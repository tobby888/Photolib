package cn.photolib.doc;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.doc.model.DocVisibility;
import cn.photolib.user.UserLookupCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 文档与文件的读者范围：判定和"指定权限组 / 指定成员"名单的读写，两边共用这一份。
 *
 * <p>三档范围（{@link DocVisibility}）：</p>
 * <ul>
 *   <li>{@code PUBLIC}——任何人，包括未登录访客；</li>
 *   <li>{@code MEMBERS}——登录即可；</li>
 *   <li>{@code RESTRICTED}——必须登录，并且属于名单里的某个权限组，或者本人就在名单里。</li>
 * </ul>
 *
 * <p>判定只有 {@link #allows} 一处。文档的目录、正文、插图、PDF 直链，文件的列表和下载，
 * 都必须过它——谁另写一份，谁就成了那道被漏掉的门。编辑者的"看得到自己管的东西"
 * 不在这里，由各自的调用方在外面叠加（文档看 DOC_MANAGE / DOC_PUBLISH，文件看上传者和
 * FILE_MANAGE），因为两边的编辑权限不一样。</p>
 */
@Component
public class DocAudience {
    /** 名单上限：这是给人手挑的名单，不是群发；再多就该新建一个权限组。 */
    static final int MAX_GROUPS = 50;
    static final int MAX_USERS = 500;

    private final JdbcClient jdbc;
    private final TransactionalCache<ResourceType, Map<Long, Grants>> grantsCache;
    private UserLookupCache userLookupCache;

    @Autowired
    public DocAudience(JdbcClient jdbc, AppCacheRegistry cacheRegistry) {
        this.jdbc = jdbc;
        this.grantsCache = cacheRegistry.create("doc-audience-grants", 8,
                cacheRegistry.properties().docTtl(), false);
    }

    @Autowired(required = false)
    void setUserLookupCache(UserLookupCache userLookupCache) {
        this.userLookupCache = userLookupCache;
    }

    public void invalidateAll() {
        grantsCache.invalidateAll();
    }

    public enum ResourceType {
        DOC,
        FILE,
        FILE_SHARE
    }

    /** 只有 RESTRICTED 时才有名单。文件分享还允许从整组授权中排除个别账号。 */
    public record Grants(Set<Long> groupIds, Set<Long> userIds, Set<Long> excludedUserIds) {
        public static final Grants NONE = new Grants(Set.of(), Set.of());

        public Grants(Set<Long> groupIds, Set<Long> userIds) {
            this(groupIds, userIds, Set.of());
        }

        public Grants {
            groupIds = groupIds == null ? Set.of() : Set.copyOf(groupIds);
            userIds = userIds == null ? Set.of() : Set.copyOf(userIds);
            excludedUserIds = Set.copyOf(excludedUserIds);
        }

        public boolean isEmpty() {
            return groupIds.isEmpty() && userIds.isEmpty();
        }
    }

    /**
     * 读者范围判定的唯一实现。{@code visibility} 为 null（脏数据）时按 MEMBERS 处理：
     * 宁可少给人看，也不当成公开。
     */
    public static boolean allows(DocVisibility visibility, Grants grants, DocReader reader) {
        if (visibility == DocVisibility.PUBLIC) return true;
        if (reader == null || !reader.authenticated()) return false;
        if (visibility != DocVisibility.RESTRICTED) return true;
        Grants list = grants == null ? Grants.NONE : grants;
        if (list.excludedUserIds().contains(reader.userId())) return false;
        return list.userIds().contains(reader.userId())
                || (reader.groupId() != null && list.groupIds().contains(reader.groupId()));
    }

    public Grants load(ResourceType type, long resourceId) {
        if (type == ResourceType.FILE_SHARE) return loadFor(type, List.of(resourceId)).getOrDefault(resourceId, Grants.NONE);
        return loadAll(type).getOrDefault(resourceId, Grants.NONE);
    }

    /** 一类资源的全部名单。文档树最多 1000 个节点，整表读进来走 Caffeine 缓存比逐个查便宜得多。 */
    public Map<Long, Grants> loadAll(ResourceType type) {
        return grantsCache.get(type, t -> Map.copyOf(group(jdbc.sql("""
                        SELECT resource_id, grantee_type, grantee_id FROM resource_access_grant
                        WHERE resource_type=:type
                        """).param("type", t.name())
                .query((rs, row) -> new Row(rs.getLong("resource_id"), rs.getString("grantee_type"),
                        rs.getLong("grantee_id")))
                .list())));
    }

    public Map<Long, Grants> loadFor(ResourceType type, Collection<Long> resourceIds) {
        if (resourceIds == null || resourceIds.isEmpty()) return Map.of();
        // 每个文件可以创建多条链接。按主键前缀取相关名单，避免每次创建都重建全站分享名单缓存。
        if (type == ResourceType.FILE_SHARE) {
            return group(jdbc.sql("""
                            SELECT resource_id, grantee_type, grantee_id FROM resource_access_grant
                            WHERE resource_type='FILE_SHARE' AND resource_id IN (:ids)
                            """).param("ids", resourceIds)
                    .query((rs, row) -> new Row(rs.getLong(1), rs.getString(2), rs.getLong(3))).list());
        }
        Map<Long, Grants> all = loadAll(type);
        Map<Long, Grants> subset = new HashMap<>();
        for (Long id : resourceIds) {
            Grants grants = all.get(id);
            if (grants != null) subset.put(id, grants);
        }
        return subset;
    }

    /**
     * 校验并整理一份名单：只有 RESTRICTED 需要名单，而且至少一个组或一个人——
     * 空名单的"指定读者"谁也读不到，几乎一定是忘了选。其余两档一律清空名单，
     * 免得从 RESTRICTED 改成 MEMBERS 再改回来时，旧名单悄悄复活。
     */
    public Grants normalize(DocVisibility visibility, Collection<Long> groupIds, Collection<Long> userIds) {
        if (visibility != DocVisibility.RESTRICTED) return Grants.NONE;
        Set<Long> users = clean(userIds);
        if (users.size() > MAX_USERS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "最多单独指定 " + MAX_USERS + " 位成员，人更多时请改用权限组");
        }
        Set<Long> groups = clean(groupIds);
        validateGroups(groups, users);
        if (!users.isEmpty() && count("SELECT COUNT(*) FROM app_user WHERE deleted=FALSE AND id IN (:ids)",
                users) != users.size()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "选择的成员不存在或已被删除");
        }
        return new Grants(groups, users);
    }

    /** 分享可以全选当前启用的账号，名单和排除项都必须是有效账号。 */
    public Grants normalizeShare(DocVisibility visibility, Collection<Long> groupIds, Collection<Long> userIds,
                                 Collection<Long> excludedUserIds) {
        Set<Long> excluded = clean(excludedUserIds);
        Set<Long> groups = clean(groupIds);
        Set<Long> users = clean(userIds);
        if (!excluded.isEmpty() && (visibility != DocVisibility.RESTRICTED || groups.isEmpty()
                || users.stream().anyMatch(excluded::contains))) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "只能从授权的权限组中排除账号，不能同时单独授权");
        }
        if (visibility != DocVisibility.RESTRICTED) return Grants.NONE;
        validateGroups(groups, users);
        Set<Long> accounts = new LinkedHashSet<>(users);
        accounts.addAll(excluded);
        if (!accounts.isEmpty() && count("SELECT COUNT(*) FROM app_user WHERE deleted=FALSE AND enabled=TRUE AND id IN (:ids)",
                accounts) != accounts.size()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "选择的账号不存在或已停用，请刷新名单");
        }
        return new Grants(groups, users, excluded);
    }

    private void validateGroups(Set<Long> groups, Set<Long> users) {
        if (groups.isEmpty() && users.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "「指定成员」至少要选一个权限组或一位成员");
        }
        if (groups.size() > MAX_GROUPS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "最多指定 " + MAX_GROUPS + " 个权限组");
        }
        if (!groups.isEmpty() && count("SELECT COUNT(*) FROM permission_group WHERE deleted=FALSE AND id IN (:ids)",
                groups) != groups.size()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "选择的权限组不存在或已被删除");
        }
    }

    /** 整份替换一个资源的名单。调用方先 {@link #normalize}，并在同一个事务里。 */
    public void replace(ResourceType type, long resourceId, Grants grants) {
        jdbc.sql("DELETE FROM resource_access_grant WHERE resource_type=:type AND resource_id=:id")
                .param("type", type.name()).param("id", resourceId).update();
        Grants list = grants == null ? Grants.NONE : grants;
        for (Long groupId : new TreeSet<>(list.groupIds())) insert(type, resourceId, "GROUP", groupId);
        if (type == ResourceType.FILE_SHARE) {
            insertShareUsers(resourceId, "USER", list.userIds());
            insertShareUsers(resourceId, "EXCLUDE", list.excludedUserIds());
        } else {
            for (Long userId : new TreeSet<>(list.userIds())) insert(type, resourceId, "USER", userId);
        }
        grantsCache.invalidate(type);
    }

    private void insertShareUsers(long shareId, String kind, Set<Long> ids) {
        if (ids.isEmpty()) return;
        int inserted = jdbc.sql("""
                INSERT INTO resource_access_grant(resource_type, resource_id, grantee_type, grantee_id)
                SELECT 'FILE_SHARE', :share, :kind, id FROM app_user
                WHERE deleted=FALSE AND enabled=TRUE AND id IN (:ids)
                """).param("share", shareId).param("kind", kind).param("ids", ids).update();
        if (inserted != ids.size()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "选择的账号不存在或已停用，请刷新名单");
        }
    }

    /** 挑选名单用的候选：全部权限组，以及全部启用中的账号（带所在权限组，方便按组辨认）。 */
    public Options options() {
        if (userLookupCache != null) {
            return userLookupCache.get("docAudienceOptions", this::loadOptions);
        }
        return loadOptions();
    }

    private Options loadOptions() {
        List<GroupOption> groups = jdbc.sql("""
                        SELECT g.id, g.name,
                               (SELECT COUNT(*) FROM app_user u
                                WHERE u.permission_group_id=g.id AND u.deleted=FALSE AND u.enabled=TRUE) AS members
                        FROM permission_group g
                        WHERE g.deleted=FALSE
                        ORDER BY g.built_in DESC, g.id ASC
                        """)
                .query((rs, row) -> new GroupOption(rs.getLong("id"), rs.getString("name"),
                        rs.getLong("members")))
                .list();
        List<UserOption> users = jdbc.sql("""
                        SELECT u.id, u.display_name, u.username, u.permission_group_id, g.name AS group_name
                        FROM app_user u
                        LEFT JOIN permission_group g ON g.id=u.permission_group_id AND g.deleted=FALSE
                        WHERE u.deleted=FALSE AND u.enabled=TRUE
                        ORDER BY u.display_name ASC, u.id ASC
                        """)
                .query((rs, row) -> new UserOption(rs.getLong("id"), rs.getString("display_name"),
                        rs.getString("username"), (Long) rs.getObject("permission_group_id", Long.class),
                        rs.getString("group_name")))
                .list();
        return new Options(groups, users);
    }

    private void insert(ResourceType type, long resourceId, String granteeType, long granteeId) {
        jdbc.sql("""
                INSERT INTO resource_access_grant(resource_type, resource_id, grantee_type, grantee_id)
                VALUES (:type, :id, :granteeType, :granteeId)
                """).param("type", type.name()).param("id", resourceId)
                .param("granteeType", granteeType).param("granteeId", granteeId).update();
    }

    private long count(String sql, Set<Long> ids) {
        Long value = jdbc.sql(sql).param("ids", List.copyOf(ids)).query(Long.class).single();
        return value == null ? 0 : value;
    }

    private static Set<Long> clean(Collection<Long> ids) {
        Set<Long> result = new LinkedHashSet<>();
        if (ids != null) {
            for (Long id : ids) if (id != null && id > 0) result.add(id);
        }
        return result;
    }

    private static Map<Long, Grants> group(List<Row> rows) {
        Map<Long, Set<Long>> groups = new HashMap<>();
        Map<Long, Set<Long>> users = new HashMap<>();
        Map<Long, Set<Long>> excluded = new HashMap<>();
        for (Row row : rows) {
            Map<Long, Set<Long>> target = switch (row.granteeType()) {
                case "GROUP" -> groups;
                case "USER" -> users;
                case "EXCLUDE" -> excluded;
                default -> throw new IllegalStateException("未知读者类型");
            };
            target.computeIfAbsent(row.resourceId(), key -> new LinkedHashSet<>()).add(row.granteeId());
        }
        Map<Long, Grants> result = new HashMap<>();
        Set<Long> ids = new LinkedHashSet<>(groups.keySet());
        ids.addAll(users.keySet());
        for (Long id : ids) {
            result.put(id, new Grants(groups.getOrDefault(id, Set.of()), users.getOrDefault(id, Set.of()),
                    excluded.getOrDefault(id, Set.of())));
        }
        return result;
    }

    private record Row(long resourceId, String granteeType, long granteeId) {
    }

    public record GroupOption(Long id, String name, long memberCount) {
    }

    public record UserOption(Long id, String displayName, String username, Long permissionGroupId,
                             String permissionGroupName) {
    }

    public record Options(List<GroupOption> groups, List<UserOption> users) {
    }
}
