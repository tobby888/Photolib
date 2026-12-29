package cn.photolib.photo;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.openupload.OpenProjectUploadService;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 真正提交事务，让后台线程在独立测试库和本地存储里跑完整条消费路径。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:ftp-queue;MODE=MySQL;DATABASE_TO_LOWER=TRUE")
@DirtiesContext
class FtpUploadQueueIntegrationTests {
    @TempDir static Path directory;
    @Autowired OpenProjectUploadService service;
    @Autowired ObjectStorageService storage;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transactions;
    @MockitoSpyBean FtpUploadDispatcher dispatcher;

    @DynamicPropertySource
    static void directories(DynamicPropertyRegistry properties) {
        properties.add("photolib.storage.local-directory", () -> directory.resolve("objects").toString());
        properties.add("photolib.photo-processing.temporary-directory", () -> directory.resolve("work").toString());
    }

    @Test
    void onlyCommittedCameraUploadsWakeTheWorkerAndDrainToTheGallery() throws Exception {
        jdbc.sql("""
                INSERT INTO app_user (id,username,password_hash,display_name,role,enabled,must_change_password)
                VALUES (91161,'ftp-camera','unused','摄影师','ADMIN',true,false)
                """).update();
        jdbc.sql("""
                INSERT INTO project (id,title,status,created_by,public_photos_only)
                VALUES (91161,'在拍','ACTIVE',91161,true)
                """).update();
        var user = new AuthenticatedUser(91161L, "ftp-camera", "摄影师", UserRole.ADMIN, null, false);
        var ids = new ArrayList<Long>();
        for (int i = 0; i < 8; i++) {
            var bytes = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(64 + i, 48, BufferedImage.TYPE_INT_RGB), "jpg", bytes);
            byte[] jpeg = bytes.toByteArray();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jpeg));
            var ticket = service.createCameraTicket(user, 91161L, "IMG_" + i + ".jpg", jpeg.length, sha, null);
            String key = jdbc.sql("SELECT original_object_key FROM photo WHERE id=:id")
                    .param("id", ticket.photoId()).query(String.class).single();
            storage.put(key, new ByteArrayInputStream(jpeg), jpeg.length, "image/jpeg");
            ids.add(ticket.photoId());
        }

        transactions.executeWithoutResult(tx -> {
            service.completeCameraUpload(user, ids.getFirst());
            assertThat(queued()).isOne();
            tx.setRollbackOnly();
        });
        assertThat(queued()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo WHERE status='UPLOADING'")
                .query(Integer.class).single()).isEqualTo(ids.size());
        verify(dispatcher, never()).photosReady(any());

        transactions.executeWithoutResult(tx -> {
            ids.forEach(id -> service.completeCameraUpload(user, id));
            assertThat(queued()).isEqualTo(ids.size());
            verify(dispatcher, never()).photosReady(any());
        });
        verify(dispatcher, times(ids.size())).photosReady(any());
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT id FROM photo WHERE status='AVAILABLE' AND thumbnail_object_key IS NOT NULL")
                        .query(Long.class).list()).containsExactlyInAnyOrderElementsOf(ids));
        assertThat(queued()).isZero();
    }

    private int queued() {
        return jdbc.sql("SELECT COUNT(*) FROM photo_ftp_queue").query(Integer.class).single();
    }
}
