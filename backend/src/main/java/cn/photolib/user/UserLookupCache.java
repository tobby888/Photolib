package cn.photolib.user;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * 账号与权限组派生的只读下拉/候选视图缓存（消息收件人、可分配校区成员、文档读者选项、教学作者、需求指派人等）。
 *
 * <p>集中为独立无业务依赖的 Bean，使 {@code UserService}、{@code PermissionGroupService}、
 * {@code CampusService}、{@code DocAudience}、{@code TeachingService} 与 {@code RequestService}
 * 在任一写入口都能精准失效而不会产生循环依赖。</p>
 */
@Component
public class UserLookupCache {
    private static final long MAX_SIZE = 128;

    private final TransactionalCache<String, Object> cache;

    @Autowired
    public UserLookupCache(AppCacheRegistry registry) {
        this.cache = registry.create("user-lookup-options", MAX_SIZE, registry.properties().userOptionTtl(), false);
    }

    public UserLookupCache() {
        this(new AppCacheRegistry());
    }

    @SuppressWarnings("unchecked")
    public <T> T get(String key, Supplier<T> loader) {
        return (T) cache.get(key, ignored -> loader.get());
    }

    public void invalidateAll() {
        cache.invalidateAll();
    }
}
