package cn.photolib.auth;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * 鉴权会话热路径的进程内 Caffeine 缓存。
 *
 * <p>每个携带 Bearer 令牌的请求（含通过统一身份认证中心 PhotolibIdp 登录后签发的会话）
 * 都会进入 {@code AuthService.authenticate}。将有效会话及其关联账号、授权校区和两步验证状态
 * 缓存一小段时间（默认 30 秒），可将页面并发加载、轮询未读数与翻页检索时的鉴权查询压降至 0 次。</p>
 *
 * <p>安全与一致性保障：</p>
 * <ul>
 *   <li>只缓存<b>有效且启用中</b>的会话；无效、过期、已撤销或已停用账号绝不入缓存。</li>
 *   <li>权限组与权限码仍由 {@code PermissionGroupCache} 实时解析，修改权限组立即生效。</li>
 *   <li>登出、令牌刷新、吊销会话、账号修改/启停/删除/改授权/换头像、PhotolibIdp 登录或定时同步
 *       导致账号属性变化、MFA 全站开关或设备变动、以及整库回滚，全部触发事务级精准失效。</li>
 *   <li>{@code AuthService.touch} 续期空闲时间时同步刷新缓存条目的 {@code idleExpiresAt}，
 *       避免续期后短时间内重复写库。</li>
 * </ul>
 */
@Component
public class AuthSessionCache {
    static final long MAX_SIZE = 4_096;

    private final TransactionalCache<String, CachedAuthSession> cache;

    @Autowired
    public AuthSessionCache(AppCacheRegistry registry) {
        this.cache = registry.create("auth-session", MAX_SIZE, registry.properties().authSessionTtl(), false);
    }

    public AuthSessionCache() {
        this(new AppCacheRegistry());
    }

    AuthSessionCache(Duration ttl, Clock clock) {
        this.cache = new TransactionalCache<>("auth-session", MAX_SIZE, ttl, false, true, clock);
    }

    public CachedAuthSession get(String tokenHash, Function<String, CachedAuthSession> loader) {
        return cache.get(tokenHash, loader);
    }

    /** 仅当续期真正写入数据库后同步就地刷新缓存中的空闲过期时间，省去下一次请求的回源查询。 */
    public void refreshIdleExpiry(Long sessionId, LocalDateTime newIdleExpiresAt) {
        if (sessionId == null || newIdleExpiresAt == null) return;
        cache.replaceEntriesIf(
                (tokenHash, value) -> value != null && Objects.equals(value.sessionId(), sessionId),
                existing -> new CachedAuthSession(
                        existing.sessionId(), existing.accessExpiresAt(), newIdleExpiresAt,
                        existing.mfaVerified(), existing.userId(), existing.username(),
                        existing.displayName(), existing.role(), existing.campusId(),
                        existing.permissionGroupId(), existing.mustChangePassword(),
                        existing.avatarObjectKey(), existing.version(),
                        existing.mfaEnabled(), existing.mfaEnrolled(), existing.campusIds()));
    }

    public void invalidateByTokenHash(String tokenHash) {
        if (tokenHash == null) return;
        cache.invalidate(tokenHash);
    }

    public void invalidateBySessionId(Long sessionId) {
        if (sessionId == null) return;
        cache.invalidateEntriesIf((tokenHash, value) -> value != null && Objects.equals(value.sessionId(), sessionId));
    }

    public void invalidateByUserId(Long userId) {
        if (userId == null) return;
        cache.invalidateEntriesIf((tokenHash, value) -> value != null && Objects.equals(value.userId(), userId));
    }

    public void invalidateAll() {
        cache.invalidateAll();
    }

    /**
     * 单个有效会话在鉴权路径所需的不可变快照。
     */
    public record CachedAuthSession(
            Long sessionId,
            LocalDateTime accessExpiresAt,
            LocalDateTime idleExpiresAt,
            Boolean mfaVerified,
            Long userId,
            String username,
            String displayName,
            String role,
            Long campusId,
            Long permissionGroupId,
            Boolean mustChangePassword,
            String avatarObjectKey,
            Integer version,
            boolean mfaEnabled,
            boolean mfaEnrolled,
            Set<Long> campusIds
    ) {
        public CachedAuthSession {
            campusIds = campusIds == null ? Set.of() : Set.copyOf(campusIds);
        }
    }
}
