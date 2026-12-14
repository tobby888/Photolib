package cn.photolib.dashboard;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import cn.photolib.dashboard.mapper.DashboardStatsMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据面板的一次快照：业务计数（账号、图片、选题…）、请求流量、JVM 与服务器运行状态。
 *
 * <p>业务计数要查库，缓存 30 秒；流量和运行状态是进程内的数，每次都取最新的。查库失败时
 * 不让整次请求失败——数据库出问题时，流量和运行状态恰恰是管理员最想看的——业务计数那一块
 * 返回空并附上原因，上一次成功的结果若还在就接着用。</p>
 */
@Service
public class DashboardMetricsService {
    private static final Logger log = LoggerFactory.getLogger(DashboardMetricsService.class);
    static final long STATS_TTL_MS = 30_000;
    static final int DAILY_SERIES_DAYS = 30;
    private static final int TOP_ENDPOINTS = 20;
    private static final String STATS_KEY = "business-stats";

    private final DashboardStatsMapper stats;
    private final JdbcClient jdbc;
    private final RequestMetrics requests;
    private final Clock clock;
    private final boolean cacheEnabled;
    private final Cache<String, BusinessStats> statsCache;
    private volatile BusinessStats lastKnown;

    @Autowired
    public DashboardMetricsService(DashboardStatsMapper stats, JdbcClient jdbc, RequestMetrics requests,
                                   Clock clock, AppCacheRegistry cacheRegistry) {
        this.stats = stats;
        this.jdbc = jdbc;
        this.requests = requests;
        this.clock = clock;
        this.cacheEnabled = cacheRegistry == null || cacheRegistry.properties().isEnabled();
        Duration ttl = cacheRegistry == null
                ? Duration.ofMillis(STATS_TTL_MS)
                : cacheRegistry.properties().dashboardMetricsTtl();
        this.statsCache = Caffeine.newBuilder()
                .maximumSize(2)
                .expireAfterWrite(ttl)
                .recordStats()
                .build();
        if (cacheRegistry != null) {
            cacheRegistry.register("dashboard-business-stats", this::clearCache, this::cacheStats);
        }
    }

    public DashboardMetrics snapshot() {
        BusinessStats business = null;
        String businessError = null;
        try {
            business = businessStats();
        } catch (RuntimeException e) {
            log.warn("数据面板的业务计数查询失败", e);
            businessError = "数据库暂时无法访问，业务计数稍后自动恢复";
            business = lastKnown;
        }
        return new DashboardMetrics(requests.now(), business, businessError, requests.activeUsers(),
                requests.snapshot(TOP_ENDPOINTS), runtime());
    }

    private void clearCache() {
        statsCache.invalidateAll();
        lastKnown = null;
    }

    private TransactionalCache.CacheStatsSnapshot cacheStats() {
        CacheStats s = statsCache.stats();
        return new TransactionalCache.CacheStatsSnapshot(
                "dashboard-business-stats", cacheEnabled, statsCache.estimatedSize(),
                s.hitCount(), s.missCount(), s.hitRate(), s.evictionCount());
    }

    private synchronized BusinessStats businessStats() {
        BusinessStats hit = cacheEnabled ? statsCache.getIfPresent(STATS_KEY) : null;
        if (hit != null) return hit;
        long now = requests.now();
        LocalDateTime current = LocalDateTime.now(clock);
        LocalDate today = current.toLocalDate();
        LocalDateTime seriesStart = today.minusDays(DAILY_SERIES_DAYS - 1L).atStartOfDay();

        // 合并同表多条计数为单次扫描条件聚合，减少对 app_user / photo / project 的重复全表或大范围扫描。
        record UserSummary(long total, long enabled, long last7d, long last30d) {
        }
        UserSummary users = jdbc.sql("""
                        SELECT COUNT(*),
                               COALESCE(SUM(CASE WHEN enabled = TRUE THEN 1 ELSE 0 END), 0),
                               COALESCE(SUM(CASE WHEN created_at >= :since7d THEN 1 ELSE 0 END), 0),
                               COALESCE(SUM(CASE WHEN created_at >= :since30d THEN 1 ELSE 0 END), 0)
                        FROM app_user
                        WHERE deleted = FALSE
                        """)
                .param("since7d", today.minusDays(6).atStartOfDay())
                .param("since30d", today.minusDays(29).atStartOfDay())
                .query((rs, n) -> new UserSummary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)))
                .single();

        record PhotoSummary(long total, long bytes, long todayCount) {
        }
        PhotoSummary photos = jdbc.sql("""
                        SELECT COUNT(*),
                               COALESCE(SUM(size), 0),
                               COALESCE(SUM(CASE WHEN created_at >= :todayStart THEN 1 ELSE 0 END), 0)
                        FROM photo
                        WHERE deleted = FALSE AND status = 'AVAILABLE'
                        """)
                .param("todayStart", today.atStartOfDay())
                .query((rs, n) -> new PhotoSummary(rs.getLong(1), rs.getLong(2), rs.getLong(3)))
                .single();

        record ProjectSummary(long total, long active) {
        }
        ProjectSummary projects = jdbc.sql("""
                        SELECT COUNT(*),
                               COALESCE(SUM(CASE WHEN status = 'ACTIVE' THEN 1 ELSE 0 END), 0)
                        FROM project
                        WHERE deleted = FALSE
                        """)
                .query((rs, n) -> new ProjectSummary(rs.getLong(1), rs.getLong(2)))
                .single();

        BusinessStats computed = new BusinessStats(
                now,
                new UserStats(users.total(), users.enabled(), users.last7d(), users.last30d(),
                        stats.countPendingRegistrations(), stats.countLiveSessions(current)),
                new ContentStats(photos.total(), photos.bytes(), photos.todayCount(),
                        projects.total(), projects.active(), stats.countOpenRequests(),
                        stats.countUnresolvedAlerts()),
                daily(stats.dailyUsers(seriesStart), today),
                daily(stats.dailyPhotos(seriesStart), today));
        lastKnown = computed;
        if (cacheEnabled) {
            statsCache.put(STATS_KEY, computed);
        }
        return computed;
    }

    /** 补齐没有数据的日子，最近 30 天每天一格，按日期升序。 */
    static List<DailyCount> daily(List<DashboardStatsMapper.DayCount> rows, LocalDate today) {
        Map<LocalDate, Long> byDay = new HashMap<>();
        for (DashboardStatsMapper.DayCount row : rows) {
            if (row.getStatDay() != null) byDay.merge(row.getStatDay(), row.getTotal(), Long::sum);
        }
        List<DailyCount> result = new ArrayList<>(DAILY_SERIES_DAYS);
        for (int i = DAILY_SERIES_DAYS - 1; i >= 0; i--) {
            LocalDate day = today.minusDays(i);
            result.add(new DailyCount(day, byDay.getOrDefault(day, 0L)));
        }
        return result;
    }

    static RuntimeStats runtime() {
        var runtime = ManagementFactory.getRuntimeMXBean();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long heapMax = heap.getMax() > 0 ? heap.getMax() : heap.getCommitted();
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        Double processCpu = null;
        Double systemCpu = null;
        Long memoryTotal = null;
        Long memoryFree = null;
        if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
            processCpu = ratio(sun.getProcessCpuLoad());
            systemCpu = ratio(sun.getCpuLoad());
            memoryTotal = sun.getTotalMemorySize();
            memoryFree = sun.getFreeMemorySize();
        }
        double loadAverage = os.getSystemLoadAverage();
        // 应用的工作目录：本地存储、处理中的临时文件和备份的落脚处都在这块盘上。
        File workingDirectory = new File(".").getAbsoluteFile();
        return new RuntimeStats(runtime.getStartTime(), runtime.getUptime(),
                heap.getUsed(), heapMax, processCpu, systemCpu,
                loadAverage >= 0 ? loadAverage : null, os.getAvailableProcessors(),
                ManagementFactory.getThreadMXBean().getThreadCount(),
                memoryTotal, memoryFree,
                workingDirectory.getTotalSpace(), workingDirectory.getUsableSpace(),
                Runtime.version().toString());
    }

    /** MXBean 取不到时返回负数；面板上显示「—」比显示 -100% 诚实。 */
    private static Double ratio(double value) {
        return value >= 0 && Double.isFinite(value) ? value : null;
    }

    public record DashboardMetrics(long generatedAt, BusinessStats business, String businessError,
                                   RequestMetrics.ActiveUsers activeUsers, RequestMetrics.Snapshot traffic,
                                   RuntimeStats runtime) {
    }

    public record BusinessStats(long updatedAt, UserStats users, ContentStats content,
                                List<DailyCount> dailyUsers, List<DailyCount> dailyPhotos) {
    }

    public record UserStats(long total, long enabled, long newLast7Days, long newLast30Days,
                            long pendingRegistrations, long liveSessions) {
    }

    public record ContentStats(long photos, long photoBytes, long photosToday, long projects,
                               long activeProjects, long openRequests, long unresolvedAlerts) {
    }

    public record DailyCount(LocalDate day, long count) {
    }

    public record RuntimeStats(long startedAt, long uptimeMs, long heapUsed, long heapMax,
                               Double processCpu, Double systemCpu, Double loadAverage, int processors,
                               int threads, Long memoryTotal, Long memoryFree,
                               long diskTotal, long diskUsable, String javaVersion) {
    }
}
