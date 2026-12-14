package cn.photolib.statistics;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * 统计与分析重型聚合查询（成员统计、被引统计、工时分析、被引分析及其筛选项）的 Caffeine 缓存。
 *
 * <p>集中为独立无业务依赖的 Bean，供 {@code WorklogService}、{@code AdoptionService}、
 * {@code ProjectService}、{@code PhotoService} 与 {@code CampusService} 在写入口统一失效，
 * 避免循环依赖并兼顾“多表 JOIN / CTE 聚合结果复用”与“写后立即可见”。</p>
 */
@Component
public class StatisticsCache {
    private static final long MAX_ENTRIES = 512;

    private final TransactionalCache<Object, Object> cache;

    @Autowired
    public StatisticsCache(AppCacheRegistry registry) {
        this.cache = registry.create("statistics-query", MAX_ENTRIES, registry.properties().statisticsTtl(), false);
    }

    public StatisticsCache() {
        this(new AppCacheRegistry());
    }

    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Supplier<T> loader) {
        return (T) cache.get(key, ignored -> loader.get());
    }

    public void invalidateAll() {
        cache.invalidateAll();
    }
}
