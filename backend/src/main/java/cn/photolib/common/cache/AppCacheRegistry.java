package cn.photolib.common.cache;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 全站进程内 Caffeine 缓存注册中心。
 *
 * <p>集中管理所有业务缓存的生命周期与运行统计：
 * <ul>
 *   <li>各业务模块通过本注册中心创建有界、带 TTL 的 {@link TransactionalCache}，或登记自带容错语义的缓存；</li>
 *   <li>数据库整库回滚（{@code DatabaseBackupService.performRestore}）时只需调用 {@link #invalidateAll()}，
 *       即可一次性清空全站所有业务缓存，杜绝新增缓存遗漏清理导致回滚后读到旧数据；</li>
 *   <li>测试与运维观测可通过 {@link #snapshots()} 查看每块缓存的命中率与条目数。</li>
 * </ul>
 */
@Component
public class AppCacheRegistry {
    private final CacheProperties properties;
    private final Map<String, RegisteredCache> caches = new ConcurrentHashMap<>();

    @Autowired
    public AppCacheRegistry(CacheProperties properties) {
        this.properties = properties == null ? CacheProperties.defaults() : properties;
    }

    public AppCacheRegistry() {
        this(CacheProperties.defaults());
    }

    public CacheProperties properties() {
        return properties;
    }

    public <K, V> TransactionalCache<K, V> create(String name, long maxSize, Duration ttl) {
        return create(name, maxSize, ttl, false, null);
    }

    public <K, V> TransactionalCache<K, V> create(String name, long maxSize, Duration ttl, boolean cacheNullValues) {
        return create(name, maxSize, ttl, cacheNullValues, null);
    }

    public <K, V> TransactionalCache<K, V> create(String name, long maxSize, Duration ttl,
                                                  boolean cacheNullValues, Clock clock) {
        TransactionalCache<K, V> cache = new TransactionalCache<>(
                name, maxSize, ttl, cacheNullValues, properties.isEnabled(), clock);
        register(name, cache::clearImmediately, cache::stats);
        return cache;
    }

    public void register(String name, Runnable invalidator,
                         Supplier<TransactionalCache.CacheStatsSnapshot> statsSupplier) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(invalidator, "invalidator");
        Objects.requireNonNull(statsSupplier, "statsSupplier");
        caches.put(name, new RegisteredCache(invalidator, statsSupplier));
    }

    /** 立即清空全站所有已注册缓存（用于整库回滚或测试隔离）。 */
    public void invalidateAll() {
        caches.values().forEach(entry -> entry.invalidator().run());
    }

    /** 按缓存名升序返回所有缓存的当前统计快照。 */
    public List<TransactionalCache.CacheStatsSnapshot> snapshots() {
        return caches.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .map(entry -> entry.getValue().stats().get())
                .toList();
    }

    private record RegisteredCache(Runnable invalidator,
                                   Supplier<TransactionalCache.CacheStatsSnapshot> stats) {
    }
}
