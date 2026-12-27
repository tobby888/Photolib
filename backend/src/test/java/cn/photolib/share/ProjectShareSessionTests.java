package cn.photolib.share;

import cn.photolib.common.error.BusinessException;
import cn.photolib.share.mapper.ProjectShareLinkMapper;
import cn.photolib.storage.ObjectStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** 在密码校验返回前修改链接，模拟另一请求在耗时的 BCrypt 期间提交了变更。 */
@SpringBootTest
class ProjectShareSessionTests {
    private static final String TOKEN = "01A12345678901234567890123";

    @Autowired private ProjectShareService service;
    @Autowired private ProjectShareUploadService uploads;
    @Autowired private ProjectShareLinkMapper links;
    @Autowired private JdbcClient jdbc;
    @MockitoSpyBean private ObjectStorageService storage;
    @MockitoBean private PasswordEncoder passwords;

    @BeforeEach
    void seed() {
        jdbc.sql("""
                INSERT INTO app_user(id, username, password_hash, display_name, role, enabled, must_change_password)
                VALUES (77431, 'session-minister', 'hash', '分享部长', 'MINISTER', TRUE, FALSE)
                """).update();
        jdbc.sql("INSERT INTO project(id, title, status, created_by) VALUES (77432, '分享选题', 'ACTIVE', 77431)")
                .update();
        jdbc.sql("""
                INSERT INTO project_share_link(id, token, project_id, password_hash, created_by)
                VALUES (77433, :token, 77432, 'old-hash', 77431)
                """).param("token", TOKEN).update();
    }

    @AfterEach
    void cleanUp() {
        jdbc.sql("DELETE FROM photo_project WHERE project_id = 77432").update();
        jdbc.sql("DELETE FROM photo WHERE share_link_id = 77433").update();
        jdbc.sql("DELETE FROM project_share_session WHERE link_id = 77433").update();
        jdbc.sql("DELETE FROM project_share_link WHERE id = 77433").update();
        jdbc.sql("DELETE FROM project WHERE id = 77432").update();
        jdbc.sql("DELETE FROM app_user WHERE id = 77431").update();
    }

    @Test
    void editingAnEarlierLinkSnapshotPreservesConcurrentGuestCounters() {
        var earlier = links.selectById(77433L);
        jdbc.sql("""
                UPDATE project_share_link SET upload_count=3, view_count=2, last_viewed_at=CURRENT_TIMESTAMP
                WHERE id=77433
                """).update();
        earlier.setName("活动照片");
        assertThat(links.updateById(earlier)).isOne();
        var current = links.selectById(77433L);
        assertThat(current.getName()).isEqualTo("活动照片");
        assertThat(current.getViewCount()).isEqualTo(2);
        assertThat(current.getUploadCount()).isEqualTo(3);
        assertThat(current.getLastViewedAt()).isNotNull();
    }

    @Test
    void resetDuringStorageCheckRollsBackSubmissionAndCounter() {
        jdbc.sql("UPDATE project_share_link SET purpose='UPLOAD' WHERE id=77433").update();
        when(passwords.matches("share-pass", "old-hash")).thenReturn(true);
        var session = service.openSession(TOKEN, "share-pass", new ProjectShareService.GuestIdentity("访客", "202301"));
        var guest = service.resolveGuestContext(TOKEN, session.sessionToken());
        var ticket = uploads.createTicket(guest, new ProjectShareUploadService.TicketCommand(
                "photo.jpg", "image/jpeg", 1024L, "9ab1".repeat(16), null));
        String key = jdbc.sql("SELECT original_object_key FROM photo WHERE id=:id")
                .param("id", ticket.photoId()).query(String.class).single();
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            jdbc.sql("UPDATE project_share_link SET password_hash='new-hash' WHERE id=77433").update();
            jdbc.sql("DELETE FROM project_share_session WHERE link_id=77433").update();
            return new ObjectStorageService.ObjectInfo(1024L, "image/jpeg");
        }).when(storage).stat(key);
        assertThatThrownBy(() -> uploads.complete(guest, ticket.photoId(),
                new ProjectShareUploadService.CompleteCommand(null, null)))
                .isInstanceOf(BusinessException.class).hasMessageContaining("分享访问已过期");
        assertThat(jdbc.sql("SELECT status FROM photo WHERE id=:id").param("id", ticket.photoId())
                .query(String.class).single()).isEqualTo("UPLOADING");
        assertThat(jdbc.sql("SELECT upload_count FROM project_share_link WHERE id=77433")
                .query(Long.class).single()).isZero();
    }

    @Test
    void passwordResetWhileCheckingTheOldPasswordPreventsSessionCreation() {
        changeWhileVerifying("UPDATE project_share_link SET password_hash = 'new-hash' WHERE id = 77433");
        assertRejected("密码不正确");
    }

    @Test
    void revocationWhileCheckingThePasswordPreventsSessionCreation() {
        changeWhileVerifying("UPDATE project_share_link SET deleted = 1 WHERE id = 77433");
        assertRejected("不存在或已被撤销");
    }

    @Test
    void expiryWhileCheckingThePasswordPreventsSessionCreation() {
        changeWhileVerifying("UPDATE project_share_link SET expires_at = '2000-01-01 00:00:00' WHERE id = 77433");
        assertRejected("不存在或已被撤销");
    }

    @Test
    void sessionUsesCurrentPermissionsAfterPasswordCheck() {
        changeWhileVerifying("UPDATE project_share_link SET allow_download = TRUE WHERE id = 77433");
        assertThat(service.openSession(TOKEN, "share-pass", null).access().allowDownload()).isTrue();
        assertThat(viewCount()).isOne();
    }

    private void changeWhileVerifying(String sql) {
        when(passwords.matches("share-pass", "old-hash")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(jdbc.sql(sql).update()).isOne();
            return true;
        });
    }

    private void assertRejected(String message) {
        assertThatThrownBy(() -> service.openSession(TOKEN, "share-pass", null))
                .isInstanceOf(BusinessException.class).hasMessageContaining(message);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM project_share_session WHERE link_id = 77433")
                .query(Long.class).single()).isZero();
        assertThat(viewCount()).isZero();
    }

    private long viewCount() {
        return jdbc.sql("SELECT view_count FROM project_share_link WHERE id = 77433").query(Long.class).single();
    }
}
