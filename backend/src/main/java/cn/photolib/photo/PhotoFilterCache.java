package cn.photolib.photo;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Supplier;

/**
 * 图库筛选候选项（如「按拍摄者筛选」去重列表）的 Caffeine 缓存。
 *
 * <p>每次打开图库页面都会按当前账号可见范围分组扫描 {@code photo} 表获取拍摄者选项；
 * 缓存按规范化的可见性范围分键（全局可见用户共享同一份缓存），并在任何图片上传、修改、
 * 删除或收藏变动时精准失效。</p>
 */
@Component
public class PhotoFilterCache {
    private static final long MAX_ENTRIES = 512;

    private final TransactionalCache<Object, List<String>> cache;

    @Autowired
    public PhotoFilterCache(AppCacheRegistry registry) {
        this.cache = registry.create("photo-filter-options", MAX_ENTRIES,
                registry.properties().photoFilterTtl(), false);
    }

    public PhotoFilterCache() {
        this(new AppCacheRegistry());
    }

    public List<String> get(Object key, Supplier<List<String>> loader) {
        return cache.get(key, ignored -> List.copyOf(loader.get()));
    }

    public void invalidateAll() {
        cache.invalidateAll();
    }
}
