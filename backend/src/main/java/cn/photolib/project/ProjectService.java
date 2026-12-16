package cn.photolib.project;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.util.LikeFilter;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.photo.PhotoTags;
import cn.photolib.photo.PublicPhoto;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.notification.NotificationService;
import cn.photolib.project.mapper.ProjectMapper;
import cn.photolib.project.mapper.ProjectPinMapper;
import cn.photolib.project.mapper.ProjectSelectorMapper;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectSelectorEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.project.model.ProjectType;
import cn.photolib.permission.PermissionCode;
import cn.photolib.statistics.StatisticsCache;
import cn.photolib.user.CreatorProfileService;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class ProjectService {
    private final ProjectMapper mapper;
    private final PhotoMapper photoMapper;
    private final ProjectSelectorMapper selectorMapper;
    private final ProjectPinMapper pinMapper;
    private final UserMapper userMapper;
    private final NotificationService notifications;
    private final CreatorProfileService creators;
    private final JdbcClient jdbc;
    private StatisticsCache statisticsCache;

    @Autowired(required = false)
    void setStatisticsCache(StatisticsCache statisticsCache) {
        this.statisticsCache = statisticsCache;
    }

    @Transactional
    public ProjectEntity create(String title, String description, ProjectStatus status, AuthenticatedUser user) {
        return create(title, description, status, List.of(), ProjectType.CREATION, user);
    }

    @Transactional
    public ProjectEntity create(String title, String description, ProjectStatus status, List<String> tags,
                                AuthenticatedUser user) {
        return create(title, description, status, tags, ProjectType.CREATION, user);
    }

    @Transactional
    public ProjectEntity create(String title, String description, ProjectStatus status, List<String> tags,
                                ProjectType type, AuthenticatedUser user) {
        return create(title, description, status, tags, type, false, user);
    }

    /** @param publicPhotosOnly 仅接收公共照片（V75，见 {@link PublicPhoto}） */
    @Transactional
    public ProjectEntity create(String title, String description, ProjectStatus status, List<String> tags,
                                ProjectType type, boolean publicPhotosOnly, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.PROJECT_CREATE);
        if (status != ProjectStatus.DRAFT && status != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "新项目状态只能是 DRAFT 或 ACTIVE");
        }
        ProjectEntity project = new ProjectEntity();
        project.setTitle(title);
        project.setDescription(description);
        project.setStatus(status);
        project.setType(type == null ? ProjectType.CREATION : type);
        project.setCreatedBy(user.id());
        project.setTagsJson(PhotoTags.toJson(PhotoTags.normalizeProjectPresets(tags)));
        project.setPublicPhotosOnly(publicPhotosOnly);
        mapper.insert(project);
        invalidateStatistics();
        return project;
    }

    public PageResponse<ProjectEntity> list(int page, int pageSize, String keyword, ProjectStatus status,
                                            AuthenticatedUser user) {
        requireViewPermission(user);
        String likeKeyword = LikeFilter.escape(keyword);
        // 用字符串列名的 QueryWrapper 而不是 lambda 版：置顶排序是一段子查询，lambda 版写不进 ORDER BY。
        QueryWrapper<ProjectEntity> query = Wrappers.<ProjectEntity>query()
                .and(StringUtils.hasText(keyword), q -> q
                        .apply(LikeFilter.contains("title"), likeKeyword)
                        .or().apply(LikeFilter.contains("description"), likeKeyword)
                        .or().apply(LikeFilter.contains("tags_json"), likeKeyword))
                .eq(status != null, "status", status);

        // 没有"无条件查看"权限的账号只看得到自己参与过需求的选题（校区范围账号再叠一层校区过滤）
        if (user.seesOnlyAssignedProjects()) {
            List<Long> visibleProjectIds = assignedProjectIds(user);
            if (visibleProjectIds.isEmpty()) {
                // No visible projects - return empty result
                return PageResponse.from(Page.of(page, pageSize));
            }
            query.in("id", visibleProjectIds);
        }

        // 自己置顶的排在最前，其余按创建时间倒序。user.id() 是 Long，直接拼进 SQL 没有注入面；
        // 必须写成 project.id——project_pin 里没有 id 列，但不限定表名的话一旦以后加了就会悄悄指错。
        query.orderByDesc("EXISTS (SELECT 1 FROM project_pin pin WHERE pin.project_id = project.id"
                        + " AND pin.user_id = " + user.id() + ")")
                .orderByDesc("created_at");
        Page<ProjectEntity> result = mapper.selectPage(Page.of(page, pageSize), query);
        markPinned(result.getRecords(), user);
        fillSummaries(result.getRecords(), user);
        return PageResponse.from(result);
    }

    /**
     * 给列表卡片填需求数 / 图片数 / 采用数。口径与 {@link #projectSummary} / {@link #scopedSummary}
     * 完全一致，这样卡片上的数字和点进详情看到的一样；一页只发三条分组查询，不按选题逐个查。
     */
    private void fillSummaries(List<ProjectEntity> projects, AuthenticatedUser user) {
        if (projects.isEmpty()) return;
        List<Long> ids = projects.stream().map(ProjectEntity::getId).toList();
        boolean scoped = user.isCampusScoped();
        Map<Long, Long> requests = countByProject(scoped ? """
                SELECT r.project_id, COUNT(*) FROM photo_request r
                WHERE r.project_id IN (:ids) AND r.deleted=0
                  AND r.campus_id IN (:campusIds)
                  AND EXISTS (SELECT 1 FROM request_participant rp
                              WHERE rp.request_id=r.id AND rp.user_id=:userId)
                GROUP BY r.project_id
                """ : """
                SELECT project_id, COUNT(*) FROM photo_request
                WHERE project_id IN (:ids) AND deleted=0
                GROUP BY project_id
                """, ids, user, scoped);
        Map<Long, Long> photos = countByProject(scoped ? """
                SELECT pp.project_id, COUNT(*) FROM photo p JOIN photo_project pp ON pp.photo_id=p.id
                WHERE pp.project_id IN (:ids) AND p.deleted=0 AND p.uploaded_by=:userId
                  AND p.campus_id IN (:campusIds)
                  AND NOT (p.status='UPLOADING' AND p.failure_reason IS NOT NULL)
                GROUP BY pp.project_id
                """ : """
                SELECT pp.project_id, COUNT(*) FROM photo p JOIN photo_project pp ON pp.photo_id=p.id
                WHERE pp.project_id IN (:ids) AND p.deleted=0
                  AND NOT (p.status='UPLOADING' AND p.failure_reason IS NOT NULL)
                GROUP BY pp.project_id
                """, ids, user, scoped);
        Map<Long, Long> adoptions = countByProject(scoped ? """
                SELECT a.project_id, COUNT(*) FROM adoption a
                WHERE a.project_id IN (:ids) AND a.deleted=0
                  AND EXISTS (SELECT 1 FROM photo p
                              WHERE p.id=a.photo_id AND p.deleted=0
                                AND p.uploaded_by=:userId
                                AND p.campus_id IN (:campusIds))
                GROUP BY a.project_id
                """ : """
                SELECT project_id, COUNT(*) FROM adoption
                WHERE project_id IN (:ids) AND deleted=0
                GROUP BY project_id
                """, ids, user, scoped);
        projects.forEach(project -> {
            project.setRequestCount(requests.getOrDefault(project.getId(), 0L));
            project.setPhotoCount(photos.getOrDefault(project.getId(), 0L));
            project.setAdoptionCount(adoptions.getOrDefault(project.getId(), 0L));
        });
    }

    private Map<Long, Long> countByProject(String sql, List<Long> ids, AuthenticatedUser user, boolean scoped) {
        var spec = jdbc.sql(sql).param("ids", ids);
        if (scoped) {
            spec = spec.param("userId", user.id()).param("campusIds", user.scopedCampusIds());
        }
        Map<Long, Long> counts = new java.util.HashMap<>();
        spec.query((rs, rowNum) -> Map.entry(rs.getLong(1), rs.getLong(2)))
                .list()
                .forEach(entry -> counts.put(entry.getKey(), entry.getValue()));
        return counts;
    }

    // ---------------------------------------------------------------------
    // 置顶：每个账号各置顶各的（V65）
    // ---------------------------------------------------------------------

    /** 一个账号最多置顶几个选题。置顶得太多就等于没置顶。 */
    static final int MAX_PINS = 20;

    /**
     * 置顶一个选题。凭据就是「看得到这个选题」——置顶只影响自己的列表顺序，不该比查看要求更多。
     * 已经置顶过的再点一次是幂等的，不算进上限。
     */
    @Transactional
    public void pin(Long projectId, AuthenticatedUser user) {
        requireViewPermission(user);
        ProjectEntity project = get(projectId);
        requireVisible(project, user);
        if (isPinned(projectId, user.id())) return;
        // 只数还存在的选题：被删掉的选题留下的置顶行不该占着名额。
        long pinned = jdbc.sql("""
                SELECT COUNT(*) FROM project_pin pin JOIN project p ON p.id = pin.project_id
                WHERE pin.user_id = :userId AND p.deleted = 0
                """).param("userId", user.id()).query(Long.class).single();
        if (pinned >= MAX_PINS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "最多置顶 " + MAX_PINS + " 个选题，请先取消一些再置顶");
        }
        pinMapper.pin(user.id(), projectId);
    }

    /**
     * 取消置顶。只删自己那一行，不要求还看得到这个选题：被移出选片人名单之后，
     * 选题从列表里消失了，残留的置顶行也该能清掉（虽然它已经不影响任何列表）。
     */
    @Transactional
    public void unpin(Long projectId, AuthenticatedUser user) {
        requireViewPermission(user);
        pinMapper.unpin(user.id(), projectId);
    }

    public boolean isPinned(Long projectId, Long userId) {
        if (projectId == null || userId == null) return false;
        return jdbc.sql("SELECT COUNT(*) FROM project_pin WHERE project_id = :projectId AND user_id = :userId")
                .param("projectId", projectId)
                .param("userId", userId)
                .query(Long.class).single() > 0;
    }

    private void markPinned(List<ProjectEntity> projects, AuthenticatedUser user) {
        if (projects.isEmpty()) return;
        java.util.Set<Long> pinned = new java.util.HashSet<>(jdbc.sql(
                        "SELECT project_id FROM project_pin WHERE user_id = :userId AND project_id IN (:ids)")
                .param("userId", user.id())
                .param("ids", projects.stream().map(ProjectEntity::getId).toList())
                .query(Long.class).list());
        projects.forEach(project -> project.setPinned(pinned.contains(project.getId())));
    }

    public ProjectEntity get(Long id) {
        ProjectEntity project = mapper.selectById(id);
        if (project == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "项目不存在");
        }
        return project;
    }

    public ProjectDetail getDetail(Long id, AuthenticatedUser user) {
        requireViewPermission(user);
        ProjectEntity project = get(id);
        requireVisible(project, user);
        // Campus managers only see a slice of the project (their campus's requests, their own
        // photos). Scope the summary counts to that same slice so the header stats match the
        // request table and photo wall instead of exposing project-wide totals.
        ProjectSummary summary = user.isCampusScoped()
                ? scopedSummary(id, user)
                : projectSummary(id);
        // 两类选题都有选片（创作选题自 V65 起），区别只在结束时清不清理图片。
        return new ProjectDetail(project.getId(), project.getTitle(), project.getDescription(),
                project.getStatus(), typeOf(project), project.getCreatedBy(), project.getCreatedAt(),
                project.getUpdatedAt(), project.getVersion(), summary.requestCount(), summary.photoCount(),
                summary.adoptionCount(), project.getTags(),
                selectors(id),
                canSelect(project, user),
                canManageSelection(project, user),
                deprecatedPhotoCount(id),
                isPinned(id, user.id()),
                Boolean.TRUE.equals(project.getPublicPhotosOnly()),
                creators.of(project.getCreatedBy(), user));
    }

    /** 存量行的 {@code type} 可能是 {@code NULL}（迁移之前建的选题），一律按创作选题看待。 */
    public ProjectType typeOf(ProjectEntity project) {
        return project.getType() == null ? ProjectType.CREATION : project.getType();
    }

    private ProjectSummary projectSummary(Long id) {
        return jdbc.sql("""
                SELECT
                    (SELECT COUNT(*) FROM photo_request WHERE project_id=:id AND deleted=0) AS request_count,
                    (SELECT COUNT(*) FROM photo p JOIN photo_project pp ON pp.photo_id=p.id
                        WHERE pp.project_id=:id AND p.deleted=0
                          AND NOT (p.status='UPLOADING' AND p.failure_reason IS NOT NULL)) AS photo_count,
                    (SELECT COUNT(*) FROM adoption WHERE project_id=:id AND deleted=0) AS adoption_count
                """)
                .param("id", id)
                .query((rs, rowNum) -> new ProjectSummary(
                        rs.getLong("request_count"),
                        rs.getLong("photo_count"),
                        rs.getLong("adoption_count")))
                .single();
    }

    private ProjectSummary scopedSummary(Long id, AuthenticatedUser user) {
        // Mirrors RequestService.list (campus lock, applied only when the manager has a campus)
        // and PhotoService.list (uploader lock) so the counts equal what the manager can list.
        return jdbc.sql("""
                SELECT
                    (SELECT COUNT(*) FROM photo_request r
                        WHERE r.project_id=:id AND r.deleted=0
                          AND r.campus_id IN (:campusIds)
                          AND EXISTS (SELECT 1 FROM request_participant rp
                                      WHERE rp.request_id=r.id AND rp.user_id=:userId)) AS request_count,
                    (SELECT COUNT(*) FROM photo p JOIN photo_project pp ON pp.photo_id=p.id
                        WHERE pp.project_id=:id AND p.deleted=0 AND p.uploaded_by=:userId
                          AND p.campus_id IN (:campusIds)
                          AND NOT (p.status='UPLOADING' AND p.failure_reason IS NOT NULL)) AS photo_count,
                    (SELECT COUNT(*) FROM adoption a
                        WHERE a.project_id=:id AND a.deleted=0
                          AND EXISTS (SELECT 1 FROM photo p
                                      WHERE p.id=a.photo_id AND p.deleted=0
                                        AND p.uploaded_by=:userId
                                        AND p.campus_id IN (:campusIds))) AS adoption_count
                """)
                .param("id", id)
                .param("userId", user.id())
                .param("campusIds", user.scopedCampusIds())
                .query((rs, rowNum) -> new ProjectSummary(
                        rs.getLong("request_count"),
                        rs.getLong("photo_count"),
                        rs.getLong("adoption_count")))
                .single();
    }

    @Transactional
    public ProjectEntity update(Long id, String title, String description, int version, AuthenticatedUser user) {
        return update(id, title, description, null, version, user);
    }

    /** {@code tags} 为 {@code null} 时保留原预设标签，空列表表示取消限制。 */
    @Transactional
    public ProjectEntity update(Long id, String title, String description, List<String> tags, int version,
                                AuthenticatedUser user) {
        return update(id, title, description, tags, null, version, user);
    }

    /**
     * @param publicPhotosOnly {@code null} 时保留原设置。改开关不回写已在相册里的图，
     *                         只管之后传进来、加进来的图。
     */
    @Transactional
    public ProjectEntity update(Long id, String title, String description, List<String> tags,
                                Boolean publicPhotosOnly, int version, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.PROJECT_CREATE);
        ProjectEntity project = get(id);
        requireOwnerOrAdmin(project, user);
        if (project.getStatus() == ProjectStatus.COMPLETED || project.getStatus() == ProjectStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已结束项目不能编辑");
        }
        project.setTitle(title);
        project.setDescription(description);
        if (tags != null) project.setTagsJson(PhotoTags.toJson(PhotoTags.normalizeProjectPresets(tags)));
        if (publicPhotosOnly != null) project.setPublicPhotosOnly(publicPhotosOnly);
        project.setVersion(version);
        updateChecked(project);
        return get(id);
    }

    /** 选题是否仅接收公共照片；选题为空或不存在时为 false（直接传图库不受限）。 */
    public boolean acceptsOnlyPublicPhotos(Long projectId) {
        if (projectId == null) return false;
        ProjectEntity project = mapper.selectById(projectId);
        return project != null && Boolean.TRUE.equals(project.getPublicPhotosOnly());
    }

    /**
     * 选题仅接收公共照片时，传进来 / 加进来的图必须是公共照片。所有入口共用这一处：
     * 需求交付与选题直传（{@code PhotoService.createTicket}）、批量上传、上传链接、
     * 改图片信息，以及 {@link #addPhotos} / {@link #transferPhotos}。
     */
    public void requireAcceptsPhotographer(Long projectId, boolean publicPhoto) {
        if (!publicPhoto && acceptsOnlyPublicPhotos(projectId)) {
            throw onlyPublicPhotos();
        }
    }

    private static BusinessException onlyPublicPhotos() {
        return new BusinessException(ErrorCode.VALIDATION_ERROR,
                "本选题仅接收公共照片，请把拍摄者选为「" + PublicPhoto.PHOTOGRAPHER_NAME + "」");
    }

    /** 选题的预设标签；选题不存在或没有预设时返回空列表（即不限制）。 */
    public List<String> presetTags(Long projectId) {
        if (projectId == null) return List.of();
        ProjectEntity project = mapper.selectById(projectId);
        return project == null ? List.of() : project.getTags();
    }

    /**
     * 选题有预设标签时，新加到图片上的标签必须全部来自预设。
     * 只校验「新增」的标签：预设改过之后，图片上已有的旧标签可以保留，也可以删除。
     */
    public void requireAllowedPhotoTags(Long projectId, Collection<String> addedTags) {
        if (projectId == null || addedTags == null || addedTags.isEmpty()) return;
        List<String> presets = presetTags(projectId);
        if (presets.isEmpty()) return;
        // 保留标签（deprecated）不受预设限制：它表达的是「这张图用不上」，
        // 与选题想收哪几类图无关，把它写进每个选题的预设里只是重复劳动。
        List<String> rejected = addedTags.stream()
                .filter(tag -> !PhotoTags.isReserved(tag) && !presets.contains(tag)).toList();
        if (!rejected.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "该选题只允许使用预设标签（" + String.join("、", presets) + "），不能添加："
                            + String.join("、", rejected));
        }
    }

    /**
     * 选题状态流转。
     *
     * <p>结束选题（{@code ACTIVE -> COMPLETED}）只看 {@link PermissionCode#PROJECT_COMPLETE}：持有它的人
     * 可以结束任何一个自己看得见的选题，不要求是创建人——部长之间经常替彼此收尾，以前这里套着
     * 「创建人或管理员」，有权限的人点了按钮也只会得到 403「无权修改该项目」。可见范围照旧：
     * 只看接到的选题的账号，结束不了没参与过的选题。</p>
     *
     * <p>启动和取消仍然是 {@link PermissionCode#PROJECT_CREATE} + 创建人或管理员，与编辑、删除一致。</p>
     */
    @Transactional
    public ProjectEntity changeStatus(Long id, ProjectStatus target, int version, AuthenticatedUser user) {
        boolean completing = target == ProjectStatus.COMPLETED;
        requirePermission(user, completing ? PermissionCode.PROJECT_COMPLETE : PermissionCode.PROJECT_CREATE);
        ProjectEntity project = get(id);
        if (completing) {
            if (!isOwnerOrAdmin(project, user)) {
                requireViewPermission(user);
                requireVisible(project, user);
            }
        } else {
            requireOwnerOrAdmin(project, user);
        }
        boolean allowed = switch (project.getStatus()) {
            case DRAFT -> target == ProjectStatus.ACTIVE || target == ProjectStatus.CANCELLED;
            case ACTIVE -> target == ProjectStatus.COMPLETED || target == ProjectStatus.CANCELLED;
            default -> false;
        };
        if (!allowed) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "不允许的项目状态流转");
        }
        project.setStatus(target);
        project.setCompletedAt(target == ProjectStatus.COMPLETED ? LocalDateTime.now() : null);
        project.setVersion(version);
        updateChecked(project);
        if (target == ProjectStatus.COMPLETED || target == ProjectStatus.CANCELLED) {
            endOpenRequests(id, target);
        }
        return get(id);
    }

    /**
     * 选题结束（完成或取消）时，名下还没结束的需求随之自动结束，
     * 否则已结束选题下的需求还能继续被接受、提交、确认。
     *
     * <p>选题完成时，已有人接手的需求（ACCEPTED / SUBMITTED）按完成处理；
     * 没人接过的（DRAFT / PUBLISHED）、以及选题取消时的全部未结束需求一律取消并写明原因。
     * 选题重新开放不会把这些需求恢复回来。</p>
     *
     * <p>直接走 SQL 而不是 RequestService：RequestService 依赖本类，反过来注入会成环。
     * 版本号照常 +1，让前端手里的旧版本号在这之后提交会被乐观锁挡住。</p>
     */
    private void endOpenRequests(Long projectId, ProjectStatus target) {
        LocalDateTime now = LocalDateTime.now();
        if (target == ProjectStatus.COMPLETED) {
            jdbc.sql("""
                    UPDATE photo_request
                    SET status='COMPLETED', completed_at=:now,
                        return_reason=NULL, returned_by=NULL, returned_at=NULL,
                        version=version+1, updated_at=:now
                    WHERE project_id=:projectId AND deleted=0 AND status IN ('ACCEPTED', 'SUBMITTED')
                    """)
                    .param("now", now)
                    .param("projectId", projectId)
                    .update();
        }
        jdbc.sql("""
                UPDATE photo_request
                SET status='CANCELLED', cancel_reason=:reason, version=version+1, updated_at=:now
                WHERE project_id=:projectId AND deleted=0
                  AND status IN ('DRAFT', 'PUBLISHED', 'ACCEPTED', 'SUBMITTED')
                """)
                .param("reason", target == ProjectStatus.COMPLETED
                        ? "所属选题已完成，需求自动结束" : "所属选题已取消，需求自动结束")
                .param("now", now)
                .param("projectId", projectId)
                .update();
    }

    @Transactional
    public ProjectEntity reopen(Long id, int version) {
        ProjectEntity project = get(id);
        if (project.getStatus() != ProjectStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅已完成项目可重新开放");
        }
        project.setStatus(ProjectStatus.ACTIVE);
        project.setCompletedAt(null);
        project.setVersion(version);
        updateChecked(project);
        return get(id);
    }

    @Transactional
    public void delete(Long id, AuthenticatedUser user) {
        // 删除从 PROJECT_CREATE 里拆了出来（V62）：能建、能改选题的人不一定该能删。
        requirePermission(user, PermissionCode.PROJECT_DELETE);
        ProjectEntity project = get(id);
        requireOwnerOrAdmin(project, user);
        long related = jdbc.sql("""
                SELECT (SELECT COUNT(*) FROM photo_request WHERE project_id=:id AND deleted=0)
                     + (SELECT COUNT(*) FROM adoption WHERE project_id=:id AND deleted=0)
                     + (SELECT COUNT(*) FROM photo p JOIN photo_project pp ON pp.photo_id=p.id
                            WHERE pp.project_id=:id AND p.deleted=0)
                """).param("id", id).query(Long.class).single();
        if (related > 0) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "项目已有业务数据，只能取消");
        }
        mapper.deleteById(id);
        invalidateStatistics();
    }

    // ---------------------------------------------------------------------
    // 活动选题：选片人与选片权限（issue #94）
    // ---------------------------------------------------------------------

    /** 选题的选片人列表，按加入顺序。 */
    public List<Selector> selectors(Long projectId) {
        return jdbc.sql("""
                SELECT u.id, u.display_name, u.username
                FROM project_selector s JOIN app_user u ON u.id = s.user_id
                WHERE s.project_id = :projectId AND u.deleted = 0
                ORDER BY s.id
                """)
                .param("projectId", projectId)
                .query((rs, rowNum) -> new Selector(rs.getLong("id"),
                        rs.getString("display_name"), rs.getString("username")))
                .list();
    }

    /**
     * 可以指派为选片人的账号：所有已启用的账号。
     *
     * <p>刻意不复用 {@code GET /users}（仅管理员）或 {@code /users/message-recipients}
     * （要 {@code MESSAGE_SEND}）：指派选片人的是选题负责人，他多半两样都没有。
     * 这条接口的凭据与「改这个选题」完全一致，返回的字段也只有指人用得上的那几项，
     * 不含手机号、邮箱和校区。</p>
     */
    public List<Selector> selectorCandidates(Long projectId, AuthenticatedUser user) {
        requireSelectionManager(projectId, user);
        return jdbc.sql("""
                SELECT id, display_name, username FROM app_user
                WHERE deleted = 0 AND enabled = TRUE
                ORDER BY display_name
                """)
                .query((rs, rowNum) -> new Selector(rs.getLong("id"),
                        rs.getString("display_name"), rs.getString("username")))
                .list();
    }

    public boolean isSelector(Long projectId, Long userId) {
        if (projectId == null || userId == null) return false;
        return jdbc.sql("SELECT COUNT(*) FROM project_selector WHERE project_id=:projectId AND user_id=:userId")
                .param("projectId", projectId)
                .param("userId", userId)
                .query(Long.class).single() > 0;
    }

    /**
     * 整组替换选片人。先删后插而不是逐个增量比对：这个集合最多几十个人，
     * 一次替换让「界面上看到的就是库里存的」，省掉一整类「漏删一个」的 bug。
     */
    @Transactional
    public List<Selector> replaceSelectors(Long projectId, List<Long> userIds, AuthenticatedUser user) {
        ProjectEntity project = requireSelectionManager(projectId, user);
        boolean event = typeOf(project) == ProjectType.EVENT;
        List<Long> wanted = userIds == null ? List.of()
                : userIds.stream().filter(java.util.Objects::nonNull).distinct().limit(50).toList();
        for (Long userId : wanted) {
            UserEntity candidate = userMapper.selectById(userId);
            if (candidate == null || !Boolean.TRUE.equals(candidate.getEnabled())) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "选片人必须是已启用的账号");
            }
        }
        List<Long> before = selectors(projectId).stream().map(Selector::userId).toList();
        selectorMapper.delete(Wrappers.<ProjectSelectorEntity>lambdaQuery()
                .eq(ProjectSelectorEntity::getProjectId, projectId));
        for (Long userId : wanted) {
            ProjectSelectorEntity row = new ProjectSelectorEntity();
            row.setProjectId(projectId);
            row.setUserId(userId);
            row.setCreatedBy(user.id());
            row.setCreatedAt(LocalDateTime.now());
            selectorMapper.insert(row);
        }
        // 只通知新加进来的人：整组替换时把原有选片人再通知一遍，等于每改一次名单
        // 就给所有人重发一条同样的消息。
        wanted.stream().filter(id -> !before.contains(id)).forEach(id ->
                notifications.notifyUser(id, "PROJECT_SELECTION_ASSIGNED",
                        "你被指定为选题「" + project.getTitle() + "」的选片人",
                        NotificationService.paragraphs(
                                (event ? "活动选题「" : "创作选题「") + project.getTitle() + "」的图片已经可以开始选片。",
                                event
                                        ? "请在选题详情页进入选片，为可用的图片打上标签；用不上的图片标记为 deprecated，"
                                                + "选题完成后由负责人确认清理。"
                                        : "请在选题详情页进入选片，为可用的图片打上标签；用不上的图片可以标记为 deprecated，"
                                                + "创作选题结束时不会删除任何图片。")));
        return selectors(projectId);
    }

    /** 能不能进这个选题的选片页：选片人、选题创建者或管理员。两类选题一样。 */
    public boolean canSelect(ProjectEntity project, AuthenticatedUser user) {
        return canManageSelection(project, user) || isSelector(project.getId(), user.id());
    }

    /**
     * 能不能改选片人名单：选题创建者或管理员。两类选题一样。
     * 清理图片另有一道「只有活动选题」的门，见 {@link #requireManageableEventProject}。
     */
    public boolean canManageSelection(ProjectEntity project, AuthenticatedUser user) {
        return user.hasPermission(PermissionCode.PROJECT_CREATE)
                && (user.isAdministrator() || project.getCreatedBy().equals(user.id()));
    }

    /**
     * 选片能力的唯一判定点。返回选题实体，调用方拿它继续判状态。
     *
     * <p>刻意**不**走 {@link #requireVisible}：选片人可能既没接过需求也没有
     * {@code PROJECT_VIEW_ALL}，那条规则会先把他挡掉。指派本身就是凭据。</p>
     */
    public ProjectEntity requireSelectionAccess(Long projectId, AuthenticatedUser user) {
        requireViewPermission(user);
        ProjectEntity project = get(projectId);
        if (!canSelect(project, user)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "你不是这个选题的选片人");
        }
        return project;
    }

    /** 改选片人名单的前置校验：{@code PROJECT_CREATE} + 本人创建或管理员。两类选题一样。 */
    public ProjectEntity requireSelectionManager(Long projectId, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.PROJECT_CREATE);
        ProjectEntity project = get(projectId);
        requireOwnerOrAdmin(project, user);
        return project;
    }

    /**
     * 清理图片的前置校验：在 {@link #requireSelectionManager} 之上再要求是活动选题。
     *
     * <p>创作选题的图片是按需求交上来的成品，选题结束就是交付完成，不再按标签删图——
     * 选片在那里只是帮负责人挑图、做标记。</p>
     */
    public ProjectEntity requireManageableEventProject(Long projectId, AuthenticatedUser user) {
        ProjectEntity project = requireSelectionManager(projectId, user);
        if (typeOf(project) != ProjectType.EVENT) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "只有活动选题在结束时清理图片");
        }
        return project;
    }

    /**
     * 相册里打了 {@code deprecated} 的图片数。
     *
     * <p>用 LIKE 而不是解析 JSON：这里只做给人看的提示数字，真正的清理会逐张
     * 用 {@link PhotoTags#parse} 重新判定（见 {@code ProjectSelectionService}）。
     * 两者可能差一两张（标签里恰好含有 "deprecated" 子串的自定义标签），
     * 差异只会让提示偏大，不会让清理多删一张。</p>
     */
    public long deprecatedPhotoCount(Long projectId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM photo p JOIN photo_project pp ON pp.photo_id = p.id
                WHERE pp.project_id = :projectId AND p.deleted = 0
                  AND p.tags_json LIKE :needle
                """)
                .param("projectId", projectId)
                .param("needle", "%" + PhotoTags.DEPRECATED + "%")
                .query(Long.class).single();
    }

    private void requireOwnerOrAdmin(ProjectEntity project, AuthenticatedUser user) {
        if (!isOwnerOrAdmin(project, user)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权修改该项目");
        }
    }

    private static boolean isOwnerOrAdmin(ProjectEntity project, AuthenticatedUser user) {
        return project.getCreatedBy().equals(user.id()) || user.isAdministrator();
    }

    public ProjectEntity getVisible(Long id, AuthenticatedUser user) {
        ProjectEntity project = get(id);
        requireVisible(project, user);
        return project;
    }

    @Transactional
    public void addPhotos(Long projectId, List<Long> photoIds, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.PROJECT_ADOPT);
        if (photoIds == null || photoIds.isEmpty() || photoIds.size() > 200) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择 1 至 200 张图片");
        }
        ProjectEntity target = getVisible(projectId, user);
        if (target.getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中项目可添加图片");
        }
        boolean publicOnly = Boolean.TRUE.equals(target.getPublicPhotosOnly());

        List<Long> distinctIds = photoIds.stream().distinct().toList();
        Map<Long, PhotoEntity> photoById = loadPhotosById(distinctIds);
        if (publicOnly) {
            // 先整批查完再写：混进一张不是公共照片的，整批一张都不加。
            for (Long photoId : distinctIds) {
                PhotoEntity photo = photoById.get(photoId);
                if (photo != null && !PublicPhoto.isPublic(photo)) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                            "本选题仅接收公共照片，所选图片中有不是公共照片的");
                }
            }
        }
        for (Long photoId : distinctIds) {
            PhotoEntity photo = photoById.get(photoId);
            if (photo == null || photo.getStatus() != PhotoStatus.AVAILABLE) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "存在不可添加的图片");
            }
            if (user.isCampusScoped() && !photo.getUploadedBy().equals(user.id())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权使用不可见的图库图片");
            }
        }
        // Adding photos to an album is an idempotent membership operation. The gallery
        // can be stale by the time the user confirms a selection, so an already-linked
        // photo must not roll back other new links in the same request.
        // added_by：清算单「参与的选题」据此标出这张图是谁添加进来的（V73）。
        insertPhotoProjectLinks(projectId, distinctIds, user.id());
    }

    /**
     * 把图片移出选题相册：只删 {@code photo_project} 链接，图片本身、它在别的选题里的归属都不动。
     *
     * <p>凭据、项目状态和校区负责人的「仅限本人上传」与 {@link #addPhotos} 对称。两类图片跳过不移、
     * 计数后返回，而不是让整批失败——相册勾选可能已经过时，一张移不了不该拖累其他：</p>
     * <ul>
     *   <li>在本选题里被采用的：采用只允许落在相册里的图片上，移走会留下一条「相册里没有的采用」，
     *       得先取消采纳；</li>
     *   <li>来源项目就是本选题的（{@code photo.project_id}，按需求或上传链接传进来的）：移走之后
     *       需求交付、图片详情仍指向本选题，相册却看不到它，任何选题都不再展示这张图。</li>
     * </ul>
     * 已经不在相册里、或已被删除的图片视为已移除，幂等。
     */
    @Transactional
    public RemovePhotosResult removePhotos(Long projectId, List<Long> photoIds, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.PROJECT_ADOPT);
        if (photoIds == null || photoIds.isEmpty() || photoIds.size() > 200) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择 1 至 200 张图片");
        }
        if (getVisible(projectId, user).getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中项目可移除图片");
        }

        List<Long> distinctIds = photoIds.stream().distinct().toList();
        Map<Long, PhotoEntity> photoById = loadPhotosById(distinctIds);
        Set<Long> adoptedIds = adoptedPhotoIdsIn(projectId, distinctIds);
        int skippedAdopted = 0;
        int skippedUploadedHere = 0;
        List<Long> toDelete = new ArrayList<>(distinctIds.size());
        for (Long photoId : distinctIds) {
            PhotoEntity photo = photoById.get(photoId);
            if (photo == null) {
                continue;
            }
            if (user.isCampusScoped() && !photo.getUploadedBy().equals(user.id())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "只能移除本人上传的图片");
            }
            if (projectId.equals(photo.getProjectId())) {
                skippedUploadedHere++;
                continue;
            }
            if (adoptedIds.contains(photoId)) {
                skippedAdopted++;
                continue;
            }
            toDelete.add(photoId);
        }
        int removed = toDelete.isEmpty() ? 0 : jdbc.sql("""
                        DELETE FROM photo_project
                        WHERE project_id = :projectId AND photo_id IN (:photoIds)
                        """)
                .param("projectId", projectId)
                .param("photoIds", toDelete)
                .update();
        return new RemovePhotosResult(removed, skippedAdopted, skippedUploadedHere);
    }

    public record RemovePhotosResult(int removed, int skippedAdopted, int skippedUploadedHere) {
    }

    /**
     * 把本选题相册里勾选的图片复制或移动到另一个选题。
     *
     * <p>复制 = 往目标相册加归属（与 {@link #addPhotos} 同一条规则：目标选题可见且进行中、
     * 校区负责人只能动本人上传的图片），不复制图片本身、不带走采用记录——进了目标选题默认未被引。
     * 移动 = 复制之后再按 {@link #removePhotos} 的规则从本选题移出，移不了的（本选题已采用、
     * 或本来就是在本选题上传的）留在原处并计数，它们在目标选题里仍然有一份。</p>
     *
     * <p>和「从图库添加」不同，这里每张都必须此刻就在来源相册里：入口是来源选题的相册，
     * 不在里面的只能是一屏过期的勾选，按跳过计数。还没处理完的图片同样跳过，而不是像
     * {@code addPhotos} 那样整批失败——相册里本来就会混着几张处理中的图。</p>
     */
    @Transactional
    public TransferPhotosResult transferPhotos(Long sourceId, Long targetId, List<Long> photoIds,
                                               TransferMode mode, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.PROJECT_ADOPT);
        if (photoIds == null || photoIds.isEmpty() || photoIds.size() > 200) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择 1 至 200 张图片");
        }
        if (targetId == null || targetId.equals(sourceId)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择另一个选题");
        }
        boolean move = mode == TransferMode.MOVE;
        ProjectEntity source = getVisible(sourceId, user);
        if (move && source.getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中项目可移出图片，可以改用复制");
        }
        ProjectEntity target = getVisible(targetId, user);
        if (target.getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "只能复制或移动到进行中的选题");
        }
        List<Long> distinctIds = photoIds.stream().distinct().toList();
        Map<Long, PhotoEntity> photoById = loadPhotosById(distinctIds);
        if (Boolean.TRUE.equals(target.getPublicPhotosOnly())) {
            for (Long photoId : distinctIds) {
                PhotoEntity photo = photoById.get(photoId);
                if (photo != null && !PublicPhoto.isPublic(photo)) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                            "目标选题仅接收公共照片，所选图片中有不是公共照片的");
                }
            }
        }
        Set<Long> sourceAlbumIds = albumPhotoIdsIn(sourceId, distinctIds);
        Set<Long> targetAlbumIds = albumPhotoIdsIn(targetId, distinctIds);
        Set<Long> adoptedInSource = move ? adoptedPhotoIdsIn(sourceId, distinctIds) : Set.of();

        int skipped = 0;
        int alreadyInTarget = 0;
        int keptAdopted = 0;
        int keptUploadedHere = 0;
        List<Long> toInsert = new ArrayList<>(distinctIds.size());
        List<Long> toDeleteFromSource = new ArrayList<>(distinctIds.size());
        for (Long photoId : distinctIds) {
            PhotoEntity photo = photoById.get(photoId);
            if (photo == null || photo.getStatus() != PhotoStatus.AVAILABLE || !sourceAlbumIds.contains(photoId)) {
                skipped++;
                continue;
            }
            if (user.isCampusScoped() && !photo.getUploadedBy().equals(user.id())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "只能复制或移动本人上传的图片");
            }
            if (targetAlbumIds.contains(photoId)) {
                alreadyInTarget++;
            } else {
                toInsert.add(photoId);
            }
            if (!move) continue;

            if (sourceId.equals(photo.getProjectId())) {
                keptUploadedHere++;
            } else if (adoptedInSource.contains(photoId)) {
                keptAdopted++;
            } else {
                toDeleteFromSource.add(photoId);
            }
        }
        int copied = insertPhotoProjectLinks(targetId, toInsert, user.id());
        alreadyInTarget += toInsert.size() - copied;
        int removed = toDeleteFromSource.isEmpty() ? 0 : jdbc.sql("""
                        DELETE FROM photo_project
                        WHERE project_id = :projectId AND photo_id IN (:photoIds)
                        """)
                .param("projectId", sourceId)
                .param("photoIds", toDeleteFromSource)
                .update();
        return new TransferPhotosResult(copied, alreadyInTarget, skipped, removed, keptAdopted, keptUploadedHere);
    }

    private Map<Long, PhotoEntity> loadPhotosById(List<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        List<PhotoEntity> found = photoMapper.selectByIds(ids);
        Map<Long, PhotoEntity> byId = new java.util.HashMap<>(found.size());
        for (PhotoEntity photo : found) {
            byId.put(photo.getId(), photo);
        }
        return byId;
    }

    private Set<Long> albumPhotoIdsIn(Long projectId, List<Long> photoIds) {
        if (photoIds.isEmpty()) return Set.of();
        return new java.util.HashSet<>(jdbc.sql("""
                        SELECT photo_id FROM photo_project
                        WHERE project_id = :projectId AND photo_id IN (:photoIds)
                        """)
                .param("projectId", projectId)
                .param("photoIds", photoIds)
                .query(Long.class).list());
    }

    private Set<Long> adoptedPhotoIdsIn(Long projectId, List<Long> photoIds) {
        if (photoIds.isEmpty()) return Set.of();
        return new java.util.HashSet<>(jdbc.sql("""
                        SELECT DISTINCT photo_id FROM adoption
                        WHERE project_id = :projectId AND deleted = FALSE AND photo_id IN (:photoIds)
                        """)
                .param("projectId", projectId)
                .param("photoIds", photoIds)
                .query(Long.class).list());
    }

    private int insertPhotoProjectLinks(Long projectId, List<Long> photoIds, Long addedBy) {
        if (photoIds.isEmpty()) return 0;
        StringBuilder sql = new StringBuilder("INSERT IGNORE INTO photo_project (photo_id, project_id, added_by) VALUES ");
        for (int i = 0; i < photoIds.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append("(:p").append(i).append(", :projectId, :addedBy)");
        }
        var spec = jdbc.sql(sql.toString())
                .param("projectId", projectId)
                .param("addedBy", addedBy);
        for (int i = 0; i < photoIds.size(); i++) {
            spec = spec.param("p" + i, photoIds.get(i));
        }
        return spec.update();
    }

    private boolean inAlbum(Long photoId, Long projectId) {
        return jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE photo_id=:photoId AND project_id=:projectId")
                .param("photoId", photoId)
                .param("projectId", projectId)
                .query(Long.class).single() > 0;
    }

    private boolean adoptedIn(Long photoId, Long projectId) {
        return jdbc.sql("""
                SELECT COUNT(*) FROM adoption
                WHERE photo_id=:photoId AND project_id=:projectId AND deleted=0
                """)
                .param("photoId", photoId)
                .param("projectId", projectId)
                .query(Long.class).single() > 0;
    }

    public enum TransferMode { COPY, MOVE }

    /**
     * @param copied           新加进目标相册的张数
     * @param alreadyInTarget  本来就在目标相册里的张数（不算失败）
     * @param skipped          已不在本选题相册里、已删除或还没处理完，没有动
     * @param removed          移动时从本选题移出的张数
     * @param keptAdopted      移动时因在本选题已被采用而留在本选题的张数（目标里也有一份）
     * @param keptUploadedHere 移动时因本来就是在本选题上传的而留在本选题的张数（目标里也有一份）
     */
    public record TransferPhotosResult(int copied, int alreadyInTarget, int skipped, int removed,
                                       int keptAdopted, int keptUploadedHere) {
    }

    /**
     * 选题可见性的唯一判定点。两条限制是**正交**的，不要合并：
     * <ul>
     *   <li>参与人限制来自权限码——没有 {@code PROJECT_VIEW_ALL} 就只看得到自己接过需求的选题；</li>
     *   <li>校区限制来自数据范围——{@code DataScope.CAMPUS} 的账号连"参与过"也只在授权校区内算数。</li>
     * </ul>
     * 全局范围但只勾了 {@code PROJECT_VIEW} 的账号因此不能带上校区条件：
     * {@link AuthenticatedUser#scopedCampusIds()} 对它返回空集合，拼进 {@code IN ()} 会直接是语法错误。
     */
    private void requireVisible(ProjectEntity project, AuthenticatedUser user) {
        if (!user.seesOnlyAssignedProjects()) {
            return;
        }
        // 活动选题的选片人往往一条需求都没接过——指派本身就是"允许看这个选题"的凭据，
        // 否则被指派的人打不开自己要选片的那个选题。
        if (isSelector(project.getId(), user.id())) {
            return;
        }
        boolean campusLocked = user.isCampusScoped();
        var statement = jdbc.sql("""
                SELECT COUNT(*)
                FROM photo_request r
                JOIN request_participant rp ON rp.request_id=r.id
                WHERE r.project_id=:projectId AND r.deleted=0 AND rp.user_id=:userId
                """ + (campusLocked ? "  AND r.campus_id IN (:campusIds)" : ""))
                .param("projectId", project.getId())
                .param("userId", user.id());
        if (campusLocked) {
            statement = statement.param("campusIds", user.scopedCampusIds());
        }
        if (statement.query(Long.class).single() == 0) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看未指派需求所属的项目");
        }
    }

    /** {@link #requireVisible} 的列表版：同一套参与人 + 校区规则，一次取出全部可见选题 id。 */
    private List<Long> assignedProjectIds(AuthenticatedUser user) {
        boolean campusLocked = user.isCampusScoped();
        var statement = jdbc.sql(
                "SELECT DISTINCT r.project_id FROM photo_request r "
                        + "JOIN request_participant rp ON rp.request_id = r.id "
                        + "WHERE r.deleted = 0 AND rp.user_id = :userId"
                        + (campusLocked ? " AND r.campus_id IN (:campusIds)" : ""))
                .param("userId", user.id());
        if (campusLocked) {
            statement = statement.param("campusIds", user.scopedCampusIds());
        }
        // 与 requireVisible 同一套规则的列表版：被指派为选片人的活动选题同样要能列出来，
        // 不然选片人在选题列表里看不到自己该去选片的那一个。
        List<Long> ids = new java.util.ArrayList<>(
                statement.query((rs, rowNum) -> rs.getLong("project_id")).list());
        ids.addAll(jdbc.sql("SELECT project_id FROM project_selector WHERE user_id=:userId")
                .param("userId", user.id())
                .query((rs, rowNum) -> rs.getLong("project_id")).list());
        return ids.stream().distinct().toList();
    }

    private void updateChecked(ProjectEntity project) {
        if (mapper.updateById(project) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "项目已被其他操作修改");
        }
        invalidateStatistics();
    }

    private void invalidateStatistics() {
        if (statisticsCache != null) statisticsCache.invalidateAll();
    }

    private void requireViewPermission(AuthenticatedUser user) {
        if (!user.canViewProjects()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权执行该选题操作");
        }
    }

    private void requirePermission(AuthenticatedUser user, PermissionCode permission) {
        if (!user.hasPermission(permission)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权执行该选题操作");
        }
    }

    private record ProjectSummary(long requestCount, long photoCount, long adoptionCount) {
    }

    /**
     * @param selectors      选题的选片人
     * @param canSelect      当前账号能不能进这个选题的选片页
     * @param canManageSelection 当前账号能不能改选片人；活动选题还意味着能清理 deprecated 图片
     * @param deprecatedCount 相册里打了 {@code deprecated} 的图片数（含已被引的，前端按需提示）
     * @param pinned         当前账号有没有置顶这个选题
     * @param publicPhotosOnly 仅接收公共照片（V75）
     * @param creator        创建人资料，见 {@link CreatorProfileService}
     */
    public record ProjectDetail(Long id, String title, String description, ProjectStatus status,
                                ProjectType type, Long createdBy, LocalDateTime createdAt,
                                LocalDateTime updatedAt, Integer version, long requestCount,
                                long photoCount, long adoptionCount, List<String> tags,
                                List<Selector> selectors, boolean canSelect, boolean canManageSelection,
                                long deprecatedCount, boolean pinned, boolean publicPhotosOnly,
                                CreatorProfileService.CreatorProfile creator) {
    }

    public record Selector(Long userId, String displayName, String username) {
    }
}
