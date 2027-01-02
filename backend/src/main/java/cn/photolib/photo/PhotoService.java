package cn.photolib.photo;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.campus.CampusService;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.util.LikeFilter;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.photo.mapper.PhotoFavoriteMapper;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.request.RequestService;
import cn.photolib.request.mapper.RequestParticipantMapper;
import cn.photolib.request.model.PhotoRequestEntity;
import cn.photolib.request.model.RequestParticipantEntity;
import cn.photolib.project.ProjectService;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.statistics.StatisticsCache;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.storage.StorageProperties;
import cn.photolib.permission.PermissionCode;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import cn.photolib.uploadlimit.UploadLimit;
import cn.photolib.uploadlimit.UploadLimitService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.text.Collator;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Service
public class PhotoService {
    private static final Logger log = LoggerFactory.getLogger(PhotoService.class);
    private static final AtomicInteger STORAGE_IO_THREAD_SEQ = new AtomicInteger(1);
    private static final ExecutorService STORAGE_IO_POOL = Executors.newFixedThreadPool(8, runnable -> {
        Thread thread = new Thread(runnable, "photo-storage-io-" + STORAGE_IO_THREAD_SEQ.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });
    private final PhotoMapper mapper;
    private final PhotoFavoriteMapper favoriteMapper;
    private final RequestService requestService;
    private final ProjectService projectService;
    private final RequestParticipantMapper participantMapper;
    private final ObjectStorageService storage;
    private final StorageProperties properties;
    private final ApplicationEventPublisher events;
    private final JdbcClient jdbc;
    private final CampusService campusService;
    private final cn.photolib.directory.CampusMemberService campusMemberService;
    private final AbandonedUploadCleanupJob abandonedUploads;
    private final UploadLimitService uploadLimits;
    private final TransactionTemplate transactions;
    private PhotoFilterCache photoFilterCache;
    private StatisticsCache statisticsCache;

    @Autowired(required = false)
    void setPhotoFilterCache(PhotoFilterCache photoFilterCache) {
        this.photoFilterCache = photoFilterCache;
    }

    @Autowired(required = false)
    void setStatisticsCache(StatisticsCache statisticsCache) {
        this.statisticsCache = statisticsCache;
    }

    @Autowired
    public PhotoService(PhotoMapper mapper, PhotoFavoriteMapper favoriteMapper, RequestService requestService,
                        ProjectService projectService, RequestParticipantMapper participantMapper,
                        ObjectStorageService storage, StorageProperties properties,
                        ApplicationEventPublisher events, JdbcClient jdbc, CampusService campusService,
                        cn.photolib.directory.CampusMemberService campusMemberService,
                        AbandonedUploadCleanupJob abandonedUploads, UploadLimitService uploadLimits,
                        TransactionTemplate transactions) {
        this.mapper = mapper;
        this.favoriteMapper = favoriteMapper;
        this.requestService = requestService;
        this.projectService = projectService;
        this.participantMapper = participantMapper;
        this.storage = storage;
        this.properties = properties;
        this.events = events;
        this.jdbc = jdbc;
        this.campusService = campusService;
        this.campusMemberService = campusMemberService;
        this.abandonedUploads = abandonedUploads;
        this.uploadLimits = uploadLimits;
        this.transactions = transactions;
    }

    public PhotoService(PhotoMapper mapper, PhotoFavoriteMapper favoriteMapper, RequestService requestService,
                        ProjectService projectService, RequestParticipantMapper participantMapper,
                        ObjectStorageService storage, StorageProperties properties,
                        ApplicationEventPublisher events, JdbcClient jdbc, CampusService campusService,
                        cn.photolib.directory.CampusMemberService campusMemberService,
                        AbandonedUploadCleanupJob abandonedUploads, UploadLimitService uploadLimits) {
        this(mapper, favoriteMapper, requestService, projectService, participantMapper, storage, properties,
                events, jdbc, campusService, campusMemberService, abandonedUploads, uploadLimits, null);
    }

    private <T> T inTransaction(Supplier<T> action) {
        return transactions == null ? action.get() : transactions.execute(status -> action.get());
    }

    @Transactional
    public UploadTicket createTicket(CreateTicket command, AuthenticatedUser user) {
        validateUploadFile(command.fileName(), command.contentType(), command.size());
        requireUploadPermission(command.requestId(), user);

        Long campusId;
        Long projectId;
        if (command.requestId() != null) {
            PhotoRequestEntity request = requestService.requireParticipantAccess(command.requestId(), user);
            campusId = request.getCampusId();
            projectId = request.getProjectId();
        } else {
            campusId = requireGalleryUploadCampus(user);
            projectId = command.projectId();
            if (projectId != null) requireProjectUploadAccess(projectId, user);
        }
        // 先完成业务上下文授权，再执行可能暴露既有图片标题的全库哈希查询。
        String sha256Lower = command.sha256().toLowerCase();
        List<PhotoEntity> duplicates = findDuplicates(sha256Lower);
        if (!duplicates.isEmpty()) {
            PhotoEntity blocking = duplicates.stream()
                    .filter(candidate -> !isResumableTicket(candidate, command.requestId(), projectId, user))
                    .findFirst().orElse(null);
            if (blocking != null) {
                throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE,
                        "已经上传过该图片（标题：" + blocking.getTitle() + "）");
            }
            // 撞上的全是自己在同一处没传完的票据：续一张新地址，而不是让人干等清理任务。
            return resumeTicket(duplicates.get(0), user);
        }
        // 强制拍摄者来自通讯录（或选公共照片）：解析放在文件校验、参与人校区校验之后，快照姓名/学号写入照片。
        var photographer = PublicPhoto.resolve(command.publicPhoto(), command.photographerContactId(),
                campusId, campusMemberService);
        projectService.requireAcceptsPhotographer(projectId, photographer.isPublic());
        String extension = ImageUploadPolicy.extension(command.contentType());
        String id = UUID.randomUUID().toString();
        String originalKey = "temporary/photos/" + id + extension;
        String finalKey = "photos/" + LocalDateTime.now().getYear() + "/" + id
                + ImageUploadPolicy.extension(ImageUploadPolicy.finishedType(command.contentType()));
        PhotoEntity photo = new PhotoEntity();
        photo.setRequestId(command.requestId());
        photo.setProjectId(projectId);
        photo.setPhotographerStudentId(photographer.studentId());
        photo.setPhotographerName(photographer.name());
        photo.setUploadedBy(user.id());
        photo.setCampusId(campusId);
        photo.setTakenAt(command.takenAt());
        photo.setSize(command.size());
        photo.setContentType(command.contentType());
        photo.setObjectKey(finalKey);
        photo.setOriginalObjectKey(originalKey);
        photo.setSha256(sha256Lower);
        photo.setStatus(PhotoStatus.UPLOADING);
        // 直传地址的有效期跟着一起记下来：传了一半就走的那些，要等这个时刻过了
        // 才轮得到清理任务动手（Flyway V50）。
        photo.setUploadUrlExpiresAt(abandonedUploads.uploadUrlExpiresAt());
        mapper.insert(photo);
        invalidatePhotoFilters();
        // 归属链接：项目相册/计数以 photo_project 为准。新照片 id 全新，(photo_id,project_id) 不会撞主键。
        if (projectId != null) {
            jdbc.sql("INSERT INTO photo_project (photo_id, project_id) VALUES (:photoId, :projectId)")
                    .param("photoId", photo.getId())
                    .param("projectId", projectId)
                    .update();
        }
        ObjectStorageService.SignedUrl signed = storage.presignPut(
                originalKey, command.contentType(), properties.uploadUrlTtl());
        // 顺手看一眼有没有别人留下的半成品该清了；节流且异步，不拖慢这次上传。
        abandonedUploads.nudge();
        return new UploadTicket(photo.getId(), signed.url().toString(), signed.method(),
                command.contentType(), signed.expiresAt());
    }

    public PhotoView complete(Long id, CompleteUpload command, AuthenticatedUser user) {
        PhotoEntity precheck = require(id);
        requireUploaderOrAdmin(precheck, user);
        requireUploadContext(precheck, user);
        if (precheck.getStatus() != PhotoStatus.UPLOADING) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片不处于待上传状态");
        }
        // 往选题（含其需求）里上传时，选题有预设标签就只能从预设里选；直接传图库不受限。
        List<String> tags = PhotoTags.normalize(command.tags());
        projectService.requireAllowedPhotoTags(precheck.getProjectId(), tags);
        // 远程 HEAD 校验移出数据库事务，避免对象存储抖动时长时间占用 HikariCP 连接。
        ObjectStorageService.ObjectInfo info = storage.stat(precheck.getOriginalObjectKey());
        if (info.size() <= 0 || info.size() > uploadLimits.value(UploadLimit.PHOTO_IMAGE_MAX_BYTES)) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE,
                    "图片为空或超过 " + uploadLimits.describe(UploadLimit.PHOTO_IMAGE_MAX_BYTES));
        }
        PhotoEntity updatedPhoto = inTransaction(() -> {
            PhotoEntity photo = require(id);
            requireUploaderOrAdmin(photo, user);
            requireUploadContext(photo, user);
            if (photo.getStatus() != PhotoStatus.UPLOADING) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片不处于待上传状态");
            }
            photo.setTitle(command.title());
            photo.setDescription(command.description());
            photo.setTagsJson(PhotoTags.toJson(tags));
            photo.setSize(info.size());
            photo.setStatus(PhotoStatus.PROCESSING);
            photo.setFailureReason(null);
            // 这是一次新的处理，恢复任务的重提交次数从头算（Flyway V53）。
            photo.setProcessingRecoveries(0);

            // Guard against concurrent completion: only the request that still sees
            // UPLOADING wins. Optimistic version bump/check is applied automatically by
            // the @Version OptimisticLockerInnerInterceptor (BaseEntity.version) — do NOT
            // touch version by hand here. Manually setting version and adding an explicit
            // version predicate double-applies the lock: the interceptor injects
            // `WHERE version = <manual value>` which never matches the stored row, so the
            // update silently affects 0 rows and every complete-upload 409s (H-3 regression).
            int updated = mapper.update(photo, Wrappers.<PhotoEntity>lambdaUpdate()
                    .eq(PhotoEntity::getId, id)
                    .eq(PhotoEntity::getStatus, PhotoStatus.UPLOADING));
            if (updated != 1) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片状态已变更，请刷新后重试");
            }

            events.publishEvent(new PhotoProcessingService.PhotoProcessRequested(photo.getId()));
            invalidatePhotoFilters();
            return photo;
        });
        return toView(updatedPhoto, user);
    }

    public PageResponse<PhotoView> list(int page, int pageSize, String keyword, Long projectId,
                                        Long requestId, String studentId, String photographerName,
                                        Long uploadedBy, Long campusId, PhotoStatus status,
                                        boolean includeAllStatuses, boolean favoritesOnly,
                                        boolean selectableOnly, List<String> tags,
                                        AuthenticatedUser user) {
        return list(page, pageSize, keyword, projectId, requestId, studentId, photographerName, uploadedBy,
                campusId, status, includeAllStatuses, favoritesOnly, selectableOnly, tags, List.of(), user);
    }

    /**
     * @param photographerName 拍摄者姓名的模糊匹配（包含即可）
     * @param photographers    拍摄者姓名的精确匹配，任意其一；图库「按拍摄者筛选」用的是这个，
     *                         候选来自 {@link #photographers}
     */
    public PageResponse<PhotoView> list(int page, int pageSize, String keyword, Long projectId,
                                        Long requestId, String studentId, String photographerName,
                                        Long uploadedBy, Long campusId, PhotoStatus status,
                                        boolean includeAllStatuses, boolean favoritesOnly,
                                        boolean selectableOnly, List<String> tags, List<String> photographers,
                                        AuthenticatedUser user) {
        return list(page, pageSize, keyword, projectId, requestId, studentId, photographerName, uploadedBy,
                campusId, status, includeAllStatuses, favoritesOnly, selectableOnly, tags, photographers,
                LibraryFilter.NONE, user);
    }

    /**
     * @param library 图库页额外的筛选（拍摄日期、被引与否、是否进过选题、标签任意其一），
     *                见 {@link LibraryFilter}
     */
    public PageResponse<PhotoView> list(int page, int pageSize, String keyword, Long projectId,
                                        Long requestId, String studentId, String photographerName,
                                        Long uploadedBy, Long campusId, PhotoStatus status,
                                        boolean includeAllStatuses, boolean favoritesOnly,
                                        boolean selectableOnly, List<String> tags, List<String> photographers,
                                        LibraryFilter library, AuthenticatedUser user) {
        requireListPermission(projectId, requestId, favoritesOnly, selectableOnly, user);
        if (requestId != null && user.isCampusScoped()) requestService.requireParticipantAccess(requestId, user);
        if (projectId != null) projectService.getVisible(projectId, user);
        LibraryFilter extra = library == null ? LibraryFilter.NONE : library;
        if (extra.takenFrom() != null && extra.takenTo() != null && extra.takenFrom().isAfter(extra.takenTo())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "拍摄日期的开始不能晚于结束");
        }
        List<String> normalizedTags = PhotoTags.normalize(tags);
        var query = buildListQuery(keyword, projectId, requestId, studentId, photographerName, photographers,
                uploadedBy, campusId, status, includeAllStatuses, favoritesOnly, selectableOnly, extra, user);
        if (!normalizedTags.isEmpty()) {
            Set<Long> tagMatches = photoIdsWithTags(buildListQuery(
                    keyword, projectId, requestId, studentId, photographerName, photographers, uploadedBy,
                    campusId, status, includeAllStatuses, favoritesOnly, selectableOnly, extra, user),
                    normalizedTags, extra.anyTag());
            if (tagMatches.isEmpty()) {
                return new PageResponse<>(List.of(), page, pageSize, 0, 0);
            }
            query.in(PhotoEntity::getId, tagMatches);
        }
        Page<PhotoEntity> result = mapper.selectPage(Page.of(page, pageSize), query);
        List<Long> pagePhotoIds = result.getRecords().stream().map(PhotoEntity::getId).toList();
        Set<Long> favoriteIds = pagePhotoIds.isEmpty() ? Set.of()
                : Set.copyOf(favoriteMapper.findFavoritePhotoIds(user.id(), pagePhotoIds));
        // 归属项目与被引数整页各查一次，不再逐张查（pageSize 最大 100，逐张查是 200 条额外 SQL）。
        Map<Long, List<ProjectLink>> projectLinks = projectLinks(pagePhotoIds);
        Map<Long, Long> adoptionCounts = adoptionCounts(pagePhotoIds);
        return new PageResponse<>(result.getRecords().stream()
                .map(photo -> toView(photo, favoriteIds.contains(photo.getId()),
                        projectLinks.getOrDefault(photo.getId(), List.of()),
                        adoptionCounts.getOrDefault(photo.getId(), 0L)))
                .toList(),
                result.getCurrent(), result.getSize(), result.getTotal(), result.getPages());
    }

    /**
     * 图库「按拍摄者筛选」下拉框的候选：在调用者可见的图片里出现过的拍摄者姓名，按姓名排序。
     *
     * <p>取的是图片上的拍摄者快照（{@code photographer_name}），不是上传账号：上传的人不一定是
     * 拍的人——负责人替同学传、上传链接进来的图片记在链接创建者名下，都是这样。和选题相册、
     * 分享页的拍摄者筛选是同一个口径（按姓名）。</p>
     *
     * <p>候选集合刻意与 {@link #list} 共用 {@link #buildListScope}，所以它天然遵守同一套
     * 可见范围：只看本人上传的账号只会看到自己传的图片上的拍摄者，校区范围账号看不到别校区的，
     * 非参与人也不会从这里知道某个需求有谁拍过图。下拉框里绝不能出现选了以后必然是空列表的人。</p>
     *
     * <p>候选不跟随状态筛选（{@code includeAllStatuses}）：状态是另一个维度的筛选条件，
     * 让下拉框随状态增减选项会让「切个状态人就没了」显得像 bug。</p>
     */
    public List<String> photographers(boolean favoritesOnly, AuthenticatedUser user) {
        requireListPermission(null, null, favoritesOnly, false, user);
        if (photoFilterCache != null) {
            boolean selfOnly = user.seesOnlyOwnPhotos();
            boolean campusScoped = user.isCampusScoped();
            Long userKey = (favoritesOnly || selfOnly || campusScoped) ? user.id() : null;
            Set<Long> campusKey = campusScoped ? Set.copyOf(user.scopedCampusIds()) : Set.of();
            return photoFilterCache.get(
                    new PhotographersCacheKey(favoritesOnly, selfOnly, campusScoped,
                            user.seesPhotosAcrossCampuses(), userKey, campusKey),
                    () -> queryPhotographers(favoritesOnly, user));
        }
        return queryPhotographers(favoritesOnly, user);
    }

    private List<String> queryPhotographers(boolean favoritesOnly, AuthenticatedUser user) {
        return mapper.selectList(buildListScope(null, null, null, null, null, List.of(),
                        null, null, null, true, favoritesOnly, false, LibraryFilter.NONE, user)
                        .select(PhotoEntity::getPhotographerName)
                        .groupBy(PhotoEntity::getPhotographerName))
                .stream().filter(Objects::nonNull).map(PhotoEntity::getPhotographerName)
                .filter(StringUtils::hasText).distinct()
                .sorted(Collator.getInstance(Locale.CHINA))
                .toList();
    }

    private record PhotographersCacheKey(boolean favoritesOnly, boolean selfOnly, boolean campusScoped,
                                         boolean acrossCampuses, Long userId, Set<Long> campusIds) {
    }

    /**
     * 拼出图片列表的基础查询（不包含分页与标签过滤）。标签过滤需要先在可见集合上做精确匹配，
     * 所以这里单独抽出来，让 list 和 photoIdsWithAllTags 复用同一套可见范围规则。
     */
    private LambdaQueryWrapper<PhotoEntity> buildListQuery(
            String keyword, Long projectId, Long requestId, String studentId,
            String photographerName, List<String> photographers, Long uploadedBy, Long campusId,
            PhotoStatus status, boolean includeAllStatuses, boolean favoritesOnly, boolean selectableOnly,
            LibraryFilter library, AuthenticatedUser user) {
        return buildListScope(keyword, projectId, requestId, studentId, photographerName, photographers,
                uploadedBy, campusId, status, includeAllStatuses, favoritesOnly, selectableOnly, library, user)
                // 批量上传常有同一秒入库的图片，只按 created_at 排时分页边界上的顺序不稳定，
                // 翻页会重复或漏图，详情页「上一张 / 下一张」也会跳号；用 id 兜底成全序。
                .orderByDesc(PhotoEntity::getCreatedAt)
                .orderByDesc(PhotoEntity::getId);
    }

    /**
     * 可见范围本身，不带排序。{@link #photographers} 要在这个范围上按 photographer_name 分组，
     * 而 MySQL 的 ONLY_FULL_GROUP_BY 不允许按分组之外的列排序，所以排序留给 buildListQuery 加。
     */
    private LambdaQueryWrapper<PhotoEntity> buildListScope(
            String keyword, Long projectId, Long requestId, String studentId,
            String photographerName, List<String> photographers, Long uploadedBy, Long campusId,
            PhotoStatus status, boolean includeAllStatuses, boolean favoritesOnly, boolean selectableOnly,
            LibraryFilter library, AuthenticatedUser user) {
        // selectableOnly 是好图精选选图弹窗用的：它要的是"这个账号能选用的图片"，而选图范围
        // 固定为授权校区（见 requireGallerySelectable），与权限组的图库可见范围无关。因此它
        // 既压过 SELF 的上传者过滤，也压过 GLOBAL 的跨校区放行——否则弹窗里会列出点下去必然
        // 403 的图片，或者反过来把本可选的同校区图片藏起来。
        boolean selfOnly = !selectableOnly && user.seesOnlyOwnPhotos();
        boolean campusFiltered = user.isCampusScoped()
                && (selectableOnly || !user.seesPhotosAcrossCampuses());
        // requireVisible 对校区范围账号有一条独立的规则：需求图片只对该需求的参与人可见。
        // 以前"只看本人上传"顺带满足了它（往需求里传图本来就得先接单），可见范围放宽之后
        // 不再成立，必须在列表里显式过滤，否则列表会摆出点进去必然 403 的图片。
        // 传了 requestId 时上面已经查过参与关系，不需要重复过滤。
        boolean nonParticipantRequestPhotosHidden = !selectableOnly
                && user.isCampusScoped() && requestId == null;
        Long effectiveUploader = selfOnly && (requestId == null || favoritesOnly)
                ? user.id() : uploadedBy;
        // status explicitly given -> filter by it; otherwise default to AVAILABLE unless the
        // caller opts into every status (used by the project detail gallery to match photoCount).
        PhotoStatus effectiveStatus = status != null ? status
                : includeAllStatuses ? null : PhotoStatus.AVAILABLE;
        String likeKeyword = LikeFilter.escape(keyword);
        String likePhotographer = LikeFilter.escape(photographerName);
        // 不 strip：候选是库里的原值，原样传回来才对得上。
        List<String> exactPhotographers = photographers == null ? List.of()
                : photographers.stream().filter(StringUtils::hasText).distinct().toList();
        return Wrappers.<PhotoEntity>lambdaQuery()
                .and(StringUtils.hasText(keyword), q -> q
                        .apply(LikeFilter.contains("title"), likeKeyword)
                        .or().apply(LikeFilter.contains("stored_file_name"), likeKeyword)
                        .or().apply(LikeFilter.contains("photographer_name"), likeKeyword)
                        .or().apply(LikeFilter.contains("photographer_student_id"), likeKeyword)
                        .or().apply(LikeFilter.contains("description"), likeKeyword)
                        .or().apply(LikeFilter.contains("tags_json"), likeKeyword))
                .inSql(projectId != null, PhotoEntity::getId,
                        "SELECT photo_id FROM photo_project WHERE project_id = " + projectId)
                .eq(requestId != null, PhotoEntity::getRequestId, requestId)
                .eq(StringUtils.hasText(studentId), PhotoEntity::getPhotographerStudentId, studentId)
                .apply(StringUtils.hasText(photographerName),
                        LikeFilter.contains("photographer_name"), likePhotographer)
                .in(!exactPhotographers.isEmpty(), PhotoEntity::getPhotographerName, exactPhotographers)
                .eq(effectiveUploader != null, PhotoEntity::getUploadedBy, effectiveUploader)
                .eq(!campusFiltered && campusId != null, PhotoEntity::getCampusId, campusId)
                .in(campusFiltered, PhotoEntity::getCampusId,
                        user.campusIds().isEmpty() ? List.of(-1L) : user.campusIds())
                .and(nonParticipantRequestPhotosHidden, q -> q
                        .isNull(PhotoEntity::getRequestId)
                        .or().inSql(PhotoEntity::getRequestId,
                                "SELECT request_id FROM request_participant WHERE user_id = " + user.id()))
                .inSql(favoritesOnly, PhotoEntity::getId,
                        "SELECT photo_id FROM photo_favorite WHERE user_id = " + user.id())
                .eq(effectiveStatus != null, PhotoEntity::getStatus, effectiveStatus)
                // 处理失败的照片（打回 UPLOADING 且带 failure_reason）不在图库/项目/需求列表里占格子，
                // 失败原因统一记在管理员操作日志与上传界面的实时反馈里。
                .not(effectiveStatus == null || effectiveStatus == PhotoStatus.UPLOADING, failed -> failed
                        .eq(PhotoEntity::getStatus, PhotoStatus.UPLOADING)
                        .isNotNull(PhotoEntity::getFailureReason))
                // 拍摄日期按整天算，两端都含：结束那天要取到次日零点之前。
                .ge(library.takenFrom() != null, PhotoEntity::getTakenAt,
                        library.takenFrom() == null ? null : library.takenFrom().atStartOfDay())
                .lt(library.takenTo() != null, PhotoEntity::getTakenAt,
                        library.takenTo() == null ? null : library.takenTo().plusDays(1).atStartOfDay())
                // 下面两组子查询是固定文本，不拼任何调用方传进来的值；NOT EXISTS 可直接命中 (photo_id, deleted) 索引。
                .exists(Boolean.TRUE.equals(library.adopted()),
                        "SELECT 1 FROM adoption a WHERE a.photo_id = photo.id AND a.deleted = 0")
                .notExists(Boolean.FALSE.equals(library.adopted()),
                        "SELECT 1 FROM adoption a WHERE a.photo_id = photo.id AND a.deleted = 0")
                .exists(Boolean.TRUE.equals(library.inProject()),
                        "SELECT 1 FROM photo_project pp WHERE pp.photo_id = photo.id")
                .notExists(Boolean.FALSE.equals(library.inProject()),
                        "SELECT 1 FROM photo_project pp WHERE pp.photo_id = photo.id");
    }

    /**
     * 标签是 JSON 数组（H2 里还会被再包一层 JSON 字符串），用 LIKE 拼不出"恰好包含这个标签"，
     * 所以分两步：先对每个标签用 LIKE 粗筛出 tags_json 文本里出现过它的行，再在内存里精确比对。
     * 图库是全库范围，不粗筛就会把整个可见图库的 tags_json 读进内存，且详情页翻上一张 / 下一张
     * 都会重跑一遍。
     */
    private Set<Long> photoIdsWithTags(LambdaQueryWrapper<PhotoEntity> baseQuery, List<String> tags,
                                       boolean anyTag) {
        baseQuery.select(PhotoEntity::getId, PhotoEntity::getTagsJson);
        if (!anyTag) {
            for (String tag : tags) {
                // 含引号、反斜杠或控制字符的标签在 JSON 文本里会被转义（H2 双层时还会转义两次），
                // 原文 LIKE 会漏掉它们；这类标签不粗筛，只靠下面的精确比对，结果不变。
                if (appearsVerbatimInJson(tag)) {
                    baseQuery.apply(LikeFilter.contains("tags_json"), LikeFilter.escape(tag));
                }
            }
        } else if (tags.stream().allMatch(PhotoService::appearsVerbatimInJson)) {
            // 「任意其一」的粗筛是一组 OR：只要有一个标签没法粗筛，整组就不能粗筛，否则会漏掉只带它的图。
            baseQuery.and(q -> {
                for (int i = 0; i < tags.size(); i++) {
                    if (i > 0) q.or();
                    q.apply(LikeFilter.contains("tags_json"), LikeFilter.escape(tags.get(i)));
                }
            });
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (PhotoEntity photo : mapper.selectList(baseQuery)) {
            List<String> photoTags = PhotoTags.parse(photo.getTagsJson());
            if (anyTag ? tags.stream().anyMatch(photoTags::contains) : photoTags.containsAll(tags)) {
                ids.add(photo.getId());
            }
        }
        return ids;
    }

    private static boolean appearsVerbatimInJson(String tag) {
        return tag.chars().noneMatch(ch -> ch == '"' || ch == '\\' || ch < 0x20);
    }

    public PhotoView get(Long id, AuthenticatedUser user) {
        return toView(readable(id, user), user);
    }

    private PhotoEntity readable(Long id, AuthenticatedUser user) {
        PhotoEntity photo = require(id);
        requireVisible(photo, user);
        requireViewPermission(photo, user);
        return photo;
    }

    public PhotoTechnicalInfo technicalInfo(Long id, AuthenticatedUser user) {
        PhotoEntity photo = readable(id, user);
        if ((photo.getStatus() != PhotoStatus.AVAILABLE && photo.getStatus() != PhotoStatus.ARCHIVED)
                || !StringUtils.hasText(photo.getObjectKey())) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片处理完成后可查看拍摄参数");
        }
        return technicalInfoOf(photo, true);
    }

    /** 存量文件按需补录。仅从存储读结构，绝不向调用者签发原图地址。 */
    PhotoTechnicalInfo technicalInfoOf(PhotoEntity photo, boolean cache) {
        String key = photo.getObjectKey();
        String previous = mapper.technicalJson(photo.getId(), key);
        PhotoTechnicalInfo stored = PhotoTechnicalInfo.fromJson(previous);
        if (stored != null && stored.focusAreas() != null) return stored;
        boolean still = !Boolean.TRUE.equals(photo.getAnimated()) && !AnimatedImages.GIF.equals(photo.getContentType());
        String originalKey = photo.getOriginalObjectKey();
        String sourceType = originalKey != null && originalKey.endsWith(".raw")
                ? ImageUploadPolicy.RAW : photo.getContentType();
        boolean retained = still && StringUtils.hasText(originalKey) && !key.equals(originalKey);
        if (stored != null) {
            // 升级已有的旧缓存时只补焦点，不能用成品的残缺 EXIF 覆盖最初的拍摄参数。
            List<FocusArea> areas = List.of();
            if (still) {
                try (var source = storage.open(retained ? originalKey : key)) {
                    areas = PhotoMetadataReader.read(source, retained ? sourceType : photo.getContentType()).focusAreas();
                } catch (Exception unavailable) {
                    return stored; // 依然可以查看原有参数，下一次打开时重试
                }
            }
            var upgraded = stored.withCamera(stored.capture(), areas);
            if (cache) mapper.cacheTechnicalJson(photo.getId(), key, previous, upgraded.toJson());
            return upgraded;
        }
        PhotoTechnicalInfo info;
        try (var stream = storage.open(key)) {
            info = PhotoMetadataReader.read(stream, photo.getContentType());
        } catch (Exception e) {
            log.warn("暂时无法读取成品参数：photoId={}, error={}", photo.getId(), e.getClass().getSimpleName());
            if (!cache) return PhotoTechnicalInfo.UNKNOWN;
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "暂时无法读取文件信息，请稍后重试");
        }
        // 旧成品有时仅保留 ICC。拍摄参数优先从仍在保留期内的上传文件补齐。
        if (retained && (!info.hasCameraSettings() || info.focusAreas().isEmpty())) {
            try (var original = storage.open(originalKey)) {
                var uploaded = PhotoMetadataReader.read(original, sourceType);
                info = info.withCamera(info.hasCameraSettings() ? info.capture() : uploaded.capture(),
                        uploaded.focusAreas().isEmpty() ? info.focusAreas() : uploaded.focusAreas());
            } catch (Exception ignored) {
                // 保留期结束或存储暂时不可用时，仍提供成品属性。允许下次重试补齐。
                return info;
            }
        }
        if (cache) mapper.cacheTechnicalJson(photo.getId(), key, previous, info.toJson());
        return info;
    }

    @Transactional
    public void favorite(Long id, AuthenticatedUser user) {
        PhotoEntity photo = requireFavoriteAccess(id, user);
        favoriteMapper.add(user.id(), photo.getId());
        invalidatePhotoFilters();
    }

    @Transactional
    public void unfavorite(Long id, AuthenticatedUser user) {
        PhotoEntity photo = requireFavoriteAccess(id, user);
        favoriteMapper.remove(user.id(), photo.getId());
        invalidatePhotoFilters();
    }

    @Transactional
    public PhotoView update(Long id, Metadata command, AuthenticatedUser user) {
        PhotoEntity photo = require(id);
        requireCanManageMetadata(photo, user);
        List<String> tags = PhotoTags.normalize(command.tags());
        projectService.requireAllowedPhotoTags(photo.getProjectId(), newlyAdded(photo, tags));
        var photographer = PublicPhoto.resolve(command.publicPhoto(), command.photographerContactId(),
                photo.getCampusId(), campusMemberService);
        projectService.requireAcceptsPhotographer(photo.getProjectId(), photographer.isPublic());
        requireMayBecomePublic(photo, photographer.isPublic());
        photo.setTitle(command.title());
        photo.setDescription(command.description());
        photo.setPhotographerStudentId(photographer.studentId());
        photo.setPhotographerName(photographer.name());
        photo.setTakenAt(command.takenAt());
        photo.setTagsJson(PhotoTags.toJson(tags));
        photo.setVersion(command.version());
        if (mapper.updateById(photo) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片已被其他操作修改");
        }
        invalidatePhotoAndStats();
        return toView(require(id), user);
    }

    /**
     * 批量给图片添加/删除标签，全部成功或全部回滚。
     *
     * <p>在选题相册里操作（传了 {@code projectId}）时标签不受预设限制：预设只是候选，负责人可以随手
     * 补自定义标签。不带 {@code projectId} 的图库入口，新增标签仍要满足每张图片来源选题
     * （{@code photo.project_id}，即通过需求或选题上传进来的那个选题）的预设。
     * 删除标签不受预设限制。权限与单张编辑 {@link #update} 相同，逐张校验。</p>
     */
    @Transactional
    public List<TaggedPhoto> batchTags(BatchTags command, AuthenticatedUser user) {
        List<Long> ids = command.photoIds() == null ? List.of()
                : command.photoIds().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty() || ids.size() > 200) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择 1 至 200 张图片");
        }
        List<String> add = PhotoTags.normalize(command.addTags());
        List<String> remove = PhotoTags.normalize(command.removeTags());
        if (add.isEmpty() && remove.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请至少选择一个要添加或删除的标签");
        }
        Long contextProjectId = command.projectId();
        if (contextProjectId != null) {
            if (!user.canViewProjects()) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权执行该选题操作");
            }
            projectService.getVisible(contextProjectId, user);
        }
        List<PhotoEntity> photos = requireAll(ids);
        Set<Long> participatedRequests = participatedRequestIds(photos, user);
        Set<Long> inProjectIds = contextProjectId == null ? Set.of()
                : new HashSet<>(jdbc.sql("""
                                SELECT photo_id FROM photo_project
                                WHERE project_id = :projectId AND photo_id IN (:photoIds)
                                """)
                        .param("projectId", contextProjectId)
                        .param("photoIds", ids)
                        .query(Long.class).list());
        Map<Long, Set<String>> newTagsByProject = contextProjectId == null ? new LinkedHashMap<>() : Map.of();
        for (PhotoEntity photo : photos) {
            requireCanManageMetadata(photo, user, participatedRequests);
            if (contextProjectId != null && !inProjectIds.contains(photo.getId())) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "所选图片不在该选题中，请刷新后重试");
            }
            if (contextProjectId == null && photo.getProjectId() != null && !add.isEmpty()) {
                List<String> newly = newlyAdded(photo, add);
                if (!newly.isEmpty()) {
                    newTagsByProject.computeIfAbsent(photo.getProjectId(), key -> new LinkedHashSet<>()).addAll(newly);
                }
            }
        }
        for (Map.Entry<Long, Set<String>> entry : newTagsByProject.entrySet()) {
            projectService.requireAllowedPhotoTags(entry.getKey(), List.copyOf(entry.getValue()));
        }
        List<TaggedPhoto> result = new ArrayList<>();
        for (PhotoEntity photo : photos) {
            List<String> existing = PhotoTags.parse(photo.getTagsJson());
            Set<String> merged = new LinkedHashSet<>(existing);
            remove.forEach(merged::remove);
            merged.addAll(add);
            if (merged.size() > PhotoTags.MAX_TAGS) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "图片「"
                        + Objects.requireNonNullElse(photo.getTitle(), "#" + photo.getId())
                        + "」的标签将超过 " + PhotoTags.MAX_TAGS + " 个");
            }
            List<String> next = List.copyOf(merged);
            if (next.equals(existing)) {
                result.add(new TaggedPhoto(photo.getId(), existing, photo.getVersion()));
                continue;
            }
            // 走 mapper 而不是 JdbcClient：同一事务里 MyBatis 会缓存 selectById 的结果，
            // 绕过它直接写库，之后的读取会拿到改之前的标签。只写 tags_json 一列，
            // 避免把整行旧值写回去；版本条件手写，因为实体参数为 null 时乐观锁拦截器不介入。
            int updated = mapper.update(null, Wrappers.<PhotoEntity>lambdaUpdate()
                    .set(PhotoEntity::getTagsJson, PhotoTags.toJson(next))
                    .set(PhotoEntity::getUpdatedAt, LocalDateTime.now())
                    .setSql("version = version + 1")
                    .eq(PhotoEntity::getId, photo.getId())
                    .eq(PhotoEntity::getVersion, photo.getVersion()));
            if (updated != 1) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片已被其他操作修改，请刷新后重试");
            }
            result.add(new TaggedPhoto(photo.getId(), next, photo.getVersion() + 1));
        }
        return result;
    }

    private boolean inProject(Long photoId, Long projectId) {
        return jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE photo_id=:photoId AND project_id=:projectId")
                .param("photoId", photoId)
                .param("projectId", projectId)
                .query(Long.class).single() > 0;
    }

    /** {@code tags} 中图片原本没有的那部分——预设限制只管「新加」的标签。 */
    private List<String> newlyAdded(PhotoEntity photo, List<String> tags) {
        List<String> existing = PhotoTags.parse(photo.getTagsJson());
        return tags.stream().filter(tag -> !existing.contains(tag)).toList();
    }

    @Transactional
    public PhotoView updateCampus(Long id, Long campusId, int version, AuthenticatedUser user) {
        if (!user.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅管理员可修改图片校区");
        }
        PhotoEntity photo = require(id);
        if (campusId != null) {
            campusService.get(campusId);
        }
        int updated = jdbc.sql("""
                UPDATE photo
                SET campus_id=:campusId, version=version+1, updated_at=CURRENT_TIMESTAMP
                WHERE id=:id AND version=:version AND deleted=0
                """)
                .param("campusId", campusId)
                .param("id", id)
                .param("version", version)
                .update();
        if (updated != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片已被其他操作修改");
        }
        photo.setCampusId(campusId);
        photo.setVersion(version + 1);
        invalidatePhotoAndStats();
        return toView(photo, user);
    }

    /**
     * 管理员直接改一张图片的基本信息。与 {@link #update} 不同：拍摄者是直接填的姓名/学号，
     * 不要求出自通讯录——迁移来的老图、上传链接进来的站外拍摄者本来就不在通讯录里，
     * 拍摄者记错时只有这条路能改回来。
     *
     * <p>{@code syncAdoptions} 为真且拍摄者确实变了时，把这张图未撤销的被引记录上的拍摄者快照
     * 一并改掉：成员核算、被引排行按快照算，不改的话功劳仍记在原来那个人头上。</p>
     */
    @Transactional
    public AdminEdit adminUpdate(Long id, AdminMetadata command, AuthenticatedUser user) {
        requireAdministratorForMetadata(user);
        PhotoEntity photo = require(id);
        requireMetadataEditable(photo);
        if (command.campusId() != null) campusService.get(command.campusId());
        List<String> tags = PhotoTags.normalize(command.tags());
        projectService.requireAllowedPhotoTags(photo.getProjectId(), newlyAdded(photo, tags));
        String title = requireText(command.title(), "图片标题不能为空");
        String name = requireText(command.photographerName(), "拍摄者姓名不能为空");
        String studentId = Objects.requireNonNullElse(command.photographerStudentId(), "").strip();
        if (PublicPhoto.isPublic(name)) {
            // 公共照片没有学号：手填的学号丢掉，否则同一个作者会按学号裂成几份。
            name = PublicPhoto.PHOTOGRAPHER_NAME;
            studentId = PublicPhoto.PHOTOGRAPHER_STUDENT_ID;
        }
        requireMayBecomePublic(photo, PublicPhoto.isPublic(name));
        Map<String, Object> previous = previousValues(photo);
        boolean photographerChanged = !name.equals(photo.getPhotographerName())
                || !studentId.equals(photo.getPhotographerStudentId());
        // 走 lambdaUpdate 而不是 updateById：后者跳过 null 字段，清空说明、改成「无校区」都会悄悄不生效。
        int updated = mapper.update(null, Wrappers.<PhotoEntity>lambdaUpdate()
                .set(PhotoEntity::getTitle, title)
                .set(PhotoEntity::getDescription, StringUtils.hasText(command.description())
                        ? command.description() : null)
                .set(PhotoEntity::getPhotographerName, name)
                .set(PhotoEntity::getPhotographerStudentId, studentId)
                .set(PhotoEntity::getTakenAt, command.takenAt())
                .set(PhotoEntity::getCampusId, command.campusId())
                .set(PhotoEntity::getTagsJson, PhotoTags.toJson(tags))
                .set(PhotoEntity::getUpdatedAt, LocalDateTime.now())
                .setSql("version = version + 1")
                .eq(PhotoEntity::getId, id)
                .eq(PhotoEntity::getVersion, command.version()));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片已被其他操作修改，请刷新后重试");
        }
        int adoptions = command.syncAdoptions() && photographerChanged
                ? syncAdoptionPhotographer(id, studentId, name) : 0;
        invalidatePhotoAndStats();
        return new AdminEdit(toView(require(id), user), previous, adoptions);
    }

    /**
     * 管理员批量改基本信息：只改请求里给了的那几项，其余保持原样；全部成功或全部回滚。
     * 「筛选后批量改」由前端按图库同一套筛选取回勾选，再按 200 张一批发过来。
     *
     * <p>不提供批量改拍摄时间：一批图改成同一个时刻会抹掉它们的先后顺序，几乎不会是想要的结果。</p>
     */
    @Transactional
    public BatchMetadataResult adminBatchUpdate(BatchMetadata command, AuthenticatedUser user) {
        requireAdministratorForMetadata(user);
        List<Long> ids = command.photoIds() == null ? List.of()
                : command.photoIds().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty() || ids.size() > 200) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择 1 至 200 张图片");
        }
        if (command.title() == null && command.description() == null
                && command.photographer() == null && command.campus() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请至少选择一项要修改的信息");
        }
        String title = command.title() == null ? null : requireText(command.title(), "图片标题不能为空");
        String description = command.description() == null ? null
                : StringUtils.hasText(command.description()) ? command.description() : "";
        String name = command.photographer() == null ? null
                : requireText(command.photographer().name(), "拍摄者姓名不能为空");
        String studentId = command.photographer() == null ? null
                : Objects.requireNonNullElse(command.photographer().studentId(), "").strip();
        if (PublicPhoto.isPublic(name)) {
            name = PublicPhoto.PHOTOGRAPHER_NAME;
            studentId = PublicPhoto.PHOTOGRAPHER_STUDENT_ID;
        }
        Long campusId = command.campus() == null ? null : command.campus().campusId();
        if (campusId != null) campusService.get(campusId);

        List<PhotoEntity> photos = requireAll(ids);
        photos.forEach(this::requireMetadataEditable);
        boolean toPublic = PublicPhoto.isPublic(name);
        if (toPublic) {
            List<Long> nonPublicIds = photos.stream()
                    .filter(photo -> !PublicPhoto.isPublic(photo))
                    .map(PhotoEntity::getId)
                    .toList();
            if (!nonPublicIds.isEmpty()) {
                long adoptedAny = jdbc.sql("""
                                SELECT COUNT(*) FROM adoption
                                WHERE deleted = FALSE AND photo_id IN (:photoIds)
                                """)
                        .param("photoIds", nonPublicIds)
                        .query(Long.class).single();
                if (adoptedAny > 0) {
                    throw PublicPhoto.adoptedCannotBecomePublic();
                }
            }
        }
        List<Map<String, Object>> previous = new ArrayList<>();
        int changed = 0;
        List<Long> syncAdoptionPhotoIds = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (PhotoEntity photo : photos) {
            var update = Wrappers.<PhotoEntity>lambdaUpdate();
            boolean dirty = false;
            if (title != null && !title.equals(photo.getTitle())) {
                update.set(PhotoEntity::getTitle, title);
                dirty = true;
            }
            if (description != null && !description.equals(Objects.requireNonNullElse(photo.getDescription(), ""))) {
                update.set(PhotoEntity::getDescription, description.isEmpty() ? null : description);
                dirty = true;
            }
            boolean photographerChanged = name != null && (!name.equals(photo.getPhotographerName())
                    || !studentId.equals(photo.getPhotographerStudentId()));
            if (photographerChanged) {
                update.set(PhotoEntity::getPhotographerName, name)
                        .set(PhotoEntity::getPhotographerStudentId, studentId);
                dirty = true;
            }
            if (command.campus() != null && !Objects.equals(campusId, photo.getCampusId())) {
                update.set(PhotoEntity::getCampusId, campusId);
                dirty = true;
            }
            if (!dirty) continue;
            int updated = mapper.update(null, update
                    .set(PhotoEntity::getUpdatedAt, now)
                    .setSql("version = version + 1")
                    .eq(PhotoEntity::getId, photo.getId())
                    .eq(PhotoEntity::getVersion, photo.getVersion()));
            if (updated != 1) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                        "图片「" + displayName(photo) + "」已被其他操作修改，请刷新后重试");
            }
            previous.add(previousValues(photo));
            changed++;
            if (photographerChanged && command.syncAdoptions()) {
                syncAdoptionPhotoIds.add(photo.getId());
            }
        }
        int adoptions = syncAdoptionPhotoIds.isEmpty() ? 0
                : jdbc.sql("""
                        UPDATE adoption SET photographer_student_id = :sid, photographer_name = :name
                        WHERE photo_id IN (:photoIds) AND deleted = FALSE
                          AND (photographer_student_id <> :sid OR photographer_name <> :name)
                        """)
                .param("sid", studentId)
                .param("name", name)
                .param("photoIds", syncAdoptionPhotoIds)
                .update();
        if (changed > 0 || adoptions > 0) {
            invalidatePhotoAndStats();
        }
        return new BatchMetadataResult(ids.size(), changed, adoptions, previous);
    }

    private void requireAdministratorForMetadata(AuthenticatedUser user) {
        if (!user.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅管理员可直接修改图片信息");
        }
    }

    /**
     * 上传中、处理中的图片不能改：处理流水线完成时按读到的 version 落库
     * （{@code PhotoProcessingService.completeProcessing}），这里一改版本号，那张图就处理失败了。
     */
    private void requireMetadataEditable(PhotoEntity photo) {
        if (photo.getStatus() != PhotoStatus.AVAILABLE && photo.getStatus() != PhotoStatus.ARCHIVED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "图片「" + displayName(photo) + "」还在上传或处理中，处理完成后才能修改");
        }
    }

    /**
     * 改成公共照片之前，图上不能有未撤销的被引：公共照片不计被引（{@link PublicPhoto}），
     * 留着那条记录就会让「公共照片」出现在成员核算和被引排行里。本来就是公共照片的不拦。
     */
    private void requireMayBecomePublic(PhotoEntity photo, boolean toPublic) {
        if (!toPublic || PublicPhoto.isPublic(photo)) return;
        long active = jdbc.sql("SELECT COUNT(*) FROM adoption WHERE photo_id=:photoId AND deleted=FALSE")
                .param("photoId", photo.getId()).query(Long.class).single();
        if (active > 0) throw PublicPhoto.adoptedCannotBecomePublic();
    }

    private int syncAdoptionPhotographer(Long photoId, String studentId, String name) {
        return jdbc.sql("""
                UPDATE adoption SET photographer_student_id=:sid, photographer_name=:name
                WHERE photo_id=:photoId AND deleted=FALSE
                  AND (photographer_student_id<>:sid OR photographer_name<>:name)
                """).param("sid", studentId).param("name", name).param("photoId", photoId).update();
    }

    /** 审计用：改之前的样子，事后要回退时照着它改回去。 */
    private static Map<String, Object> previousValues(PhotoEntity photo) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("id", photo.getId());
        values.put("title", photo.getTitle());
        values.put("photographerName", photo.getPhotographerName());
        values.put("photographerStudentId", photo.getPhotographerStudentId());
        values.put("takenAt", photo.getTakenAt() == null ? null : photo.getTakenAt().toString());
        values.put("campusId", photo.getCampusId());
        return values;
    }

    private static String requireText(String value, String message) {
        if (!StringUtils.hasText(value)) throw new BusinessException(ErrorCode.VALIDATION_ERROR, message);
        return value.strip();
    }

    private static String displayName(PhotoEntity photo) {
        return StringUtils.hasText(photo.getTitle()) ? photo.getTitle() : "#" + photo.getId();
    }

    public DownloadUrl download(Long id, AuthenticatedUser user) {
        PhotoEntity photo = require(id);
        if (photo.getStatus() != PhotoStatus.AVAILABLE && photo.getStatus() != PhotoStatus.ARCHIVED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片暂不可下载");
        }
        requireVisible(photo, user);
        requireDownloadPermission(photo, user);
        ObjectStorageService.SignedUrl signed = storage.presignGet(
                photo.getObjectKey(), photo.getStoredFileName(), properties.downloadUrlTtl());
        return new DownloadUrl(signed.url().toString(), signed.expiresAt(), photo.getStoredFileName());
    }

    @Transactional
    public PhotoView changeArchive(Long id, boolean archive, AuthenticatedUser user) {
        PhotoEntity photo = require(id);
        // 归档 / 恢复从 PHOTO_DELETE 里拆了出来（V62）：可撤销的归档不必和不可撤销的删除绑在一起。
        if (!user.hasPermission(PermissionCode.PHOTO_ARCHIVE)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权归档或恢复图片");
        }
        requireVisible(photo, user);
        if (user.isCampusScoped() && !photo.getUploadedBy().equals(user.id())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权归档或恢复其他成员的图库图片");
        }
        PhotoStatus expected = archive ? PhotoStatus.AVAILABLE : PhotoStatus.ARCHIVED;
        if (photo.getStatus() != expected) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片状态不允许该操作");
        }
        photo.setStatus(archive ? PhotoStatus.ARCHIVED : PhotoStatus.AVAILABLE);
        mapper.updateById(photo);
        invalidatePhotoAndStats();
        return toView(photo, user);
    }

    public void delete(Long id, AuthenticatedUser user) {
        PhotoEntity photo = inTransaction(() -> {
            PhotoEntity target = require(id);
            validateDelete(target, user);
            mapper.deleteById(target.getId());
            invalidatePhotoAndStats();
            return target;
        });
        if (photo != null) {
            deleteObjectsOf(List.of(photo));
        }
    }

    public void batchDelete(List<Long> ids, AuthenticatedUser user) {
        List<Long> uniqueIds = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
        if (uniqueIds.isEmpty()) return;
        List<PhotoEntity> photos = inTransaction(() -> {
            List<PhotoEntity> found = mapper.selectByIds(uniqueIds);
            Map<Long, PhotoEntity> byId = new HashMap<>(found.size());
            for (PhotoEntity photo : found) {
                byId.put(photo.getId(), photo);
            }
            List<PhotoEntity> ordered = new ArrayList<>(uniqueIds.size());
            for (Long id : uniqueIds) {
                PhotoEntity photo = byId.get(id);
                if (photo == null) {
                    throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在");
                }
                ordered.add(photo);
            }
            Set<Long> participatedRequests = Set.of();
            if (user.isCampusScoped()) {
                List<Long> requestIds = ordered.stream()
                        .map(PhotoEntity::getRequestId)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                if (!requestIds.isEmpty()) {
                    participatedRequests = new HashSet<>(jdbc.sql("""
                                    SELECT request_id FROM request_participant
                                    WHERE user_id = :userId AND request_id IN (:requestIds)
                                    """)
                            .param("userId", user.id())
                            .param("requestIds", requestIds)
                            .query(Long.class).list());
                }
            }
            Set<Long> adoptedPhotoIds = Set.of();
            if (!user.isAdministrator()) {
                adoptedPhotoIds = new HashSet<>(jdbc.sql("""
                                SELECT DISTINCT photo_id FROM adoption
                                WHERE deleted = 0 AND photo_id IN (:photoIds)
                                """)
                        .param("photoIds", uniqueIds)
                        .query(Long.class).list());
            }
            for (PhotoEntity photo : ordered) {
                validateDelete(photo, user, participatedRequests, adoptedPhotoIds);
            }
            mapper.deleteByIds(uniqueIds);
            invalidatePhotoAndStats();
            return ordered;
        });
        deleteObjectsOf(photos);
    }

    private void validateDelete(PhotoEntity photo, AuthenticatedUser user) {
        requireVisible(photo, user);
        boolean requestManage = photo.getRequestId() != null
                && user.hasPermission(PermissionCode.REQUEST_PHOTO_MANAGE)
                && (!user.isCampusScoped() || isParticipant(photo.getRequestId(), user.id()));
        boolean galleryDelete = user.hasPermission(PermissionCode.PHOTO_DELETE)
                && (!user.isCampusScoped() || photo.getUploadedBy().equals(user.id()));
        if (!requestManage && !galleryDelete) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权删除该图片");
        }
        if (!user.isAdministrator()) {
            long adopted = adoptionCount(photo.getId());
            if (adopted > 0) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已被采用的图片只能归档");
            }
        }
    }

    private void validateDelete(PhotoEntity photo, AuthenticatedUser user,
                                Set<Long> participatedRequests, Set<Long> adoptedPhotoIds) {
        requireVisible(photo, user);
        boolean requestManage = photo.getRequestId() != null
                && user.hasPermission(PermissionCode.REQUEST_PHOTO_MANAGE)
                && (!user.isCampusScoped() || participatedRequests.contains(photo.getRequestId()));
        boolean galleryDelete = user.hasPermission(PermissionCode.PHOTO_DELETE)
                && (!user.isCampusScoped() || photo.getUploadedBy().equals(user.id()));
        if (!requestManage && !galleryDelete) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权删除该图片");
        }
        if (!user.isAdministrator() && adoptedPhotoIds.contains(photo.getId())) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已被采用的图片只能归档");
        }
    }

    /**
     * 活动选题清理未选中图片时的删除入口（issue #94）。
     *
     * <p>刻意绕开 {@link #validateDelete}：那套规则问的是「这个账号能不能删这张图」，
     * 而清理的凭据是「选题已完成 + 操作者是选题负责人」，逐张的上传者/校区/需求参与人
     * 条件在这里既不适用也不该适用——活动选题的相册本来就是一整批别人拍的图。
     * 「已被采用的图片不能删」这条仍然成立，由
     * {@code ProjectSelectionService.cleanup} 在挑选待删图片时逐张跳过。</p>
     */
    @Transactional
    public void deleteForSelectionCleanup(PhotoEntity photo) {
        performDelete(photo);
    }

    /**
     * 上传链接的访客删除自己传的图片。
     *
     * <p>同样绕开 {@link #validateDelete}：访客没有账号，凭据是「这条链接 + 会话当前拍摄者的学号」，
     * 归属、已被采用、已加入其他选题、选题是否还开着都由
     * {@code ProjectShareUploadService.deleteOwnUploads} 在调这里之前判完。删除本身与站内同一套：
     * 软删行，再删成品图、缩略图和原图。</p>
     */
    @Transactional
    public void deleteForShareUploader(PhotoEntity photo) {
        performDelete(photo);
    }

    /**
     * 展示用的短期签名「大图」地址：指向成品图，不带 {@code Content-Disposition}，
     * 因此浏览器会内联渲染而不是当附件下载（{@link #download} 恰恰相反）。
     *
     * <p>活动选题的选片人要靠它判断清晰度和构图，所以这里不能退回预览图——
     * 480px 的 WebP 看不出虚焦。授权由调用方负责（见
     * {@code ProjectSelectionController}），这里只负责签名。</p>
     */
    public DownloadUrl fullImageUrl(PhotoEntity photo) {
        if (photo.getStatus() != PhotoStatus.AVAILABLE && photo.getStatus() != PhotoStatus.ARCHIVED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片暂不可查看");
        }
        if (!StringUtils.hasText(photo.getObjectKey())) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片还没有可用的成品图");
        }
        ObjectStorageService.SignedUrl signed = storage.presignGet(
                photo.getObjectKey(), null, properties.downloadUrlTtl());
        return new DownloadUrl(signed.url().toString(), signed.expiresAt(), photo.getStoredFileName());
    }

    /** 给同包内的编辑流程用：按 id 取图片，不存在就 404。 */
    PhotoEntity requireEntity(Long id) {
        return require(id);
    }

    /** 给同包内的编辑流程用：把实体转成对外视图。 */
    PhotoView viewOf(PhotoEntity photo, AuthenticatedUser user) {
        return toView(photo, user);
    }

    /** 上传时的格式与体积校验，编辑保存复用同一套规则。 */
    void requireSupportedImage(String fileName, String contentType, long size) {
        validateUploadFile(fileName, contentType, size);
    }

    /** 全库重复图片拦截，与单张上传 {@link #createTicket} 同一条规则；{@code exceptPhotoId} 是自己。 */
    public void requireUniqueSha256(String sha256Lower, Long exceptPhotoId) {
        PhotoEntity existing = findDuplicate(sha256Lower, exceptPhotoId);
        if (existing != null) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE,
                    "图库里已经有一张一模一样的图片（标题：" + existing.getTitle() + "）");
        }
    }

    /**
     * 查重的候选：没删的、同一个 sha256 的照片，但**处理失败的那些不算**（停在
     * {@code UPLOADING} 且带着 {@code failure_reason}）。那张图从没进过相册，把它算作
     * "已经上传过"只会让上传者换一种说法再失败一次——改好格式重新导出的文件哈希
     * 不同，碰不到这里；可同一个文件在修好处理链之后重传，就是被这条卡住的。
     * 失败行本身由 {@link FailedUploadRetentionJob} 到期收走。
     */
    private PhotoEntity findDuplicate(String sha256Lower, Long exceptPhotoId) {
        return mapper.selectOne(duplicateQuery(sha256Lower, exceptPhotoId).last("LIMIT 1"));
    }

    /** 同一条查重规则下的全部候选，新的在前；签票据时要逐条判断能不能续用。 */
    public List<PhotoEntity> findDuplicates(String sha256Lower) {
        return mapper.selectList(duplicateQuery(sha256Lower, null)
                .orderByDesc(PhotoEntity::getId).last("LIMIT 20"));
    }

    private LambdaQueryWrapper<PhotoEntity> duplicateQuery(String sha256Lower, Long exceptPhotoId) {
        return Wrappers.<PhotoEntity>lambdaQuery()
                .eq(PhotoEntity::getSha256, sha256Lower)
                .eq(PhotoEntity::getDeleted, false)
                .ne(exceptPhotoId != null, PhotoEntity::getId, exceptPhotoId)
                .not(failed -> failed
                        .eq(PhotoEntity::getStatus, PhotoStatus.UPLOADING)
                        .isNotNull(PhotoEntity::getFailureReason));
    }

    /**
     * 这张查重命中的照片是不是「同一个人在同一处签过、还没传完」的票据（issue #156）。
     *
     * <p>PUT 失败、complete 失败、关掉页面，都会留下 {@code UPLOADING} 且没有失败原因的行，
     * 要等直传地址过期再加一小时宽限才会被清理任务收走。在那之前同一个文件的每次重传
     * 都会撞上它。条件要卡死在「同一上传者 + 同一需求 + 同一选题」：换了人、换了地方，
     * 那就是另一次上传，仍按重复处理。上传链接（访客）的行不续用——它的 {@code uploaded_by}
     * 记的是链接创建者，不是这次上传的人。</p>
     */
    private static boolean isResumableTicket(PhotoEntity photo, Long requestId, Long projectId,
                                             AuthenticatedUser user) {
        return photo.getStatus() == PhotoStatus.UPLOADING
                && photo.getFailureReason() == null
                && StringUtils.hasText(photo.getOriginalObjectKey())
                && photo.getShareLinkId() == null
                && Objects.equals(photo.getUploadedBy(), user.id())
                && Objects.equals(photo.getRequestId(), requestId)
                && Objects.equals(photo.getProjectId(), projectId);
    }

    /**
     * 给没传完的票据续一张新的直传地址：同一行、同一个原图 key、同一个 photoId。
     *
     * <p>只刷新 {@code upload_url_expires_at}，不动 {@code status}、{@code failure_reason}、
     * {@code version}——version 是 complete 乐观锁的依据，这里用 JdbcClient 正是为了不经过
     * {@code @Version} 拦截器。也不再插 {@code photo_project}，那条归属在签第一张票时已经插过。
     * 签名用行上存的 {@code content_type}，不用这次请求声明的：浏览器 PUT 时带的必须与签名
     * 时一致，而 complete 和处理流程认的都是行上那一个。</p>
     *
     * <p>更新带上全部条件并检查影响行数：清理任务可能正好在这一刻收走这一行。两个清理任务
     * 删之前也会再确认到期时间没被续过，见 {@link AbandonedUploadCleanupJob}、
     * {@link MissingUploadObjectScanJob}。</p>
     */
    private UploadTicket resumeTicket(PhotoEntity pending, AuthenticatedUser user) {
        String sameRequest = pending.getRequestId() == null ? "request_id IS NULL" : "request_id = :requestId";
        String sameProject = pending.getProjectId() == null ? "project_id IS NULL" : "project_id = :projectId";
        var update = jdbc.sql("""
                        UPDATE photo SET upload_url_expires_at = :expiresAt
                        WHERE id = :id AND deleted = 0 AND status = 'UPLOADING' AND failure_reason IS NULL
                          AND original_object_key = :originalKey AND share_link_id IS NULL
                          AND uploaded_by = :userId AND sha256 = :sha256
                          AND %s AND %s
                          AND NOT EXISTS (SELECT 1 FROM photo_upload_item i WHERE i.photo_id = photo.id)
                        """.formatted(sameRequest, sameProject))
                .param("expiresAt", abandonedUploads.uploadUrlExpiresAt())
                .param("id", pending.getId())
                .param("originalKey", pending.getOriginalObjectKey())
                .param("userId", user.id())
                .param("sha256", pending.getSha256());
        if (pending.getRequestId() != null) update = update.param("requestId", pending.getRequestId());
        if (pending.getProjectId() != null) update = update.param("projectId", pending.getProjectId());
        if (update.update() != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "这张图片上一次没传完的记录刚刚发生了变化，请重新上传");
        }
        ObjectStorageService.SignedUrl signed = storage.presignPut(
                pending.getOriginalObjectKey(), pending.getContentType(), properties.uploadUrlTtl());
        abandonedUploads.nudge();
        return new UploadTicket(pending.getId(), signed.url().toString(), signed.method(),
                pending.getContentType(), signed.expiresAt());
    }

    private record ObjectRef(Long photoId, String objectType, String objectKey) {
    }

    /**
     * 在数据库事务提交、连接归还后批量清理对象存储文件（成品图、缩略图、原图）。
     * 单张直接同步删；多张走有界并发池（8 线程），避免在事务内或单线程串行阻塞几十秒。
     */
    public void deleteObjectsOf(Collection<PhotoEntity> photos) {
        if (photos == null || photos.isEmpty()) return;
        List<ObjectRef> refs = new ArrayList<>(photos.size() * 3);
        for (PhotoEntity photo : photos) {
            if (photo == null) continue;
            if (StringUtils.hasText(photo.getObjectKey())) {
                refs.add(new ObjectRef(photo.getId(), "成品图", photo.getObjectKey()));
            }
            if (StringUtils.hasText(photo.getThumbnailObjectKey())) {
                refs.add(new ObjectRef(photo.getId(), "缩略图", photo.getThumbnailObjectKey()));
            }
            if (StringUtils.hasText(photo.getOriginalObjectKey())) {
                refs.add(new ObjectRef(photo.getId(), "原图", photo.getOriginalObjectKey()));
            }
        }
        if (refs.isEmpty()) return;
        if (refs.size() <= 3) {
            refs.forEach(ref -> deleteObject(ref.photoId(), ref.objectType(), ref.objectKey()));
            return;
        }
        List<CompletableFuture<Void>> futures = refs.stream()
                .map(ref -> CompletableFuture.runAsync(
                        () -> deleteObject(ref.photoId(), ref.objectType(), ref.objectKey()),
                        STORAGE_IO_POOL))
                .toList();
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
    }

    private void performDelete(PhotoEntity photo) {
        mapper.deleteById(photo.getId());
        invalidatePhotoAndStats();
        deleteObject(photo.getId(), "成品图", photo.getObjectKey());
        deleteObject(photo.getId(), "缩略图", photo.getThumbnailObjectKey());
        deleteObject(photo.getId(), "原图", photo.getOriginalObjectKey());
    }

    private void invalidatePhotoFilters() {
        if (photoFilterCache != null) photoFilterCache.invalidateAll();
    }

    private void invalidatePhotoAndStats() {
        if (photoFilterCache != null) photoFilterCache.invalidateAll();
        if (statisticsCache != null) statisticsCache.invalidateAll();
    }

    private void deleteObject(Long photoId, String objectType, String objectKey) {
        if (!StringUtils.hasText(objectKey)) return;
        try {
            storage.delete(objectKey);
        } catch (RuntimeException exception) {
            log.warn("数据库记录已删除，但{}清理失败（photoId={}, objectKey={}），需要人工或清理任务重试",
                    objectType, photoId, objectKey, exception);
        }
    }

    /**
     * 单张上传的文件校验。公开给分享链接的上传通道复用（{@code ProjectShareUploadService}）：
     * 站外传进来的文件与站内走的是同一条流水线，允许的类型和大小上限就必须是同一份。
     */
    public void validateUploadFile(String fileName, String contentType, long size) {
        if (size <= 0 || size > uploadLimits.value(UploadLimit.PHOTO_IMAGE_MAX_BYTES)) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE,
                    "单张图片不得超过 " + uploadLimits.describe(UploadLimit.PHOTO_IMAGE_MAX_BYTES));
        }
        if (!ImageUploadPolicy.galleryFileNameMatchesContentType(fileName, contentType)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, "仅支持 JPG、PNG、GIF 和 RAW");
        }
    }

    private boolean isParticipant(Long requestId, Long userId) {
        return participantMapper.selectCount(Wrappers.<RequestParticipantEntity>lambdaQuery()
                .eq(RequestParticipantEntity::getRequestId, requestId)
                .eq(RequestParticipantEntity::getUserId, userId)) > 0;
    }

    private PhotoEntity require(Long id) {
        PhotoEntity photo = mapper.selectById(id);
        if (photo == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在");
        return photo;
    }

    private void requireUploaderOrAdmin(PhotoEntity photo, AuthenticatedUser user) {
        if (!photo.getUploadedBy().equals(user.id()) && !user.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权操作该图片");
        }
    }

    private void requireVisible(PhotoEntity photo, AuthenticatedUser user) {
        if (!user.canViewPhotoCampus(photo.getCampusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问该图片");
        }
        if (user.isCampusScoped() && photo.getRequestId() != null
                && !isParticipant(photo.getRequestId(), user.id())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅已接受需求的参与人可访问需求图片");
        }
    }

    private void requireUploadPermission(Long requestId, AuthenticatedUser user) {
        PermissionCode required = requestId == null
                ? PermissionCode.PHOTO_UPLOAD : PermissionCode.REQUEST_PHOTO_MANAGE;
        if (!user.hasPermission(required)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权上传图片");
        }
    }

    private void requireUploadContext(PhotoEntity photo, AuthenticatedUser user) {
        requireUploadPermission(photo.getRequestId(), user);
        if (photo.getRequestId() != null) {
            requestService.requireParticipantAccess(photo.getRequestId(), user);
        } else if (user.isCampusScoped() && !user.canAccessCampus(photo.getCampusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权继续处理原校区的图库上传");
        }
    }

    private Long requireGalleryUploadCampus(AuthenticatedUser user) {
        Long campusId = user.campusId();
        if (user.isCampusScoped() && (campusId == null || !user.canAccessCampus(campusId))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "校区范围账号尚未分配可用校区");
        }
        return campusId;
    }

    private void requireProjectUploadAccess(Long projectId, AuthenticatedUser user) {
        if (!user.hasPermission(PermissionCode.PROJECT_ADOPT)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权将上传图片加入项目相册");
        }
        if (projectService.getVisible(projectId, user).getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中项目可上传图片");
        }
    }

    private void requireListPermission(Long projectId, Long requestId, boolean favoritesOnly,
                                       boolean selectableOnly, AuthenticatedUser user) {
        // The favorites sidebar is a gallery capability, not a way for users with
        // only project/request access to construct a cross-context photo feed.
        if (favoritesOnly && !user.hasPermission(PermissionCode.PHOTO_VIEW)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问收藏图片列表");
        }
        // 与 requireGallerySelectable 的第一道判断保持一致：选图列表同样是图库能力。
        if (selectableOnly && !user.hasPermission(PermissionCode.PHOTO_VIEW)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问图库图片");
        }
        boolean allowed = requestId != null
                ? user.hasAnyPermission(PermissionCode.REQUEST_VIEW, PermissionCode.REQUEST_PHOTO_MANAGE)
                : projectId != null
                ? user.canViewProjects()
                : user.hasPermission(PermissionCode.PHOTO_VIEW);
        if (!allowed) throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问图片列表");
    }

    /**
     * 好图精选选图范围：必须有图库访问权限，且图片在账号的授权校区内——负责人只能选
     * 同校区的图片，无论是谁上传的。
     *
     * <p><b>这里刻意用 {@link AuthenticatedUser#canAccessCampus} 而不是
     * {@link AuthenticatedUser#canViewPhotoCampus}</b>：权限组把图库可见范围放宽到全站后，
     * 负责人能在图库里浏览别的校区的图片，但精选是按校区分章节成稿的
     * （{@code FeaturedCollectionService.addEntry} 用图片的 campusId 定章节），
     * 选到别校区的图片会把稿子写进不属于自己的章节里。图库可见范围与精选选图范围
     * 从此是两件事，不要再把它们合并回一套判断。</p>
     *
     * <p>选图弹窗的列表走 {@code GET /photos?selectableOnly=true}，那条分支必须与这里的
     * 范围一致，否则会列出点下去必然 403 的图片。</p>
     */
    public PhotoEntity requireGallerySelectable(Long id, AuthenticatedUser user) {
        if (!user.hasPermission(PermissionCode.PHOTO_VIEW)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问图库图片");
        }
        PhotoEntity photo = require(id);
        if (!user.canAccessCampus(photo.getCampusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权选用其他校区的图库图片");
        }
        return photo;
    }

    /**
     * 展示用的短期签名预览地址，照片不可展示时返回 null。
     * 与图库列表用的是同一份回退规则（见 {@link #renderableObjectKey}）。
     */
    public String previewUrl(PhotoEntity photo) {
        return previewUrl(photo, true);
    }

    /** Browse-only share links must never use a finished object in place of a pending preview. */
    public String previewUrl(PhotoEntity photo, boolean allowFinishedFallback) {
        if (photo.getStatus() != PhotoStatus.AVAILABLE && photo.getStatus() != PhotoStatus.ARCHIVED) {
            return null;
        }
        if (!allowFinishedFallback && !hasThumbnail(photo)) return null;
        String previewKey = renderableObjectKey(photo);
        if (previewKey == null) return null;
        // Previews are immutable and re-rendered on every gallery view, so this
        // is the one URL worth making cacheable: the signature is quantised to a
        // window and the response carries a matching Cache-Control.
        return storage.presignGet(previewKey, null, properties.downloadUrlTtl(),
                properties.previewCacheControl()).url().toString();
    }

    private PhotoEntity requireFavoriteAccess(Long id, AuthenticatedUser user) {
        if (!user.hasPermission(PermissionCode.PHOTO_VIEW)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权收藏图库图片");
        }
        PhotoEntity photo = require(id);
        // Match GET /photos without a project/request context exactly, including the
        // permission group's photo visibility and the campus/participation rules in
        // requireVisible. In particular, participating in a request does not make another
        // uploader's photo part of a self-only gallery.
        requireVisible(photo, user);
        if (user.seesOnlyOwnPhotos() && !photo.getUploadedBy().equals(user.id())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权收藏其他成员的图库图片");
        }
        return photo;
    }

    private void requireViewPermission(PhotoEntity photo, AuthenticatedUser user) {
        boolean requestAllowed = photo.getRequestId() != null
                && user.hasAnyPermission(PermissionCode.REQUEST_VIEW, PermissionCode.REQUEST_PHOTO_MANAGE);
        boolean projectAllowed = user.canViewProjects()
                && jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE photo_id = :photoId")
                .param("photoId", photo.getId()).query(Long.class).single() > 0;
        if (!requestAllowed && !projectAllowed && !user.hasPermission(PermissionCode.PHOTO_VIEW)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该图片");
        }
        if (user.seesOnlyOwnPhotos() && !requestAllowed && !photo.getUploadedBy().equals(user.id())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看其他成员的图库图片");
        }
    }

    private List<PhotoEntity> requireAll(List<Long> uniqueIds) {
        List<PhotoEntity> found = mapper.selectByIds(uniqueIds);
        Map<Long, PhotoEntity> byId = new HashMap<>(found.size());
        for (PhotoEntity photo : found) {
            byId.put(photo.getId(), photo);
        }
        List<PhotoEntity> ordered = new ArrayList<>(uniqueIds.size());
        for (Long id : uniqueIds) {
            PhotoEntity photo = byId.get(id);
            if (photo == null) {
                throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在");
            }
            ordered.add(photo);
        }
        return ordered;
    }

    private Set<Long> participatedRequestIds(Collection<PhotoEntity> photos, AuthenticatedUser user) {
        if (!user.isCampusScoped()) return Set.of();
        List<Long> requestIds = photos.stream()
                .map(PhotoEntity::getRequestId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (requestIds.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.sql("""
                        SELECT request_id FROM request_participant
                        WHERE user_id = :userId AND request_id IN (:requestIds)
                        """)
                .param("userId", user.id())
                .param("requestIds", requestIds)
                .query(Long.class).list());
    }

    private void requireVisible(PhotoEntity photo, AuthenticatedUser user, Set<Long> participatedRequests) {
        if (!user.canViewPhotoCampus(photo.getCampusId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问该图片");
        }
        if (user.isCampusScoped() && photo.getRequestId() != null
                && !participatedRequests.contains(photo.getRequestId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅已接受需求的参与人可访问需求图片");
        }
    }

    private void requireCanManageMetadata(PhotoEntity photo, AuthenticatedUser user) {
        requireVisible(photo, user);
        requireMetadataPermission(photo, user);
    }

    private void requireCanManageMetadata(PhotoEntity photo, AuthenticatedUser user, Set<Long> participatedRequests) {
        requireVisible(photo, user, participatedRequests);
        requireMetadataPermission(photo, user);
    }

    private void requireMetadataPermission(PhotoEntity photo, AuthenticatedUser user) {
        boolean requestManage = photo.getRequestId() != null
                && user.hasPermission(PermissionCode.REQUEST_PHOTO_MANAGE);
        boolean galleryManage = user.hasPermission(PermissionCode.PHOTO_UPLOAD)
                && (!user.isCampusScoped() || photo.getUploadedBy().equals(user.id()));
        if (!requestManage && !galleryManage && !user.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权编辑该图片");
        }
    }

    private void requireDownloadPermission(PhotoEntity photo, AuthenticatedUser user) {
        boolean requestDownload = photo.getRequestId() != null
                && user.hasPermission(PermissionCode.REQUEST_PHOTO_MANAGE);
        boolean projectDownload = user.hasPermission(PermissionCode.PROJECT_DOWNLOAD)
                && jdbc.sql("""
                        SELECT COUNT(*) FROM photo_project pp
                        WHERE pp.photo_id=:photoId
                          AND (:globalScope=TRUE OR EXISTS (
                              SELECT 1 FROM photo_request r
                              JOIN request_participant rp ON rp.request_id=r.id
                              WHERE r.project_id=pp.project_id AND r.deleted=FALSE AND rp.user_id=:userId))
                        """).param("photoId", photo.getId())
                .param("globalScope", !user.isCampusScoped()).param("userId", user.id())
                .query(Long.class).single() > 0;
        // 下载跟着图库可见范围走：看得到就下得到（仍然需要 PHOTO_DOWNLOAD）。编辑、归档、
        // 删除不在此列，它们保持"仅限本人上传"。
        boolean galleryDownload = user.hasPermission(PermissionCode.PHOTO_DOWNLOAD)
                && (!user.seesOnlyOwnPhotos() || photo.getUploadedBy().equals(user.id()));
        if (!requestDownload && !projectDownload && !galleryDownload) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权下载该图片");
        }
    }

    /** 单张图片的视图（详情、编辑、完成上传等）：与列表走同一套批量查询，只是 id 只有一个。 */
    private PhotoView toView(PhotoEntity p, AuthenticatedUser user) {
        Long id = p.getId();
        return toView(p, favoriteMapper.count(user.id(), id) > 0,
                projectLinks(List.of(id)).getOrDefault(id, List.of()),
                adoptionCount(id));
    }

    private PhotoView toView(PhotoEntity p, boolean favorited, List<ProjectLink> projects, long adoptionCount) {
        String thumbnailUrl = previewUrl(p);
        List<Long> projectIds = projects.stream().map(ProjectLink::id).toList();

        return new PhotoView(p.getId(), p.getRequestId(), p.getProjectId(), p.getTitle(), p.getDescription(),
                p.getPhotographerStudentId(), p.getPhotographerName(), p.getUploadedBy(), p.getCampusId(),
                p.getTakenAt(), PhotoTags.parse(p.getTagsJson()), p.getWidth(), p.getHeight(), p.getSize(), p.getContentType(),
                p.getStoredFileName(), thumbnailUrl, p.getThumbnailSize(), p.getStatus(), p.getFailureReason(),
                p.getCreatedAt(), p.getVersion(), adoptionCount, favorited, projectIds, projects,
                Boolean.TRUE.equals(p.getAnimated()), animationUrl(p));
    }

    /**
     * 动图的播放地址：成品图（就是原样保存的原文件）的内联签名地址。静态图返回 {@code null}。
     *
     * <p>缩略图只是静态首帧，网格悬停和详情页要放动画就得拿成品图。能看到这张图的人
     * 都能拿到它——和选片页列表里一起签出来的 {@code imageUrl} 同一个道理：签名只是一次
     * HMAC，不访问存储。注意这意味着没有「下载原图」权限的人也能拿到动图原文件。</p>
     */
    private String animationUrl(PhotoEntity p) {
        if (!Boolean.TRUE.equals(p.getAnimated())) return null;
        if (p.getStatus() != PhotoStatus.AVAILABLE && p.getStatus() != PhotoStatus.ARCHIVED) return null;
        if (!StringUtils.hasText(p.getObjectKey())) return null;
        return storage.presignGet(p.getObjectKey(), null, properties.downloadUrlTtl()).url().toString();
    }

    /**
     * 图片所在的项目相册（按 photo_id 分组，组内按项目 id 升序），已软删除的项目不算。
     * 归属以 photo_project 为准（AGENTS.md §2.5），不看 photo.project_id。
     * 没有归属的图片不会出现在返回的 Map 里。
     */
    private Map<Long, List<ProjectLink>> projectLinks(List<Long> photoIds) {
        if (photoIds.isEmpty()) return Map.of(); // IN () 是语法错误
        Map<Long, List<ProjectLink>> links = new HashMap<>();
        jdbc.sql("""
                SELECT DISTINCT pp.photo_id, pr.id, pr.title
                FROM photo_project pp
                JOIN project pr ON pr.id = pp.project_id AND pr.deleted = 0
                WHERE pp.photo_id IN (:photoIds)
                ORDER BY pp.photo_id, pr.id
                """)
                .param("photoIds", photoIds)
                .query(rs -> {
                    links.computeIfAbsent(rs.getLong("photo_id"), key -> new ArrayList<>())
                            .add(new ProjectLink(rs.getLong("id"), rs.getString("title")));
                });
        return links;
    }

    /** 未取消（deleted=0）的采用记录数，按 photo_id 分组；没有采用记录的图片不会出现在返回的 Map 里。 */
    private Map<Long, Long> adoptionCounts(List<Long> photoIds) {
        if (photoIds.isEmpty()) return Map.of(); // IN () 是语法错误
        Map<Long, Long> counts = new HashMap<>();
        jdbc.sql("""
                SELECT photo_id, COUNT(*) AS adoption_count
                FROM adoption
                WHERE photo_id IN (:photoIds) AND deleted = 0
                GROUP BY photo_id
                """)
                .param("photoIds", photoIds)
                .query(rs -> {
                    counts.put(rs.getLong("photo_id"), rs.getLong("adoption_count"));
                });
        return counts;
    }

    /**
     * Picks the object the gallery should render. A missing preview reference is
     * a normal, self-healing state: encoding can fail for one source, and the
     * reconciliation job clears references whose object is confirmed gone. In
     * both cases the finished photo itself is intact, so fall back to it instead
     * of leaving the caller with a blank tile. Falling back costs bandwidth
     * (the finished object is capped at {@code imageTargetBytes}, not thumbnail
     * sized), so the background repair pipeline still regenerates the preview.
     *
     * <p>Never falls back to {@code original_object_key}: {@code
     * OriginalCleanupJob} deletes it once the retention window passes.</p>
     */
    public String renderableObjectKey(PhotoEntity p) {
        if (hasThumbnail(p)) return p.getThumbnailObjectKey();
        return StringUtils.hasText(p.getObjectKey()) ? p.getObjectKey() : null;
    }

    public boolean hasThumbnail(PhotoEntity photo) {
        return StringUtils.hasText(photo.getThumbnailObjectKey())
                && photo.getThumbnailSize() != null && photo.getThumbnailSize() > 0;
    }

    private long adoptionCount(Long photoId) {
        return adoptionCounts(List.of(photoId)).getOrDefault(photoId, 0L);
    }

    /** @param publicPhoto 拍摄者选「公共照片」；为真时不看 {@code photographerContactId} */
    public record CreateTicket(Long requestId, Long projectId, String fileName, String contentType, long size,
                               String sha256, Long photographerContactId,
                               LocalDateTime takenAt, Boolean publicPhoto) {
        public CreateTicket(Long requestId, Long projectId, String fileName, String contentType, long size,
                            String sha256, Long photographerContactId, LocalDateTime takenAt) {
            this(requestId, projectId, fileName, contentType, size, sha256, photographerContactId, takenAt, false);
        }
    }
    public record CompleteUpload(String title, String description, List<String> tags) {}
    public record Metadata(String title, String description, Long photographerContactId,
                           LocalDateTime takenAt, List<String> tags, int version, Boolean publicPhoto) {
        public Metadata(String title, String description, Long photographerContactId,
                        LocalDateTime takenAt, List<String> tags, int version) {
            this(title, description, photographerContactId, takenAt, tags, version, false);
        }
    }
    public record BatchTags(List<Long> photoIds, List<String> addTags, List<String> removeTags,
                            Long projectId) {}
    public record TaggedPhoto(Long id, List<String> tags, Integer version) {}
    /** 管理员单张编辑：整张表单覆盖写，带版本号。拍摄者直接给姓名/学号，不经通讯录。 */
    public record AdminMetadata(String title, String description, String photographerName,
                                String photographerStudentId, LocalDateTime takenAt, Long campusId,
                                List<String> tags, int version, boolean syncAdoptions) {}
    /** {@code previous} 只进审计日志，不回给前端。 */
    public record AdminEdit(PhotoView photo, Map<String, Object> previous, int adoptionsUpdated) {}
    public record PhotographerChange(String name, String studentId) {}
    /** 包一层是为了区分「不改校区」（整个字段缺省）和「改成无校区」（{@code campusId: null}）。 */
    public record CampusChange(Long campusId) {}
    /** 管理员批量编辑：为 {@code null} 的项不改；{@code description} 传空串表示清空。 */
    public record BatchMetadata(List<Long> photoIds, String title, String description,
                                PhotographerChange photographer, CampusChange campus, boolean syncAdoptions) {}
    public record BatchMetadataResult(int photoCount, int changedCount, int adoptionsUpdated,
                                      @JsonIgnore
                                      List<Map<String, Object>> previous) {}

    /**
     * 图库页额外的筛选条件，全部可空（不限）。
     *
     * @param takenFrom 拍摄日期起（含当天）
     * @param takenTo   拍摄日期止（含当天）
     * @param adopted   {@code true} 只看被任意选题引用过的，{@code false} 只看从没被引用过的
     * @param inProject {@code true} 只看进过某个选题相册的，{@code false} 只看还没进过任何选题的
     * @param anyTag    多个标签时按「任意其一」匹配；默认 {@code false} 是「同时包含」
     */
    public record LibraryFilter(java.time.LocalDate takenFrom, java.time.LocalDate takenTo,
                                Boolean adopted, Boolean inProject, boolean anyTag) {
        public static final LibraryFilter NONE = new LibraryFilter(null, null, null, null, false);
    }
    public record UploadTicket(Long photoId, String uploadUrl, String method, String contentType,
                               java.time.Instant expiresAt) {}
    public record DownloadUrl(String downloadUrl, java.time.Instant expiresAt, String fileName) {}
    public record PhotoView(Long id, Long requestId, Long projectId, String title, String description,
                            String photographerStudentId, String photographerName, Long uploadedBy,
                            Long campusId, LocalDateTime takenAt, List<String> tags, Integer width,
                            Integer height, Long size, String contentType, String storedFileName,
                            String thumbnailUrl, Long thumbnailSize, PhotoStatus status, String failureReason,
                            LocalDateTime uploadedAt, Integer version, long adoptionCount, boolean favorited,
                            List<Long> relatedProjectIds, List<ProjectLink> relatedProjects,
                            boolean animated, String animationUrl) {}
    public record ProjectLink(Long id, String title) {}
    /** 图库上传者筛选的候选项。 */
}
