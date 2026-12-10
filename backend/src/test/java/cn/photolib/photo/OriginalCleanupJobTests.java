package cn.photolib.photo;

import cn.photolib.admin.AdminAlertMapper;
import cn.photolib.photo.mapper.PhotoMapper;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 专门验证 {@link OriginalCleanupJob} 能真正将数据库中的 {@code original_object_key}
 * 与 {@code original_delete_after} 清为 {@code NULL}（防止 MyBatis-Plus {@code updateById}
 * 默认忽略 null 导致每晚死循环重复更新前 1000 行并阻塞后续原图清理）。
 */
@SpringBootTest
@Transactional
class OriginalCleanupJobTests {
    private static final long UPLOADER_ID = 88_701L;

    @Autowired private PhotoMapper photoMapper;
    @Autowired private AdminAlertMapper alertMapper;
    @Autowired private JdbcClient jdbc;

    private ObjectStorageService storage;
    private OriginalCleanupJob job;

    @BeforeEach
    void setUp() {
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled,
                     must_change_password, version, deleted)
                VALUES (:id, 'orig-cleanup-user', 'hash', '原图清理测试', 'ADMIN',
                        null, TRUE, FALSE, 1, FALSE)
                """).param("id", UPLOADER_ID).update();
        jdbc.sql("UPDATE photo SET deleted = 1 WHERE deleted = 0").update();
        storage = mock(ObjectStorageService.class);
        job = new OriginalCleanupJob(photoMapper, storage, alertMapper);
    }

    @Test
    void clearsOriginalColumnsToNullInDatabaseAndDoesNotRepeatOnNextRun() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 10, 0, 0);
        insertPhoto(88_711L, "originals/expired-1.jpg", now.minusHours(1));
        insertPhoto(88_712L, "originals/future-1.jpg", now.plusDays(1));
        doNothing().when(storage).delete("originals/expired-1.jpg");

        int firstRun = job.clean(now);
        assertThat(firstRun).isEqualTo(1);
        verify(storage, times(1)).delete("originals/expired-1.jpg");
        verify(storage, never()).delete("originals/future-1.jpg");

        // 关键断言：数据库里的两列必须真正变为 NULL。
        assertThat(originalObjectKey(88_711L)).isNull();
        assertThat(originalDeleteAfter(88_711L)).isNull();
        assertThat(originalObjectKey(88_712L)).isEqualTo("originals/future-1.jpg");

        // 第二次执行必须幂等：不会再次选中 88_711L，也不会产生多余 UPDATE / delete。
        int secondRun = job.clean(now.plusMinutes(1));
        assertThat(secondRun).isZero();
        verify(storage, times(1)).delete("originals/expired-1.jpg");
    }

    @Test
    void failureOnOnePhotoDoesNotBlockOthersAndDeduplicatesAdminAlerts() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 10, 0, 0);
        insertPhoto(88_721L, "originals/broken.jpg", now.minusDays(2));
        insertPhoto(88_722L, "originals/ok.jpg", now.minusDays(1));
        doThrow(new RuntimeException("OSS timeout")).when(storage).delete("originals/broken.jpg");
        doNothing().when(storage).delete("originals/ok.jpg");

        assertThat(job.clean(now)).isEqualTo(1);
        assertThat(originalObjectKey(88_721L)).isEqualTo("originals/broken.jpg");
        assertThat(originalObjectKey(88_722L)).isNull();

        // 连续多次失败只保留一条未解决告警，避免 admin_alert 表无限增长。
        assertThat(job.clean(now.plusDays(1))).isZero();
        long alertCount = jdbc.sql("""
                SELECT COUNT(*) FROM admin_alert
                WHERE type = 'ORIGINAL_CLEANUP_FAILED'
                  AND resource_type = 'PHOTO'
                  AND resource_id = '88721'
                  AND resolved = FALSE
                """).query(Long.class).single();
        assertThat(alertCount).isEqualTo(1L);
    }

    private void insertPhoto(long id, String originalKey, LocalDateTime deleteAfter) {
        LocalDateTime created = deleteAfter.minusDays(30);
        jdbc.sql("""
                INSERT INTO photo
                    (id, photographer_student_id, photographer_name, uploaded_by, taken_at, size,
                     content_type, object_key, original_object_key, original_delete_after, sha256,
                     status, title, version, deleted, created_at, updated_at)
                VALUES (:id, '20230001', '张三', :uploader, :created, 2048, 'image/jpeg',
                        :objectKey, :originalKey, :deleteAfter, :sha,
                        'AVAILABLE', '原图清理测试图片', 1, FALSE, :created, :created)
                """)
                .param("id", id)
                .param("uploader", UPLOADER_ID)
                .param("created", created)
                .param("objectKey", "photos/finished/" + id + ".jpg")
                .param("originalKey", originalKey)
                .param("deleteAfter", deleteAfter)
                .param("sha", String.format("%064x", id))
                .update();
    }

    private String originalObjectKey(long id) {
        return jdbc.sql("SELECT original_object_key FROM photo WHERE id = :id")
                .param("id", id).query(String.class).optional().orElse(null);
    }

    private LocalDateTime originalDeleteAfter(long id) {
        return jdbc.sql("SELECT original_delete_after FROM photo WHERE id = :id")
                .param("id", id).query(LocalDateTime.class).optional().orElse(null);
    }
}
