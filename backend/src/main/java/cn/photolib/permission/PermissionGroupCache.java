package cn.photolib.permission;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 权限组及其权限码的 Caffeine 进程内缓存。
 *
 * <p>每个带令牌的请求在认证时都要查一次权限组和它的权限码（{@link PermissionGroupService#toPrincipal}），
 * 账号列表、统一认证中心同步（{@code syncFromIdp}）和权限管理页也会反复按 ID 或代码读取权限组，
 * 而这两张表一天里几乎不变。</p>
 *
 * <p>底层托管给 {@link TransactionalCache}（Caffeine）：有界容量、带 TTL 自动过期、
 * 写入口触发立即 + 事务完成后二次清空，并用代际计数挡住“读库读到一半、写入方已提交并清缓存”的竞争。
 * 同时注册到 {@link AppCacheRegistry}，整库回滚时自动一并清空。</p>
 */
@Component
public class PermissionGroupCache {
    static final Duration TTL = Duration.ofSeconds(30);
    private static final long MAX_GROUPS = 512;
    private static final String ALL_KEY = "all";

    private final TransactionalCache<Long, Snapshot> snapshots;
    private final TransactionalCache<String, PermissionGroupEntity> byCode;
    private final TransactionalCache<String, List<PermissionGroupEntity>> allGroups;

    @Autowired
    public PermissionGroupCache(AppCacheRegistry registry) {
        Duration ttl = registry.properties().permissionGroupTtl();
        this.snapshots = registry.create("permission-group-snapshot", MAX_GROUPS, ttl, false);
        this.byCode = registry.create("permission-group-by-code", MAX_GROUPS, ttl, false);
        this.allGroups = registry.create("permission-group-all", 4, ttl, false);
    }

    public PermissionGroupCache() {
        this(Clock.systemUTC());
    }

    PermissionGroupCache(Clock clock) {
        this.snapshots = new TransactionalCache<>("permission-group-snapshot", MAX_GROUPS, TTL, false, true, clock);
        this.byCode = new TransactionalCache<>("permission-group-by-code", MAX_GROUPS, TTL, false, true, clock);
        this.allGroups = new TransactionalCache<>("permission-group-all", 4, TTL, false, true, clock);
    }

    /**
     * 认证用到的那部分权限组信息。实体是从库里读出来的可变对象，调用方只能读、不能改。
     */
    public record Snapshot(PermissionGroupEntity group, Set<PermissionCode> permissions) {
        public Snapshot {
            permissions = Set.copyOf(permissions);
        }
    }

    /** 取缓存；没有或过期时用 {@code loader} 读库。{@code loader} 返回 null（权限组不存在）时不缓存。 */
    public Snapshot get(Long groupId, Function<Long, Snapshot> loader) {
        if (groupId == null) return null;
        return snapshots.get(groupId, loader);
    }

    /** 按权限组代码取缓存（返回防御性拷贝，避免调用方修改实体污染缓存）。 */
    public PermissionGroupEntity getByCode(String code, Function<String, PermissionGroupEntity> loader) {
        if (code == null) return null;
        PermissionGroupEntity cached = byCode.get(code, key -> {
            PermissionGroupEntity loaded = loader.apply(key);
            return loaded == null ? null : copy(loaded);
        });
        return cached == null ? null : copy(cached);
    }

    /** 取全量权限组列表（按内置优先、ID 升序），返回防御性拷贝列表。 */
    public List<PermissionGroupEntity> getAll(Supplier<List<PermissionGroupEntity>> loader) {
        List<PermissionGroupEntity> cached = allGroups.get(ALL_KEY, ignored -> {
            List<PermissionGroupEntity> loaded = loader.get();
            if (loaded == null) return null;
            return loaded.stream().map(PermissionGroupCache::copy).toList();
        });
        return cached == null ? List.of() : cached.stream().map(PermissionGroupCache::copy).toList();
    }

    /** 立即清空；若在事务里，提交或回滚后再清一次。 */
    public void invalidateAll() {
        snapshots.invalidateAll();
        byCode.invalidateAll();
        allGroups.invalidateAll();
    }

    static PermissionGroupEntity copy(PermissionGroupEntity source) {
        PermissionGroupEntity target = new PermissionGroupEntity();
        target.setId(source.getId());
        target.setCode(source.getCode());
        target.setName(source.getName());
        target.setDescription(source.getDescription());
        target.setDataScope(source.getDataScope());
        target.setPhotoVisibility(source.getPhotoVisibility());
        target.setMfaPolicy(source.getMfaPolicy());
        target.setBuiltIn(source.getBuiltIn());
        target.setLowest(source.getLowest());
        target.setCreatedAt(source.getCreatedAt());
        target.setUpdatedAt(source.getUpdatedAt());
        target.setVersion(source.getVersion());
        target.setDeleted(source.getDeleted());
        return target;
    }
}
