package cn.photolib.common.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 基于 Caffeine 的事务感知进程内缓存。
 *
 * <p>同时解决进程内缓存最容易踩到的两类一致性问题：</p>
 * <ul>
 *   <li><b>事务提交前后的脏读：</b>写操作在事务内调用 {@link #invalidate} / {@link #invalidateAll} 时，
 *       先立即清理（确保同事务内后续读取不命中旧值），同时注册 {@code TransactionSynchronization.afterCompletion}
 *       在事务结束（提交或回滚）后再清理一次，防止提交前并发读回旧值或回滚后残留未提交数据。</li>
 *   <li><b>读-写并发竞态：</b>每次失效递增 {@link #generation}。读取未命中回源前先记录观察到的代际，
 *       回源结束后若代际已变化，说明期间发生过写失效，本次结果直接返回给调用方而不写回缓存。</li>
 * </ul>
 *
 * <p>缓存本身有界（{@code maximumSize}）且带写入过期时间（{@code expireAfterWrite}），
 * 即便极端场景下外部直接改库，TTL 到期也会自愈。</p>
 */
public final class TransactionalCache<K, V> {
    private static final Object NULL_SENTINEL = new Object();

    private final String name;
    private final boolean enabled;
    private final boolean cacheNullValues;
    private final Cache<K, Object> delegate;
    private final AtomicLong generation = new AtomicLong();

    public TransactionalCache(String name, long maxSize, Duration ttl,
                              boolean cacheNullValues, boolean enabled, Clock clock) {
        this.name = Objects.requireNonNull(name, "name");
        this.enabled = enabled;
        this.cacheNullValues = cacheNullValues;
        Caffeine<Object, Object> builder = Caffeine.newBuilder()
                .maximumSize(Math.max(1, maxSize))
                .expireAfterWrite(ttl)
                .ticker(tickerFor(clock))
                .recordStats();
        this.delegate = builder.build();
    }

    public String name() {
        return name;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 读取缓存；未命中时调用 {@code loader} 回源并按代际一致性规则写入缓存。
     */
    @SuppressWarnings("unchecked")
    public V get(K key, Function<K, V> loader) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(loader, "loader");
        if (!enabled) {
            return loader.apply(key);
        }
        Object hit = delegate.getIfPresent(key);
        if (hit != null) {
            return hit == NULL_SENTINEL ? null : (V) hit;
        }
        long observed = generation.get();
        V loaded = loader.apply(key);
        if (generation.get() == observed) {
            if (loaded != null) {
                delegate.put(key, loaded);
            } else if (cacheNullValues) {
                delegate.put(key, NULL_SENTINEL);
            }
        }
        return loaded;
    }

    @SuppressWarnings("unchecked")
    public V getIfPresent(K key) {
        if (!enabled || key == null) {
            return null;
        }
        Object hit = delegate.getIfPresent(key);
        if (hit == null || hit == NULL_SENTINEL) {
            return null;
        }
        return (V) hit;
    }

    public void put(K key, V value) {
        if (!enabled || key == null) {
            return;
        }
        if (value != null) {
            delegate.put(key, value);
        } else if (cacheNullValues) {
            delegate.put(key, NULL_SENTINEL);
        }
    }

    /** 立即失效指定键；若当前处于事务同步中，事务完成后再失效一次。 */
    public void invalidate(K key) {
        if (key == null) return;
        doInvalidate(key);
        afterTransactionCompletion(() -> doInvalidate(key));
    }

    /** 批量失效多个键；若当前处于事务同步中，事务完成后再失效一次。 */
    public void invalidateKeys(Collection<? extends K> keys) {
        if (keys == null || keys.isEmpty()) return;
        Collection<K> copy = java.util.List.copyOf(keys);
        doInvalidateKeys(copy);
        afterTransactionCompletion(() -> doInvalidateKeys(copy));
    }

    /** 按键条件失效匹配条目；若当前处于事务同步中，事务完成后再失效一次。 */
    public void invalidateIf(Predicate<K> keyPredicate) {
        Objects.requireNonNull(keyPredicate, "keyPredicate");
        doInvalidateIf(keyPredicate);
        afterTransactionCompletion(() -> doInvalidateIf(keyPredicate));
    }

    /** 按键值条件失效匹配条目；若当前处于事务同步中，事务完成后再失效一次。 */
    public void invalidateEntriesIf(BiPredicate<K, V> entryPredicate) {
        Objects.requireNonNull(entryPredicate, "entryPredicate");
        doInvalidateEntriesIf(entryPredicate);
        afterTransactionCompletion(() -> doInvalidateEntriesIf(entryPredicate));
    }

    /**
     * 原子就地更新已存在且满足条件的缓存条目（不会把已失效或不存在的键重新放回缓存）。
     * 适用于非事务轻量字段续期（例如会话空闲过期时间顺延）。
     */
    @SuppressWarnings("unchecked")
    public void replaceEntriesIf(BiPredicate<K, V> entryPredicate, Function<V, V> updater) {
        if (!enabled) return;
        Objects.requireNonNull(entryPredicate, "entryPredicate");
        Objects.requireNonNull(updater, "updater");
        var map = delegate.asMap();
        for (Map.Entry<K, Object> entry : map.entrySet()) {
            Object raw = entry.getValue();
            if (raw == null || raw == NULL_SENTINEL) continue;
            V current = (V) raw;
            if (entryPredicate.test(entry.getKey(), current)) {
                map.computeIfPresent(entry.getKey(), (k, existing) -> {
                    if (existing == null || existing == NULL_SENTINEL) return existing;
                    V cur = (V) existing;
                    if (!entryPredicate.test(k, cur)) return existing;
                    V next = updater.apply(cur);
                    return next == null ? existing : next;
                });
            }
        }
    }

    /** 立即清空全部条目；若当前处于事务同步中，事务完成后再清空一次。 */
    public void invalidateAll() {
        doInvalidateAll();
        afterTransactionCompletion(this::doInvalidateAll);
    }

    /** 立即清空，不注册事务同步（用于整库回滚完成等非业务事务回调场景）。 */
    public void clearImmediately() {
        doInvalidateAll();
    }

    public CacheStatsSnapshot stats() {
        CacheStats s = delegate.stats();
        return new CacheStatsSnapshot(
                name,
                enabled,
                delegate.estimatedSize(),
                s.hitCount(),
                s.missCount(),
                s.hitRate(),
                s.evictionCount()
        );
    }

    private void doInvalidate(K key) {
        generation.incrementAndGet();
        delegate.invalidate(key);
    }

    private void doInvalidateKeys(Collection<K> keys) {
        generation.incrementAndGet();
        delegate.invalidateAll(keys);
    }

    private void doInvalidateIf(Predicate<K> predicate) {
        generation.incrementAndGet();
        for (K key : delegate.asMap().keySet()) {
            if (predicate.test(key)) {
                delegate.invalidate(key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void doInvalidateEntriesIf(BiPredicate<K, V> predicate) {
        generation.incrementAndGet();
        for (Map.Entry<K, Object> entry : delegate.asMap().entrySet()) {
            Object raw = entry.getValue();
            V value = raw == NULL_SENTINEL ? null : (V) raw;
            if (predicate.test(entry.getKey(), value)) {
                delegate.invalidate(entry.getKey());
            }
        }
    }

    private void doInvalidateAll() {
        generation.incrementAndGet();
        delegate.invalidateAll();
    }

    private static void afterTransactionCompletion(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    action.run();
                }
            });
        }
    }

    private static Ticker tickerFor(Clock clock) {
        if (clock == null) {
            return Ticker.systemTicker();
        }
        Instant origin = clock.instant();
        return () -> {
            Instant now = clock.instant();
            long sec = now.getEpochSecond() - origin.getEpochSecond();
            int nano = now.getNano() - origin.getNano();
            return sec * 1_000_000_000L + nano;
        };
    }

    public record CacheStatsSnapshot(
            String name,
            boolean enabled,
            long estimatedSize,
            long hitCount,
            long missCount,
            double hitRate,
            long evictionCount
    ) {
    }
}
