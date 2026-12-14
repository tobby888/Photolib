package cn.photolib.permission;

import cn.photolib.auth.AuthSessionCache;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.MfaSummary;
import cn.photolib.auth.mfa.MfaPolicy;
import cn.photolib.auth.mfa.MfaService;
import cn.photolib.campus.mapper.CampusMapper;
import cn.photolib.campus.model.CampusEntity;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.doc.DocAudience;
import cn.photolib.permission.mapper.PermissionGroupMapper;
import cn.photolib.user.UserLookupCache;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import cn.photolib.user.model.UserRole;
import cn.photolib.user.UserAvatarService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class PermissionGroupService {
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]{2,63}$");

    private final PermissionGroupMapper mapper;
    private final UserMapper userMapper;
    private final CampusMapper campusMapper;
    private final JdbcClient jdbc;
    private final MfaService mfa;
    private final PermissionGroupCache cache;
    private AuthSessionCache authSessionCache;
    private UserLookupCache userLookupCache;
    private DocAudience docAudience;

    @Autowired(required = false)
    void setAuthSessionCache(AuthSessionCache authSessionCache) {
        this.authSessionCache = authSessionCache;
    }

    @Autowired(required = false)
    void setUserLookupCache(UserLookupCache userLookupCache) {
        this.userLookupCache = userLookupCache;
    }

    @Autowired(required = false)
    void setDocAudience(DocAudience docAudience) {
        this.docAudience = docAudience;
    }

    public List<CategoryDefinition> definitions() {
        return Arrays.stream(PermissionCategory.values())
                .map(category -> new CategoryDefinition(category.name(), category.label(),
                        Arrays.stream(PermissionCode.values())
                                .filter(permission -> permission.category() == category)
                                .map(permission -> new PermissionDefinition(permission.name(), permission.label(),
                                        permission.unlocksStepUpOperation(),
                                        permission.splitFrom() == null ? null : permission.splitFrom().name()))
                                .toList()))
                .toList();
    }

    public List<GroupView> list() {
        List<PermissionGroupEntity> groups = allGroups();
        if (groups.isEmpty()) return List.of();
        Map<Long, Long> counts = memberCountsByGroup();
        return groups.stream()
                .map(group -> toView(group, cachedPermissions(group), counts.getOrDefault(group.getId(), 0L)))
                .toList();
    }

    public GroupView get(Long id) {
        return toView(require(id));
    }

    public PermissionGroupEntity require(Long id) {
        PermissionGroupEntity group = mapper.selectById(id);
        if (group == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "权限组不存在");
        }
        return group;
    }

    /**
     * Serializes permission-group scope changes with account assignment. Callers must
     * already run in a transaction so the row lock is held through the user write.
     */
    public PermissionGroupEntity requireForAuthorization(Long id) {
        Long lockedId = jdbc.sql("""
                SELECT id FROM permission_group
                WHERE id=:id AND deleted=FALSE
                FOR UPDATE
                """).param("id", id).query(Long.class).optional().orElse(null);
        if (lockedId == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "权限组不存在");
        }
        return require(lockedId);
    }

    public PermissionGroupEntity requireByCode(String code) {
        PermissionGroupEntity group = cache.getByCode(code, c -> mapper.selectOne(Wrappers.<PermissionGroupEntity>lambdaQuery()
                .eq(PermissionGroupEntity::getCode, c)));
        if (group == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "权限组不存在");
        }
        return group;
    }

    public PermissionGroupEntity resolveLegacyRole(UserRole role) {
        return requireByCode(role == null ? "NO_ACCESS" : role.name());
    }

    public PermissionGroupEntity resolveForUser(UserEntity user) {
        if (user.getPermissionGroupId() != null) {
            for (PermissionGroupEntity group : allGroups()) {
                if (user.getPermissionGroupId().equals(group.getId())) {
                    return group;
                }
            }
        }
        return resolveLegacyRole(user.getRole());
    }

    /**
     * {@link #resolveForUser} 的批量版：直接从缓存的全量权限组映射，不额外查询数据库。
     */
    public Map<Long, PermissionGroupEntity> resolveForUsers(Collection<UserEntity> users) {
        if (users.isEmpty()) return Map.of();
        List<PermissionGroupEntity> all = allGroups();
        Map<Long, PermissionGroupEntity> byId = new HashMap<>(all.size() * 2);
        Map<String, PermissionGroupEntity> byCodeMap = new HashMap<>(all.size() * 2);
        for (PermissionGroupEntity group : all) {
            byId.put(group.getId(), group);
            if (group.getCode() != null) byCodeMap.put(group.getCode(), group);
        }
        Map<Long, PermissionGroupEntity> result = new HashMap<>();
        for (UserEntity user : users) {
            PermissionGroupEntity group = user.getPermissionGroupId() == null
                    ? null : byId.get(user.getPermissionGroupId());
            if (group == null) {
                String legacyCode = user.getRole() == null ? "NO_ACCESS" : user.getRole().name();
                group = byCodeMap.get(legacyCode);
                if (group == null) group = resolveLegacyRole(user.getRole());
            }
            result.put(user.getId(), group);
        }
        return result;
    }

    /** {@link #campusIds} 的批量版：一条 SQL，按用户 id 返回各自的授权校区（升序）。没有授权的用户得到空集合。 */
    public Map<Long, Set<Long>> campusIdsByUser(Collection<Long> userIds) {
        Map<Long, Set<Long>> result = new HashMap<>();
        if (userIds.isEmpty()) return result;
        List<Long> distinct = userIds.stream().filter(Objects::nonNull).distinct().toList();
        for (Long userId : distinct) result.put(userId, new LinkedHashSet<>());
        for (int from = 0; from < distinct.size(); from += 500) {
            jdbc.sql("""
                    SELECT user_id, campus_id FROM user_campus_permission
                    WHERE user_id IN (:userIds) ORDER BY user_id, campus_id
                    """).param("userIds", distinct.subList(from, Math.min(distinct.size(), from + 500)))
                    .query((rs, rowNum) -> {
                        result.get(rs.getLong("user_id")).add(rs.getLong("campus_id"));
                        return null;
                    }).list();
        }
        return result;
    }

    @Transactional
    public GroupView create(CreateCommand command) {
        String code = normalizeCode(command.code());
        validateMutableFields(command.name(), command.dataScope(), command.photoVisibility(),
                command.permissions());
        PermissionGroupEntity group = new PermissionGroupEntity();
        group.setCode(code);
        group.setName(command.name().trim());
        group.setDescription(normalizeDescription(command.description()));
        group.setDataScope(command.dataScope());
        group.setPhotoVisibility(command.photoVisibility());
        group.setMfaPolicy(effectiveMfaPolicy(code, command.mfaPolicy(), command.permissions()));
        group.setBuiltIn(false);
        group.setLowest(false);
        try {
            mapper.insert(group);
            replacePermissions(group.getId(), command.permissions());
            cache.invalidateAll();
            invalidateUserLookups();
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "权限组代码已存在");
        }
        return get(group.getId());
    }

    @Transactional
    public GroupView update(Long id, UpdateCommand command) {
        PermissionGroupEntity group = requireForAuthorization(id);
        if (Boolean.TRUE.equals(group.getLowest())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "最低权限组不能编辑");
        }
        validateMutableFields(command.name(), command.dataScope(), command.photoVisibility(),
                command.permissions());
        DataScope targetScope = Boolean.TRUE.equals(group.getBuiltIn())
                ? group.getDataScope() : command.dataScope();
        if (group.getDataScope() != targetScope && memberCount(id) > 0) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "修改数据范围前必须先清空权限组成员");
        }
        Set<PermissionCode> permissions = command.permissions();
        // 图库可见范围是纯粹的权限设置，内置权限组也必须可调——"校区负责人只能看自己上传的
        // 图片"正是内置组的默认值，锁住它等于这个开关对最需要它的账号不可用。因此它写在
        // built_in 分支之外，与 name/description/data_scope 的处理不同。
        PhotoVisibility photoVisibility = command.photoVisibility();
        if ("ADMIN".equals(group.getCode())) {
            // 系统管理员组是权限系统自身的管理入口（权限组、账号、校区、操作日志都靠
            // hasRole('ADMIN')）。允许裁剪它的权限明细会造出"能进管理页但业务权限被削掉"
            // 的不一致状态，且没有其他角色能恢复，因此固定为全集。
            permissions = Set.of(PermissionCode.values());
            // 同理固定为全站可见：管理员把自己的图库范围收窄后没有别的角色能改回来。
            photoVisibility = PhotoVisibility.GLOBAL;
        }
        group.setPhotoVisibility(photoVisibility);
        // 两步验证策略和图库可见范围一样对内置组开放——部长、校区负责人正是最需要
        // 按组决定的账号。系统管理员组固定为强制：不传就沿用原值，兼容不认识这个字段的
        // 调用方（MCP 工具、旧版前端）。
        group.setMfaPolicy(effectiveMfaPolicy(group.getCode(),
                command.mfaPolicy() != null ? command.mfaPolicy() : group.getMfaPolicy(), permissions));
        if (!Boolean.TRUE.equals(group.getBuiltIn())) {
            group.setName(command.name().trim());
            group.setDescription(normalizeDescription(command.description()));
            group.setDataScope(command.dataScope());
        }
        group.setVersion(command.version());
        if (mapper.updateById(group) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "权限组已被其他操作修改");
        }
        replacePermissions(id, permissions);
        cache.invalidateAll();
        invalidateUserLookups();
        return get(id);
    }

    @Transactional
    public void delete(Long id) {
        PermissionGroupEntity group = require(id);
        if (Boolean.TRUE.equals(group.getBuiltIn())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "系统内置权限组不能删除");
        }
        PermissionGroupEntity lowest = requireByCode("NO_ACCESS");
        // 文档 / 文件的读者授权里指向这个组的那几行一并删掉（授权表没有外键，见 V62）。
        // 方向是"少给人看"：组没了，按组授予的读者范围随之收窄，而不是悄悄落到别的组上。
        jdbc.sql("DELETE FROM resource_access_grant WHERE grantee_type='GROUP' AND grantee_id=:groupId")
                .param("groupId", id).update();
        jdbc.sql("""
                DELETE FROM user_campus_permission
                WHERE user_id IN (SELECT id FROM app_user WHERE permission_group_id = :groupId)
                """).param("groupId", id).update();
        jdbc.sql("""
                UPDATE app_user
                SET permission_group_id = :lowestId, role = 'CAMPUS_MANAGER', campus_id = NULL,
                    version = version + 1, updated_at = :updatedAt
                WHERE permission_group_id = :groupId
                """).param("lowestId", lowest.getId()).param("groupId", id)
                .param("updatedAt", LocalDateTime.now()).update();
        if (mapper.deletePhysically(id) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "权限组删除失败");
        }
        cache.invalidateAll();
        if (authSessionCache != null) authSessionCache.invalidateAll();
        invalidateUserLookups();
        if (docAudience != null) docAudience.invalidateAll();
    }

    public AuthenticatedUser toPrincipal(UserEntity user) {
        PermissionGroupCache.Snapshot snapshot = principalGroup(user);
        PermissionGroupEntity group = snapshot.group();
        Set<PermissionCode> permissions = snapshot.permissions();
        Set<Long> campusIds = new LinkedHashSet<>(jdbc.sql("""
                SELECT campus_id FROM user_campus_permission WHERE user_id = :userId ORDER BY campus_id
                """).param("userId", user.getId()).query(Long.class).list());
        MfaSummary mfaSummary = mfa.summarize(user.getId(), group.getCode(),
                effectiveMfaPolicy(group.getCode(), group.getMfaPolicy(), permissions));
        return assemblePrincipal(user, group, permissions, campusIds, mfaSummary);
    }

    /**
     * 使用单条鉴权 SQL 预取的校区权限与两步验证状态组装主体，避免每次请求额外发起 2 次串行 DB 查询。
     */
    public AuthenticatedUser toPrincipal(UserEntity user, Set<Long> preloadedCampusIds,
                                         boolean mfaEnabled, boolean mfaEnrolled) {
        PermissionGroupCache.Snapshot snapshot = principalGroup(user);
        PermissionGroupEntity group = snapshot.group();
        Set<PermissionCode> permissions = snapshot.permissions();
        Set<Long> campusIds = new LinkedHashSet<>(preloadedCampusIds == null ? Set.of() : preloadedCampusIds);
        MfaPolicy policy = "ADMIN".equals(group.getCode())
                ? MfaPolicy.REQUIRED
                : effectiveMfaPolicy(group.getCode(), group.getMfaPolicy(), permissions);
        MfaSummary mfaSummary = MfaSummary.of(mfaEnabled, policy, mfaEnrolled);
        return assemblePrincipal(user, group, permissions, campusIds, mfaSummary);
    }

    private AuthenticatedUser assemblePrincipal(UserEntity user, PermissionGroupEntity group,
                                                Set<PermissionCode> permissions, Set<Long> campusIds,
                                                MfaSummary mfaSummary) {
        if (campusIds.isEmpty() && user.getCampusId() != null && group.getDataScope() == DataScope.CAMPUS) {
            campusIds.add(user.getCampusId());
        }
        UserRole compatibleRole = switch (group.getCode()) {
            case "ADMIN" -> UserRole.ADMIN;
            case "MINISTER" -> UserRole.MINISTER;
            default -> UserRole.CAMPUS_MANAGER;
        };
        Long primaryCampusId = campusIds.stream().findFirst().orElse(null);
        return new AuthenticatedUser(user.getId(), user.getUsername(), user.getDisplayName(),
                compatibleRole, primaryCampusId, Boolean.TRUE.equals(user.getMustChangePassword()),
                group.getId(), group.getCode(), group.getName(), group.getDataScope(),
                photoVisibility(group), permissions, campusIds, UserAvatarService.avatarUrl(user),
                mfaSummary);
    }

    /**
     * 认证路径上的权限组和权限码走 {@link PermissionGroupCache}：每个请求都要用，而它们几乎不变。
     * 管理页的读写（{@link #get}、{@link #list}）仍然直接读库，编辑后立刻看到新值。
     * 账号没挂权限组、或挂的组已被删时按旧角色兜底，这条少见的路径不缓存。
     */
    private PermissionGroupCache.Snapshot principalGroup(UserEntity user) {
        if (user.getPermissionGroupId() != null) {
            PermissionGroupCache.Snapshot cached = cache.get(user.getPermissionGroupId(), id -> {
                PermissionGroupEntity group = mapper.selectById(id);
                return group == null ? null : new PermissionGroupCache.Snapshot(group, permissionCodes(id));
            });
            if (cached != null) return cached;
        }
        PermissionGroupEntity legacy = resolveLegacyRole(user.getRole());
        return new PermissionGroupCache.Snapshot(legacy, permissionCodes(legacy.getId()));
    }

    public Set<Long> campusIds(Long userId) {
        return new LinkedHashSet<>(jdbc.sql("""
                SELECT campus_id FROM user_campus_permission WHERE user_id = :userId ORDER BY campus_id
                """).param("userId", userId).query(Long.class).list());
    }

    @Transactional
    public void replaceUserCampuses(Long userId, DataScope scope, Set<Long> campusIds) {
        replaceUserCampusesValidation(scope, campusIds);
        Set<Long> normalized = campusIds == null ? Set.of() : new LinkedHashSet<>(campusIds);
        jdbc.sql("DELETE FROM user_campus_permission WHERE user_id = :userId")
                .param("userId", userId).update();
        for (Long campusId : normalized) {
            jdbc.sql("INSERT INTO user_campus_permission(user_id, campus_id) VALUES (:userId, :campusId)")
                    .param("userId", userId).param("campusId", campusId).update();
        }
        if (authSessionCache != null) authSessionCache.invalidateByUserId(userId);
        invalidateUserLookups();
    }

    public void replaceUserCampusesValidation(DataScope scope, Set<Long> campusIds) {
        Set<Long> normalized = campusIds == null ? Set.of() : new LinkedHashSet<>(campusIds);
        if (scope == DataScope.CAMPUS && normalized.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "校区范围权限组必须至少指定一个校区");
        }
        if (scope != DataScope.CAMPUS && !normalized.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "仅校区范围权限组可以指定校区权限");
        }
        for (Long campusId : normalized) {
            CampusEntity campus = campusMapper.selectById(campusId);
            if (campus == null || !Boolean.TRUE.equals(campus.getEnabled())) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "校区不存在或已停用");
            }
        }
    }

    public UserRole compatibleRole(PermissionGroupEntity group) {
        return switch (group.getCode()) {
            case "ADMIN" -> UserRole.ADMIN;
            case "MINISTER" -> UserRole.MINISTER;
            default -> UserRole.CAMPUS_MANAGER;
        };
    }

    private void validateMutableFields(String name, DataScope scope, PhotoVisibility photoVisibility,
                                       Set<PermissionCode> permissions) {
        if (!StringUtils.hasText(name) || name.trim().length() > 100) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "权限组名称长度必须为 1 到 100 个字符");
        }
        if (scope == null || scope == DataScope.NONE) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "自定义权限组的数据范围必须为全局或校区");
        }
        if (photoVisibility == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "必须指定图库可见范围");
        }
        if (permissions == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "权限列表不能为空");
        }
    }

    private String normalizeCode(String code) {
        String normalized = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (!CODE_PATTERN.matcher(normalized).matches()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "权限组代码需为 3-64 位大写字母、数字或下划线");
        }
        return normalized;
    }

    private String normalizeDescription(String description) {
        if (!StringUtils.hasText(description)) return null;
        String normalized = description.trim();
        if (normalized.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "权限组说明不能超过 500 个字符");
        }
        return normalized;
    }

    private void replacePermissions(Long groupId, Set<PermissionCode> permissions) {
        jdbc.sql("DELETE FROM permission_group_permission WHERE group_id = :groupId")
                .param("groupId", groupId).update();
        permissions.stream().sorted(Comparator.comparing(PermissionCode::name)).forEach(permission ->
                jdbc.sql("""
                        INSERT INTO permission_group_permission(group_id, permission_code)
                        VALUES (:groupId, :permissionCode)
                        """).param("groupId", groupId).param("permissionCode", permission.name()).update());
    }

    private Set<PermissionCode> permissionCodes(Long groupId) {
        Set<PermissionCode> result = new LinkedHashSet<>();
        jdbc.sql("""
                SELECT permission_code FROM permission_group_permission
                WHERE group_id = :groupId ORDER BY permission_code
                """).param("groupId", groupId).query(String.class).list().forEach(code -> {
            try {
                result.add(PermissionCode.valueOf(code));
            } catch (IllegalArgumentException ignored) {
                // Ignore codes introduced by a newer deployment during a rolling update.
            }
        });
        return result;
    }

    private GroupView toView(PermissionGroupEntity group) {
        return toView(group, permissionCodes(group.getId()), memberCount(group.getId()));
    }

    private GroupView toView(PermissionGroupEntity group, Set<PermissionCode> codes, long members) {
        return new GroupView(group.getId(), group.getCode(), group.getName(), group.getDescription(),
                group.getDataScope(), photoVisibility(group), Boolean.TRUE.equals(group.getBuiltIn()),
                Boolean.TRUE.equals(group.getLowest()), codes, members,
                effectiveMfaPolicy(group.getCode(), group.getMfaPolicy(), codes),
                group.getCreatedAt(), group.getUpdatedAt(), group.getVersion());
    }

    private List<PermissionGroupEntity> allGroups() {
        return cache.getAll(() -> mapper.selectList(Wrappers.<PermissionGroupEntity>lambdaQuery()
                .orderByDesc(PermissionGroupEntity::getBuiltIn)
                .orderByAsc(PermissionGroupEntity::getId)));
    }

    private Set<PermissionCode> cachedPermissions(PermissionGroupEntity group) {
        PermissionGroupCache.Snapshot snapshot = cache.get(group.getId(), id ->
                new PermissionGroupCache.Snapshot(PermissionGroupCache.copy(group), permissionCodes(id)));
        return snapshot == null ? permissionCodes(group.getId()) : snapshot.permissions();
    }

    private Map<Long, Long> memberCountsByGroup() {
        Map<Long, Long> counts = new HashMap<>();
        jdbc.sql("""
                SELECT permission_group_id, COUNT(*) AS cnt
                FROM app_user
                WHERE deleted = FALSE AND permission_group_id IS NOT NULL
                GROUP BY permission_group_id
                """).query((rs, rowNum) -> {
            counts.put(rs.getLong("permission_group_id"), rs.getLong("cnt"));
            return null;
        }).list();
        return counts;
    }

    private void invalidateUserLookups() {
        if (userLookupCache != null) userLookupCache.invalidateAll();
    }

    /**
     * 存量行在 V36 之前没有这一列，滚动升级期间也可能读到还没补值的行；一律按数据范围
     * 回退到改动前的行为（全局看全站、其余仅看本人上传），不要把 null 当成"全站可见"。
     */
    private PhotoVisibility photoVisibility(PermissionGroupEntity group) {
        if (group.getPhotoVisibility() != null) return group.getPhotoVisibility();
        return group.getDataScope() == DataScope.GLOBAL ? PhotoVisibility.GLOBAL : PhotoVisibility.SELF;
    }

    private long memberCount(Long groupId) {
        return userMapper.selectCount(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getPermissionGroupId, groupId));
    }

    /**
     * 权限组实际执行的两步验证策略。系统管理员组、以及持有任何一个能打开"要求再验证"操作的
     * 权限（{@link PermissionCode#unlocksStepUpOperation()}）的组，一律强制——不管存的、传的是什么。
     *
     * <p>保存时把结果写回库，读的时候（登录身份、列表）再算一遍：库里的旧行、或者绕过这里
     * 直接改库的行，照样按规则执行。去掉这些权限之后，存下的"强制"会保留，管理员可以再改低。
     */
    static MfaPolicy effectiveMfaPolicy(String groupCode, MfaPolicy requested, Set<PermissionCode> permissions) {
        if ("ADMIN".equals(groupCode)) return MfaPolicy.REQUIRED;
        if (permissions != null && permissions.stream().anyMatch(PermissionCode::unlocksStepUpOperation)) {
            return MfaPolicy.REQUIRED;
        }
        return requested == null ? MfaPolicy.OFF : requested;
    }

    /**
     * @param requiresMfa 授予这个权限的权限组会被强制两步验证
     * @param splitFrom   这条权限是从哪条旧权限拆出来的（V62），没有则为 null
     */
    public record PermissionDefinition(String code, String label, boolean requiresMfa, String splitFrom) {}
    public record CategoryDefinition(String code, String label, List<PermissionDefinition> permissions) {}
    public record GroupView(Long id, String code, String name, String description, DataScope dataScope,
                            PhotoVisibility photoVisibility, boolean builtIn, boolean lowest,
                            Set<PermissionCode> permissions, long memberCount, MfaPolicy mfaPolicy,
                            LocalDateTime createdAt,
                            LocalDateTime updatedAt, Integer version) {}
    public record CreateCommand(String code, String name, String description, DataScope dataScope,
                                PhotoVisibility photoVisibility, Set<PermissionCode> permissions,
                                MfaPolicy mfaPolicy) {
        public CreateCommand(String code, String name, String description, DataScope dataScope,
                             PhotoVisibility photoVisibility, Set<PermissionCode> permissions) {
            this(code, name, description, dataScope, photoVisibility, permissions, null);
        }
    }
    public record UpdateCommand(String name, String description, DataScope dataScope,
                                PhotoVisibility photoVisibility, Set<PermissionCode> permissions,
                                int version, MfaPolicy mfaPolicy) {
        public UpdateCommand(String name, String description, DataScope dataScope,
                             PhotoVisibility photoVisibility, Set<PermissionCode> permissions, int version) {
            this(name, description, dataScope, photoVisibility, permissions, version, null);
        }
    }
}
