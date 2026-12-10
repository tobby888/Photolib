package cn.photolib.statistics;

import cn.photolib.storage.ObjectStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 定时清理已过期的导出产物对象（{@code exports/*.zip} 与 {@code exports/*.xlsx}）。
 *
 * <p>{@link ExportService} 在任务成功时将 {@code expires_at} 设为 1 天后，过期后接口不再签发下载链接，
 * 但此前没有定时任务删除对象存储中的大文件（批量图片 ZIP 单包可达 2 GB 以上）。本任务每小时按批
 * 删除过期对象并清空 {@code object_key}，保留任务元数据行供追溯。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExpiredExportCleanupJob {
    static final int BATCH_SIZE = 200;
    static final int MAX_BATCHES_PER_RUN = 20;

    private final JdbcClient jdbc;
    private final ObjectStorageService storage;

    @Value("${photolib.statistics.expired-export-cleanup-enabled:true}")
    private boolean enabled = true;

    @Scheduled(cron = "0 40 * * * *", zone = "Asia/Shanghai")
    public void cleanExpiredExports() {
        if (!enabled) return;
        int cleaned = clean(LocalDateTime.now());
        if (cleaned > 0) {
            log.info("已清理 {} 个过期的导出存储对象", cleaned);
        }
    }

    int clean(LocalDateTime now) {
        int cleaned = 0;
        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            List<ExpiredExport> candidates = jdbc.sql("""
                            SELECT id, object_key
                            FROM export_job
                            WHERE status = 'SUCCEEDED'
                              AND object_key IS NOT NULL
                              AND expires_at IS NOT NULL
                              AND expires_at < :now
                            ORDER BY expires_at ASC, id ASC
                            LIMIT :limit
                            """)
                    .param("now", now)
                    .param("limit", BATCH_SIZE)
                    .query((rs, n) -> new ExpiredExport(rs.getString("id"), rs.getString("object_key")))
                    .list();
            if (candidates.isEmpty()) {
                break;
            }
            int batchCleaned = 0;
            for (ExpiredExport item : candidates) {
                try {
                    storage.delete(item.objectKey());
                    int updated = jdbc.sql("""
                                    UPDATE export_job
                                    SET object_key = NULL, updated_at = :now
                                    WHERE id = :id AND object_key = :objectKey
                                    """)
                            .param("now", now)
                            .param("id", item.id())
                            .param("objectKey", item.objectKey())
                            .update();
                    if (updated > 0) {
                        cleaned++;
                        batchCleaned++;
                    }
                } catch (Exception ex) {
                    log.warn("清理过期导出对象失败: jobId={}, objectKey={}", item.id(), item.objectKey(), ex);
                }
            }
            if (candidates.size() < BATCH_SIZE || batchCleaned == 0) {
                break;
            }
        }
        return cleaned;
    }

    private record ExpiredExport(String id, String objectKey) {
    }
}
