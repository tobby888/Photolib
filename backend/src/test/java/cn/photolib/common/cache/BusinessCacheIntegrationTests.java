package cn.photolib.common.cache;

import cn.photolib.auth.AuthService;
import cn.photolib.campus.CampusService;
import cn.photolib.campus.model.CampusEntity;
import cn.photolib.dashboard.DashboardLayoutService;
import cn.photolib.mail.MailTemplateStore;
import cn.photolib.notification.NotificationService;
import cn.photolib.permission.PermissionGroupEntity;
import cn.photolib.permission.PermissionGroupService;
import cn.photolib.statistics.StatisticsService;
import cn.photolib.user.UserService;
import cn.photolib.user.model.UserEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端到端验证主库核心业务模块接入 Caffeine 后的命中率与事务级精准失效（含 PhotolibIdp 同步场景）。
 */
@SpringBootTest
@Transactional
class BusinessCacheIntegrationTests {
    @Autowired private AppCacheRegistry cacheRegistry;
    @Autowired private AuthService authService;
    @Autowired private UserService userService;
    @Autowired private PermissionGroupService permissionGroupService;
    @Autowired private NotificationService notificationService;
    @Autowired private CampusService campusService;
    @Autowired private DashboardLayoutService dashboardLayoutService;
    @Autowired private MailTemplateStore mailTemplateStore;
    @Autowired private StatisticsService statisticsService;

    @BeforeEach
    void resetCaches() {
        cacheRegistry.invalidateAll();
    }

    @Test
    void idpSessionAuthenticationHitsCaffeineAndInvalidatesPreciselyOnProfileChangeOrDisable() {
        UserService.IdpUserProfile initial = new UserService.IdpUserProfile(
                "idp-cache-sub-1", "idp_cache_user_1", "缓存测试甲",
                "idp_cache_1@example.test", null, null, false, true);
        UserEntity synced = userService.syncFromIdp(initial);
        AuthService.TokenPair pair = authService.issueForIdpUser(synced.getId());

        long hitsBefore = hitCount("auth-session");
        AuthService.SessionAuthentication first = authService.authenticate(pair.accessToken());
        AuthService.SessionAuthentication second = authService.authenticate(pair.accessToken());
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(second.user().displayName()).isEqualTo("缓存测试甲");
        assertThat(hitCount("auth-session")).isGreaterThan(hitsBefore);

        // 资料未变动的 IdP 定时同步不应白白失效在线会话缓存
        long hitsBeforeNoopSync = hitCount("auth-session");
        userService.syncFromIdp(initial);
        AuthService.SessionAuthentication afterNoop = authService.authenticate(pair.accessToken());
        assertThat(afterNoop).isNotNull();
        assertThat(hitCount("auth-session")).isGreaterThan(hitsBeforeNoopSync);

        // IdP 修改显示名后立即失效，下一次鉴权直接看到新姓名
        userService.syncFromIdp(new UserService.IdpUserProfile(
                "idp-cache-sub-1", "idp_cache_user_1", "缓存测试甲-改名",
                "idp_cache_1@example.test", null, null, false, true));
        AuthService.SessionAuthentication renamed = authService.authenticate(pair.accessToken());
        assertThat(renamed).isNotNull();
        assertThat(renamed.user().displayName()).isEqualTo("缓存测试甲-改名");

        // IdP 停用账号后立即吊销并失效，原令牌不可再通过鉴权
        userService.syncFromIdp(new UserService.IdpUserProfile(
                "idp-cache-sub-1", "idp_cache_user_1", "缓存测试甲-改名",
                "idp_cache_1@example.test", null, null, false, false));
        assertThat(authService.authenticate(pair.accessToken())).isNull();
    }

    @Test
    void logoutImmediatelyInvalidatesAuthSessionCache() {
        UserEntity user = userService.syncFromIdp(new UserService.IdpUserProfile(
                "idp-cache-sub-logout", "idp_cache_logout", "登出测试",
                "idp_cache_logout@example.test", null, null, false, true));
        AuthService.TokenPair pair = authService.issueForIdpUser(user.getId());

        assertThat(authService.authenticate(pair.accessToken())).isNotNull();
        assertThat(authService.authenticate(pair.accessToken())).isNotNull();

        authService.logout(pair.refreshToken());
        assertThat(authService.authenticate(pair.accessToken())).isNull();
    }

    @Test
    void notificationUnreadCountCachesAndInvalidatesOnNotifyAndRead() {
        UserEntity user = userService.syncFromIdp(new UserService.IdpUserProfile(
                "idp-cache-sub-notify", "idp_cache_notify", "通知缓存测试",
                "idp_cache_notify@example.test", null, null, false, true));

        long hitsBefore = hitCount("notification-unread-count");
        assertThat(notificationService.unreadCount(user.getId())).isZero();
        assertThat(notificationService.unreadCount(user.getId())).isZero();
        assertThat(hitCount("notification-unread-count")).isGreaterThan(hitsBefore);

        notificationService.notifyUser(user.getId(), "PROJECT_CREATED", "新通知", "<p>测试</p>");
        assertThat(notificationService.unreadCount(user.getId())).isEqualTo(1L);

        notificationService.markAllRead(user.getId());
        assertThat(notificationService.unreadCount(user.getId())).isZero();
    }

    @Test
    void campusCacheReturnsDefensiveCopiesAndInvalidatesOnWrite() {
        CampusEntity created = campusService.create("CACHE_CAMPUS", "缓存校区");
        long hitsBefore = hitCount("campuses-all");

        List<CampusEntity> first = campusService.list(true);
        List<CampusEntity> second = campusService.list(true);
        assertThat(hitCount("campuses-all")).isGreaterThan(hitsBefore);

        // 篡改返回实体不应污染缓存内的对象
        CampusEntity fromCache = second.stream()
                .filter(c -> c.getId().equals(created.getId()))
                .findFirst().orElseThrow();
        int version = fromCache.getVersion();
        fromCache.setName("被调用方篡改的名字");
        assertThat(campusService.get(created.getId()).getName()).isEqualTo("缓存校区");

        campusService.update(created.getId(), "缓存校区-更新", true, version);
        assertThat(campusService.get(created.getId()).getName()).isEqualTo("缓存校区-更新");
    }

    @Test
    void permissionGroupDashboardLayoutMailTemplateAndStatisticsCachesHitAndRegister() {
        long pgHitsBefore = hitCount("permission-group-by-code");
        PermissionGroupEntity admin1 = permissionGroupService.requireByCode("ADMIN");
        PermissionGroupEntity admin2 = permissionGroupService.requireByCode("ADMIN");
        assertThat(admin1.getId()).isEqualTo(admin2.getId());
        assertThat(hitCount("permission-group-by-code")).isGreaterThan(pgHitsBefore);

        UserEntity user = userService.syncFromIdp(new UserService.IdpUserProfile(
                "idp-cache-sub-layout", "idp_cache_layout", "布局缓存测试",
                "idp_cache_layout@example.test", null, null, true, true));

        long layoutHitsBefore = hitCount("dashboard-layout");
        assertThat(dashboardLayoutService.get(user.getId()).layout()).isNull();
        assertThat(dashboardLayoutService.get(user.getId()).layout()).isNull();
        assertThat(hitCount("dashboard-layout")).isGreaterThan(layoutHitsBefore);

        DashboardLayoutService.Layout savedLayout = new DashboardLayoutService.Layout(List.of(), 30);
        DashboardLayoutService.LayoutView saved = dashboardLayoutService.save(user.getId(), savedLayout, null);
        assertThat(saved.layout().refreshSeconds()).isEqualTo(30);
        assertThat(dashboardLayoutService.get(user.getId()).layout().refreshSeconds()).isEqualTo(30);
        dashboardLayoutService.reset(user.getId());
        assertThat(dashboardLayoutService.get(user.getId()).layout()).isNull();

        long mailHitsBefore = hitCount("mail-templates");
        mailTemplateStore.stored("NON_EXISTENT_CACHE_CODE");
        mailTemplateStore.stored("NON_EXISTENT_CACHE_CODE");
        assertThat(hitCount("mail-templates")).isGreaterThan(mailHitsBefore);

        long statsHitsBefore = hitCount("statistics-query");
        LocalDate from = LocalDate.of(2026, 1, 1);
        LocalDate to = LocalDate.of(2026, 12, 31);
        statisticsService.overview(from, to, null);
        statisticsService.overview(from, to, null);
        assertThat(hitCount("statistics-query")).isGreaterThan(statsHitsBefore);

        // 整库回滚依赖的全站清空注册中心覆盖所有已注册缓存
        Map<String, TransactionalCache.CacheStatsSnapshot> byName = cacheRegistry.snapshots().stream()
                .collect(Collectors.toMap(TransactionalCache.CacheStatsSnapshot::name, Function.identity()));
        assertThat(byName.keySet()).contains(
                "auth-session",
                "permission-group-snapshot",
                "permission-group-by-code",
                "permission-group-all",
                "notification-unread-count",
                "branding-setting",
                "campuses-all",
                "upload-limits",
                "doc-tree-nodes",
                "doc-audience-grants",
                "teaching-materials",
                "campus-members",
                "dashboard-layout",
                "dashboard-business-stats",
                "mail-templates",
                "photo-filter-options",
                "statistics-query",
                "user-lookup-options",
                "idp-student-id"
        );
    }

    private long hitCount(String cacheName) {
        return cacheRegistry.snapshots().stream()
                .filter(s -> cacheName.equals(s.name()))
                .findFirst()
                .map(TransactionalCache.CacheStatsSnapshot::hitCount)
                .orElse(0L);
    }
}
