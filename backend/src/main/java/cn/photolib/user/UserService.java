package cn.photolib.user;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthSessionCache;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.mfa.MfaService;
import cn.photolib.notification.NotificationService;
import cn.photolib.campus.mapper.CampusMapper;
import cn.photolib.campus.model.CampusEntity;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.util.LikeFilter;
import cn.photolib.common.util.LoginIdentifiers;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import cn.photolib.user.model.UserRole;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionGroupEntity;
import cn.photolib.permission.PermissionGroupService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class UserService {
    private static final char[] PASSWORD_CHARS =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789".toCharArray();
    /** 登录账号的写法，与 {@code UserController} 建号时的校验一致。 */
    public static final String USERNAME_PATTERN = "^[A-Za-z0-9_.-]{3,64}$";
    private final UserMapper userMapper;
    private final CampusMapper campusMapper;
    private final PasswordEncoder passwordEncoder;
    private final AuthService authService;
    private final NotificationService notifications;
    private final PermissionGroupService permissionGroups;
    private final UserAvatarService avatars;
    private final MfaService mfa;
    private final AuthSessionCache authSessionCache;
    private final UserLookupCache userLookupCache;
    private final SecureRandom random = new SecureRandom();

    @Transactional
    public CreatedUser create(CreateUser command) {
        PermissionGroupEntity group = resolveGroup(command.permissionGroupId(), command.role());
        Set<Long> campusIds = resolveCampusIds(command.campusIds(), command.campusId());
        validateAuthorization(group, campusIds);
        if (userMapper.selectCount(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getUsername, command.username())) > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "资源已存在");
        }
        String email = normalizeEmail(command.email());
        validateEmailAvailable(email, null);
        String wecomUserid = normalizeWecomUserid(command.wecomUserid());
        validateWecomUseridAvailable(wecomUserid, null);
        String initialPassword = randomPassword();
        UserEntity user = new UserEntity();
        user.setUsername(command.username());
        user.setPasswordHash(passwordEncoder.encode(initialPassword));
        user.setDisplayName(command.displayName());
        user.setRole(permissionGroups.compatibleRole(group));
        user.setPermissionGroupId(group.getId());
        user.setCampusId(campusIds.stream().findFirst().orElse(null));
        user.setPhone(command.phone());
        user.setEmail(email);
        user.setWecomUserid(wecomUserid);
        user.setEnabled(true);
        user.setMustChangePassword(true);
        try {
            userMapper.insert(user);
            permissionGroups.replaceUserCampuses(user.getId(), group.getDataScope(), campusIds);
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE,
                    "用户名、邮箱或企业微信 UserID 已被其他用户使用");
        }
        notifications.notifyUser(user.getId(), "ACCOUNT_CREATED", "PhotoLib 账号已创建",
                "<p>您的 PhotoLib 账号已创建，请向管理员获取初始密码并在首次登录后修改。</p>");
        userLookupCache.invalidateAll();
        return new CreatedUser(toView(user), initialPassword);
    }

    /**
     * 注册申请审核通过时建账号（{@code RegistrationService.approve}）。和 {@link #create} 的区别：
     * 密码是申请人自己设的，只传哈希进来，因此不要求首次改密，也不发「向管理员获取初始密码」的通知。
     * 账号、邮箱唯一性与权限组 / 校区校验和管理员建号走的是同一套。
     */
    @Transactional
    public UserView createRegistered(RegisteredUser command) {
        PermissionGroupEntity group = permissionGroups.requireForAuthorization(command.permissionGroupId());
        Set<Long> campusIds = command.campusIds() == null ? Set.of() : new LinkedHashSet<>(command.campusIds());
        validateAuthorization(group, campusIds);
        if (userMapper.selectCount(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getUsername, command.username())) > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE,
                    "登录账号「" + command.username() + "」已被其他用户使用");
        }
        String email = normalizeEmail(command.email());
        validateEmailAvailable(email, null);
        UserEntity user = new UserEntity();
        user.setUsername(command.username());
        user.setPasswordHash(command.passwordHash());
        user.setDisplayName(command.displayName());
        user.setRole(permissionGroups.compatibleRole(group));
        user.setPermissionGroupId(group.getId());
        user.setCampusId(campusIds.stream().findFirst().orElse(null));
        user.setEmail(email);
        user.setEnabled(true);
        user.setMustChangePassword(false);
        try {
            userMapper.insert(user);
            permissionGroups.replaceUserCampuses(user.getId(), group.getDataScope(), campusIds);
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "登录账号或邮箱已被其他用户使用");
        }
        userLookupCache.invalidateAll();
        return toView(user);
    }

    public PageResponse<UserView> list(int page, int pageSize, String keyword, UserRole role,
                                       Long campusId, Boolean enabled) {
        return list(page, pageSize, keyword, role, null, campusId, enabled);
    }

    public PageResponse<UserView> list(int page, int pageSize, String keyword, UserRole role,
                                       Long permissionGroupId, Long campusId, Boolean enabled) {
        String likeKeyword = LikeFilter.escape(keyword);
        var query = Wrappers.<UserEntity>lambdaQuery()
                .and(StringUtils.hasText(keyword), q -> q
                        .apply(LikeFilter.contains("username"), likeKeyword)
                        .or().apply(LikeFilter.contains("display_name"), likeKeyword)
                        .or().apply(LikeFilter.contains("email"), likeKeyword))
                .eq(role != null, UserEntity::getRole, role)
                .eq(permissionGroupId != null, UserEntity::getPermissionGroupId, permissionGroupId)
                .inSql(campusId != null, UserEntity::getId,
                        "SELECT user_id FROM user_campus_permission WHERE campus_id = " + campusId)
                .eq(enabled != null, UserEntity::getEnabled, enabled)
                .orderByDesc(UserEntity::getCreatedAt);
        Page<UserEntity> result = userMapper.selectPage(Page.of(page, pageSize), query);
        return new PageResponse<>(toViews(result.getRecords()),
                result.getCurrent(), result.getSize(), result.getTotal(), result.getPages());
    }

    public UserView get(Long id) {
        return toView(require(id));
    }

    public List<RecipientView> messageRecipients() {
        return userLookupCache.get("messageRecipients", () -> {
            List<UserEntity> users = userMapper.selectList(Wrappers.<UserEntity>lambdaQuery()
                    .eq(UserEntity::getEnabled, true)
                    .orderByAsc(UserEntity::getDisplayName));
            Map<Long, PermissionGroupEntity> groups = permissionGroups.resolveForUsers(users);
            return users.stream()
                    .map(user -> new RecipientView(user.getId(), user.getDisplayName(),
                            groups.get(user.getId()).getName()))
                    .toList();
        });
    }

    public List<CampusAssignmentView> campusAssignableUsers() {
        return campusAssignableUsers(null);
    }

    public List<CampusAssignmentView> campusAssignableUsers(AuthenticatedUser principal) {
        List<CampusAssignmentView> all = userLookupCache.get("campusAssignableUsers", () -> {
            List<UserEntity> users = userMapper.selectList(Wrappers.<UserEntity>lambdaQuery()
                    .eq(UserEntity::getEnabled, true)
                    .orderByAsc(UserEntity::getDisplayName));
            Map<Long, PermissionGroupEntity> groups = permissionGroups.resolveForUsers(users);
            List<UserEntity> campusScoped = users.stream()
                    .filter(user -> groups.get(user.getId()).getDataScope() == DataScope.CAMPUS)
                    .toList();
            Map<Long, Set<Long>> campuses = permissionGroups.campusIdsByUser(
                    campusScoped.stream().map(UserEntity::getId).toList());
            return campusScoped.stream()
                    .map(user -> new CampusAssignmentView(user.getId(), user.getDisplayName(),
                            groups.get(user.getId()).getName(),
                            Set.copyOf(campuses.getOrDefault(user.getId(), Set.of())), user.getVersion()))
                    .toList();
        });
        if (principal == null || !principal.isCampusScoped()) {
            return all;
        }
        return all.stream()
                .filter(view -> principal.campusIds().containsAll(view.campusIds()))
                .toList();
    }

    @Transactional
    public UserView update(Long id, UpdateUser command) {
        return updateTracked(id, command).user();
    }

    /**
     * 同 {@link #update}，另外告诉调用方登录账号有没有改、原来是什么，供审计详情留底：
     * 审计日志按 operator_id 现查用户名，改名之后从日志里就看不出它以前叫什么了。
     */
    @Transactional
    public Updated updateTracked(Long id, UpdateUser command) {
        UserEntity user = require(id);
        PermissionGroupEntity group = resolveGroup(command.permissionGroupId(), command.role());
        Set<Long> campusIds = resolveCampusIds(command.campusIds(), command.campusId());
        validateAuthorization(group, campusIds);
        requireAdminCanChange(user, group.getId(), command.enabled());
        String email = normalizeEmail(command.email());
        validateEmailAvailable(email, id);
        String wecomUserid = normalizeWecomUserid(command.wecomUserid());
        validateWecomUseridAvailable(wecomUserid, id);
        String previousUsername = user.getUsername();
        // 不传 username 表示不改（老调用方、只改邮箱的表单）。
        String username = command.username() == null ? previousUsername : LoginIdentifiers.clean(command.username());
        boolean renamed = !username.equals(previousUsername);
        if (renamed) {
            validateUsernameAvailable(username, id);
            user.setUsername(username);
        }
        user.setDisplayName(command.displayName());
        user.setRole(permissionGroups.compatibleRole(group));
        user.setPermissionGroupId(group.getId());
        user.setCampusId(campusIds.stream().findFirst().orElse(null));
        user.setPhone(command.phone());
        user.setEmail(email);
        user.setWecomUserid(wecomUserid);
        user.setEnabled(command.enabled());
        user.setVersion(command.version());
        try {
            if (userMapper.updateById(user) != 1) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "用户已被其他操作修改");
            }
            permissionGroups.replaceUserCampuses(id, group.getDataScope(), campusIds);
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE,
                    "登录账号、邮箱或企业微信 UserID 已被其他用户使用");
        }
        if (!command.enabled()) {
            authService.revokeAll(id);
        }
        authSessionCache.invalidateByUserId(id);
        userLookupCache.invalidateAll();
        // 会话按用户 id 记、每次请求都从库里重读账号，所以改名不用踢下线；
        // 但本人得知道下次该用什么登录，不然只能来问管理员。
        if (renamed && command.enabled()) {
            notifications.notifyUser(id, "ACCOUNT_USERNAME_CHANGED", "PhotoLib 登录账号已修改",
                    NotificationService.paragraphs("管理员已把您的登录账号从「" + previousUsername
                            + "」改为「" + username + "」，下次请用新账号登录，密码不变。"));
        }
        return new Updated(toView(require(id)), renamed ? previousUsername : null);
    }

    /**
     * 新登录账号不能和别的账号重复，也不能抢正在审核的注册申请占着的名字（否则那份申请
     * 批准时才失败）。{@code del.} 开头的是删除账号时腾出来的名字（见 {@link #delete}），不许手动取。
     */
    private void validateUsernameAvailable(String username, Long excludedUserId) {
        if (!username.matches(USERNAME_PATTERN)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "登录账号须为 3-64 位字母、数字或 ._-");
        }
        if (username.regionMatches(true, 0, "del.", 0, 4)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "登录账号不能以 del. 开头，这是删除账号时保留的前缀");
        }
        long existing = userMapper.selectCount(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getUsername, username)
                .ne(UserEntity::getId, excludedUserId));
        if (existing > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE,
                    "登录账号「" + username + "」已被其他用户使用");
        }
    }

    @Transactional
    public UserEntity syncFromIdp(IdpUserProfile profile) {
        String sub = StringUtils.hasText(profile.sub()) ? profile.sub().trim() : null;
        String username = LoginIdentifiers.clean(profile.username());
        String displayName = StringUtils.hasText(profile.displayName()) ? profile.displayName().trim() : username;
        String email = normalizeEmail(profile.email());
        String phone = StringUtils.hasText(profile.phone()) ? profile.phone().trim() : null;
        String wecom = normalizeWecomUserid(profile.wecomUserid());
        boolean enabled = profile.enabled();

        UserEntity existing = null;
        if (sub != null) {
            existing = userMapper.selectOne(Wrappers.<UserEntity>lambdaQuery().eq(UserEntity::getIdpSub, sub));
        }
        // 删掉的账号还占着 uk_user_idp_sub：再建一个同 sub 的会撞唯一约束，而且删除本来就是不让它回来。
        if (existing == null && sub != null && removedIdpSubs().contains(sub)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "该账号已从 PhotoLib 删除，如需恢复请联系 PhotoLib 管理员");
        }
        if (existing == null && StringUtils.hasText(username)) {
            existing = userMapper.selectOne(Wrappers.<UserEntity>lambdaQuery().eq(UserEntity::getUsername, username));
        }
        if (existing == null && email != null) {
            existing = userMapper.selectOne(Wrappers.<UserEntity>lambdaQuery().eq(UserEntity::getEmail, email));
        }
        if (existing == null) {
            PermissionGroupEntity group = permissionGroups.requireByCode(profile.admin() ? "ADMIN" : "NO_ACCESS");
            UserEntity created = new UserEntity();
            created.setIdpSub(sub);
            created.setUsername(username);
            created.setPasswordHash(passwordEncoder.encode(randomPassword()));
            created.setDisplayName(displayName);
            created.setRole(permissionGroups.compatibleRole(group));
            created.setPermissionGroupId(group.getId());
            created.setEmail(email);
            created.setPhone(phone);
            created.setWecomUserid(wecom);
            created.setEnabled(enabled);
            created.setMustChangePassword(false);
            userMapper.insert(created);
            userLookupCache.invalidateAll();
            return created;
        }
        String targetUsername = StringUtils.hasText(username) ? username : existing.getUsername();
        String targetPhone = phone != null ? phone : existing.getPhone();
        String targetWecom = wecom != null ? wecom : existing.getWecomUserid();
        Long targetGroupId = existing.getPermissionGroupId();
        UserRole targetRole = existing.getRole();
        if (profile.admin()) {
            PermissionGroupEntity adminGroup = permissionGroups.requireByCode("ADMIN");
            targetGroupId = adminGroup.getId();
            targetRole = UserRole.ADMIN;
        }
        boolean unchanged = Objects.equals(existing.getIdpSub(), sub)
                && Objects.equals(existing.getUsername(), targetUsername)
                && Objects.equals(existing.getDisplayName(), displayName)
                && Objects.equals(existing.getEmail(), email)
                && Objects.equals(existing.getPhone(), targetPhone)
                && Objects.equals(existing.getWecomUserid(), targetWecom)
                && Objects.equals(existing.getEnabled(), enabled)
                && Boolean.FALSE.equals(existing.getMustChangePassword())
                && Objects.equals(existing.getPermissionGroupId(), targetGroupId)
                && Objects.equals(existing.getRole(), targetRole);
        if (unchanged) {
            return existing;
        }
        existing.setIdpSub(sub);
        existing.setUsername(targetUsername);
        existing.setDisplayName(displayName);
        existing.setEmail(email);
        existing.setPhone(targetPhone);
        existing.setWecomUserid(targetWecom);
        existing.setEnabled(enabled);
        existing.setMustChangePassword(false);
        existing.setPermissionGroupId(targetGroupId);
        existing.setRole(targetRole);
        userMapper.updateById(existing);
        if (!enabled) {
            authService.revokeAll(existing.getId());
        }
        authSessionCache.invalidateByUserId(existing.getId());
        userLookupCache.invalidateAll();
        return existing;
    }

    /** 已在 PhotoLib 删除的统一认证中心账号：同步时跳过，不再建回来。 */
    public Set<String> removedIdpSubs() {
        return new HashSet<>(userMapper.selectRemovedIdpSubs());
    }

    public record IdpUserProfile(String sub, String username, String displayName, String email,
                                 String phone, String wecomUserid, boolean admin, boolean enabled) {
    }

    @Transactional
    public UserView updateCampus(Long id, Long campusId, int version) {
        return updateCampus(id, campusId, version, null);
    }

    @Transactional
    public UserView updateCampus(Long id, Long campusId, int version, AuthenticatedUser principal) {
        UserEntity user = require(id);
        PermissionGroupEntity group = permissionGroups.resolveForUser(user);
        if (group.getDataScope() != DataScope.CAMPUS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "只能修改校区负责人的负责校区");
        }
        validateCampusId(campusId);
        Set<Long> currentCampuses = permissionGroups.campusIds(id);
        if (principal != null && principal.isCampusScoped()
                && (!principal.canAccessCampus(campusId)
                || !principal.campusIds().containsAll(currentCampuses))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权重新指定该账号的负责校区");
        }
        user.setCampusId(campusId);
        user.setVersion(version);
        if (userMapper.updateById(user) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "用户已被其他操作修改");
        }
        permissionGroups.replaceUserCampuses(id, DataScope.CAMPUS, Set.of(campusId));
        authSessionCache.invalidateByUserId(id);
        userLookupCache.invalidateAll();
        return toView(require(id));
    }

    @Transactional
    public UserView updateAuthorization(Long id, Long permissionGroupId, Set<Long> campusIds, int version) {
        UserEntity user = require(id);
        PermissionGroupEntity group = permissionGroups.requireForAuthorization(permissionGroupId);
        Set<Long> normalizedCampuses = campusIds == null ? Set.of() : new LinkedHashSet<>(campusIds);
        validateAuthorization(group, normalizedCampuses);
        requireAdminCanChange(user, group.getId(), Boolean.TRUE.equals(user.getEnabled()));
        user.setPermissionGroupId(group.getId());
        user.setRole(permissionGroups.compatibleRole(group));
        user.setCampusId(normalizedCampuses.stream().findFirst().orElse(null));
        user.setVersion(version);
        if (userMapper.updateById(user) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "用户已被其他操作修改");
        }
        permissionGroups.replaceUserCampuses(id, group.getDataScope(), normalizedCampuses);
        authSessionCache.invalidateByUserId(id);
        userLookupCache.invalidateAll();
        return toView(require(id));
    }

    @Transactional
    public String resetPassword(Long id) {
        UserEntity user = require(id);
        String initialPassword = randomPassword();
        user.setPasswordHash(passwordEncoder.encode(initialPassword));
        user.setMustChangePassword(true);
        userMapper.updateById(user);
        authService.revokeAll(id);
        authSessionCache.invalidateByUserId(id);
        // 密码被重置往往意味着账号可能已不在本人手里：验证设备和信任过的浏览器一并清掉，
        // 本人重新登录后按所在权限组的要求重新绑定（强制组必须先绑定、再设置新密码）。
        mfa.resetForUser(id);
        notifications.notifyUser(id, "PASSWORD_RESET", "PhotoLib 密码已重置",
                "<p>管理员已重置您的密码，请通过安全渠道获取新的初始密码。</p>");
        return initialPassword;
    }

    @Transactional
    public void delete(Long id, Long operatorId) {
        UserEntity user = require(id);
        if (id.equals(operatorId)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "不能删除当前登录的账号");
        }
        if (isLastEnabledAdmin(user)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "不能删除唯一可用的管理员");
        }
        // 释放用户名：软删除后 uk_user_username 唯一约束仍占用原用户名，
        // 重命名（保留唯一的 id 前缀）以便后续可重新创建同名账号。
        String freed = "del." + id + "." + user.getUsername();
        user.setUsername(freed.length() > 64 ? freed.substring(0, 64) : freed);
        user.setEmail(null);
        // 同样释放企微绑定：uk_user_wecom_userid 在软删除后仍然占位，不清掉的话
        // 这个人换账号重新入职时没法再绑同一个 userid。
        user.setWecomUserid(null);
        user.setEnabled(false);
        if (userMapper.updateById(user) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "用户已被其他操作修改，请重试删除");
        }
        userMapper.deleteById(id);
        authService.revokeAll(id);
        authSessionCache.invalidateByUserId(id);
        userLookupCache.invalidateAll();
        mfa.resetForUser(id);
        avatars.cleanupAfterCommit(user.getAvatarObjectKey());
    }

    @Transactional
    public UserView setEnabled(Long id, boolean enabled) {
        UserEntity user = require(id);
        if (!enabled && isLastEnabledAdmin(user)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "不能停用唯一可用的管理员");
        }
        user.setEnabled(enabled);
        userMapper.updateById(user);
        if (!enabled) authService.revokeAll(id);
        authSessionCache.invalidateByUserId(id);
        userLookupCache.invalidateAll();
        return toView(user);
    }

    private PermissionGroupEntity resolveGroup(Long permissionGroupId, UserRole legacyRole) {
        if (permissionGroupId != null) {
            return permissionGroups.requireForAuthorization(permissionGroupId);
        }
        PermissionGroupEntity legacyGroup = permissionGroups.resolveLegacyRole(legacyRole);
        return permissionGroups.requireForAuthorization(legacyGroup.getId());
    }

    private Set<Long> resolveCampusIds(Set<Long> campusIds, Long legacyCampusId) {
        if (campusIds != null) return new LinkedHashSet<>(campusIds);
        return legacyCampusId == null ? Set.of() : Set.of(legacyCampusId);
    }

    private void validateAuthorization(PermissionGroupEntity group, Set<Long> campusIds) {
        permissionGroups.replaceUserCampusesValidation(group.getDataScope(), campusIds);
    }

    private void validateCampusId(Long campusId) {
        CampusEntity campus = campusMapper.selectById(campusId);
        if (campus == null || !Boolean.TRUE.equals(campus.getEnabled())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "校区不存在或已停用");
        }
    }

    private boolean isLastEnabledAdmin(UserEntity user) {
        PermissionGroupEntity adminGroup = permissionGroups.requireByCode("ADMIN");
        return adminGroup.getId().equals(user.getPermissionGroupId())
                && Boolean.TRUE.equals(user.getEnabled())
                && userMapper.selectCount(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getPermissionGroupId, adminGroup.getId())
                .eq(UserEntity::getEnabled, true)) <= 1;
    }

    private void requireAdminCanChange(UserEntity user, Long targetGroupId, boolean targetEnabled) {
        PermissionGroupEntity adminGroup = permissionGroups.requireByCode("ADMIN");
        if (isLastEnabledAdmin(user)
                && (!adminGroup.getId().equals(targetGroupId) || !targetEnabled)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "不能移除唯一可用管理员的管理员权限");
        }
    }

    private void validateEmailAvailable(String email, Long excludedUserId) {
        if (email == null) {
            return;
        }
        long existing = userMapper.selectCount(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getEmail, email)
                .ne(excludedUserId != null, UserEntity::getId, excludedUserId));
        if (existing > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "邮箱已被其他用户使用");
        }
    }

    private void validateWecomUseridAvailable(String wecomUserid, Long excludedUserId) {
        if (wecomUserid == null) {
            return;
        }
        long existing = userMapper.selectCount(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getWecomUserid, wecomUserid)
                .ne(excludedUserId != null, UserEntity::getId, excludedUserId));
        if (existing > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "企业微信 UserID 已被其他用户使用");
        }
    }

    private String normalizeEmail(String email) {
        return LoginIdentifiers.email(email);
    }

    /**
     * 企业微信的 userid 大小写不敏感，但通讯录里存的是管理员当初录入的写法，
     * 这里只去空白、不改大小写，避免展示出来的和企微后台看到的对不上。
     */
    private String normalizeWecomUserid(String wecomUserid) {
        return StringUtils.hasText(wecomUserid) ? wecomUserid.trim() : null;
    }

    private UserEntity require(Long id) {
        UserEntity user = userMapper.selectById(id);
        if (user == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "用户不存在");
        }
        return user;
    }

    private String randomPassword() {
        StringBuilder value = new StringBuilder("P1!");
        for (int i = 0; i < 13; i++) {
            value.append(PASSWORD_CHARS[random.nextInt(PASSWORD_CHARS.length)]);
        }
        return value.toString();
    }

    private UserView toView(UserEntity user) {
        return toViews(List.of(user)).getFirst();
    }

    /**
     * 账号视图只用到权限组的 id、代码、名称和数据范围。以前每个用户都走一遍
     * {@code permissionGroups.get()}（再查一次组、两次权限码、一次成员数）加上校区，
     * 一页 20 人要 120 条 SQL；现在整页共 2 条。
     */
    private List<UserView> toViews(List<UserEntity> users) {
        if (users.isEmpty()) return List.of();
        Map<Long, PermissionGroupEntity> groups = permissionGroups.resolveForUsers(users);
        Map<Long, Set<Long>> campuses = permissionGroups.campusIdsByUser(
                users.stream().map(UserEntity::getId).toList());
        return users.stream().map(user -> {
            PermissionGroupEntity group = groups.get(user.getId());
            return new UserView(user.getId(), user.getUsername(), user.getDisplayName(), user.getRole(),
                    user.getCampusId(), user.getPhone(), user.getEmail(), user.getWecomUserid(),
                    user.getEnabled(),
                    user.getMustChangePassword(), user.getCreatedAt(), user.getUpdatedAt(), user.getVersion(),
                    group.getId(), group.getCode(), group.getName(), group.getDataScope(),
                    campuses.getOrDefault(user.getId(), new LinkedHashSet<>()),
                    UserAvatarService.avatarUrl(user), StringUtils.hasText(user.getIdpSub()));
        }).toList();
    }

    public record CreateUser(String username, String displayName, UserRole role, Long campusId,
                             String phone, String email, String wecomUserid,
                             Long permissionGroupId, Set<Long> campusIds) {
        public CreateUser(String username, String displayName, UserRole role, Long campusId,
                          String phone, String email) {
            this(username, displayName, role, campusId, phone, email, null, null, null);
        }
    }

    /** @param username 新的登录账号；{@code null} 表示不改 */
    public record UpdateUser(String displayName, UserRole role, Long campusId, String phone,
                             String email, String wecomUserid, boolean enabled, int version,
                             Long permissionGroupId, Set<Long> campusIds, String username) {
        public UpdateUser(String displayName, UserRole role, Long campusId, String phone,
                          String email, String wecomUserid, boolean enabled, int version,
                          Long permissionGroupId, Set<Long> campusIds) {
            this(displayName, role, campusId, phone, email, wecomUserid, enabled, version,
                    permissionGroupId, campusIds, null);
        }

        public UpdateUser(String displayName, UserRole role, Long campusId, String phone,
                          String email, boolean enabled, int version) {
            this(displayName, role, campusId, phone, email, null, enabled, version, null, null, null);
        }
    }

    /** @param previousUsername 本次改了登录账号时是原来的账号，没改为 {@code null} */
    public record Updated(UserView user, String previousUsername) {
    }

    public record CreatedUser(UserView user, String initialPassword) {
    }

    public record UserView(Long id, String username, String displayName, UserRole role, Long campusId,
                           String phone, String email, String wecomUserid,
                           Boolean enabled, Boolean mustChangePassword,
                           java.time.LocalDateTime createdAt, java.time.LocalDateTime updatedAt,
                           Integer version, Long permissionGroupId, String permissionGroupCode,
                           String permissionGroupName, DataScope dataScope, Set<Long> campusIds,
                           String avatarUrl,
                           /* 关联了统一认证中心账号：登录账号、姓名、邮箱、停用状态等以认证中心为准，会被同步覆盖。 */
                           boolean idpLinked) {
    }

    public record RegisteredUser(String username, String displayName, String email, String passwordHash,
                                 Long permissionGroupId, Set<Long> campusIds) {
    }

    public record RecipientView(Long id, String displayName, String permissionGroupName) {}
    public record CampusAssignmentView(Long id, String displayName, String permissionGroupName,
                                       Set<Long> campusIds, Integer version) {}
}
