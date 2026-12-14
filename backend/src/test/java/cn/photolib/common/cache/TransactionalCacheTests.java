package cn.photolib.common.cache;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class TransactionalCacheTests {
    private final MutableClock clock = new MutableClock();

    @AfterEach
    void clearTransactionSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void cachesRepeatedLookupsUntilTtlExpiresAndRecordsStats() {
        TransactionalCache<String, String> cache = new TransactionalCache<>(
                "sample", 100, Duration.ofSeconds(30), false, true, clock);
        AtomicInteger loads = new AtomicInteger();

        assertThat(cache.get("k1", k -> "v" + loads.incrementAndGet())).isEqualTo("v1");
        assertThat(cache.get("k1", k -> "v" + loads.incrementAndGet())).isEqualTo("v1");
        assertThat(loads).hasValue(1);
        assertThat(cache.stats().hitCount()).isEqualTo(1);
        assertThat(cache.stats().missCount()).isEqualTo(1);

        clock.advanceMillis(30_001);
        assertThat(cache.get("k1", k -> "v" + loads.incrementAndGet())).isEqualTo("v2");
        assertThat(loads).hasValue(2);
    }

    @Test
    void cachesNullValuesOnlyWhenConfigured() {
        AtomicInteger nonNullLoads = new AtomicInteger();
        TransactionalCache<String, String> noNullCache = new TransactionalCache<>(
                "no-null", 16, Duration.ofMinutes(1), false, true, clock);
        assertThat(noNullCache.get("missing", k -> {
            nonNullLoads.incrementAndGet();
            return null;
        })).isNull();
        assertThat(noNullCache.get("missing", k -> {
            nonNullLoads.incrementAndGet();
            return null;
        })).isNull();
        assertThat(nonNullLoads).hasValue(2);

        AtomicInteger nullLoads = new AtomicInteger();
        TransactionalCache<String, String> withNullCache = new TransactionalCache<>(
                "with-null", 16, Duration.ofMinutes(1), true, true, clock);
        assertThat(withNullCache.get("missing", k -> {
            nullLoads.incrementAndGet();
            return null;
        })).isNull();
        assertThat(withNullCache.get("missing", k -> {
            nullLoads.incrementAndGet();
            return null;
        })).isNull();
        assertThat(nullLoads).hasValue(1);
    }

    @Test
    void bypassesCacheWhenDisabled() {
        TransactionalCache<String, String> disabled = new TransactionalCache<>(
                "disabled", 16, Duration.ofMinutes(5), true, false, clock);
        AtomicInteger loads = new AtomicInteger();

        assertThat(disabled.get("k", k -> "v" + loads.incrementAndGet())).isEqualTo("v1");
        assertThat(disabled.get("k", k -> "v" + loads.incrementAndGet())).isEqualTo("v2");
        assertThat(loads).hasValue(2);
    }

    @Test
    void guardsAgainstConcurrentLoadRacingWithInvalidation() {
        TransactionalCache<String, String> cache = new TransactionalCache<>(
                "race", 16, Duration.ofMinutes(5), false, true, clock);
        AtomicInteger loads = new AtomicInteger();

        String first = cache.get("k", k -> {
            cache.invalidate(k);
            return "stale-" + loads.incrementAndGet();
        });
        assertThat(first).isEqualTo("stale-1");

        // 失效发生在回源期间，旧值不应被写入缓存，下一次必须重新加载。
        assertThat(cache.get("k", k -> "fresh-" + loads.incrementAndGet())).isEqualTo("fresh-2");
        assertThat(loads).hasValue(2);
    }

    @Test
    void invalidationInsideTransactionClearsImmediatelyAndAgainAfterCompletion() {
        TransactionalCache<String, String> cache = new TransactionalCache<>(
                "tx", 16, Duration.ofMinutes(5), false, true, clock);
        AtomicInteger loads = new AtomicInteger();

        cache.get("k", k -> "v" + loads.incrementAndGet());
        assertThat(loads).hasValue(1);

        TransactionSynchronizationManager.initSynchronization();
        cache.invalidate("k");

        // 提交前并发读到旧值塞入缓存
        assertThat(cache.get("k", k -> "v" + loads.incrementAndGet())).isEqualTo("v2");
        assertThat(cache.get("k", k -> "v" + loads.incrementAndGet())).isEqualTo("v2");
        assertThat(loads).hasValue(2);

        // 事务完成后二次清理，确保提交前读入的旧值不会存活
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        }
        assertThat(cache.get("k", k -> "v" + loads.incrementAndGet())).isEqualTo("v3");
        assertThat(loads).hasValue(3);
    }

    @Test
    void invalidateEntriesIfAndReplaceEntriesIfOperateOnlyOnMatchingPresentEntries() {
        TransactionalCache<String, String> cache = new TransactionalCache<>(
                "entries", 16, Duration.ofMinutes(5), false, true, clock);
        cache.put("t1", "user:1:old");
        cache.put("t2", "user:1:old");
        cache.put("t3", "user:2:old");

        cache.replaceEntriesIf((k, v) -> v.startsWith("user:2:"), v -> v.replace(":old", ":renewed"));
        assertThat(cache.getIfPresent("t3")).isEqualTo("user:2:renewed");
        assertThat(cache.getIfPresent("t1")).isEqualTo("user:1:old");

        cache.invalidateEntriesIf((k, v) -> v != null && v.startsWith("user:1:"));
        assertThat(cache.getIfPresent("t1")).isNull();
        assertThat(cache.getIfPresent("t2")).isNull();
        assertThat(cache.getIfPresent("t3")).isEqualTo("user:2:renewed");
    }

    @Test
    void registryInvalidatesAllRegisteredCachesAndReportsSortedSnapshots() {
        AppCacheRegistry registry = new AppCacheRegistry(CacheProperties.defaults());
        TransactionalCache<String, String> b = registry.create("z-cache", 16, Duration.ofMinutes(1));
        TransactionalCache<String, String> a = registry.create("a-cache", 16, Duration.ofMinutes(1));

        a.put("k", "1");
        b.put("k", "2");
        assertThat(registry.snapshots()).extracting(TransactionalCache.CacheStatsSnapshot::name)
                .containsExactly("a-cache", "z-cache");

        registry.invalidateAll();
        assertThat(a.getIfPresent("k")).isNull();
        assertThat(b.getIfPresent("k")).isNull();
    }

    private static final class MutableClock extends Clock {
        private long millis = 1_000_000L;

        void advanceMillis(long delta) {
            millis += delta;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }
}
