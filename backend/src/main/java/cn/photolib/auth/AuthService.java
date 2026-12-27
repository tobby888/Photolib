package cn.photolib.auth;

import cn.photolib.auth.mapper.AuthSessionMapper;
import cn.photolib.auth.mfa.MfaService;
import cn.photolib.auth.mfa.WebAuthnSupport;
import cn.photolib.auth.model.AuthSessionEntity;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.util.LoginIdentifiers;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import cn.photolib.user.UserAvatarService;
import cn.photolib.permission.PermissionGroupService;
import cn.photolib.user.model.UserRole;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

@Service
public class AuthService {
    /** 会话空闲期续期的最小间隔，见 {@link #renewalDue}。 */
    static final Duration RENEWAL_INTERVAL = Duration.ofMinutes(1);
    private static final String DUMMY_PASSWORD_HASH =
            "$2a$12$wHhY5zYDsMdG2mvvEJPi7eM6FBfXwLwqEyqfL7IGRBxV6JrxEzk3q";
    private final UserMapper userMapper;
    private final AuthSessionMapper sessionMapper;
    private final PasswordEncoder passwordEncoder;
    private final AuthProperties properties;
    private final PermissionGroupService permissionGroups;
    private final MfaService mfa;
    private final JdbcClient jdbc;
    private final AuthSessionCache sessionCache;
    private final Set<Long> renewingSessions = ConcurrentHashMap.newKeySet();

    @Autowired
    public AuthService(UserMapper userMapper, AuthSessionMapper sessionMapper,
                       PasswordEncoder passwordEncoder, AuthProperties properties,
                       PermissionGroupService permissionGroups, MfaService mfa, JdbcClient jdbc,
                       AuthSessionCache sessionCache) {
        this.userMapper = userMapper;
        this.sessionMapper = sessionMapper;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.permissionGroups = permissionGroups;
        this.mfa = mfa;
        this.jdbc = jdbc;
        this.sessionCache = sessionCache;
    }

    public AuthService(UserMapper userMapper, AuthSessionMapper sessionMapper,
                       PasswordEncoder passwordEncoder, AuthProperties properties,
                       PermissionGroupService permissionGroups, MfaService mfa, JdbcClient jdbc) {
        this(userMapper, sessionMapper, passwordEncoder, properties, permissionGroups, mfa, jdbc, null);
    }

    public AuthService(UserMapper userMapper, AuthSessionMapper sessionMapper,
                       PasswordEncoder passwordEncoder, AuthProperties properties,
                       PermissionGroupService permissionGroups, MfaService mfa) {
        this(userMapper, sessionMapper, passwordEncoder, properties, permissionGroups, mfa, null);
    }

    public AuthService(UserMapper userMapper, AuthSessionMapper sessionMapper,
                       PasswordEncoder passwordEncoder, AuthProperties properties) {
        this(userMapper, sessionMapper, passwordEncoder, properties, null, null, null);
    }

    /**
     * 只用密码登录，不认信任浏览器。两步验证对账号生效时拿不到会话——调用方
     * （测试、内部工具）不该绕开第二步。
     */
    @Transactional
    public TokenPair login(String loginIdentifier, String password) {
        LoginOutcome outcome = login(loginIdentifier, password, userId -> null);
        if (outcome.pair() == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "该账号需要完成两步验证");
        }
        return outcome.pair();
    }

    /**
     * 密码登录。两步验证对账号生效时，只有带着有效信任令牌的浏览器能直接拿到会话；
     * 其余情况返回一张登录票据，会话要等 {@link #completeMfaLogin} 验过第二步才签发。
     *
     * @param trustedToken 按账号取出浏览器带来的信任令牌（Cookie 名里带账号 id）
     */
    @Transactional
    public LoginOutcome login(String loginIdentifier, String password, Function<Long, String> trustedToken) {
        UserEntity user = authenticate(loginIdentifier, password == null ? "" : password);
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "账号、邮箱或密码错误");
        }
        if (mfa != null && toPrincipal(user).mfa().active()) {
            String token = trustedToken.apply(user.getId());
            if (token != null && mfa.useTrustedBrowser(user.getId(), token)) {
                return new LoginOutcome(issue(user, null, true), null, token);
            }
            return new LoginOutcome(null, mfa.startLogin(user.getId()), null);
        }
        return new LoginOutcome(issue(user, null, false), null, null);
    }

    /**
     * 找出这个标识和密码对应的启用账号，对不上返回 {@code null}。
     *
     * <p>账号和邮箱两路都要查，再按密码挑：不能"账号命中就不再看邮箱"。旧系统迁来的
     * 账号用户名可以就是一个邮箱，它会把"同一个邮箱挂在新账号上"的人永远挡在门外——
     * 邮箱、密码都对，查到的却是那个旧账号，密码自然对不上。两路都命中且密码都对时
     * 以账号为准。
     *
     * <p>一个候选都没有时照样算一次哈希，响应时间不暴露标识是否存在。
     */
    private UserEntity authenticate(String loginIdentifier, String password) {
        List<UserEntity> candidates = loginCandidates(loginIdentifier);
        if (candidates.isEmpty()) {
            passwordEncoder.matches(password, DUMMY_PASSWORD_HASH);
            return null;
        }
        for (UserEntity candidate : candidates) {
            if (passwordEncoder.matches(password, candidate.getPasswordHash())
                    && Boolean.TRUE.equals(candidate.getEnabled())) {
                return candidate;
            }
        }
        return null;
    }

    /** 按账号命中的排在前面；邮箱只在标识里带 @ 时才查，且必须恰好命中一个。 */
    private List<UserEntity> loginCandidates(String loginIdentifier) {
        String cleaned = LoginIdentifiers.clean(loginIdentifier);
        if (cleaned.isEmpty()) return List.of();
        // 账号先按清洗后的写法找；旧系统迁来的账号名里若本身就有全角字符，NFKC 会把它
        // 折掉，所以再带上只去首尾空白的原样写法。
        Set<String> usernames = new LinkedHashSet<>();
        usernames.add(cleaned);
        usernames.add(loginIdentifier.strip());
        List<UserEntity> candidates = new ArrayList<>(userMapper.selectList(Wrappers.<UserEntity>lambdaQuery()
                .in(UserEntity::getUsername, usernames)));
        String email = LoginIdentifiers.email(loginIdentifier);
        if (email != null && email.indexOf('@') > 0) {
            List<UserEntity> emailMatches = userMapper.selectList(Wrappers.<UserEntity>lambdaQuery()
                    .eq(UserEntity::getEmail, email)
                    .last("LIMIT 2"));
            if (emailMatches.size() == 1) {
                UserEntity match = emailMatches.getFirst();
                if (candidates.stream().noneMatch(candidate -> candidate.getId().equals(match.getId()))) {
                    candidates.add(match);
                }
            }
        }
        return candidates;
    }

    /** 验过第二步、消费登录票据之后签发会话。账号在两步之间被停用的，照样拒绝。 */
    @Transactional
    public TokenPair completeMfaLogin(String ticket, MfaService.Verification verification,
                                      WebAuthnSupport.RelyingParty rp) {
        Long userId = mfa.completeLogin(ticket, verification, rp);
        return issue(requireEnabledUser(userId), null, true);
    }

    @Transactional
    public TokenPair refresh(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "刷新令牌不存在");
        }
        AuthSessionEntity session = sessionMapper.selectOne(Wrappers.<AuthSessionEntity>lambdaQuery()
                .eq(AuthSessionEntity::getRefreshTokenHash, TokenSupport.hash(rawRefreshToken)));
        LocalDateTime now = LocalDateTime.now();
        if (session == null || session.getRevokedAt() != null || !session.getIdleExpiresAt().isAfter(now)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "会话已失效");
        }
        UserEntity user = requireEnabledUser(session.getUserId());
        // 两步验证在这个会话签发之后才对账号生效（开关刚打开、组策略收紧、在别处绑了设备）：
        // 这个会话从没过第二步，不能靠续期一直活下去。
        if (!secondFactorSatisfied(toPrincipal(user), session)) {
            throw new BusinessException(ErrorCode.MFA_SESSION_UNVERIFIED, "账号已启用两步验证，请重新登录");
        }
        if (sessionMapper.revokeActive(session.getId(), now) != 1) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "会话已失效");
        }
        if (sessionCache != null) {
            sessionCache.invalidateByTokenHash(session.getAccessTokenHash());
            sessionCache.invalidateBySessionId(session.getId());
        }
        // 访问令牌 15 分钟就换一次会话，敏感操作的 15 分钟信任期要跟着带过去，
        // 否则刚验证完就可能因为一次续期而失效。
        return issue(user, session.getStepUpUntil(), Boolean.TRUE.equals(session.getMfaVerified()));
    }

    /**
     * 为一个已经在浏览器里批准过的 MCP 客户端签发会话（见
     * {@code cn.photolib.mcp.McpAuthorizationService}）。
     *
     * <p>刻意复用 {@link #issue}：MCP 客户端拿到的必须是一次**普通登录**签发的会话，
     * 权限、TTL、改密与停用后的失效全都和浏览器一致。这里唯一比登录少的是密码校验，
     * 那一步已经在浏览器里由成员本人完成过了；账号是否仍然启用仍要现查，因为批准
     * 和取令牌之间隔着一段时间。
     */
    @Transactional
    public TokenPair issueForPairedClient(Long userId) {
        UserEntity user = requireEnabledUser(userId);
        // 两步验证生效的账号，批准配对前必须在浏览器里再验证过（批准接口带 @RequiresStepUp），
        // 所以配对出来的会话算通过了第二步。
        return issue(user, null, toPrincipal(user).mfa().active());
    }

    @Transactional
    public TokenPair issueForIdpUser(Long userId) {
        UserEntity user = requireEnabledUser(userId);
        return issue(user, LocalDateTime.now().plusMinutes(15), true);
    }

    public SessionAuthentication authenticate(String rawAccessToken) {
        String tokenHash = TokenSupport.hash(rawAccessToken);
        if (jdbc != null && permissionGroups != null) {
            return authenticateFast(tokenHash);
        }
        AuthSessionEntity session = sessionMapper.selectOne(Wrappers.<AuthSessionEntity>lambdaQuery()
                .eq(AuthSessionEntity::getAccessTokenHash, tokenHash));
        LocalDateTime now = LocalDateTime.now();
        if (session == null || session.getRevokedAt() != null || !session.getAccessExpiresAt().isAfter(now)
                || !session.getIdleExpiresAt().isAfter(now)) {
            return null;
        }
        UserEntity user = requireEnabledUser(session.getUserId());
        AuthenticatedUser principal = toPrincipal(user);
        if (!secondFactorSatisfied(principal, session)) return null;
        return new SessionAuthentication(session.getId(), principal, renewalDue(session.getIdleExpiresAt(), now));
    }

    /**
     * 单条 SQL 合并鉴权路径所需的会话、账号、两步验证开关/绑定状态和校区权限列表，
     * 并通过 {@link AuthSessionCache}（Caffeine 短 TTL + 全写入口事务级精确失效）避免同一会话
     * 在短时间内反复打库；无效、过期、撤销或停用账号绝不入缓存。
     */
    private SessionAuthentication authenticateFast(String tokenHash) {
        LocalDateTime now = LocalDateTime.now();
        AuthSessionCache.CachedAuthSession row = sessionCache != null
                ? sessionCache.get(tokenHash, this::loadAuthSession)
                : loadAuthSession(tokenHash);
        if (row == null) {
            return null;
        }
        if (!row.accessExpiresAt().isAfter(now) || !row.idleExpiresAt().isAfter(now)) {
            if (sessionCache != null) sessionCache.invalidateByTokenHash(tokenHash);
            return null;
        }
        UserEntity user = new UserEntity();
        user.setId(row.userId());
        user.setUsername(row.username());
        user.setDisplayName(row.displayName());
        if (row.role() != null) {
            user.setRole(UserRole.valueOf(row.role()));
        }
        user.setCampusId(row.campusId());
        user.setPermissionGroupId(row.permissionGroupId());
        user.setEnabled(true);
        user.setMustChangePassword(row.mustChangePassword());
        user.setAvatarObjectKey(row.avatarObjectKey());
        user.setVersion(row.version());

        AuthenticatedUser principal = permissionGroups.toPrincipal(
                user, row.campusIds(), row.mfaEnabled(), row.mfaEnrolled());
        AuthSessionEntity session = new AuthSessionEntity();
        session.setId(row.sessionId());
        session.setMfaVerified(row.mfaVerified());
        if (!secondFactorSatisfied(principal, session)) return null;
        return new SessionAuthentication(row.sessionId(), principal, renewalDue(row.idleExpiresAt(), now));
    }

    private AuthSessionCache.CachedAuthSession loadAuthSession(String tokenHash) {
        record AuthRow(Long sessionId, LocalDateTime accessExpiresAt, LocalDateTime idleExpiresAt,
                       LocalDateTime revokedAt, Boolean mfaVerified, Long userId, String username,
                       String displayName, String role, Long campusId, Long permissionGroupId,
                       Boolean enabled, Boolean mustChangePassword, String avatarObjectKey, Integer version,
                       boolean mfaEnabled, boolean mfaEnrolled, String campusIdsCsv) {
        }
        AuthRow row = jdbc.sql("""
                        SELECT s.id AS session_id, s.access_expires_at, s.idle_expires_at, s.revoked_at, s.mfa_verified,
                               u.id AS user_id, u.username, u.display_name, u.role, u.campus_id, u.permission_group_id,
                               u.enabled, u.must_change_password, u.avatar_object_key, u.version,
                               (SELECT enabled FROM mfa_setting WHERE id = 1) AS mfa_enabled,
                               EXISTS (SELECT 1 FROM mfa_device d
                                       WHERE d.user_id = s.user_id AND d.confirmed_at IS NOT NULL) AS mfa_enrolled,
                               (SELECT GROUP_CONCAT(ucp.campus_id ORDER BY ucp.campus_id SEPARATOR ',')
                                FROM user_campus_permission ucp WHERE ucp.user_id = s.user_id) AS campus_ids_csv
                        FROM auth_session s
                        LEFT JOIN app_user u ON u.id = s.user_id AND u.deleted = FALSE
                        WHERE s.access_token_hash = :tokenHash
                        """)
                .param("tokenHash", tokenHash)
                .query((rs, n) -> new AuthRow(
                        rs.getLong("session_id"),
                        rs.getObject("access_expires_at", LocalDateTime.class),
                        rs.getObject("idle_expires_at", LocalDateTime.class),
                        rs.getObject("revoked_at", LocalDateTime.class),
                        rs.getObject("mfa_verified", Boolean.class),
                        rs.getObject("user_id", Long.class),
                        rs.getString("username"),
                        rs.getString("display_name"),
                        rs.getString("role"),
                        rs.getObject("campus_id", Long.class),
                        rs.getObject("permission_group_id", Long.class),
                        rs.getObject("enabled", Boolean.class),
                        rs.getObject("must_change_password", Boolean.class),
                        rs.getString("avatar_object_key"),
                        rs.getObject("version", Integer.class),
                        rs.getBoolean("mfa_enabled"),
                        rs.getBoolean("mfa_enrolled"),
                        rs.getString("campus_ids_csv")))
                .optional().orElse(null);
        LocalDateTime now = LocalDateTime.now();
        if (row == null || row.revokedAt() != null || !row.accessExpiresAt().isAfter(now)
                || !row.idleExpiresAt().isAfter(now)) {
            return null;
        }
        if (row.userId() == null || !Boolean.TRUE.equals(row.enabled())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "用户已停用");
        }
        return new AuthSessionCache.CachedAuthSession(
                row.sessionId(), row.accessExpiresAt(), row.idleExpiresAt(), row.mfaVerified(),
                row.userId(), row.username(), row.displayName(), row.role(),
                row.campusId(), row.permissionGroupId(), row.mustChangePassword(),
                row.avatarObjectKey(), row.version(),
                row.mfaEnabled(), row.mfaEnrolled(), parseCampusIdsCsv(row.campusIdsCsv()));
    }

    private static Set<Long> parseCampusIdsCsv(String csv) {
        Set<Long> result = new LinkedHashSet<>();
        if (!StringUtils.hasText(csv)) return result;
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(Long.valueOf(trimmed));
            }
        }
        return result;
    }

    /**
     * 空闲期续期要不要写库。会话行刚才已经读出来了，比较一下即可，不多查一次。
     *
     * <p>以前每个请求都 UPDATE 一次 {@code auth_session}，10·26 活动当天 2,526 次、合计 27.5 秒，
     * 是全站最耗时的一条 SQL。30 分钟的空闲期只需要分钟级精度：上次续期不到
     * {@link #renewalInterval()} 就跳过，空闲过期时间最多比逐请求续期早这么一点。
     */
    boolean renewalDue(LocalDateTime idleExpiresAt, LocalDateTime now) {
        if (idleExpiresAt == null) return true;
        return idleExpiresAt.isBefore(now.plus(properties.idleTtl()).minus(renewalInterval()));
    }

    /** 默认 1 分钟；空闲期配得很短时（测试）按它的 1/30 算，免得节流比空闲期还长、会话续不上。 */
    Duration renewalInterval() {
        Duration fraction = properties.idleTtl().dividedBy(30);
        return fraction.compareTo(RENEWAL_INTERVAL) < 0 ? fraction : RENEWAL_INTERVAL;
    }

    public void touch(Long sessionId) {
        // 同一页面的并发请求可能读到同一份待续期会话。只让一个请求写库，其他请求无需等行锁。
        if (!renewingSessions.add(sessionId)) return;
        try {
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime nextIdleExpiresAt = now.plus(properties.idleTtl());
            int updated = sessionMapper.renewIfDue(sessionId, now, nextIdleExpiresAt,
                    nextIdleExpiresAt.minus(renewalInterval()));
            if (sessionCache != null) {
                if (updated > 0) {
                    sessionCache.refreshIdleExpiry(sessionId, nextIdleExpiresAt);
                } else {
                    sessionCache.invalidateBySessionId(sessionId);
                }
            }
        } finally {
            renewingSessions.remove(sessionId);
        }
    }

    @Transactional
    public void logout(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return;
        }
        AuthSessionEntity session = sessionMapper.selectOne(Wrappers.<AuthSessionEntity>lambdaQuery()
                .eq(AuthSessionEntity::getRefreshTokenHash, TokenSupport.hash(rawRefreshToken)));
        if (session != null && session.getRevokedAt() == null) {
            session.setRevokedAt(LocalDateTime.now());
            sessionMapper.updateById(session);
            if (sessionCache != null) {
                sessionCache.invalidateByTokenHash(session.getAccessTokenHash());
                sessionCache.invalidateBySessionId(session.getId());
            }
        }
    }

    @Transactional
    public TokenPair changeInitialPassword(AuthenticatedUser principal, String initialPassword, String newPassword) {
        return changeInitialPassword(principal, null, initialPassword, newPassword);
    }

    /**
     * @param sessionId 发起改密的会话。强制组成员是在这个会话里先绑定了设备（会话因此算通过了
     *                  第二步）再来改密的，新签发的会话要继承这一点，否则改完密码就会被踢下线。
     */
    @Transactional
    public TokenPair changeInitialPassword(AuthenticatedUser principal, Long sessionId,
                                           String initialPassword, String newPassword) {
        AuthSessionEntity current = sessionId == null ? null : sessionMapper.selectById(sessionId);
        boolean mfaVerified = current != null && current.getUserId().equals(principal.id())
                && Boolean.TRUE.equals(current.getMfaVerified());
        UserEntity user = requireEnabledUser(principal.id());
        if (!Boolean.TRUE.equals(user.getMustChangePassword())) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "当前账号不需要首次改密");
        }
        if (!passwordEncoder.matches(initialPassword, user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "初始密码错误");
        }
        updatePassword(user, newPassword, false);
        revokeAll(user.getId());
        return issue(user, null, mfaVerified);
    }

    @Transactional
    public void changePassword(AuthenticatedUser principal, String oldPassword, String newPassword) {
        UserEntity user = requireEnabledUser(principal.id());
        if (!passwordEncoder.matches(oldPassword, user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "原密码错误");
        }
        updatePassword(user, newPassword, false);
        revokeAll(user.getId());
    }

    @Transactional
    public void revokeAll(Long userId) {
        LocalDateTime now = LocalDateTime.now();
        sessionMapper.update(null, Wrappers.<AuthSessionEntity>lambdaUpdate()
                .eq(AuthSessionEntity::getUserId, userId)
                .isNull(AuthSessionEntity::getRevokedAt)
                .set(AuthSessionEntity::getRevokedAt, now));
        if (sessionCache != null) {
            sessionCache.invalidateByUserId(userId);
        }
    }

    /** 两步验证没对账号生效时不设门槛；生效了，会话就必须通过过第二步。 */
    private static boolean secondFactorSatisfied(AuthenticatedUser principal, AuthSessionEntity session) {
        return !principal.mfa().active() || Boolean.TRUE.equals(session.getMfaVerified());
    }

    private TokenPair issue(UserEntity user, LocalDateTime stepUpUntil, boolean mfaVerified) {
        String access = TokenSupport.randomToken();
        String refresh = TokenSupport.randomToken();
        LocalDateTime now = LocalDateTime.now();
        AuthSessionEntity session = new AuthSessionEntity();
        session.setUserId(user.getId());
        session.setAccessTokenHash(TokenSupport.hash(access));
        session.setRefreshTokenHash(TokenSupport.hash(refresh));
        session.setAccessExpiresAt(now.plus(properties.accessTtl()));
        session.setIdleExpiresAt(now.plus(properties.idleTtl()));
        session.setStepUpUntil(stepUpUntil);
        session.setMfaVerified(mfaVerified);
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        sessionMapper.insert(session);
        return new TokenPair(access, refresh, properties.accessTtl().toSeconds(), toPrincipal(user));
    }

    private void updatePassword(UserEntity user, String password, boolean mustChange) {
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setMustChangePassword(mustChange);
        userMapper.updateById(user);
    }

    private UserEntity requireEnabledUser(Long userId) {
        UserEntity user = userMapper.selectById(userId);
        if (user == null || !Boolean.TRUE.equals(user.getEnabled())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "用户已停用");
        }
        return user;
    }

    private AuthenticatedUser toPrincipal(UserEntity user) {
        return permissionGroups == null
                ? new AuthenticatedUser(user.getId(), user.getUsername(), user.getDisplayName(),
                user.getRole(), user.getCampusId(), Boolean.TRUE.equals(user.getMustChangePassword()),
                UserAvatarService.avatarUrl(user))
                : permissionGroups.toPrincipal(user);
    }

    public record TokenPair(String accessToken, String refreshToken, long expiresIn,
                            AuthenticatedUser user) {
    }

    /**
     * @param renewalDue 这次请求是否需要把空闲过期时间往后推（写一次 {@code auth_session}）
     */
    public record SessionAuthentication(Long sessionId, AuthenticatedUser user, boolean renewalDue) {
        public SessionAuthentication(Long sessionId, AuthenticatedUser user) {
            this(sessionId, user, true);
        }
    }

    /**
     * 密码登录的结果：要么已签发会话（{@code pair}），要么还差第二步（{@code challenge}）。
     * {@code trustedToken} 非空表示这次凭信任浏览器跳过了第二步，调用方要顺延那枚 Cookie。
     */
    public record LoginOutcome(TokenPair pair, MfaService.LoginChallenge challenge, String trustedToken) {
    }
}
