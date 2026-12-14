package cn.photolib.request;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.util.PublicId;
import cn.photolib.project.ProjectService;
import cn.photolib.notification.NotificationService;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.request.mapper.PhotoRequestMapper;
import cn.photolib.request.mapper.RequestParticipantMapper;
import cn.photolib.request.model.PhotoRequestEntity;
import cn.photolib.request.model.RequestParticipantEntity;
import cn.photolib.request.model.RequestStatus;
import cn.photolib.permission.PermissionCode;
import cn.photolib.photo.PhotoFilterCache;
import cn.photolib.statistics.StatisticsCache;
import cn.photolib.user.UserLookupCache;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class RequestService {
    private static final Logger log = LoggerFactory.getLogger(RequestService.class);
    private final PhotoRequestMapper mapper;
    private final RequestParticipantMapper participantMapper;
    private final ProjectService projectService;
    private final BatchRequestPublisher batchPublisher;
    private final RequestAssignment assignment;
    private final NotificationService notifications;
    private final JdbcClient jdbc;
    private StatisticsCache statisticsCache;
    private UserLookupCache userLookupCache;
    private PhotoFilterCache photoFilterCache;

    @Autowired(required = false)
    void setStatisticsCache(StatisticsCache statisticsCache) {
        this.statisticsCache = statisticsCache;
    }

    @Autowired(required = false)
    void setUserLookupCache(UserLookupCache userLookupCache) {
        this.userLookupCache = userLookupCache;
    }

    @Autowired(required = false)
    void setPhotoFilterCache(PhotoFilterCache photoFilterCache) {
        this.photoFilterCache = photoFilterCache;
    }

    @Transactional
    public PhotoRequestEntity create(Long projectId, CreateCommand command, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_CREATE);
        if (!user.canAccessCampus(command.campusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权在该校区创建需求");
        }
        ProjectEntity project = projectService.get(projectId);
        if (project.getStatus() == ProjectStatus.COMPLETED || project.getStatus() == ProjectStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已结束项目不能创建需求");
        }
        if (command.deadline().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "截止时间不能早于当前时间");
        }
        assignment.requireAssignable(command.assigneeId(), command.campusId());
        PhotoRequestEntity request = new PhotoRequestEntity();
        request.setProjectId(projectId);
        request.setTitle(command.title());
        request.setDescription(command.description());
        request.setCampusId(command.campusId());
        request.setRequiredCount(command.requiredCount());
        request.setDeadline(command.deadline());
        request.setStatus(RequestStatus.DRAFT);
        request.setCreatedBy(user.id());
        request.setAssigneeId(command.assigneeId());
        mapper.insert(request);
        invalidateStatistics();
        return request;
    }

    public List<BatchPublishResult> batchPublish(Long projectId, BatchPublishCommand command,
                                                 AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_CREATE);
        ProjectEntity project = projectService.get(projectId);
        if (project.getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中的项目可以发布需求");
        }
        if (command.deadline().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "截止时间不能早于当前时间");
        }

        // 部分校区失败后重试时，前端带回第一次的 batchId，让重试成功的校区并进同一批。
        String batchId = command.batchId() == null ? PublicId.next() : command.batchId();
        Set<Long> batchCampuses = command.batchId() == null ? Set.of()
                : requireRetryableBatch(projectId, command.batchId(), user);
        Set<Long> seenCampuses = new HashSet<>();
        return command.campusIds().stream().map(campusId -> {
            if (!user.canAccessCampus(campusId)) {
                return BatchPublishResult.failure(campusId, ErrorCode.FORBIDDEN, "无权在该校区发布需求");
            }
            if (!seenCampuses.add(campusId)) {
                return BatchPublishResult.failure(campusId, ErrorCode.VALIDATION_ERROR,
                        "不能重复选择同一校区");
            }
            if (batchCampuses.contains(campusId)) {
                return BatchPublishResult.failure(campusId, ErrorCode.VALIDATION_ERROR,
                        "该校区已在本批次中发布过需求");
            }
            try {
                PhotoRequestEntity request = batchPublisher.publish(projectId, campusId, command, user, batchId);
                return BatchPublishResult.success(campusId, request);
            } catch (BusinessException exception) {
                return BatchPublishResult.failure(campusId, exception.getCode(), exception.getMessage());
            } catch (RuntimeException exception) {
                log.error("向校区 {} 批量发布项目 {} 的需求失败", campusId, projectId, exception);
                return BatchPublishResult.failure(campusId, ErrorCode.INTERNAL_ERROR,
                        "需求发布失败，请稍后单独重试");
            }
        }).toList();
    }

    /**
     * 往已有批次追加校区前的校验：批次必须存在、属于同一项目，并且是调用人自己发的（管理员除外），
     * 免得把需求挂到别人的批次上。返回批次里已经有需求的校区。
     */
    private Set<Long> requireRetryableBatch(Long projectId, String batchId, AuthenticatedUser user) {
        List<PhotoRequestEntity> batch = mapper.selectList(Wrappers.<PhotoRequestEntity>lambdaQuery()
                .eq(PhotoRequestEntity::getBatchId, batchId));
        if (batch.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "需求批次不存在");
        }
        if (batch.stream().anyMatch(request -> !request.getProjectId().equals(projectId))) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "需求批次不属于该项目");
        }
        if (!user.isAdministrator()
                && batch.stream().anyMatch(request -> !request.getCreatedBy().equals(user.id()))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权向该需求批次追加校区");
        }
        return batch.stream().map(PhotoRequestEntity::getCampusId).collect(Collectors.toSet());
    }

    /** 新建需求时可以指派的用户：能同时接收所选全部校区需求的账号。 */
    public List<AssignableUser> assignableUsers(List<Long> campusIds, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_CREATE);
        if (!campusIds.stream().allMatch(user::canAccessCampus)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权在该校区创建需求");
        }
        Set<Long> normalized = Set.copyOf(campusIds);
        if (userLookupCache != null) {
            return userLookupCache.get("requestAssignable:" + new java.util.TreeSet<>(normalized),
                    () -> assignment.candidates(normalized));
        }
        return assignment.candidates(normalized);
    }

    public PageResponse<PhotoRequestEntity> list(int page, int pageSize, Long projectId,
                                                 RequestStatus status, Long campusId,
                                                 Long participantId,
                                                 AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_VIEW);
        Long effectiveCampus = user.isCampusScoped() ? null : campusId;
        Long effectiveParticipant = participantId == null ? null
                : user.isCampusScoped() ? user.id() : participantId;
        List<Long> participatedRequestIds = effectiveParticipant == null ? null
                : participantMapper.selectList(Wrappers.<RequestParticipantEntity>lambdaQuery()
                        .eq(RequestParticipantEntity::getUserId, effectiveParticipant))
                        .stream().map(RequestParticipantEntity::getRequestId).toList();
        List<Long> scopedParticipatedIds = user.isCampusScoped()
                ? participantMapper.selectList(Wrappers.<RequestParticipantEntity>lambdaQuery()
                        .eq(RequestParticipantEntity::getUserId, user.id()))
                        .stream().map(RequestParticipantEntity::getRequestId).toList()
                : List.of();
        Page<PhotoRequestEntity> result = mapper.selectPage(Page.of(page, pageSize),
                Wrappers.<PhotoRequestEntity>lambdaQuery()
                        .eq(projectId != null, PhotoRequestEntity::getProjectId, projectId)
                        .eq(status != null, PhotoRequestEntity::getStatus, status)
                        .ne(user.isCampusScoped(),
                                PhotoRequestEntity::getStatus, RequestStatus.DRAFT)
                        .eq(effectiveCampus != null, PhotoRequestEntity::getCampusId, effectiveCampus)
                        .in(user.isCampusScoped(), PhotoRequestEntity::getCampusId,
                                user.campusIds().isEmpty() ? List.of(-1L) : user.campusIds())
                        .and(user.isCampusScoped(), q -> q
                                .eq(PhotoRequestEntity::getStatus, RequestStatus.PUBLISHED)
                                .or().in(PhotoRequestEntity::getId,
                                        scopedParticipatedIds.isEmpty() ? List.of(-1L) : scopedParticipatedIds))
                        .in(effectiveParticipant != null, PhotoRequestEntity::getId,
                                participatedRequestIds == null || participatedRequestIds.isEmpty()
                                        ? List.of(-1L) : participatedRequestIds)
                        .orderByDesc(PhotoRequestEntity::getCreatedAt));
        return PageResponse.from(result);
    }

    public PhotoRequestEntity get(Long id) {
        PhotoRequestEntity request = mapper.selectById(id);
        if (request == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片需求不存在");
        }
        return request;
    }

    public PhotoRequestEntity get(Long id, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_VIEW);
        PhotoRequestEntity request = get(id);
        requireVisible(request, user);
        return request;
    }

    /**
     * 往这个需求上传图片时能用哪些标签：所属选题有预设标签就只能从预设里选，否则不限制。
     * 上传者（{@code REQUEST_PHOTO_MANAGE}）不一定有选题查看权限，所以单独给一条接口，
     * 可见范围与 {@link #get(Long, AuthenticatedUser)} / 参与人校验一致。
     */
    public TagOptions tagOptions(Long id, AuthenticatedUser user) {
        PhotoRequestEntity request = user.hasPermission(PermissionCode.REQUEST_VIEW)
                ? get(id, user)
                : requireParticipantAccess(id, user);
        List<String> presets = projectService.presetTags(request.getProjectId());
        return new TagOptions(!presets.isEmpty(), presets,
                projectService.acceptsOnlyPublicPhotos(request.getProjectId()));
    }

    /**
     * Revalidates both the caller's current campus scope and the persisted participant
     * relationship. Historical participation must not outlive a revoked campus grant.
     */
    public PhotoRequestEntity requireParticipantAccess(Long id, AuthenticatedUser user) {
        PhotoRequestEntity request = get(id);
        requireCampusAccess(request, user);
        requireParticipantOrAdmin(id, user);
        return request;
    }

    @Transactional
    public PhotoRequestEntity publish(Long id, int version, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_CREATE);
        PhotoRequestEntity request = get(id);
        requireCreatorOrAdmin(request, user);
        ProjectEntity project = projectService.get(request.getProjectId());
        if (project.getStatus() != ProjectStatus.ACTIVE || request.getStatus() != RequestStatus.DRAFT) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中项目的草稿需求可发布");
        }
        // 草稿存下来之后被指派人的权限或校区授权可能已经变了，发布前再核一次。
        if (request.getAssigneeId() != null
                && !assignment.canBeAssigned(request.getAssigneeId(), request.getCampusId())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "被指派人已不能接收该需求，请修改指派后再发布");
        }
        request.setStatus(RequestStatus.PUBLISHED);
        request.setVersion(version);
        updateChecked(request);
        if (request.getAssigneeId() != null) {
            // 已指派的需求不再广播给校区负责人：它发布即被接走，其他负责人的列表里本来也看不到。
            assignment.applyOnPublish(id);
        } else {
            notifyCampusManagers(request);
        }
        return get(id);
    }

    @Transactional
    public PhotoRequestEntity update(Long id, CreateCommand command, int version, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_CREATE);
        if (!user.canAccessCampus(command.campusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权把需求调整到该校区");
        }
        PhotoRequestEntity request = get(id);
        requireCreatorOrAdmin(request, user);
        if (request.getStatus() != RequestStatus.DRAFT) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅草稿需求可编辑");
        }
        assignment.requireAssignable(command.assigneeId(), command.campusId());
        request.setTitle(command.title());
        request.setDescription(command.description());
        request.setCampusId(command.campusId());
        request.setRequiredCount(command.requiredCount());
        request.setDeadline(command.deadline());
        request.setAssigneeId(command.assigneeId());
        request.setVersion(version);
        updateChecked(request);
        return get(id);
    }

    @Transactional
    public PhotoRequestEntity accept(Long id, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_VIEW);
        PhotoRequestEntity request = get(id);
        if (!user.canAccessCampus(request.getCampusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "只能接受所属校区的需求");
        }
        if (request.getStatus() != RequestStatus.PUBLISHED && request.getStatus() != RequestStatus.ACCEPTED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "当前需求不可接受");
        }
        if (participantMapper.selectCount(Wrappers.<RequestParticipantEntity>lambdaQuery()
                .eq(RequestParticipantEntity::getRequestId, id)
                .eq(RequestParticipantEntity::getUserId, user.id())) > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "已接受该需求");
        }
        LocalDateTime now = LocalDateTime.now();
        RequestParticipantEntity participant = new RequestParticipantEntity();
        participant.setRequestId(id);
        participant.setUserId(user.id());
        participant.setAcceptedAt(now);
        participant.setCreatedAt(now);
        participantMapper.insert(participant);
        if (photoFilterCache != null) photoFilterCache.invalidateAll();
        if (request.getStatus() == RequestStatus.PUBLISHED) {
            request.setStatus(RequestStatus.ACCEPTED);
            request.setFirstAcceptedAt(now);
            mapper.updateById(request);
        }
        notifications.notifyUser(request.getCreatedBy(), "REQUEST_ACCEPTED",
                "图片需求已被接受", NotificationService.paragraphs(request.getTitle()));
        return get(id);
    }

    public List<RequestParticipantEntity> participants(Long id) {
        get(id);
        return participantMapper.selectList(Wrappers.<RequestParticipantEntity>lambdaQuery()
                .eq(RequestParticipantEntity::getRequestId, id)
                .orderByAsc(RequestParticipantEntity::getAcceptedAt));
    }

    public List<RequestParticipantEntity> participants(Long id, AuthenticatedUser user) {
        requireVisible(get(id), user);
        return participants(id);
    }

    @Transactional
    public void leave(Long id, AuthenticatedUser user) {
        get(id);
        long related = jdbc.sql("""
                SELECT (SELECT COUNT(*) FROM photo WHERE request_id=:r AND uploaded_by=:u AND deleted=0)
                     + (SELECT COUNT(*) FROM worklog WHERE request_id=:r AND user_id=:u AND deleted=0)
                """).param("r", id).param("u", user.id()).query(Long.class).single();
        if (related > 0) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已有图片或工时记录，不能退出需求");
        }
        int deleted = participantMapper.delete(Wrappers.<RequestParticipantEntity>lambdaQuery()
                .eq(RequestParticipantEntity::getRequestId, id)
                .eq(RequestParticipantEntity::getUserId, user.id()));
        if (deleted == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "尚未接受该需求");
        }
        if (photoFilterCache != null) photoFilterCache.invalidateAll();
        if (participantMapper.selectCount(Wrappers.<RequestParticipantEntity>lambdaQuery()
                .eq(RequestParticipantEntity::getRequestId, id)) == 0) {
            PhotoRequestEntity request = get(id);
            request.setStatus(RequestStatus.PUBLISHED);
            request.setFirstAcceptedAt(null);
            mapper.updateById(request);
        }
    }

    @Transactional
    public PhotoRequestEntity submit(Long id, int version, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_VIEW);
        PhotoRequestEntity request = requireParticipantAccess(id, user);
        if (request.getStatus() != RequestStatus.ACCEPTED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅已接受需求可提交");
        }
        request.setStatus(RequestStatus.SUBMITTED);
        clearReturn(request);
        request.setVersion(version);
        updateChecked(request);
        clearReturnFields(id);
        notifications.notifyUser(request.getCreatedBy(), "REQUEST_SUBMITTED",
                "图片需求已提交", NotificationService.paragraphs(request.getTitle()));
        return get(id);
    }

    @Transactional
    public PhotoRequestEntity complete(Long id, int version, AuthenticatedUser reviewer) {
        requirePermission(reviewer, PermissionCode.REQUEST_CONFIRM);
        PhotoRequestEntity request = get(id);
        requireCampusAccess(request, reviewer);
        if (request.getStatus() != RequestStatus.SUBMITTED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅已提交需求可完成");
        }
        request.setStatus(RequestStatus.COMPLETED);
        clearReturn(request);
        request.setCompletedAt(LocalDateTime.now());
        request.setVersion(version);
        updateChecked(request);
        clearReturnFields(id);
        return get(id);
    }

    @Transactional
    public PhotoRequestEntity returnForRevision(Long id, String reason, int version, AuthenticatedUser reviewer) {
        if (!reviewer.hasPermission(PermissionCode.REQUEST_CONFIRM)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅管理员或部长可退回需求");
        }
        PhotoRequestEntity request = get(id);
        requireCampusAccess(request, reviewer);
        if (request.getStatus() != RequestStatus.SUBMITTED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅待确认需求可退回");
        }
        String normalizedReason = reason == null ? "" : reason.trim();
        if (normalizedReason.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "退回原因不能为空");
        }
        request.setStatus(RequestStatus.ACCEPTED);
        request.setReturnReason(normalizedReason);
        request.setReturnedBy(reviewer.id());
        request.setReturnedAt(LocalDateTime.now());
        request.setVersion(version);
        updateChecked(request);

        String notificationBody = NotificationService.paragraphs(
                "需求“" + request.getTitle() + "”已被退回，请修改后重新提交。",
                "退回原因：" + normalizedReason);
        participantMapper.selectList(Wrappers.<RequestParticipantEntity>lambdaQuery()
                        .eq(RequestParticipantEntity::getRequestId, id))
                .forEach(participant -> notifications.notifyUser(participant.getUserId(), "REQUEST_RETURNED",
                        "图片需求被退回", notificationBody));
        notifications.notifyUser(request.getCreatedBy(), "REQUEST_RETURNED",
                "图片需求被退回", notificationBody);
        return get(id);
    }

    @Transactional
    public PhotoRequestEntity cancel(Long id, String reason, int version, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_CLOSE);
        PhotoRequestEntity request = get(id);
        requireCreatorOrAdmin(request, user);
        if (request.getStatus() == RequestStatus.COMPLETED || request.getStatus() == RequestStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已结束需求不能取消");
        }
        request.setStatus(RequestStatus.CANCELLED);
        request.setCancelReason(reason);
        request.setVersion(version);
        updateChecked(request);
        return get(id);
    }

    @Transactional
    public void delete(Long id, AuthenticatedUser user) {
        requirePermission(user, PermissionCode.REQUEST_DELETE);
        PhotoRequestEntity request = get(id);
        requireCampusAccess(request, user);
        mapper.deleteById(request);
        invalidateStatistics();
    }

    private void requireParticipantOrAdmin(Long requestId, AuthenticatedUser user) {
        if (user.isAdministrator()) {
            return;
        }
        if (participantMapper.selectCount(Wrappers.<RequestParticipantEntity>lambdaQuery()
                .eq(RequestParticipantEntity::getRequestId, requestId)
                .eq(RequestParticipantEntity::getUserId, user.id())) == 0) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅需求参与人可执行该操作");
        }
    }

    private void requireCreatorOrAdmin(PhotoRequestEntity request, AuthenticatedUser user) {
        if (!request.getCreatedBy().equals(user.id()) && !user.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权操作该需求");
        }
    }

    private void requireVisible(PhotoRequestEntity request, AuthenticatedUser user) {
        if (!user.isCampusScoped()) {
            return;
        }
        if (!user.canAccessCampus(request.getCampusId())
                || request.getStatus() == RequestStatus.DRAFT
                || participantMapper.selectCount(Wrappers.<RequestParticipantEntity>lambdaQuery()
                        .eq(RequestParticipantEntity::getRequestId, request.getId())
                        .eq(RequestParticipantEntity::getUserId, user.id())) == 0) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该图片需求");
        }
    }

    private void clearReturn(PhotoRequestEntity request) {
        request.setReturnReason(null);
        request.setReturnedBy(null);
        request.setReturnedAt(null);
    }

    private void clearReturnFields(Long id) {
        mapper.update(null, Wrappers.<PhotoRequestEntity>lambdaUpdate()
                .eq(PhotoRequestEntity::getId, id)
                .set(PhotoRequestEntity::getReturnReason, null)
                .set(PhotoRequestEntity::getReturnedBy, null)
                .set(PhotoRequestEntity::getReturnedAt, null));
    }

    private void updateChecked(PhotoRequestEntity request) {
        if (mapper.updateById(request) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "需求已被其他操作修改");
        }
        invalidateStatistics();
    }

    private void invalidateStatistics() {
        if (statisticsCache != null) statisticsCache.invalidateAll();
    }

    private void notifyCampusManagers(PhotoRequestEntity request) {
        jdbc.sql("""
                SELECT DISTINCT u.id
                FROM app_user u
                JOIN permission_group pg
                  ON pg.id=COALESCE(u.permission_group_id,
                      (SELECT legacy_pg.id FROM permission_group legacy_pg WHERE legacy_pg.code=u.role))
                 AND pg.data_scope='CAMPUS'
                JOIN permission_group_permission p ON p.group_id=pg.id AND p.permission_code='REQUEST_VIEW'
                JOIN user_campus_permission ucp ON ucp.user_id=u.id AND ucp.campus_id=:campusId
                WHERE u.enabled=TRUE AND u.deleted=FALSE AND pg.deleted=FALSE
                """).param("campusId", request.getCampusId()).query(Long.class).list()
                .forEach(userId -> notifications.notifyUser(userId, "REQUEST_PUBLISHED",
                        "新的图片需求", NotificationService.paragraphs(request.getTitle())));
    }

    private void requireCampusAccess(PhotoRequestEntity request, AuthenticatedUser user) {
        if (!user.canAccessCampus(request.getCampusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权操作该校区的图片需求");
        }
    }

    private void requirePermission(AuthenticatedUser user, PermissionCode permission) {
        if (!user.hasPermission(permission)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权执行该需求操作");
        }
    }

    /**
     * 上传表单要知道的选题设置。上传者不一定能看选题，所以从需求这边带过去（§2.22）。
     *
     * @param publicPhotosOnly 选题仅接收公共照片，表单把拍摄者锁成「公共照片」
     */
    public record TagOptions(boolean restricted, List<String> tags, boolean publicPhotosOnly) {
    }

    public record AssignableUser(Long id, String username, String displayName) {
    }

    public record CreateCommand(String title, String description, Long campusId,
                                Integer requiredCount, LocalDateTime deadline, Long assigneeId) {
        public CreateCommand(String title, String description, Long campusId,
                             Integer requiredCount, LocalDateTime deadline) {
            this(title, description, campusId, requiredCount, deadline, null);
        }
    }

    public record BatchPublishCommand(String title, String description, List<Long> campusIds,
                                      Integer requiredCount, LocalDateTime deadline, Long assigneeId,
                                      String batchId) {
        public BatchPublishCommand(String title, String description, List<Long> campusIds,
                                   Integer requiredCount, LocalDateTime deadline) {
            this(title, description, campusIds, requiredCount, deadline, null, null);
        }

        public BatchPublishCommand(String title, String description, List<Long> campusIds,
                                   Integer requiredCount, LocalDateTime deadline, Long assigneeId) {
            this(title, description, campusIds, requiredCount, deadline, assigneeId, null);
        }
    }

    public record BatchPublishResult(Long campusId, boolean success, PhotoRequestEntity request,
                                     String errorCode, String message) {
        static BatchPublishResult success(Long campusId, PhotoRequestEntity request) {
            return new BatchPublishResult(campusId, true, request, null, null);
        }

        static BatchPublishResult failure(Long campusId, ErrorCode code, String message) {
            return new BatchPublishResult(campusId, false, null, code.name(), message);
        }
    }
}
