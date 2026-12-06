package cn.photolib.openupload;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.permission.PermissionCode;
import cn.photolib.photo.AbandonedUploadCleanupJob;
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
 * 选题上传<b>自己</b>拍的照片，并申报<b>自己</b>的工时。
 *
 * <p>几条不变量，改这个类之前先读一遍：</p>
 * <ol>
 *   <li><b>只能传自己的、只能报自己的。</b> 拍摄者和申报人一律是当前账号：姓名取账号的显示姓名，学号取
 *       统一认证中心登记的学号（{@link IdpStudentIdDirectory}）。请求里没有任何「替谁传」的字段，后端也不收；
 *       每一次签票据、提交、改标签、整理批次、申报工时都重新解析一遍本人身份。看、改、继续传，都只认
 *       「上传账号是本人 + 拍摄者学号是本人」的图片和「开批次的是本人」的批次。</li>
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
 *   <li><b>申报工时先得在这个选题交过图。</b> 与上传链接同一条线：没有这一条，有权限的人可以给任何进行中的
 *       选题报工时。工时直接落成「待确认」，挂在选题上（{@code worklog.open_project_id}），填报账号就是本人。</li>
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

    /** 每次写操作前解析一遍本人身份：姓名来自账号，学号来自认证中心，缺一样都不能传。 */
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
        return new Uploader(user.id(), name, RecruitmentStudentId.normalize(studentId).value());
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
     * 现在能传的选题：进行中、且不是「仅收公共照片」的（这里传的都记在本人名下，见
     * {@code ProjectService.requireAcceptsPhotographer}）。不看选题可见范围——这个权限本身就是「向开放的项目上传」，
     * 列表里也只有标题、说明和类型。
     */
    public List<OpenProject> projects(AuthenticatedUser user) {
        requirePermission(user);
        return projectMapper.selectList(Wrappers.<ProjectEntity>lambdaQuery()
                        .eq(ProjectEntity::getStatus, ProjectStatus.ACTIVE)
                        .orderByDesc(ProjectEntity::getId)).stream()
                .filter(project -> !Boolean.TRUE.equals(project.getPublicPhotosOnly()))
                .map(project -> new OpenProject(project.getId(), project.getTitle(), project.getDescription(),
                        project.getType()))
                .toList();
    }

    /** 一个选题的标签候选：预设单列，相册里已有的另列（与上传链接页同一份）。 */
    public ProjectTags projectTags(AuthenticatedUser user, Long projectId) {
        requirePermission(user);
        ProjectEntity project = requireOpenProject(projectId);
        return new ProjectTags(project.getId(), projectService.presetTags(project.getId()),
                shareService.existingTags(project.getId()));
    }

    private ProjectEntity requireOpenProject(Long projectId) {
        ProjectEntity project = projectId == null ? null : projectMapper.selectById(projectId);
        if (project == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "选题不存在");
        if (project.getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "这个选题已经不再接收上传了");
        }
        projectService.requireAcceptsPhotographer(project.getId(), false);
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
        Uploader uploader = requireUploader(user);
        photoService.validateUploadFile(command.fileName(), command.contentType(), command.size());
        ProjectEntity project = requireOpenProject(projectId);
        Long campusId = galleryCampus(user);
        if (!StringUtils.hasText(command.sha256()) || !command.sha256().matches("(?i)[0-9a-f]{64}")) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "缺少图片校验值");
        }
        String sha256Lower = command.sha256().toLowerCase(Locale.ROOT);
        List<PhotoEntity> duplicates = photoService.findDuplicates(sha256Lower);
        if (!duplicates.isEmpty()) {
            PhotoEntity existing = duplicates.getFirst();
            if (duplicates.size() == 1 && isOwn(existing, uploader) && project.getId().equals(existing.getProjectId())) {
                if (existing.getStatus() == PhotoStatus.UPLOADING && StringUtils.hasText(existing.getOriginalObjectKey())) {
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

        String extension = ImageUploadPolicy.extension(command.contentType()).substring(1);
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
        photo.setObjectKey("photos/" + LocalDateTime.now(clock).getYear() + "/" + id + "." + extension);
        photo.setOriginalObjectKey("temporary/photos/" + id + "." + extension);
        photo.setSha256(sha256Lower);
        photo.setStatus(PhotoStatus.UPLOADING);
        photo.setUploadUrlExpiresAt(abandonedUploads.uploadUrlExpiresAt());
        photoMapper.insert(photo);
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
        Uploader uploader = requireUploader(user);
        PhotoEntity photo = requireOwnPhoto(uploader, photoId);
        requireOpenProject(photo.getProjectId());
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
        events.publishEvent(new PhotoProcessingService.PhotoProcessRequested(photo.getId()));
        return new UploadedPhoto(photo.getId(), photo.getTitle(), PhotoStatus.PROCESSING, null);
    }

    /** 本人刚传的那张处理完了没有；压缩失败会打回 UPLOADING 并带上原因。 */
    public UploadedPhoto status(AuthenticatedUser user, Long photoId) {
        Uploader uploader = requireUploader(user);
        PhotoEntity photo = requireOwnPhoto(uploader, photoId);
        return new UploadedPhoto(photo.getId(), photo.getTitle(), photo.getStatus(), photo.getFailureReason());
    }

    /**
     * 给本人在选题里的一张图改标签。规则与上传链接的「改标签」相同：只在 AVAILABLE 时可改（处理中途改会让
     * 压缩管线提交成品时的版本比对失败），保留标签原样留着，其余以提交的为准；选题结束后不再改。
     */
    @Transactional
    public TaggedPhoto updateTags(AuthenticatedUser user, Long photoId, List<String> requested) {
        Uploader uploader = requireUploader(user);
        PhotoEntity photo = requireOwnPhoto(uploader, photoId);
        requireOpenProject(photo.getProjectId());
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
     * 本人在这个选题里传的图（上传账号是本人、拍摄者学号是本人），新的在前。处理中的也列出来，
     * 只有处理完的带缩略图。别人传的、本人替别人传的（站内上传可以选通讯录里的拍摄者）都不在这里。
     */
    public PageResponse<OwnPhoto> ownPhotos(AuthenticatedUser user, Long projectId, int page, int pageSize) {
        Uploader uploader = requireUploader(user);
        var query = Wrappers.<PhotoEntity>lambdaQuery()
                .eq(PhotoEntity::getProjectId, projectId)
                .eq(PhotoEntity::getUploadedBy, uploader.userId())
                .eq(PhotoEntity::getPhotographerStudentId, uploader.studentId())
                .isNull(PhotoEntity::getShareLinkId)
                .in(PhotoEntity::getStatus, PhotoStatus.PROCESSING, PhotoStatus.AVAILABLE);
        long total = photoMapper.selectCount(query);
        long totalPages = (total + pageSize - 1) / pageSize;
        List<OwnPhoto> items = photoMapper.selectList(query
                        .orderByDesc(PhotoEntity::getCreatedAt).orderByDesc(PhotoEntity::getId)
                        .last("LIMIT " + pageSize + " OFFSET " + (long) (page - 1) * pageSize)).stream()
                .map(photo -> new OwnPhoto(photo.getId(), photo.getTitle(),
                        photo.getStatus() == PhotoStatus.AVAILABLE ? photoService.previewUrl(photo) : null,
                        photo.getStatus(), photo.getTakenAt(), photo.getCreatedAt(),
                        visibleTags(PhotoTags.parse(photo.getTagsJson()))))
                .toList();
        return new PageResponse<>(items, page, pageSize, total, totalPages);
    }

    // ------------------------------------------------------------------ ZIP

    /** 签一个 ZIP 批次：限额、解包与站内批量上传同一套；批次标记为开放项目上传，开批次的就是本人。 */
    @Transactional
    public BatchUploadService.BatchTicket createZipTicket(AuthenticatedUser user, Long projectId, ZipCommand command) {
        requireUploader(user);
        ProjectEntity project = requireOpenProject(projectId);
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
        requireUploader(user);
        PhotoUploadBatchEntity batch = requireOwnBatch(user, batchId);
        requireOpenProject(batch.getProjectId());
        return view(batchService.completeZipBatch(batchId).batch());
    }

    public OwnBatch batchStatus(AuthenticatedUser user, String batchId) {
        requirePermission(user);
        return view(requireOwnBatch(user, batchId));
    }

    /**
     * 解包完成后把整包落成照片：拍摄者是本人，标题取包内原文件名；标签可以整包共用，也可以按压缩包文件夹
     * 逐张给（{@code itemTags} 整份替换整包那一份），都按 {@link PhotoTags#uploaderTags} 校验。
     */
    @Transactional
    public OwnBatch finishZip(AuthenticatedUser user, String batchId, LocalDateTime takenAt,
                              List<String> requestedTags, Map<Long, List<String>> requestedItemTags) {
        Uploader uploader = requireUploader(user);
        PhotoUploadBatchEntity batch = requireOwnBatch(user, batchId);
        requireOpenProject(batch.getProjectId());
        Long campusId = galleryCampus(user);
        List<String> tags = PhotoTags.uploaderTags(requestedTags);
        Map<Long, List<String>> itemTags = new HashMap<>();
        if (requestedItemTags != null) {
            requestedItemTags.forEach((itemId, value) -> itemTags.put(itemId, PhotoTags.uploaderTags(value)));
        }
        BatchUploadService.BatchView view = batchService.finishAllWithSnapshot(batchId,
                new BatchUploadService.PhotoSnapshot(uploader.studentId(), uploader.name(), campusId,
                        uploader.userId(), null, takenAt == null ? LocalDateTime.now(clock) : takenAt, null,
                        tags, itemTags));
        return view(view.batch());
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
                : batchService.waitingItems(batch.getId()).stream()
                        .map(item -> new OwnBatchItem(item.getId(), item.getOriginalFileName(), item.getFolderPath()))
                        .toList();
        return new OwnBatch(batch.getId(), batch.getStatus(),
                batch.getTotalCount() == null ? 0 : batch.getTotalCount(),
                batch.getSuccessCount() == null ? 0 : batch.getSuccessCount(),
                batch.getFailureCount() == null ? 0 : batch.getFailureCount(),
                batch.getFailureReason(), items);
    }

    // ------------------------------------------------------------------ 工时

    /** 申报本人在这个选题的工时：姓名学号是本人的，先得在这个选题交过图，落成「待确认」。 */
    @Transactional
    public OwnWorklog declareWorklog(AuthenticatedUser user, Long projectId, WorklogDeclaration declaration) {
        Uploader uploader = requireUploader(user);
        ProjectEntity project = requireOpenProject(projectId);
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
     * 本人在这个选题交过图：至少一张由本人上传、记在本人学号下、已经交给压缩管线（不再是 UPLOADING）的图。
     * 不看 {@code deleted}：图片事后被选片清理掉，不该让已经干完的活报不了工时。
     */
    private void requireHandedInPhotos(Uploader uploader, Long projectId) {
        long handedIn = jdbc.sql("""
                        SELECT COUNT(*) FROM photo
                        WHERE project_id = :projectId AND uploaded_by = :userId
                          AND photographer_student_id = :studentId AND status <> 'UPLOADING'
                        """).param("projectId", projectId).param("userId", uploader.userId())
                .param("studentId", uploader.studentId()).query(Long.class).single();
        if (handedIn == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "请先在这个选题上传自己的照片，传完之后再申报工时");
        }
    }

    private OwnWorklog view(WorklogEntity worklog) {
        return new OwnWorklog(worklog.getId(), worklog.getOpenProjectId(), worklog.getProjectTitle(),
                worklog.getMemberName(), worklog.getMemberStudentId(), worklog.getWorkDate(),
                worklog.getShootingMinutes(), worklog.getRetouchingMinutes(), worklog.getRemark(),
                worklog.getStatus(), worklog.getRejectReason(), worklog.getCreatedAt());
    }

    // ------------------------------------------------------------------ 共用

    /** 「本人的图」：本人账号上传、拍摄者学号是本人、不是从上传链接进来的。 */
    private static boolean isOwn(PhotoEntity photo, Uploader uploader) {
        return uploader.userId().equals(photo.getUploadedBy())
                && uploader.studentId().equals(photo.getPhotographerStudentId())
                && photo.getShareLinkId() == null;
    }

    private PhotoEntity requireOwnPhoto(Uploader uploader, Long photoId) {
        PhotoEntity photo = photoId == null ? null : photoMapper.selectById(photoId);
        if (photo == null || !isOwn(photo, uploader) || photo.getProjectId() == null) {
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

    private record Uploader(Long userId, String name, String studentId) {
    }

    /**
     * @param needsStudentId   认证中心里还没有学号，页面要先让本人填
     * @param studentIdProblem 读不到学号的原因（认证中心连不上、没给 PhotoLib 开放学号、账号没关联等）
     */
    public record Me(String displayName, String studentId, boolean needsStudentId, String studentIdProblem) {
    }

    public record OpenProject(Long id, String title, String description, ProjectType type) {
    }

    public record ProjectTags(Long projectId, List<String> presetTags, List<String> existingTags) {
    }

    public record TicketCommand(String fileName, String contentType, long size, String sha256,
                                LocalDateTime takenAt) {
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
                           LocalDateTime takenAt, LocalDateTime createdAt, List<String> tags) {
    }

    public record ZipCommand(String archiveFileName, Long archiveSize) {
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
