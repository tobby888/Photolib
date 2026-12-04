package cn.photolib.storage.consistency;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OSS 核对缓存的两项设置：核对记录保留多久（{@code cacheTtlMinutes}），以及多久之内不再对同一个对象
 * 发 HEAD（{@code recheckIntervalMinutes}）。存在 {@code oss_consistency_setting} 的唯一一行里，
 * 重启、重新部署都不会丢。
 *
 * <p>每次读都查库：只有发起核对、打开管理页和启动清理时才读，一次主键查询，不值得再加一层内存缓存
 * （多加一层反而要处理多实例下的失效）。读库失败时退回默认值，不让设置读不到把核对整个拦下。</p>
 */
@Slf4j
@Service
public class OssConsistencySettingsService {
    /** 保留时长下限 1 小时：再短，两次核对之间几乎总是已经过期，缓存形同虚设。 */
    public static final int MIN_CACHE_TTL_MINUTES = 60;
    /** 保留时长上限 90 天：再长，「查过」这件事本身就不可信了。 */
    public static final int MAX_CACHE_TTL_MINUTES = 90 * 24 * 60;
    public static final int DEFAULT_CACHE_TTL_MINUTES = 7 * 24 * 60;
    public static final int DEFAULT_RECHECK_INTERVAL_MINUTES = 24 * 60;

    private final JdbcClient jdbc;

    public OssConsistencySettingsService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Settings current() {
        try {
            return jdbc.sql("""
                            SELECT cache_ttl_minutes, recheck_interval_minutes, updated_by, updated_at
                            FROM oss_consistency_setting WHERE id=1
                            """)
                    .query((rs, rowNum) -> new Settings(
                            rs.getInt("cache_ttl_minutes"),
                            rs.getInt("recheck_interval_minutes"),
                            rs.getObject("updated_by", Long.class),
                            rs.getObject("updated_at", LocalDateTime.class)))
                    .optional()
                    .orElseGet(OssConsistencySettingsService::defaults);
        } catch (DataAccessException exception) {
            log.warn("读取 OSS 核对设置失败，本次使用默认值", exception);
            return defaults();
        }
    }

    /**
     * 两项都要给：冷却期是否合法取决于保留时长，分开改会出现「先改的那项在旧值下越界」的半截状态。
     *
     * @return 真正变化了的项（旧值 → 新值），供审计日志记录
     */
    @Transactional
    public Map<String, Change> update(Integer cacheTtlMinutes, Integer recheckIntervalMinutes, Long operatorId) {
        if (cacheTtlMinutes == null || recheckIntervalMinutes == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "缓存保留时长和复查间隔都必须填写");
        }
        if (cacheTtlMinutes < MIN_CACHE_TTL_MINUTES || cacheTtlMinutes > MAX_CACHE_TTL_MINUTES) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "缓存保留时长必须在 1 小时到 90 天之间");
        }
        if (recheckIntervalMinutes < 0 || recheckIntervalMinutes > cacheTtlMinutes) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "复查间隔不能小于 0，也不能长于缓存保留时长（否则记录在可以复查之前就被删除了）");
        }
        Settings before = current();
        int updated = jdbc.sql("""
                        UPDATE oss_consistency_setting
                        SET cache_ttl_minutes=:ttl, recheck_interval_minutes=:recheck,
                            updated_by=:operator, updated_at=CURRENT_TIMESTAMP
                        WHERE id=1
                        """)
                .param("ttl", cacheTtlMinutes)
                .param("recheck", recheckIntervalMinutes)
                .param("operator", operatorId)
                .update();
        if (updated == 0) {
            jdbc.sql("""
                            INSERT INTO oss_consistency_setting
                                (id, cache_ttl_minutes, recheck_interval_minutes, updated_by)
                            VALUES (1, :ttl, :recheck, :operator)
                            """)
                    .param("ttl", cacheTtlMinutes)
                    .param("recheck", recheckIntervalMinutes)
                    .param("operator", operatorId)
                    .update();
        }
        Map<String, Change> changes = new LinkedHashMap<>();
        if (before.cacheTtlMinutes() != cacheTtlMinutes) {
            changes.put("cacheTtlMinutes", new Change(before.cacheTtlMinutes(), cacheTtlMinutes));
        }
        if (before.recheckIntervalMinutes() != recheckIntervalMinutes) {
            changes.put("recheckIntervalMinutes",
                    new Change(before.recheckIntervalMinutes(), recheckIntervalMinutes));
        }
        return changes;
    }

    static Settings defaults() {
        return new Settings(DEFAULT_CACHE_TTL_MINUTES, DEFAULT_RECHECK_INTERVAL_MINUTES, null, null);
    }

    /** {@code updatedBy}/{@code updatedAt} 为空表示从没改过（或读库失败退回了默认值）。 */
    public record Settings(int cacheTtlMinutes, int recheckIntervalMinutes, Long updatedBy,
                           LocalDateTime updatedAt) {
        public Duration cacheTtl() {
            return Duration.ofMinutes(cacheTtlMinutes);
        }

        public Duration recheckInterval() {
            return Duration.ofMinutes(recheckIntervalMinutes);
        }
    }

    public record Change(int from, int to) {
    }
}
