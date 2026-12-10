package cn.photolib.statistics;

import cn.photolib.storage.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@SpringBootTest
@Transactional
class ExpiredExportCleanupJobTests {
    private static final long OWNER_ID = 93_101L;

    @Autowired private JdbcClient jdbc;

    private ObjectStorageService storage;
    private ExpiredExportCleanupJob cleanupJob;

    @BeforeEach
    void setUp() {
        jdbc.sql("""
                INSERT INTO app_user (id, username, password_hash, display_name, role, enabled, must_change_password)
                VALUES (:id, 'export-cleanup', 'x', '导出清理测试', 'ADMIN', TRUE, FALSE)
                """).param("id", OWNER_ID).update();
        jdbc.sql("DELETE FROM export_job").update();
        storage = mock(ObjectStorageService.class);
        cleanupJob = new ExpiredExportCleanupJob(jdbc, storage);
    }

    @Test
    void deletesExpiredSucceededExportObjectsAndClearsObjectKey() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 10, 12, 0);
        insertJob("EXP1", "SUCCEEDED", "exports/EXP1.zip", now.minusHours(2));
        insertJob("EXP2", "SUCCEEDED", "exports/EXP2.xlsx", now.plusHours(2));
        insertJob("EXP3", "FAILED", "exports/EXP3.zip", now.minusHours(2));
        doNothing().when(storage).delete("exports/EXP1.zip");

        int cleaned = cleanupJob.clean(now);

        assertThat(cleaned).isEqualTo(1);
        verify(storage).delete("exports/EXP1.zip");
        verify(storage, never()).delete("exports/EXP2.xlsx");
        verify(storage, never()).delete("exports/EXP3.zip");
        assertThat(objectKey("EXP1")).isNull();
        assertThat(objectKey("EXP2")).isEqualTo("exports/EXP2.xlsx");
        assertThat(objectKey("EXP3")).isEqualTo("exports/EXP3.zip");

        // 幂等复跑不再重复删除。
        assertThat(cleanupJob.clean(now.plusMinutes(5))).isZero();
    }

    @Test
    void continuesCleaningRemainingJobsWhenSingleDeleteFails() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 10, 12, 0);
        insertJob("FAIL1", "SUCCEEDED", "exports/FAIL1.zip", now.minusHours(3));
        insertJob("OK1", "SUCCEEDED", "exports/OK1.zip", now.minusHours(1));
        doThrow(new RuntimeException("transient oss error")).when(storage).delete("exports/FAIL1.zip");
        doNothing().when(storage).delete("exports/OK1.zip");

        assertThat(cleanupJob.clean(now)).isEqualTo(1);
        assertThat(objectKey("FAIL1")).isEqualTo("exports/FAIL1.zip");
        assertThat(objectKey("OK1")).isNull();
    }

    private void insertJob(String id, String status, String objectKey, LocalDateTime expiresAt) {
        LocalDateTime createdAt = expiresAt.minusDays(1);
        jdbc.sql("""
                INSERT INTO export_job
                    (id, type, status, progress, object_key, expires_at, created_by, created_at, updated_at)
                VALUES (:id, 'PHOTO_BATCH', :status, 100, :objectKey, :expiresAt, :owner, :createdAt, :createdAt)
                """)
                .param("id", id)
                .param("status", status)
                .param("objectKey", objectKey)
                .param("expiresAt", expiresAt)
                .param("owner", OWNER_ID)
                .param("createdAt", createdAt)
                .update();
    }

    private String objectKey(String id) {
        return jdbc.sql("SELECT object_key FROM export_job WHERE id = :id")
                .param("id", id).query(String.class).optional().orElse(null);
    }
}
