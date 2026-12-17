package cn.photolib.openupload;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.common.error.BusinessException;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.photo.PhotoProcessingWorkspace;
import cn.photolib.photo.PhotoTags;
import cn.photolib.photo.PublicPhoto;
import cn.photolib.photo.batch.BatchStatus;
import cn.photolib.photo.batch.BatchUploadService;
import cn.photolib.project.ProjectService;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 开放项目上传的 ZIP：与站内批量上传、上传链接是同一个解包器和同一张批次表。解包必须在事务之外跑，
 * 所以这个类不是 {@code @Transactional} 的，夹具靠 {@link #cleanUp} 自己收拾（与 {@code ProjectShareZipUploadTests} 同一个写法）。
 */
@SpringBootTest
class OpenProjectZipUploadTests {
    private static final long MINISTER_ID = 9_901L;
    private static final long MEMBER_ID = 9_902L;
    private static final String MEMBER_SUB = "idp-zip-9902";

    @Autowired private OpenProjectUploadService service;
    @Autowired private ProjectService projectService;
    @Autowired private ObjectStorageService storage;
    @Autowired private PhotoProcessingWorkspace workspace;
    @Autowired private JdbcClient jdbc;
    @Autowired @Qualifier("photoProcessingExecutor") private ThreadPoolTaskExecutor processingExecutor;
    @MockitoBean private IdpStudentIdDirectory studentIds;

    private AuthenticatedUser member;
    private ProjectEntity project;

    @BeforeEach
    void setUp() {
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password,
                     version, deleted, idp_sub)
                VALUES (:id, 'zip-open-minister', 'hash', '打包部长', 'MINISTER', null, TRUE, FALSE, 1, FALSE, null),
                       (:member, 'zip-open-member', 'hash', '周本人', 'MINISTER', null, TRUE, FALSE, 1, FALSE, :sub)
                """).param("id", MINISTER_ID).param("member", MEMBER_ID).param("sub", MEMBER_SUB).update();
        AuthenticatedUser minister = new AuthenticatedUser(MINISTER_ID, "zip-open-minister", "打包部长",
                UserRole.MINISTER, null, false);
        member = new AuthenticatedUser(MEMBER_ID, "zip-open-member", "周本人", UserRole.MINISTER, null, false, 33L,
                "OPEN_UPLOADER", "开放上传", DataScope.GLOBAL, Set.of(PermissionCode.PROJECT_OPEN_UPLOAD), Set.of());
        project = projectService.create("打包开放选题", "说明", ProjectStatus.ACTIVE, minister);
        // 选题设了预设标签；文件夹识别出来的不在预设里，照样能交——与上传链接同一条规则。
        jdbc.sql("UPDATE project SET tags_json = '[\"合影\"]' WHERE id = :id").param("id", project.getId()).update();
        when(studentIds.lookup(eq(MEMBER_SUB), anyBoolean()))
                .thenReturn(new IdpStudentIdDirectory.StudentIdRecord("S2023200"));
    }

    @AfterEach
    void cleanUp() {
        // 用例中途失败时也要等工作线程释放临时文件，尤其是 Windows 上。
        await().pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(30))
                .until(() -> processingExecutor.getActiveCount() == 0
                        && processingExecutor.getThreadPoolExecutor().getQueue().isEmpty());
        jdbc.sql("""
                SELECT temp_local_path FROM photo_upload_item
                WHERE batch_id IN (SELECT id FROM photo_upload_batch WHERE created_by = :user)
                  AND temp_local_path IS NOT NULL
                """).param("user", MEMBER_ID).query(String.class).list().forEach(value -> {
            Path path = Path.of(value);
            if (Files.exists(path)) workspace.deleteBatchFile(path);
        });
        jdbc.sql("""
                DELETE FROM photo_upload_item WHERE batch_id IN
                    (SELECT id FROM photo_upload_batch WHERE created_by = :user)
                """).param("user", MEMBER_ID).update();
        jdbc.sql("DELETE FROM photo_upload_batch WHERE created_by = :user").param("user", MEMBER_ID).update();
        jdbc.sql("DELETE FROM worklog_review_log WHERE worklog_id IN (SELECT id FROM worklog WHERE user_id = :user)")
                .param("user", MEMBER_ID).update();
        jdbc.sql("DELETE FROM worklog WHERE user_id = :user").param("user", MEMBER_ID).update();
        jdbc.sql("""
                SELECT original_object_key, object_key, thumbnail_object_key
                FROM photo WHERE uploaded_by = :user
                """).param("user", MEMBER_ID).query().listOfRows().forEach(row -> {
            for (Object key : row.values()) {
                if (key instanceof String path) storage.delete(path);
            }
        });
        jdbc.sql("DELETE FROM photo_project WHERE project_id = :project").param("project", project.getId()).update();
        jdbc.sql("DELETE FROM photo WHERE uploaded_by = :user").param("user", MEMBER_ID).update();
        jdbc.sql("DELETE FROM project WHERE id = :project").param("project", project.getId()).update();
        jdbc.sql("DELETE FROM audit_log WHERE operator_id IN (:users)")
                .param("users", List.of(MINISTER_ID, MEMBER_ID)).update();
        jdbc.sql("DELETE FROM app_user WHERE id IN (:users)").param("users", List.of(MINISTER_ID, MEMBER_ID)).update();
    }

    private OpenProjectUploadService.OwnBatch uploadZip(String name, boolean publicPhoto, String... paths)
            throws IOException {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(archive)) {
            // 生成能通过真实解码和魔数校验的 JPEG。尺寸各异，避免同一批被 SHA-256 查重。
            for (int i = 0; i < paths.length; i++) {
                zip.putNextEntry(new ZipEntry(paths[i]));
                var image = new BufferedImage(64 + i, 48, BufferedImage.TYPE_INT_RGB);
                assertThat(ImageIO.write(image, "jpeg", zip)).isTrue();
                zip.closeEntry();
            }
        }
        byte[] bytes = archive.toByteArray();
        BatchUploadService.BatchTicket ticket = service.createZipTicket(member, project.getId(),
                new OpenProjectUploadService.ZipCommand(name, (long) bytes.length, publicPhoto));
        String archiveKey = jdbc.sql("SELECT archive_object_key FROM photo_upload_batch WHERE id=:id")
                .param("id", ticket.batchId()).query(String.class).single();
        storage.put(archiveKey, new ByteArrayInputStream(bytes), bytes.length, "application/zip");
        // completeZip 提交后已触发异步解包，再手动 processZip 会让两个线程争抢同一批次。
        service.completeZip(member, ticket.batchId());
        var extracted = awaitBatch(ticket.batchId());
        assertThat(extracted.status()).as("解包结果 %s", extracted).isEqualTo(BatchStatus.WAITING_METADATA);
        assertThat(extracted.items()).hasSize(paths.length);
        return extracted;
    }

    private OpenProjectUploadService.OwnBatch awaitBatch(String batchId) {
        return await().alias("ZIP 批次 " + batchId)
                .atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20))
                .until(() -> service.batchStatus(member, batchId), batch -> batch.status() != BatchStatus.PROCESSING);
    }

    private void assertUploaded(OpenProjectUploadService.OwnBatch extracted) {
        // PROCESSING 期间也能申报工时，必须等照片全部入库后再验证本人和公共照片的区别。
        var finished = awaitBatch(extracted.batchId());
        assertThat(finished.status()).as("批次处理结果 %s", finished).isEqualTo(BatchStatus.SUCCEEDED);
        assertThat(finished.successCount()).isEqualTo(extracted.items().size());
        assertThat(finished.failureCount()).isZero();
    }

    @Test
    void aZipLandsInTheAlbumAndLibraryUnderTheMembersOwnNameWithConfirmedFolderTags() throws Exception {
        var extracted = uploadZip("运动会.zip", false, "运动会/开幕式/1.jpg", "运动会/2.jpg", "3.jpg");
        assertThat(extracted.items())
                .extracting(OpenProjectUploadService.OwnBatchItem::originalFileName,
                        OpenProjectUploadService.OwnBatchItem::folderPath)
                .containsExactly(tuple("1.jpg", "运动会/开幕式"), tuple("2.jpg", "运动会"), tuple("3.jpg", null));
        List<Long> ids = extracted.items().stream().map(OpenProjectUploadService.OwnBatchItem::itemId).toList();

        assertThatThrownBy(() -> service.finishZip(member, extracted.batchId(), null, List.of(),
                Map.of(ids.get(0), List.of("deprecated"))))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("保留标签");

        service.finishZip(member, extracted.batchId(), null, List.of("合影"),
                Map.of(ids.get(0), List.of("运动会", "开幕式"), ids.get(1), List.of("运动会")));
        assertUploaded(extracted);

        record Landed(Long projectId, String name, String studentId, Long uploadedBy, Object shareLink, String tags,
                      long albums) {
        }
        List<Landed> photos = jdbc.sql("""
                        SELECT p.project_id, p.photographer_name, p.photographer_student_id, p.uploaded_by,
                               p.share_link_id, p.tags_json,
                               (SELECT COUNT(*) FROM photo_project pp WHERE pp.photo_id = p.id
                                  AND pp.project_id = :project)
                        FROM photo p WHERE p.uploaded_by = :user ORDER BY p.id
                        """).param("user", MEMBER_ID).param("project", project.getId())
                .query((rs, n) -> new Landed(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getObject(5), rs.getString(6), rs.getLong(7))).list();
        assertThat(photos).hasSize(3).allSatisfy(photo -> {
            assertThat(photo.projectId()).isEqualTo(project.getId());
            assertThat(photo.albums()).isEqualTo(1);
            assertThat(photo.name()).isEqualTo("周本人");
            assertThat(photo.studentId()).isEqualTo("S2023200");
            assertThat(photo.uploadedBy()).isEqualTo(MEMBER_ID);
            assertThat(photo.shareLink()).isNull();
        });
        assertThat(photos).extracting(photo -> PhotoTags.parse(photo.tags()))
                .containsExactly(List.of("运动会", "开幕式"), List.of("运动会"), List.of("合影"));
        // 交过图之后才能申报工时：ZIP 落成的图同样算数。
        assertThat(service.declareWorklog(member, project.getId(), new OpenProjectUploadService.WorklogDeclaration(
                java.time.LocalDate.now(), 120, 0, null)).memberStudentId()).isEqualTo("S2023200");
    }

    @Test
    void aZipUploadedAsPublicPhotosRecordsPublicPhotographerAndDoesNotUnlockWorklogs() throws Exception {
        var extracted = uploadZip("风光.zip", true, "风光/1.jpg", "2.jpg");
        List<Long> ids = extracted.items().stream().map(OpenProjectUploadService.OwnBatchItem::itemId).toList();
        service.finishZip(member, extracted.batchId(), null, List.of("公共素材"),
                Map.of(ids.get(0), List.of("风光")), true);
        assertUploaded(extracted);

        record Landed(String name, String studentId, Long uploadedBy, String tags) {}
        List<Landed> photos = jdbc.sql("""
                        SELECT photographer_name, photographer_student_id, uploaded_by, tags_json
                        FROM photo WHERE uploaded_by = :user AND project_id = :project ORDER BY id
                        """).param("user", MEMBER_ID).param("project", project.getId())
                .query((rs, n) -> new Landed(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4))).list();
        assertThat(photos).hasSize(2).allSatisfy(photo -> {
            assertThat(photo.name()).isEqualTo(PublicPhoto.PHOTOGRAPHER_NAME);
            assertThat(photo.studentId()).isEqualTo(PublicPhoto.PHOTOGRAPHER_STUDENT_ID);
            assertThat(photo.uploadedBy()).isEqualTo(MEMBER_ID);
        });
        assertThat(photos).extracting(photo -> PhotoTags.parse(photo.tags()))
                .containsExactly(List.of("风光"), List.of("公共素材"));
        // 公共照片 ZIP 不解锁本人申报工时。
        assertThatThrownBy(() -> service.declareWorklog(member, project.getId(),
                new OpenProjectUploadService.WorklogDeclaration(java.time.LocalDate.now(), 60, 0, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("请先在这个选题上传自己的照片");
    }
}
