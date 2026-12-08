package cn.photolib.statistics.exportmail;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.storage.StorageProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 统计导出邮件的 Excel 下载链接（CDN / 对象存储签名链接）有效期设置。
 * 存库在单行表 {@code statistics_export_mail_setting}（id = 1），由管理员在后台面板随时调整。
 */
@Service
@RequiredArgsConstructor
public class StatisticsExportMailSettingService {
    public static final int DEFAULT_TTL_MINUTES = 1440;
    public static final int MIN_TTL_MINUTES = 5;
    public static final int MAX_TTL_MINUTES = 43_200; // 30 天

    private final JdbcClient jdbc;
    private final StorageProperties storageProperties;

    public SettingView current() {
        Row row = jdbc.sql("""
                SELECT download_ttl_minutes, updated_by_name, updated_at
                FROM statistics_export_mail_setting WHERE id = 1
                """)
                .query((rs, n) -> new Row(rs.getInt(1), rs.getString(2), rs.getObject(3, LocalDateTime.class)))
                .optional()
                .orElse(new Row(DEFAULT_TTL_MINUTES, null, null));
        return new SettingView(
                row.downloadTtlMinutes(),
                MIN_TTL_MINUTES,
                MAX_TTL_MINUTES,
                storageProperties.cdnEnabled(),
                storageProperties.cdnEnabled() ? storageProperties.cdnDomain() : null,
                row.updatedByName(),
                row.updatedAt());
    }

    public Duration downloadTtl() {
        return Duration.ofMinutes(current().downloadTtlMinutes());
    }

    @Transactional
    public SettingView update(int downloadTtlMinutes, AuthenticatedUser user) {
        if (downloadTtlMinutes < MIN_TTL_MINUTES || downloadTtlMinutes > MAX_TTL_MINUTES) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "链接有效期需在 " + formatTtlLabel(MIN_TTL_MINUTES) + " 至 " + formatTtlLabel(MAX_TTL_MINUTES) + " 之间");
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = jdbc.sql("""
                UPDATE statistics_export_mail_setting
                SET download_ttl_minutes = :minutes, updated_by = :userId,
                    updated_by_name = :userName, updated_at = :now
                WHERE id = 1
                """)
                .param("minutes", downloadTtlMinutes)
                .param("userId", user.id())
                .param("userName", user.displayName())
                .param("now", now)
                .update();
        if (updated == 0) {
            jdbc.sql("""
                    INSERT INTO statistics_export_mail_setting
                        (id, download_ttl_minutes, updated_by, updated_by_name, updated_at)
                    VALUES (1, :minutes, :userId, :userName, :now)
                    """)
                    .param("minutes", downloadTtlMinutes)
                    .param("userId", user.id())
                    .param("userName", user.displayName())
                    .param("now", now)
                    .update();
        }
        return current();
    }

    public static String formatTtlLabel(int minutes) {
        if (minutes <= 0) return "0 分钟";
        if (minutes % 1440 == 0) return (minutes / 1440) + " 天";
        if (minutes % 60 == 0) {
            int hours = minutes / 60;
            if (hours > 24 && hours % 24 != 0) {
                return (hours / 24) + " 天 " + (hours % 24) + " 小时";
            }
            return hours + " 小时";
        }
        if (minutes > 60) {
            int hours = minutes / 60;
            int rest = minutes % 60;
            return hours + " 小时 " + rest + " 分钟";
        }
        return minutes + " 分钟";
    }

    private record Row(int downloadTtlMinutes, String updatedByName, LocalDateTime updatedAt) {}

    public record SettingView(int downloadTtlMinutes, int minTtlMinutes, int maxTtlMinutes,
                              boolean cdnEnabled, String cdnDomain, String updatedByName,
                              LocalDateTime updatedAt) {}
}
