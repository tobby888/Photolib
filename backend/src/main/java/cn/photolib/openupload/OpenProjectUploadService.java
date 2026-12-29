package cn.photolib.openupload;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.permission.PermissionCode;
import cn.photolib.photo.AbandonedUploadCleanupJob;
import cn.photolib.photo.PhotoFilterCache;
import cn.photolib.photo.PhotoProcessingService;
import cn.photolib.photo.PhotoService;
import cn.photolib.photo.PhotoTags;
import cn.photolib.photo.PublicPhoto;
import cn.photolib.photo.batch.BatchStatus;
import cn.photolib.photo.batch.BatchUploadService;
import cn.photolib.photo.batch.PhotoUploadBatchEntity;
import cn.photolib.photo.batch.PhotoUploadBatchMapper;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.project.ProjectService;
import cn.photolib.project.mapper.ProjectMapper;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.project.model.ProjectType;
import cn.photolib.recruitment.RecruitmentStudentId;
import cn.photolib.share.ProjectShareService;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.storage.StorageProperties;
import cn.photolib.uploadlimit.UploadLimit;
import cn.photolib.uploadlimit.UploadLimitService;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import cn.photolib.worklog.WorklogService;
import cn.photolib.worklog.model.WorklogEntity;
import cn.photolib.worklog.model.WorklogStatus;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 开放项目上传：持有 {@link PermissionCode#PROJECT_OPEN_UPLOAD} 的成员向进行中（{@link ProjectStatus#ACTIVE}）的
 * 选题上传<b>自己</b>拍的照片或<b>公共照片</b>（{@link PublicPhoto}），并为本人拍的照片申报<b>自己</b>的工时。
 *
 * <p>几条不变量，改这个类之前先读一遍：</p>
 * <ol>
 *   <li><b>只能传自己的或公共照片，只能报自己的工时。</b> 默认拍摄者和申报人一律是当前账号：姓名取账号的显示姓名，
 *       学号取统一认证中心登记的学号（{@link IdpStudentIdDirectory}）。当请求显式传 {@code publicPhoto=true}
 *       时，拍摄者记为 {@link PublicPhoto#PHOTOGRAPHER}（不属于任何成员、不计被引、不能申报工时）。请求里没有任何
 *       「替别人传」的字段，后端也不收；看、改、继续传，都只认「上传账号是本人且（拍摄者学号是本人或公共照片）」的
 *       图片和「开批次的是本人」的批次。</li>
 *   <li><b>学号只存在统一认证中心。</b> 本人没有登记时，页面让他填一次，经 {@link #fillStudentId} 写回认证中心
 *       （认证中心只接受「还没有学号」的账号，唯一性也由它判），之后照常使用。照片和工时行上仍落一份
 *       姓名学号快照，与其他上传方式一致——统计和清算按快照归并。</li>
 *   <li><b>同时进选题相册和总库。</b> 图库就是 {@code photo} 表，相册是 {@code photo_project}：每张图都写
 *       {@code photo.project_id} 和一行 {@code photo_project}，校区按站内图库上传的规则取本人的校区。</li>
 *   <li><b>上传流水线、限额与站内完全一样。</b> 单张走预签名 PUT 到 {@code temporary/photos/}、完成时置 PROCESSING
 *       并交给 {@link PhotoProcessingService}；ZIP 走 {@link BatchUploadService} 的中立接口和同一个解包器。
 *       大小和张数上限都是 {@link UploadLimitService} 那一套。</li>
 *   <li><b>标签规则与上传链接完全一样。</b> {@link PhotoTags#uploaderTags}：预设和相册里已有的标签只是候选，
 *       可以自己造，保留标签不收；改标签时保留标签原样留着。</li>
 *   <li><b>申报工时先得在这个选题以本人身份交过图。</b> 与上传链接同一条线：没有这一条，有权限的人可以给任何进行中的
 *       选题报工时；公共照片不算本人交过图，「仅接收公共照片」的选题不接受工时申报。工时直接落成「待确认」，
 *       挂在选题上（{@code worklog.open_project_id}），填报账号就是本人。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class OpenProjectUploadService {
    private final ProjectService projectService;
    private final ProjectMapper projectMapper;
    private final ProjectShareService shareService;
    private final PhotoService photoService;
    private final PhotoMapper photoMapper;
    private final BatchUploadService batchService;
    private final PhotoUploadBatchMapper batchMapper;
    private final AbandonedUploadCleanupJob abandonedUploads;
    private final ObjectStorageService storage;
    private final StorageProperties storageProperties;
    private final ApplicationEventPublisher events;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final UploadLimitService uploadLimits;
    private final WorklogService worklogService;
    private final UserMapper userMapper;
    private final IdpStudentIdDirectory studentIds;
    private PhotoFilterCache photoFilterCache;

    @Autowired(required = false)
    void setPhotoFilterCache(PhotoFilterCache photoFilterCache) {
        this.photoFilterCache = photoFilterCache;
    }

    // ------------------------------------------------------------------ 身份与学号

    /**
     * 页面打开时的上下文：本人的姓名和学号。学号每次都重新问一次认证中心（管理员在那边改过要能看到），
     * 读不到时把原因放在 {@code studentIdProblem} 里，而不是让整页打不开。
     */
    public Me me(AuthenticatedUser user) {
        requirePermission(user);
        UserEntity account = requireAccount(user);
        String name = displayName(account);
        try {
            String studentId = studentIds.lookup(account.getIdpSub(), true).studentId();
            return new Me(name, studentId, studentId == null, null);
        } catch (BusinessException ex) {
            return new Me(name, null, false, ex.getMessage());
        }
    }

    /**
     * 本人还没有学号时补录一次：先按本站的学号格式校验，再写回统一认证中心。认证中心里已经有学号的
     * （哪怕是刚被管理员登记的）不会被覆盖，填的和已有的不一样时返回 409。
     */
    public Me fillStudentId(AuthenticatedUser user, String requested) {
        requirePermission(user);
        UserEntity account = requireAccount(user);
        String studentId = RecruitmentStudentId.normalize(requested).value();
        String stored = studentIds.fill(account.getIdpSub(), studentId);
        return new Me(displayName(account), stored, false, null);
    }

    /** 每次以本人身份写操作前解析一遍本人身份：姓名来自账号，学号来自认证中心，缺一样都不能传。 */
    private Uploader requireUploader(AuthenticatedUser user) {
        requirePermission(user);
        UserEntity account = requireAccount(user);
        String name = displayName(account);
        if (PublicPhoto.isPublic(name)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "账号的显示姓名与「" + PublicPhoto.PHOTOGRAPHER_NAME + "」相同，不能作为拍摄者，请联系管理员修改姓名");
        }
        String studentId = studentIds.lookup(account.getIdpSub(), false).studentId();
        if (!StringUtils.hasText(studentId)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "请先填写学号，再上传照片或申报工时");
        }
        return new Uploader(user.id(), name, RecruitmentStudentId.normalize(studentId).value(), false);
    }

    /** 解析本次上传的拍摄者：选了公共照片则记为 {@link PublicPhoto#PHOTOGRAPHER}，否则一律记为本人。 */
    private Uploader resolveUploadIdentity(AuthenticatedUser user, Boolean publicPhoto) {
        if (Boolean.TRUE.equals(publicPhoto)) {
            requirePermission(user);
            requireAccount(user);
            return new Uploader(user.id(), PublicPhoto.PHOTOGRAPHER_NAME, PublicPhoto.PHOTOGRAPHER_STUDENT_ID, true);
        }
        return requireUploader(user);
    }

    /** 尽力读取本人学号（用于展示本人照片列表和判断工时前置条件）；未登记或读取异常时返回 null。 */
    private String optionalOwnStudentId(AuthenticatedUser user) {
        UserEntity account = requireAccount(user);
        if (PublicPhoto.isPublic(displayName(account))) return null;
        try {
            String studentId = studentIds.lookup(account.getIdpSub(), false).studentId();
            return StringUtils.hasText(studentId) ? RecruitmentStudentId.normalize(studentId).value() : null;
        } catch (BusinessException ignored) {
            return null;
        }
    }

    private UserEntity requireAccount(AuthenticatedUser user) {
        UserEntity account = userMapper.selectById(user.id());
        if (account == null) throw new BusinessException(ErrorCode.UNAUTHORIZED, "账号不存在");
        return account;
    }

    private static String displayName(UserEntity account) {
        String name = StringUtils.hasText(account.getDisplayName()) ? account.getDisplayName().strip()
                : account.getUsername();
        return name.length() > 100 ? name.substring(0, 100) : name;
    }

    private static void requirePermission(AuthenticatedUser user) {
        if (!user.hasPermission(PermissionCode.PROJECT_OPEN_UPLOAD)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权向开放的项目上传图片和申报工时");
        }
    }

    // ------------------------------------------------------------------ 选题

    /**
     * 现在能传的选题：所有进行中的选题（含「仅收公共照片」的，这类选题只能勾选作为公共照片上传，
     * 见 {@code ProjectService.requireAcceptsPhotographer}）。不看选题可见范围——这个权限本身就是
     * 「向开放的项目上传」，列表里也只有标题、说明、类型和是否仅收公共照片。
     */
    public List<OpenProject> projects(AuthenticatedUser user) {
        requirePermission(user);
        return projectMapper.selectList(Wrappers.<ProjectEntity>lambdaQuery()
                        .eq(ProjectEntity::getStatus, ProjectStatus.ACTIVE)
                        .orderByDesc(ProjectEntity::getId)).stream()
                .map(project -> new OpenProject(project.getId(), project.getTitle(), project.getDescription(),
                        project.getType(), Boolean.TRUE.equals(project.getPublicPhotosOnly())))
                .toList();
    }

    /** 一个选题的标签候选：预设单列，相册里已有的另列（与上传链接页同一份），并附带是否仅收公共照片及本人是否已交过个人图。 */
    public ProjectTags projectTags(AuthenticatedUser user, Long projectId) {
        requirePermission(user);
        ProjectEntity project = requireActiveProject(projectId);
        boolean publicOnly = Boolean.TRUE.equals(project.getPublicPhotosOnly());
        boolean hasPersonalPhotos = false;
        if (!publicOnly) {
            String ownStudentId = optionalOwnStudentId(user);
            if (ownStudentId != null) {
                hasPersonalPhotos = countPersonalHandedInPhotos(user.id(), ownStudentId, project.getId()) > 0;
            }
        }
        return new ProjectTags(project.getId(), projectService.presetTags(project.getId()),
                shareService.existingTags(project.getId()), publicOnly, hasPersonalPhotos);
    }

    private ProjectEntity requireActiveProject(Long projectId) {
        ProjectEntity project = projectId == null ? null : projectMapper.selectById(projectId);
        if (project == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "选题不存在");
        if (project.getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "这个选题已经不再接收上传了");
        }
        return project;
    }

    /** 与站内图库上传同一条规则：照片记本人的校区；校区范围账号必须分配了可用校区。 */
    private static Long galleryCampus(AuthenticatedUser user) {
        Long campusId = user.campusId();
        if (user.isCampusScoped() && (campusId == null || !user.canAccessCampus(campusId))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "校区范围账号尚未分配可用校区");
        }
        return campusId;
    }

    // ------------------------------------------------------------------ 单张 / 多张上传

    /**
     * 签一张上传票据并占好这一行（UPLOADING）。拍摄者是本人，同时写 {@code photo.project_id} 和
     * {@code photo_project}：传完即在选题相册里，也在总库里。
     *
     * <p>撞上全库已有的同一张图时：是本人在同一选题没传完的，续签一张新地址；已经交上去的，回它现在的状态
     * （重传同一个文件不报错）；其余一律拒绝——不告诉他那张图是谁的。</p>
     */
    @Transactional
    public UploadTicket createTicket(AuthenticatedUser user, Long projectId, TicketCommand command) {
        Uploader uploader = resolveUploadIdentity(user, command.publicPhoto());
        photoService.validateUploadFile(command.fileName(), command.contentType(), command.size());
        return issueTicket(command, requireActiveProject(projectId), user, uploader, false);
    }

    /** 相机只带文件名，上传身份和格式一律由主站决定。 */
    @Transactional
    public UploadTicket createCameraTicket(AuthenticatedUser user, Long projectId, String fileName, long size,
                                           String sha256, LocalDateTime takenAt) {
        requirePermission(user);
        ProjectEntity project = requireActiveProject(projectId);
        boolean publicOnly = Boolean.TRUE.equals(project.getPublicPhotosOnly());
        String type = ImageUploadPolicy.galleryContentTypeFromFileName(fileName);
        photoService.validateUploadFile(fileName, type, size);
        // 服务器所在时区可能不同于摄影师。使用主站业务时钟判断，忽略相机误设的未来时间。
        LocalDateTime now = LocalDateTime.now(clock);
        TicketCommand command = new TicketCommand(fileName, type, size, sha256,
                takenAt == null || takenAt.isAfter(now) ? now : takenAt, publicOnly);
        return issueTicket(command, project, user, resolveUploadIdentity(user, publicOnly), true);
    }

    private UploadTicket issueTicket(TicketCommand command, ProjectEntity project, AuthenticatedUser user,
                                     Uploader uploader, boolean camera) {
        projectService.requireAcceptsPhotographer(project.getId(), uploader.isPublic());
        Long campusId = galleryCampus(user);
        if (!StringUtils.hasText(command.sha256()) || !command.sha256().matches("(?i)[0-9a-f]{64}")) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "缺少图片校验值");
        }
        String sha256Lower = command.sha256().toLowerCase(Locale.ROOT);
        List<PhotoEntity> duplicates = photoService.findDuplicates(sha256Lower);
        if (!duplicates.isEmpty()) {
            PhotoEntity existing = duplicates.getFirst();
            if (duplicates.size() == 1 && isOwn(existing, uploader) && project.getId().equals(existing.getProjectId())) {
                if (existing.getStatus() == PhotoStatus.UPLOADING && StringUtils.hasText(existing.getOriginalObjectKey())
                        && camera == existing.hasCameraSource()) {
                    return renewTicket(existing, uploader);
                }
                if (existing.getStatus() == PhotoStatus.PROCESSING || existing.getStatus() == PhotoStatus.AVAILABLE
                        || existing.getStatus() == PhotoStatus.ARCHIVED) {
                    return new UploadTicket(existing.getId(), null, null, existing.getContentType(), null,
                            existing.getStatus());
                }
            }
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "图库里已经有一张一模一样的图片");
        }

        String extension = ImageUploadPolicy.extension(command.contentType());
        String id = UUID.randomUUID().toString();
        PhotoEntity photo = new PhotoEntity();
        photo.setProjectId(project.getId());
        photo.setPhotographerStudentId(uploader.studentId());
        photo.setPhotographerName(uploader.name());
        photo.setUploadedBy(uploader.userId());
        photo.setCampusId(campusId);
        photo.setTakenAt(command.takenAt() == null ? LocalDateTime.now(clock) : command.takenAt());
        photo.setSize(command.size());
        photo.setContentType(command.contentType());
        photo.setObjectKey("photos/" + LocalDateTime.now(clock).getYear() + "/" + id
                + ImageUploadPolicy.extension(ImageUploadPolicy.finishedType(command.contentType())));
        photo.setOriginalObjectKey((camera ? PhotoEntity.CAMERA_SOURCE_PREFIX : "temporary/photos/") + id + extension);
        if (camera) photo.setTitle(trimmedOrNull(ImageUploadPolicy.safeDisplayFileName(command.fileName()), 200));
        photo.setSha256(sha256Lower);
        photo.setStatus(PhotoStatus.UPLOADING);
        photo.setUploadUrlExpiresAt(abandonedUploads.uploadUrlExpiresAt());
        photoMapper.insert(photo);
        if (photoFilterCache != null) photoFilterCache.invalidateAll();
        jdbc.sql("INSERT INTO photo_project (photo_id, project_id) VALUES (:photoId, :projectId)")
                .param("photoId", photo.getId())
                .param("projectId", project.getId())
                .update();
        return signTicket(photo);
    }

    private UploadTicket renewTicket(PhotoEntity pending, Uploader uploader) {
        int updated = jdbc.sql("""
                        UPDATE photo SET upload_url_expires_at = :expiresAt
                        WHERE id = :id AND deleted = 0 AND status = 'UPLOADING' AND failure_reason IS NULL
                          AND uploaded_by = :userId AND original_object_key = :originalKey
                        """).param("expiresAt", abandonedUploads.uploadUrlExpiresAt())
                .param("id", pending.getId()).param("userId", uploader.userId())
                .param("originalKey", pending.getOriginalObjectKey()).update();
        if (updated != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "这张图片上一次没传完的记录刚刚发生了变化，请重新上传");
        }
        return signTicket(pending);
    }

    private UploadTicket signTicket(PhotoEntity photo) {
        ObjectStorageService.SignedUrl signed = storage.presignPut(
                photo.getOriginalObjectKey(), photo.getContentType(), storageProperties.uploadUrlTtl());
        abandonedUploads.nudge();
        return new UploadTicket(photo.getId(), signed.url().toString(), signed.method(), photo.getContentType(),
                signed.expiresAt(), PhotoStatus.UPLOADING);
    }

    /** 字节 PUT 完之后：确认对象真的在、写标题说明标签、置 PROCESSING、交给压缩管线。 */
    @Transactional
    public UploadedPhoto complete(AuthenticatedUser user, Long photoId, CompleteCommand command) {
        PhotoEntity photo = requireOwnPhoto(user, photoId);
        return completeUpload(photo, command);
    }

    @Transactional
    public UploadedPhoto completeCameraUpload(AuthenticatedUser user, Long photoId) {
        PhotoEntity photo = requireOwnPhoto(user, photoId);
        if (!photo.hasCameraSource()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "没有对应的相机上传票据");
        }
        if (photo.getStatus() != PhotoStatus.UPLOADING || StringUtils.hasText(photo.getFailureReason())) {
            // complete 的回包丢失后可以安全重试，不能再次触发处理。
            return new UploadedPhoto(photoId, photo.getTitle(), photo.getStatus(), photo.getFailureReason());
        }
        return completeUpload(photo, new CompleteCommand(photo.getTitle(), null, List.of()));
    }

    private UploadedPhoto completeUpload(PhotoEntity photo, CompleteCommand command) {
        Long photoId = photo.getId();
        requireActiveProject(photo.getProjectId());
        projectService.requireAcceptsPhotographer(photo.getProjectId(), PublicPhoto.isPublic(photo));
        if (photo.getStatus() != PhotoStatus.UPLOADING) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "这张图片已经提交过了");
        }
        List<String> tags = PhotoTags.uploaderTags(command.tags());
        ObjectStorageService.ObjectInfo info = storage.stat(photo.getOriginalObjectKey());
        if (info.size() <= 0 || info.size() > uploadLimits.value(UploadLimit.PHOTO_IMAGE_MAX_BYTES)) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE,
                    "图片为空或超过 " + uploadLimits.describe(UploadLimit.PHOTO_IMAGE_MAX_BYTES));
        }
        photo.setTitle(trimmedOrNull(command.title(), 200));
        photo.setDescription(trimmedOrNull(command.description(), 500));
        photo.setTagsJson(PhotoTags.toJson(tags));
        photo.setStatus(PhotoStatus.PROCESSING);
        photo.setFailureReason(null);
        photo.setProcessingRecoveries(0);
        // version 由乐观锁拦截器处理，不要手动设置（见 PhotoService.complete）。
        int updated = photoMapper.update(photo, Wrappers.<PhotoEntity>lambdaUpdate()
                .eq(PhotoEntity::getId, photoId)
                .eq(PhotoEntity::getStatus, PhotoStatus.UPLOADING));
        if (updated != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "这张图片已经提交过了");
        }
        if (photo.hasCameraSource()) {
            // 与 PROCESSING 同事务提交。通知只负责唤醒，主站重启后仍能按编号从对象存储拉取原件。
            if (photoMapper.enqueueFtpPhoto(photoId) != 1) {
                throw new IllegalStateException("相机照片入队失败");
            }
            events.publishEvent(new PhotoProcessingService.FtpPhotosReady());
        } else {
            events.publishEvent(new PhotoProcessingService.PhotoProcessRequested(photoId));
        }
        return new UploadedPhoto(photo.getId(), photo.getTitle(), PhotoStatus.PROCESSING, null);
    }

    /** 本人刚传的那张处理完了没有；压缩失败会打回 UPLOADING 并带上原因。 */
    public UploadedPhoto status(AuthenticatedUser user, Long photoId) {
        PhotoEntity photo = requireOwnPhoto(user, photoId);
        return new UploadedPhoto(photo.getId(), photo.getTitle(), photo.getStatus(), photo.getFailureReason());
    }

    /**
     * 给本人在选题里的一张图改标签。规则与上传链接的「改标签」相同：只在 AVAILABLE 时可改（处理中途改会让
     * 压缩管线提交成品时的版本比对失败），保留标签原样留着，其余以提交的为准；选题结束后不再改。
     */
    @Transactional
    public TaggedPhoto updateTags(AuthenticatedUser user, Long photoId, List<String> requested) {
        PhotoEntity photo = requireOwnPhoto(user, photoId);
        requireActiveProject(photo.getProjectId());
        if (photo.getStatus() != PhotoStatus.AVAILABLE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    photo.getStatus() == PhotoStatus.PROCESSING
                            ? "这张图片还在处理中，处理完再打标签" : "这张图片没有进入图库，不能打标签");
        }
        List<String> chosen = PhotoTags.uploaderTags(requested);
        List<String> existing = PhotoTags.parse(photo.getTagsJson());
        Set<String> merged = new LinkedHashSet<>();
        existing.stream().filter(PhotoTags::isReserved).forEach(merged::add);
        merged.addAll(chosen);
        if (merged.size() > PhotoTags.MAX_TAGS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "这张图片的标签将超过 " + PhotoTags.MAX_TAGS + " 个");
        }
        List<String> next = List.copyOf(merged);
        if (!next.equals(existing)) {
            int updated = photoMapper.update(null, Wrappers.<PhotoEntity>lambdaUpdate()
                    .set(PhotoEntity::getTagsJson, PhotoTags.toJson(next))
                    .set(PhotoEntity::getUpdatedAt, LocalDateTime.now(clock))
                    .setSql("version = version + 1")
                    .eq(PhotoEntity::getId, photo.getId())
                    .eq(PhotoEntity::getVersion, photo.getVersion())
                    .eq(PhotoEntity::getStatus, PhotoStatus.AVAILABLE));
            if (updated != 1) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片已被其他操作修改，请刷新后重试");
            }
        }
        return new TaggedPhoto(photo.getId(), visibleTags(next));
    }

    /**
     * 本人在这个选题里传的图（上传账号是本人，且拍摄者是本人学号或作为公共照片上传），新的在前。处理中的也列出来，
     * 只有处理完的带缩略图。别人传的、本人替别人传的（站内上传可以选通讯录里的拍摄者）都不在这里。
     */
    public PageResponse<OwnPhoto> ownPhotos(AuthenticatedUser user, Long projectId, int page, int pageSize) {
        requirePermission(user);
        String ownStudentId = optionalOwnStudentId(user);
        var query = Wrappers.<PhotoEntity>lambdaQuery()
                .eq(PhotoEntity::getProjectId, projectId)
                .eq(PhotoEntity::getUploadedBy, user.id())
                .isNull(PhotoEntity::getShareLinkId)
                .in(PhotoEntity::getStatus, PhotoStatus.PROCESSING, PhotoStatus.AVAILABLE);
        if (ownStudentId != null) {
            query.and(q -> q
                    .and(pub -> pub.eq(PhotoEntity::getPhotographerName, PublicPhoto.PHOTOGRAPHER_NAME)
                            .eq(PhotoEntity::getPhotographerStudentId, PublicPhoto.PHOTOGRAPHER_STUDENT_ID))
                    .or()
                    .eq(PhotoEntity::getPhotographerStudentId, ownStudentId));
        } else {
            query.eq(PhotoEntity::getPhotographerName, PublicPhoto.PHOTOGRAPHER_NAME)
                    .eq(PhotoEntity::getPhotographerStudentId, PublicPhoto.PHOTOGRAPHER_STUDENT_ID);
        }
        long total = photoMapper.selectCount(query);
        long totalPages = (total + pageSize - 1) / pageSize;
        List<OwnPhoto> items = photoMapper.selectList(query
                        .orderByDesc(PhotoEntity::getCreatedAt).orderByDesc(PhotoEntity::getId)
                        .last("LIMIT " + pageSize + " OFFSET " + (long) (page - 1) * pageSize)).stream()
                .map(photo -> new OwnPhoto(photo.getId(), photo.getTitle(),
                        photo.getStatus() == PhotoStatus.AVAILABLE ? photoService.previewUrl(photo) : null,
                        photo.getStatus(), photo.getTakenAt(), photo.getCreatedAt(),
                        visibleTags(PhotoTags.parse(photo.getTagsJson())),
                        PublicPhoto.isPublic(photo)))
                .toList();
        return new PageResponse<>(items, page, pageSize, total, totalPages);
    }

    // ------------------------------------------------------------------ ZIP

    /** 签一个 ZIP 批次：限额、解包与站内批量上传同一套；批次标记为开放项目上传，开批次的就是本人。 */
    @Transactional
    public BatchUploadService.BatchTicket createZipTicket(AuthenticatedUser user, Long projectId, ZipCommand command) {
        Uploader uploader = resolveUploadIdentity(user, command.publicPhoto());
        ProjectEntity project = requireActiveProject(projectId);
        projectService.requireAcceptsPhotographer(project.getId(), uploader.isPublic());
        galleryCampus(user);
        if (!StringUtils.hasText(command.archiveFileName())
                || !command.archiveFileName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, "请选择 .zip 压缩包");
        }
        return batchService.createZipBatch(new BatchUploadService.ZipBatch(null, project.getId(), user.id(), null,
                command.archiveFileName(), command.archiveSize(), true));
    }

    @Transactional
    public OwnBatch completeZip(AuthenticatedUser user, String batchId) {
        requirePermission(user);
        requireAccount(user);
        PhotoUploadBatchEntity batch = requireOwnBatch(user, batchId);
        requireActiveProject(batch.getProjectId());
        return view(batchService.completeZipBatch(batchId).batch());
    }

    public OwnBatch batchStatus(AuthenticatedUser user, String batchId) {
        requirePermission(user);
        return view(requireOwnBatch(user, batchId));
    }

    /**
     * 解包完成后把整包落成照片：拍摄者是本人或公共照片，标题取包内原文件名；标签可以整包共用，也可以按压缩包文件夹
     * 逐张给（{@code itemTags} 整份替换整包那一份），都按 {@link PhotoTags#uploaderTags} 校验。
     */
    @Transactional
    public OwnBatch finishZip(AuthenticatedUser user, String batchId, LocalDateTime takenAt,
                              List<String> requestedTags, Map<Long, List<String>> requestedItemTags) {
        return finishZip(user, batchId, takenAt, requestedTags, requestedItemTags, false);
    }

    @Transactional
    public OwnBatch finishZip(AuthenticatedUser user, String batchId, LocalDateTime takenAt,
                              List<String> requestedTags, Map<Long, List<String>> requestedItemTags,
                              Boolean publicPhoto) {
        Uploader uploader = resolveUploadIdentity(user, publicPhoto);
        PhotoUploadBatchEntity batch = requireOwnBatch(user, batchId);
        requireActiveProject(batch.getProjectId());
        projectService.requireAcceptsPhotographer(batch.getProjectId(), uploader.isPublic());
        Long campusId = galleryCampus(user);
        List<String> tags = PhotoTags.uploaderTags(requestedTags);
        Map<Long, List<String>> itemTags = new HashMap<>();
        if (requestedItemTags != null) {
            requestedItemTags.forEach((itemId, value) -> itemTags.put(itemId, PhotoTags.uploaderTags(value)));
        }
        PhotoUploadBatchEntity updated = batchService.finishAllWithSnapshot(batchId,
                new BatchUploadService.PhotoSnapshot(uploader.studentId(), uploader.name(), campusId,
                        uploader.userId(), null, takenAt == null ? LocalDateTime.now(clock) : takenAt, null,
                        tags, itemTags));
        return view(updated);
    }

    /** 批次必须是本人在开放项目上传页开的；站内批量上传开的批次不在这里继续，反之亦然。 */
    private PhotoUploadBatchEntity requireOwnBatch(AuthenticatedUser user, String batchId) {
        PhotoUploadBatchEntity batch = batchId == null ? null : batchMapper.selectById(batchId);
        if (batch == null || !Boolean.TRUE.equals(batch.getOpenProjectUpload())
                || !user.id().equals(batch.getCreatedBy())) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "上传批次不存在");
        }
        return batch;
    }

    private OwnBatch view(PhotoUploadBatchEntity batch) {
        List<OwnBatchItem> items = batch.getStatus() != BatchStatus.WAITING_METADATA ? List.of()
                : batchService.waitingNames(batch.getId()).stream()
                        .map(item -> new OwnBatchItem(item.id(), item.originalFileName(), item.folderPath()))
                        .toList();
        return new OwnBatch(batch.getId(), batch.getStatus(),
                batch.getTotalCount() == null ? 0 : batch.getTotalCount(),
                batch.getSuccessCount() == null ? 0 : batch.getSuccessCount(),
                batch.getFailureCount() == null ? 0 : batch.getFailureCount(),
                batch.getFailureReason(), items);
    }

    // ------------------------------------------------------------------ 工时

    /** 申报本人在这个选题的工时：姓名学号是本人的，先得在这个选题以本人身份交过图，落成「待确认」。 */
    @Transactional
    public OwnWorklog declareWorklog(AuthenticatedUser user, Long projectId, WorklogDeclaration declaration) {
        Uploader uploader = requireUploader(user);
        ProjectEntity project = requireActiveProject(projectId);
        projectService.requireAcceptsPhotographer(project.getId(), false);
        requireHandedInPhotos(uploader, project.getId());
        return view(worklogService.createForOpenProject(new WorklogService.OpenProjectWorklog(
                project.getId(), uploader.userId(), uploader.name(), uploader.studentId(),
                declaration.workDate(), declaration.shootingMinutes(), declaration.retouchingMinutes(),
                declaration.remark())));
    }

    /** 本人在开放项目上传页申报过的工时和审核结果（可按选题收窄）。 */
    public List<OwnWorklog> worklogs(AuthenticatedUser user, Long projectId) {
        requirePermission(user);
        return worklogService.listForOpenProject(user.id(), projectId).stream().map(this::view).toList();
    }

    /**
     * 本人在这个选题交过图：至少一张由本人上传、记在本人学号下（不含公共照片）、已经交给压缩管线（不再是 UPLOADING）的图。
     * 不看 {@code deleted}：图片事后被选片清理掉，不该让已经干完的活报不了工时。
     */
    private void requireHandedInPhotos(Uploader uploader, Long projectId) {
        long handedIn = countPersonalHandedInPhotos(uploader.userId(), uploader.studentId(), projectId);
        if (handedIn == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "请先在这个选题上传自己的照片，传完之后再申报工时（公共照片不计入工时）");
        }
    }

    private long countPersonalHandedInPhotos(Long userId, String studentId, Long projectId) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM photo
                        WHERE project_id = :projectId AND uploaded_by = :userId
                          AND photographer_student_id = :studentId AND photographer_name <> :publicName
                          AND status <> 'UPLOADING'
                        """).param("projectId", projectId).param("userId", userId)
                .param("studentId", studentId).param("publicName", PublicPhoto.PHOTOGRAPHER_NAME)
                .query(Long.class).single();
    }

    private OwnWorklog view(WorklogEntity worklog) {
        return new OwnWorklog(worklog.getId(), worklog.getOpenProjectId(), worklog.getProjectTitle(),
                worklog.getMemberName(), worklog.getMemberStudentId(), worklog.getWorkDate(),
                worklog.getShootingMinutes(), worklog.getRetouchingMinutes(), worklog.getRemark(),
                worklog.getStatus(), worklog.getRejectReason(), worklog.getCreatedAt());
    }

    // ------------------------------------------------------------------ 共用

    /** 「同一拍摄者身份的图」：本人账号上传、拍摄者学号与公共状态一致、不是从上传链接进来的。 */
    private static boolean isOwn(PhotoEntity photo, Uploader uploader) {
        return uploader.userId().equals(photo.getUploadedBy())
                && uploader.studentId().equals(photo.getPhotographerStudentId())
                && uploader.isPublic() == PublicPhoto.isPublic(photo)
                && photo.getShareLinkId() == null;
    }

    private PhotoEntity requireOwnPhoto(AuthenticatedUser user, Long photoId) {
        requirePermission(user);
        PhotoEntity photo = photoId == null ? null : photoMapper.selectById(photoId);
        if (photo == null || photo.getProjectId() == null
                || !user.id().equals(photo.getUploadedBy())
                || photo.getShareLinkId() != null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在或不是你上传的");
        }
        if (PublicPhoto.isPublic(photo)) {
            requireAccount(user);
            return photo;
        }
        Uploader uploader = requireUploader(user);
        if (!uploader.studentId().equals(photo.getPhotographerStudentId())) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在或不是你上传的");
        }
        return photo;
    }

    private static List<String> visibleTags(List<String> tags) {
        return tags.stream().filter(tag -> !PhotoTags.isReserved(tag)).toList();
    }

    private static String trimmedOrNull(String value, int maxLength) {
        if (!StringUtils.hasText(value)) return null;
        String trimmed = value.trim();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }

    private record Uploader(Long userId, String name, String studentId, boolean isPublic) {
    }

    /**
     * @param needsStudentId   认证中心里还没有学号，页面要先让本人填
     * @param studentIdProblem 读不到学号的原因（认证中心连不上、没给 PhotoLib 开放学号、账号没关联等）
     */
    public record Me(String displayName, String studentId, boolean needsStudentId, String studentIdProblem) {
    }

    public record OpenProject(Long id, String title, String description, ProjectType type, boolean publicPhotosOnly) {
        public OpenProject(Long id, String title, String description, ProjectType type) {
            this(id, title, description, type, false);
        }
    }

    public record ProjectTags(Long projectId, List<String> presetTags, List<String> existingTags,
                              boolean publicPhotosOnly, boolean hasPersonalPhotos) {
        public ProjectTags(Long projectId, List<String> presetTags, List<String> existingTags) {
            this(projectId, presetTags, existingTags, false, false);
        }
    }

    public record TicketCommand(String fileName, String contentType, long size, String sha256,
                                LocalDateTime takenAt, Boolean publicPhoto) {
        public TicketCommand(String fileName, String contentType, long size, String sha256, LocalDateTime takenAt) {
            this(fileName, contentType, size, sha256, takenAt, false);
        }
    }

    public record CompleteCommand(String title, String description, List<String> tags) {
    }

    public record UploadTicket(Long photoId, String uploadUrl, String method, String contentType,
                               Instant expiresAt, PhotoStatus status) {
    }

    public record UploadedPhoto(Long photoId, String title, PhotoStatus status, String failureReason) {
    }

    public record TaggedPhoto(Long photoId, List<String> tags) {
    }

    public record OwnPhoto(Long id, String title, String thumbnailUrl, PhotoStatus status,
                           LocalDateTime takenAt, LocalDateTime createdAt, List<String> tags, boolean publicPhoto) {
        public OwnPhoto(Long id, String title, String thumbnailUrl, PhotoStatus status,
                        LocalDateTime takenAt, LocalDateTime createdAt, List<String> tags) {
            this(id, title, thumbnailUrl, status, takenAt, createdAt, tags, false);
        }
    }

    public record ZipCommand(String archiveFileName, Long archiveSize, Boolean publicPhoto) {
        public ZipCommand(String archiveFileName, Long archiveSize) {
            this(archiveFileName, archiveSize, false);
        }
    }

    public record OwnBatch(String batchId, BatchStatus status, int totalCount, int successCount,
                           int failureCount, String failureReason, List<OwnBatchItem> items) {
    }

    public record OwnBatchItem(Long itemId, String originalFileName, String folderPath) {
    }

    public record WorklogDeclaration(LocalDate workDate, int shootingMinutes, int retouchingMinutes, String remark) {
    }

    public record OwnWorklog(Long id, Long projectId, String projectTitle, String memberName, String memberStudentId,
                             LocalDate workDate, int shootingMinutes, int retouchingMinutes, String remark,
                             WorklogStatus status, String rejectReason, LocalDateTime createdAt) {
    }
}
