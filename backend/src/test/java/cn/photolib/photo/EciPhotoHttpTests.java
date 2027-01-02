package cn.photolib.photo;

import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.storage.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:eci;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "photolib.storage.image-target-bytes=" + EciPhotoHttpTests.TARGET_BYTES,
        "server.address=${photolib.test-ip:127.0.0.1}", "photolib.eci.enabled=true",
        "photolib.eci.region-id=cn-hangzhou", "photolib.eci.v-switch-id=vsw-test",
        "photolib.eci.security-group-id=sg-test", "photolib.eci.deployment-id=photolib-test",
        "photolib.eci.main-url=http://10.0.0.1:8080", "photolib.eci.bucket=test-bucket",
        "photolib.eci.access-key-id=test", "photolib.eci.access-key-secret=test"
})
@DirtiesContext
class EciPhotoHttpTests {
    static final int TARGET_BYTES = 64 * 1024;
    private static final String API = "/api/v1/internal/eci";
    @TempDir static Path directory;
    @Autowired WebApplicationContext context;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectStorageService storage;
    @Autowired PhotoMapper photos;
    @Autowired EciSession session;
    @MockitoSpyBean PhotoProcessingService processing;
    @MockitoBean EciCloud cloud;
    @MockitoBean EciScaler scaler;
    @MockitoBean PhotoUploadDispatcher dispatcher;
    @LocalServerPort int port;
    MockMvc mvc;
    byte[] jpeg;
    byte[] largeJpeg;

    @DynamicPropertySource
    static void directories(DynamicPropertyRegistry properties) {
        properties.add("photolib.storage.local-directory", () -> directory.resolve("objects").toString());
        properties.add("photolib.photo-processing.temporary-directory", () -> directory.resolve("work").toString());
    }

    @BeforeEach
    void setup() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("DELETE FROM photo_processing_queue").update();
        jdbc.sql("""
                INSERT INTO app_user (id,username,password_hash,display_name,role,enabled,must_change_password)
                VALUES (95301,'eci','unused','摄影师','ADMIN',true,false)
                ON DUPLICATE KEY UPDATE enabled=true
                """).update();
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "jpg", bytes);
        jpeg = bytes.toByteArray();
        var image = new BufferedImage(384, 384, BufferedImage.TYPE_BYTE_GRAY);
        new Random(1).nextBytes(((DataBufferByte) image.getRaster().getDataBuffer()).getData());
        bytes.reset();
        ImageIO.write(image, "jpg", bytes);
        largeJpeg = bytes.toByteArray();
        session.start("test-session", 2);
    }

    private void enqueue(long id, String type, byte[] bytes, boolean interactive) {
        String key = "temporary/photos/eci/" + id;
        storage.put(key, new ByteArrayInputStream(bytes), bytes.length, type);
        jdbc.sql("""
                INSERT INTO photo (id,photographer_student_id,photographer_name,uploaded_by,taken_at,size,
                    content_type,object_key,original_object_key,sha256,status,title,version,deleted)
                VALUES (:id,'20230001','摄影师',95301,CURRENT_TIMESTAMP,:size,:type,:key,:original,:sha,
                        'PROCESSING','ECI 测试',1,0)
                """).param("id",id).param("size",bytes.length).param("type", type)
                .param("key","photos/eci/" + id + ".jpg").param("original", key).param("sha","0".repeat(64)).update();
        photos.enqueuePhoto(id, interactive);
    }

    private MockHttpServletRequestBuilder worker(String path) {
        return post(API + path).header("Authorization", "Bearer test-session")
                .with(req -> { req.setRemoteAddr("10.0.0.9"); return req; });
    }

    @Test
    void requiresPrivateDirectConnectionAndInstanceCredentials() throws Exception {
        mvc.perform(post(API + "/claim").header("Authorization", "Bearer test-session")
                .with(req -> { req.setRemoteAddr("203.0.113.2"); return req; })).andExpect(status().isUnauthorized());
        mvc.perform(worker("/claim").header("X-Forwarded-For", "10.0.0.8")).andExpect(status().isUnauthorized());
        mvc.perform(post(API + "/claim").header("Authorization", "Bearer wrong")
                .with(req -> { req.setRemoteAddr("10.0.0.9"); return req; })).andExpect(status().isUnauthorized());
        mvc.perform(get(API + "/native/processor").header("Authorization", "Bearer test-session")
                .with(req -> { req.setRemoteAddr("10.0.0.9"); return req; })).andExpect(status().isNotFound());
        mvc.perform(worker("/claim")).andExpect(status().isNoContent());
    }

    @Test
    void smallAndExactTargetJpegsStayInTheLocalQueue() throws Exception {
        for (long id = 95400; id < 95411; id++) enqueue(id, "image/jpeg", jpeg, true);
        enqueue(95411, "image/jpeg", new byte[TARGET_BYTES], false);
        assertThat(photos.countEciPhotos(TARGET_BYTES)).isZero();
        assertThat(photos.nextEciPhoto(TARGET_BYTES)).isNull();
        mvc.perform(worker("/claim")).andExpect(status().isNoContent());
        assertThat(photos.nextPhoto()).isEqualTo(95400L);
        assertThat(photos.countEciPhotos(TARGET_BYTES - 1)).isOne();
        assertThat(photos.nextEciPhoto(TARGET_BYTES - 1)).isEqualTo(95411L);
    }

    @Test
    void actualSmallJpegStaysLocalEvenIfQueuedSizeIsStale() throws Exception {
        enqueue(95412, "image/jpeg", jpeg, false);
        jdbc.sql("UPDATE photo SET size=:size WHERE id=95412").param("size", TARGET_BYTES + 1).update();
        mvc.perform(worker("/claim")).andExpect(status().isNoContent());
        available(95412);
        assertThat(read("photos/eci/95412.jpg")).isEqualTo(jpeg);
    }

    @Test
    void oneQueueIncludesOnlyEligibleBacklogAndRejectsLateResults() throws Exception {
        enqueue(95310, "image/png", new byte[TARGET_BYTES + 1], false);
        enqueue(95311, ImageUploadPolicy.RAW, raw(), false);
        enqueue(95312, "image/jpeg", largeJpeg, true);
        assertThat(photos.countEciPhotos(TARGET_BYTES)).isEqualTo(2);
        assertThat(photos.nextPhoto()).isEqualTo(95312L);
        var response = mvc.perform(worker("/claim")).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getContentAsByteArray()).isEqualTo(largeJpeg);
        assertThat(response.getHeader("X-Target-Bytes")).isEqualTo(String.valueOf(TARGET_BYTES));
        assertThat(photos.nextPhoto()).isEqualTo(95310L);
        assertThat(photos.nextEciPhoto(TARGET_BYTES)).isEqualTo(95311L);
        assertThat(photos.countEciPhotos(TARGET_BYTES)).isOne();
        assertThat(processing.isInFlight(95312L)).isTrue();
        String path = "/jobs/" + response.getHeader("X-Job-Id");
        mvc.perform(worker(path + "/result").contentType("image/jpeg").content(jpeg)).andExpect(status().isNoContent());
        mvc.perform(worker(path + "/fail")).andExpect(status().isConflict());
        mvc.perform(worker(path + "/result").contentType("image/jpeg").content(jpeg)).andExpect(status().isConflict());
        available(95312);
        assertThat(session.lastResult()).isNotNull();
        assertThat(read("photos/eci/95312.jpg")).isEqualTo(jpeg);
    }

    @Test
    void failedAndInvalidResultsFallBackToLocalWithoutLosingTheOriginal() throws Exception {
        enqueue(95320, ImageUploadPolicy.RAW, raw(), false);
        enqueue(95321, "image/jpeg", largeJpeg, false);
        String first = mvc.perform(worker("/claim")).andReturn().getResponse().getHeader("X-Job-Id");
        String second = mvc.perform(worker("/claim")).andReturn().getResponse().getHeader("X-Job-Id");
        mvc.perform(worker("/jobs/" + first + "/fail")).andExpect(status().isNoContent());
        mvc.perform(worker("/jobs/" + second + "/result").contentType("image/jpeg")
                .content(new byte[]{1, 2, 3})).andExpect(status().isNoContent());
        available(95320);
        available(95321);
        assertThat(session.lastResult()).isNull();
        assertThat(photos.selectById(95320L).getContentType()).isEqualTo("image/jpeg");
        assertThat(read("temporary/photos/eci/95320")).isEqualTo(raw());
        assertThat(read("photos/eci/95321.jpg").length).isBetween(1, TARGET_BYTES);
    }

    private void available(long id) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(processing.isInFlight(id)).isFalse();
            var photo = photos.selectById(id);
            assertThat(photo.getStatus()).isEqualTo(PhotoStatus.AVAILABLE);
            assertThat(photo.getThumbnailObjectKey()).isNotNull();
        });
    }

    private byte[] read(String key) throws Exception {
        try (var stream = storage.open(key)) {
            return stream.readAllBytes();
        }
    }

    private byte[] raw() throws Exception {
        try (var in = getClass().getResourceAsStream("/camera/portrait.dng")) {
            return in.readAllBytes();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "photolib.test-worker", matches = ".+")
    void liveGoWorkerReturnsRawAndJpegOverPrivateHttp() throws Exception {
        enqueue(95330, ImageUploadPolicy.RAW, raw(), false);
        enqueue(95331, "image/jpeg", largeJpeg, false);
        String platform = System.getProperty("os.name").startsWith("Mac") ? "darwin-aarch64" : "linux-x86_64";
        var builder = new ProcessBuilder(System.getProperty("photolib.test-worker"))
                .directory(Path.of("target/classes/native", platform).toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("PHOTOLIB_TOKEN", "test-session");
        builder.environment().put("PHOTOLIB_WORKERS", "2");
        builder.environment().put("PHOTOLIB_URL", "http://" + System.getProperty("photolib.test-ip") + ":" + port);
        Process worker = builder.start();
        try {
            available(95330);
            available(95331);
            verify(processing, times(2)).finishRemote(any(), notNull());
            assertThat(photos.selectById(95330L).getWidth()).isEqualTo(64);
            assertThat(photos.selectById(95330L).getHeight()).isEqualTo(96);
            assertThat(read("photos/eci/95331.jpg").length).isBetween(1, TARGET_BYTES);
        } finally {
            worker.destroyForcibly().waitFor();
        }
    }
}
