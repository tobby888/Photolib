package cn.photolib.auth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 定时清理已失效的 {@code auth_session} 历史记录。
 *
 * <p>每次刷新令牌都会新插一行会话，长期不清理会让 {@code auth_session} 表无限膨胀，
 * 拖慢会话校验与数据面板活跃会话统计。仅删除超过保留宽限期（默认 7 天）的过期或已吊销会话，
 * 按批删除以控制单次事务锁范围。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthSessionCleanupJob {
    private static final int BATCH_SIZE = 2_000;
    private static final int MAX_BATCHES_PER_RUN = 50;

    private final JdbcClient jdbc;
    private final Clock clock;

    @Value("${photolib.auth.session-cleanup-enabled:true}")
    private boolean enabled = true;

    @Value("${photolib.auth.session-retention-days:7}")
    private int retentionDays = 7;

    @Scheduled(cron = "0 35 3 * * *", zone = "Asia/Shanghai")
    public void cleanupScheduled() {
        if (!enabled) return;
        try {
            int removed = cleanup();
            if (removed > 0) {
                log.info("清理过期登录会话 {} 条", removed);
            }
        } catch (RuntimeException failure) {
            log.warn("清理过期登录会话失败", failure);
        }
    }

    public int cleanup() {
        LocalDateTime cutoff = LocalDateTime.now(clock).minusDays(Math.max(1, retentionDays));
        int totalDeleted = 0;
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
            List<Long> ids = jdbc.sql("""
                            SELECT id FROM auth_session
                            WHERE idle_expires_at < :cutoff
                               OR (revoked_at IS NOT NULL AND revoked_at < :cutoff)
                            ORDER BY id
                            LIMIT :limit
                            """)
                    .param("cutoff", cutoff)
                    .param("limit", BATCH_SIZE)
                    .query(Long.class).list();
            if (ids.isEmpty()) break;
            totalDeleted += jdbc.sql("DELETE FROM auth_session WHERE id IN (:ids)")
                    .param("ids", ids)
                    .update();
            if (ids.size() < BATCH_SIZE) break;
        }
        return totalDeleted;
    }
}
