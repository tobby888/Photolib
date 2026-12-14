package cn.photolib.common.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 进程内 Caffeine 缓存配置。
 *
 * <p>默认值在构造器内兜底，确保未显式配置环境变量的部署与单测都能直接获得合理 TTL，
 * 运维侧也可按需通过环境变量微调或将 {@code photolib.cache.enabled=false} 一键关闭。</p>
 */
@ConfigurationProperties(prefix = "photolib.cache")
public record CacheProperties(
        Boolean enabled,
        Duration authSessionTtl,
        Duration permissionGroupTtl,
        Duration brandingTtl,
        Duration campusTtl,
        Duration unreadCountTtl,
        Duration uploadLimitTtl,
        Duration docTtl,
        Duration teachingTtl,
        Duration directoryTtl,
        Duration userOptionTtl,
        Duration dashboardLayoutTtl,
        Duration dashboardMetricsTtl,
        Duration mailTemplateTtl,
        Duration photoFilterTtl,
        Duration statisticsTtl,
        Duration idpStudentIdTtl
) {
    public CacheProperties {
        enabled = enabled == null ? Boolean.TRUE : enabled;
        authSessionTtl = positiveOrDefault(authSessionTtl, Duration.ofSeconds(30));
        permissionGroupTtl = positiveOrDefault(permissionGroupTtl, Duration.ofMinutes(5));
        brandingTtl = positiveOrDefault(brandingTtl, Duration.ofMinutes(10));
        campusTtl = positiveOrDefault(campusTtl, Duration.ofMinutes(10));
        unreadCountTtl = positiveOrDefault(unreadCountTtl, Duration.ofMinutes(5));
        uploadLimitTtl = positiveOrDefault(uploadLimitTtl, Duration.ofMinutes(5));
        docTtl = positiveOrDefault(docTtl, Duration.ofMinutes(5));
        teachingTtl = positiveOrDefault(teachingTtl, Duration.ofMinutes(5));
        directoryTtl = positiveOrDefault(directoryTtl, Duration.ofMinutes(5));
        userOptionTtl = positiveOrDefault(userOptionTtl, Duration.ofMinutes(2));
        dashboardLayoutTtl = positiveOrDefault(dashboardLayoutTtl, Duration.ofMinutes(10));
        dashboardMetricsTtl = positiveOrDefault(dashboardMetricsTtl, Duration.ofSeconds(30));
        mailTemplateTtl = positiveOrDefault(mailTemplateTtl, Duration.ofMinutes(10));
        photoFilterTtl = positiveOrDefault(photoFilterTtl, Duration.ofSeconds(60));
        statisticsTtl = positiveOrDefault(statisticsTtl, Duration.ofSeconds(60));
        idpStudentIdTtl = positiveOrDefault(idpStudentIdTtl, Duration.ofMinutes(5));
    }

    public static CacheProperties defaults() {
        return new CacheProperties(
                true, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    private static Duration positiveOrDefault(Duration candidate, Duration fallback) {
        if (candidate == null || candidate.isZero() || candidate.isNegative()) {
            return fallback;
        }
        return candidate;
    }
}
