package cn.photolib.photo.batch;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.uploadlimit.UploadLimit;
import cn.photolib.uploadlimit.UploadLimitService;
import cn.photolib.common.util.PublicId;
import cn.photolib.photo.PhotoFilterCache;
import cn.photolib.photo.PhotoProcessingService;
import cn.photolib.photo.PhotoProcessingWorkspace;
import cn.photolib.photo.PhotoTags;
import cn.photolib.photo.ProcessingPriority;
import cn.photolib.photo.PublicPhoto;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.request.RequestService;
import cn.photolib.request.model.PhotoRequestEntity;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.storage.StorageProperties;
import cn.photolib.permission.PermissionCode;
import cn.photolib.project.ProjectService;
import cn.photolib.project.model.ProjectStatus;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class BatchUploadService {
    private final PhotoUploadBatchMapper batchMapper;
    private final PhotoUploadItemMapper itemMapper;
    private final PhotoMapper photoMapper;
    private final RequestService requestService;
    private final ProjectService projectService;
    private final ObjectStorageService storage;
    private final StorageProperties storageProperties;
    private final ApplicationEventPublisher events;
    private final JdbcClient jdbc;
    private final cn.photolib.directory.CampusMemberService campusMemberService;
    private final cn.photolib.photo.AbandonedUploadCleanupJob abandonedUploads;
    private final PhotoProcessingWorkspace workspace;
    private final UploadLimitService uploadLimits;
    private final TransactionTemplate transactions;
    private PhotoFilterCache photoFilterCache;

    @Autowired(required = false)
    void setPhotoFilterCache(PhotoFilterCache photoFilterCache) {
        this.photoFilterCache = photoFilterCache;
    }

    @Transactional
    public BatchTicket create(CreateBatch command, AuthenticatedUser user) {
        PermissionCode requiredPermission = command.requestId() == null
                ? PermissionCode.PHOTO_UPLOAD : PermissionCode.REQUEST_PHOTO_MANAGE;
        if (!user.hasPermission(requiredPermission)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权批量上传图片");
        }
        if (command.mode() == BatchMode.FILES && (command.files() == null
                || command.files().isEmpty() || command.files().size() > 100)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "FILES 模式需上传 1 至 100 张图片");
        }
        Long projectId = command.projectId();
        if (command.requestId() != null) {
            PhotoRequestEntity request = requestService.requireParticipantAccess(command.requestId(), user);
            projectId = request.getProjectId();
        } else {
            requireGalleryUploadCampus(user);
            if (projectId != null) requireProjectUploadAccess(projectId, user);
        }
        if (command.mode() == BatchMode.ZIP) {
            return createZipBatch(new ZipBatch(command.requestId(), projectId, user.id(), null,
                    command.archiveFileName(), command.archiveSize()));
        }
        String batchId = PublicId.next();
        LocalDateTime now = LocalDateTime.now();
        PhotoUploadBatchEntity batch = new PhotoUploadBatchEntity();
        batch.setId(batchId);
        batch.setMode(command.mode());
        batch.setRequestId(command.requestId());
        batch.setProjectId(projectId);
        batch.setCreatedBy(user.id());
        batch.setStatus(BatchStatus.UPLOADING);
        batch.setTotalCount(command.files().size());
        batch.setSuccessCount(0);
        batch.setFailureCount(0);
        batch.setCreatedAt(now);
        batch.setUpdatedAt(now);
        List<ItemTicket> tickets = new ArrayList<>();
        batchMapper.insert(batch);
        for (FileSpec file : command.files()) {
            validateFile(file);
            String extension = ImageUploadPolicy.extension(file.contentType()).substring(1);
            String key = "temporary/batches/" + batchId + "/" + UUID.randomUUID() + "." + extension;
            PhotoUploadItemEntity item = new PhotoUploadItemEntity();
            item.setBatchId(batchId);
            item.setOriginalFileName(file.fileName());
            item.setTempObjectKey(key);
            item.setContentType(file.contentType());
            item.setSize(file.size());
            item.setSha256(file.sha256());
            item.setStatus(BatchItemStatus.UPLOADING);
            item.setUploadUrlExpiresAt(abandonedUploads.uploadUrlExpiresAt());
            item.setCreatedAt(now);
            item.setUpdatedAt(now);
            itemMapper.insert(item);
            ObjectStorageService.SignedUrl signed = storage.presignPut(
                    key, file.contentType(), storageProperties.uploadUrlTtl());
            tickets.add(new ItemTicket(item.getId(), file.fileName(), signed.url().toString(),
                    file.contentType(), signed.expiresAt()));
        }
        abandonedUploads.nudge();
        return new BatchTicket(batchId, command.mode(), tickets);
    }

    public BatchView complete(String id, AuthenticatedUser user) {
        PhotoUploadBatchEntity batch = requireOwned(id, user);
        if (batch.getRequestId() == null && batch.getProjectId() != null) {
            requireProjectUploadAccess(batch.getProjectId(), user);
        }
        if (batch.getStatus() != BatchStatus.UPLOADING) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "批次不处于上传状态");
        }
        if (batch.getMode() == BatchMode.ZIP) {
            return completeZipBatch(id);
        }
        // 在数据库事务之外并发对对象存储执行 HEAD 校验，避免最多 100 次串行远程调用占用 DB 连接。
        List<PhotoUploadItemEntity> batchItems = items(id);
        Map<Long, ObjectStorageService.ObjectInfo> statByItemId = statItemsConcurrently(batchItems);
        long maxBytes = imageMaxBytes();
        String tooLargeReason = "图片超过 " + uploadLimits.describe(UploadLimit.PHOTO_IMAGE_MAX_BYTES);
        return transactions.execute(status -> {
            transitionBatch(id, BatchStatus.UPLOADING, BatchStatus.PROCESSING);
            for (PhotoUploadItemEntity item : batchItems) {
                ObjectStorageService.ObjectInfo info = statByItemId.get(item.getId());
                if (info.size() > maxBytes) {
                    item.setStatus(BatchItemStatus.FAILED);
                    item.setFailureReason(tooLargeReason);
                } else {
                    item.setStatus(BatchItemStatus.WAITING_METADATA);
                    item.setSize(info.size());
                }
                itemMapper.updateById(item);
            }
            transitionBatch(id, BatchStatus.PROCESSING, BatchStatus.WAITING_METADATA);
            return view(batchMapper.selectById(id));
        });
    }

    private Map<Long, ObjectStorageService.ObjectInfo> statItemsConcurrently(List<PhotoUploadItemEntity> batchItems) {
        Map<Long, ObjectStorageService.ObjectInfo> result = new java.util.concurrent.ConcurrentHashMap<>(batchItems.size());
        if (batchItems.size() <= 2) {
            for (PhotoUploadItemEntity item : batchItems) {
                result.put(item.getId(), storage.stat(item.getTempObjectKey()));
            }
            return result;
        }
        int threads = Math.min(8, batchItems.size());
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.CompletableFuture<Void>> futures = batchItems.stream()
                    .map(item -> java.util.concurrent.CompletableFuture.runAsync(
                            () -> result.put(item.getId(), storage.stat(item.getTempObjectKey())), pool))
                    .toList();
            try {
                java.util.concurrent.CompletableFuture.allOf(
                        futures.toArray(java.util.concurrent.CompletableFuture[]::new)).join();
            } catch (java.util.concurrent.CompletionException exception) {
                if (exception.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw exception;
            }
        } finally {
            pool.shutdown();
        }
        return result;
    }

    public BatchView get(String id, AuthenticatedUser user) {
        return view(requireOwned(id, user));
    }

    /** 轮询只需要计数。确认文件夹标签和展示失败原因时才读条目，始终走完整的批次鉴权。 */
    public BatchProgress progress(String id, AuthenticatedUser user) {
        PhotoUploadBatchEntity batch = requireOwned(id, user);
        List<ProgressItem> items = switch (batch.getStatus()) {
            case WAITING_METADATA -> waitingNames(id);
            case PARTIALLY_SUCCEEDED -> itemMapper.progressItems(id, BatchItemStatus.FAILED);
            default -> List.of();
        };
        return new BatchProgress(new ProgressSummary(id, batch.getMode(), batch.getStatus(),
                batch.getTotalCount(), batch.getSuccessCount(), batch.getFailureCount(), batch.getFailureReason()),
                items);
    }

    @Transactional
    public BatchView setMetadata(String batchId, Long itemId, ItemMetadata metadata, AuthenticatedUser user) {
        PhotoUploadBatchEntity batch = requireOwned(batchId, user);
        if (batch.getRequestId() == null && batch.getProjectId() != null) {
            requireProjectUploadAccess(batch.getProjectId(), user);
        }
        PhotoUploadItemEntity item = itemMapper.selectById(itemId);
        if (item == null || !item.getBatchId().equals(batchId)) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "批次图片不存在");
        }
        if (item.getStatus() != BatchItemStatus.WAITING_METADATA) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "当前图片不能填写元数据");
        }
        List<String> tags = allowedTags(batch, metadata.tags());
        // 与整批整理和后台压图保持相同锁顺序，避免一边写条目、一边重算整批时相互等待。
        batchMapper.lockForItemUpdate(batchId);
        transitionItem(itemId, BatchItemStatus.WAITING_METADATA, BatchItemStatus.PROCESSING);
        Long campusId = batch.getRequestId() == null
                ? requireGalleryUploadCampus(user)
                : requestService.get(batch.getRequestId()).getCampusId();
        var photographer = PublicPhoto.resolve(metadata.publicPhoto(), metadata.photographerContactId(),
                campusId, campusMemberService);
        projectService.requireAcceptsPhotographer(batch.getProjectId(), photographer.isPublic());
        createPhoto(batch, item, metadata.title(), metadata.description(), metadata.takenAt(),
                tags, photographer.studentId(), photographer.name(), campusId, user.id(), null,
                null);
        refreshBatch(batchId);
        return view(batchMapper.selectById(batchId));
    }

    @Transactional
    public BatchView setMetadataForAll(String batchId, BatchMetadata metadata, AuthenticatedUser user) {
        return setMetadataForAll(batchId, metadata, user, false);
    }

    @Transactional
    public BatchView setMetadataForAll(String batchId, BatchMetadata metadata, AuthenticatedUser user,
                                        boolean compact) {
        PhotoUploadBatchEntity batch = requireOwned(batchId, user);
        if (batch.getRequestId() == null && batch.getProjectId() != null) {
            requireProjectUploadAccess(batch.getProjectId(), user);
        }
        Long campusId = batch.getRequestId() == null
                ? requireGalleryUploadCampus(user)
                : requestService.get(batch.getRequestId()).getCampusId();
        var photographer = PublicPhoto.resolve(metadata.publicPhoto(), metadata.photographerContactId(),
                campusId, campusMemberService);
        projectService.requireAcceptsPhotographer(batch.getProjectId(), photographer.isPublic());
        PhotoUploadBatchEntity updated = finishAllWithSnapshot(batchId, new PhotoSnapshot(
                photographer.studentId(), photographer.name(), campusId, user.id(), null,
                metadata.takenAt(), metadata.description(), metadata.tags(), metadata.itemTags()));
        return compact ? new BatchView(updated, List.of()) : view(updated);
    }

    // ------------------------------------------------------------------ 中立接口
    //
    // 下面三个方法**不做任何授权**，授权由调用方按自己的规则完成：站内是这个类里
    // 的 create / complete / setMetadataForAll（权限码 + 参与人 + 校区），站外是
    // 上传链接（`ProjectShareUploadService`：链接用途 + 会话 + 选题是否仍在收图）。
    // 抽出来是为了让两条路共用同一套限额、同一套状态迁移和同一段"批次条目变成
    // 照片"的簿记——ZIP 解包的阈值只有一份，松的那一份才不会被拿来当入口。

    /** 建一个 ZIP 批次并签出上传地址。 */
    @Transactional
    public BatchTicket createZipBatch(ZipBatch request) {
        if (request.archiveSize() == null || request.archiveSize() <= 0
                || request.archiveSize() > uploadLimits.value(UploadLimit.PHOTO_ZIP_MAX_BYTES)) {
            throw zipTooLarge();
        }
        String batchId = PublicId.next();
        LocalDateTime now = LocalDateTime.now();
        String key = "temporary/batches/" + batchId + "/archive.zip";
        PhotoUploadBatchEntity batch = new PhotoUploadBatchEntity();
        batch.setId(batchId);
        batch.setMode(BatchMode.ZIP);
        batch.setRequestId(request.requestId());
        batch.setProjectId(request.projectId());
        batch.setCreatedBy(request.createdBy());
        batch.setShareLinkId(request.shareLinkId());
        batch.setOpenProjectUpload(request.openProjectUpload());
        batch.setStatus(BatchStatus.UPLOADING);
        batch.setTotalCount(0);
        batch.setSuccessCount(0);
        batch.setFailureCount(0);
        batch.setArchiveObjectKey(key);
        batch.setArchiveFileName(request.archiveFileName());
        batch.setArchiveSize(request.archiveSize());
        batch.setUploadUrlExpiresAt(abandonedUploads.uploadUrlExpiresAt());
        batch.setCreatedAt(now);
        batch.setUpdatedAt(now);
        batchMapper.insert(batch);
        ObjectStorageService.SignedUrl signed = storage.presignPut(
                key, "application/zip", storageProperties.uploadUrlTtl());
        // 与单张一致：每次签票据都捅一下清理任务，它自己节流。
        abandonedUploads.nudge();
        return new BatchTicket(batchId, BatchMode.ZIP, List.of(new ItemTicket(null,
                request.archiveFileName(), signed.url().toString(), "application/zip",
                signed.expiresAt())));
    }

    /**
     * ZIP 的字节已经就位：复核实际大小后交给解包。
     *
     * <p>签票据时那次校验信的是客户端自报的 size，这里问的是对象存储上真实躺着的
     * 东西——两者不一致正是"签一个小的、传一个大的"这条路。</p>
     */
    public BatchView completeZipBatch(String batchId) {
        PhotoUploadBatchEntity batch = batchMapper.selectById(batchId);
        if (batch == null || batch.getMode() != BatchMode.ZIP) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "上传批次不存在");
        }
        if (batch.getStatus() != BatchStatus.UPLOADING) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "批次不处于上传状态");
        }
        // 在事务外执行远程 HEAD，避免占住数据库连接。
        ObjectStorageService.ObjectInfo info = storage.stat(batch.getArchiveObjectKey());
        if (info.size() > uploadLimits.value(UploadLimit.PHOTO_ZIP_MAX_BYTES)) {
            throw zipTooLarge();
        }
        return transactions.execute(status -> {
            transitionBatch(batchId, BatchStatus.UPLOADING, BatchStatus.PROCESSING);
            events.publishEvent(new BatchProcessingService.ZipProcessRequested(batchId));
            return new BatchView(batchMapper.selectById(batchId), List.of());
        });
    }

    /**
     * 把批次里所有待整理的条目按同一份拍摄者快照落成照片，交给压缩管线。
     *
     * <p>标签默认整批共用 {@code snapshot.tags()}；{@code snapshot.itemTags()} 里列出的条目
     * 改用自己那一份（整份替换，不与整批的合并）——上传者在「确认标签」对话框里按压缩包
     * 文件夹识别、逐张改过的就是这一份。所有标签都按批次所属选题的预设校验，并且**在任何
     * 状态迁移之前**——被拒时批次原样留在待整理状态，可以改完再来一次。</p>
     */
    @Transactional
    public PhotoUploadBatchEntity finishAllWithSnapshot(String batchId, PhotoSnapshot snapshot) {
        PhotoUploadBatchEntity batch = batchMapper.selectById(batchId);
        if (batch == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "上传批次不存在");
        if (batch.getStatus() != BatchStatus.WAITING_METADATA) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "批次尚未完成解压或已开始处理");
        }
        List<String> tags = allowedTags(batch, snapshot.tags());
        Map<Long, List<String>> itemTags = allowedItemTags(batch, snapshot.itemTags());
        transitionBatch(batchId, BatchStatus.WAITING_METADATA, BatchStatus.PROCESSING);
        List<PhotoUploadItemEntity> waitingItems = waitingItems(batchId);
        if (waitingItems.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "批次中没有可整理的图片");
        }
        // 整批一起做的三件事，以前每张各一条 SQL（68 张的包一次 354 条）：
        // 条目状态迁移、全库查重、写 photo_project。照片本身和条目明细仍逐张写。
        List<Long> itemIds = waitingItems.stream().map(PhotoUploadItemEntity::getId).toList();
        transitionItems(itemIds, BatchItemStatus.WAITING_METADATA, BatchItemStatus.PROCESSING);
        BatchWrite write = new BatchWrite(existingPhotos(waitingItems.stream()
                .map(item -> normalizedSha256(item.getSha256())).toList()));
        for (PhotoUploadItemEntity item : waitingItems) {
            createPhoto(batch, item, titleFromFileName(item.getOriginalFileName()),
                    snapshot.description(), snapshot.takenAt(), itemTags.getOrDefault(item.getId(), tags),
                    snapshot.photographerStudentId(), snapshot.photographerName(),
                    snapshot.campusId(), snapshot.uploadedBy(), snapshot.shareLinkId(), write);
        }
        insertProjectLinks(write.projectLinks());
        if (!write.zipPhotoIds.isEmpty()) enqueueZipPhotos(write.zipPhotoIds);
        if (photoFilterCache != null) photoFilterCache.invalidateAll();
        refreshBatch(batchId);
        return batchMapper.selectById(batchId);
    }

    public List<ProgressItem> waitingNames(String batchId) {
        return itemMapper.progressItems(batchId, BatchItemStatus.WAITING_METADATA);
    }

    public int waitingCount(String batchId) {
        return Math.toIntExact(itemMapper.selectCount(Wrappers.<PhotoUploadItemEntity>lambdaQuery()
                .eq(PhotoUploadItemEntity::getBatchId, batchId)
                .eq(PhotoUploadItemEntity::getStatus, BatchItemStatus.WAITING_METADATA)));
    }

    /** 等着被整理成照片的条目，按 id 升序（解包顺序）。 */
    private List<PhotoUploadItemEntity> waitingItems(String batchId) {
        return itemMapper.selectList(Wrappers.<PhotoUploadItemEntity>lambdaQuery()
                .select(PhotoUploadItemEntity::getId, PhotoUploadItemEntity::getOriginalFileName,
                        PhotoUploadItemEntity::getTempObjectKey, PhotoUploadItemEntity::getTempLocalPath,
                        PhotoUploadItemEntity::getContentType, PhotoUploadItemEntity::getSize,
                        PhotoUploadItemEntity::getSha256)
                .eq(PhotoUploadItemEntity::getBatchId, batchId)
                .eq(PhotoUploadItemEntity::getStatus, BatchItemStatus.WAITING_METADATA)
                .orderByAsc(PhotoUploadItemEntity::getId));
    }

    public BatchView viewOf(PhotoUploadBatchEntity batch) {
        return view(batch);
    }

    /**
     * @param write 整批落库时的共享状态（预取的查重结果、待写的 photo_project）；
     *              单张填写元数据时为 null，逐张查重、立即写归属。
     */
    private void createPhoto(PhotoUploadBatchEntity batch, PhotoUploadItemEntity item, String title,
                             String description, LocalDateTime takenAt, List<String> tags,
                             String photographerStudentId, String photographerName, Long campusId,
                             Long uploadedBy, Long shareLinkId, BatchWrite write) {
        String sha256 = normalizedSha256(item.getSha256());
        if (sha256 != null) item.setSha256(sha256);
        ExistingPhoto duplicate = write == null ? findExistingPhoto(sha256) : write.existing(sha256);
        if (duplicate != null) {
            markDuplicate(item, duplicate);
            return;
        }
        String extension = ImageUploadPolicy.extension(item.getContentType()).substring(1);
        PhotoEntity photo = new PhotoEntity();
        photo.setRequestId(batch.getRequestId());
        photo.setProjectId(batch.getProjectId());
        photo.setTitle(title);
        photo.setDescription(description);
        photo.setPhotographerStudentId(photographerStudentId);
        photo.setPhotographerName(photographerName);
        photo.setUploadedBy(uploadedBy);
        photo.setShareLinkId(shareLinkId);
        photo.setCampusId(campusId);
        photo.setTakenAt(takenAt);
        photo.setTagsJson(PhotoTags.toJson(tags));
        photo.setSize(item.getSize());
        photo.setContentType(item.getContentType());
        photo.setOriginalObjectKey(item.getTempObjectKey());
        photo.setObjectKey("photos/" + LocalDateTime.now().getYear() + "/" + UUID.randomUUID() + "." + extension);
        photo.setSha256(sha256 == null ? "0".repeat(64) : sha256);
        photo.setStatus(PhotoStatus.PROCESSING);
        photoMapper.insert(photo);
        if (write == null && photoFilterCache != null) photoFilterCache.invalidateAll();
        // 归属链接：项目相册/计数以 photo_project 为准。新照片 id 全新，不会撞主键。
        if (photo.getProjectId() != null) {
            if (write != null) {
                write.projectLinks().add(new ProjectLink(photo.getId(), photo.getProjectId()));
            } else {
                insertProjectLinks(List.of(new ProjectLink(photo.getId(), photo.getProjectId())));
            }
        }
        // 同一批里后面再出现同一张图时，要认出它是重复项（与逐张查库时看到刚插入的行一致）。
        if (write != null) write.remember(sha256, title);
        item.setTitle(title);
        item.setDescription(description);
        item.setPhotographerStudentId(photographerStudentId);
        item.setPhotographerName(photographerName);
        item.setTakenAt(takenAt);
        item.setTagsJson(photo.getTagsJson());
        item.setPhotoId(photo.getId());
        item.setStatus(BatchItemStatus.PROCESSING);
        itemMapper.updateById(item);
        if (batch.getMode() == BatchMode.ZIP) {
            if (write == null) enqueueZipPhotos(List.of(photo.getId()));
            else write.zipPhotoIds.add(photo.getId());
        } else {
            events.publishEvent(new PhotoProcessingService.PhotoProcessRequested(
                    photo.getId(), ProcessingPriority.BATCH));
        }
    }

    // 与照片和条目同一事务，提交后只需唤醒一次。回滚时不留下任务。
    private void enqueueZipPhotos(List<Long> ids) {
        for (int from = 0; from < ids.size(); from += 500) {
            itemMapper.enqueueZipPhotos(ids.subList(from, Math.min(from + 500, ids.size())));
        }
        events.publishEvent(new PhotoProcessingService.ZipPhotosReady());
    }

    private String normalizedSha256(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.toLowerCase(Locale.ROOT);
        return "0".repeat(64).equals(normalized) ? null : normalized;
    }

    /**
     * 全库查重。处理失败留下的行（停在 {@code UPLOADING} 且带 {@code failure_reason}）
     * 不算：那张图从没进过相册，重传同一个 ZIP 正是为了把它补上，算作重复就永远补不进来。
     */
    private ExistingPhoto findExistingPhoto(String sha256) {
        if (sha256 == null) return null;
        return jdbc.sql("""
                SELECT title FROM photo
                WHERE sha256=:sha256 AND deleted=0
                  AND NOT (status='UPLOADING' AND failure_reason IS NOT NULL)
                ORDER BY id LIMIT 1
                """).param("sha256", sha256)
                .query((rs, rowNum) -> new ExistingPhoto(rs.getString("title")))
                .list().stream().findFirst().orElse(null);
    }

    private void markDuplicate(PhotoUploadItemEntity item, ExistingPhoto existing) {
        cleanupDuplicateSource(item);
        item.setStatus(BatchItemStatus.FAILED);
        item.setFailureReason(existing.title() == null || existing.title().isBlank()
                ? "图片已存在，已跳过重复项"
                : "图片已存在，已跳过重复项（标题：" + existing.title() + "）");
        itemMapper.updateById(item);
        itemMapper.clearTempLocalPath(item.getId(), LocalDateTime.now());
    }

    /**
     * 删掉重复项的临时字节。放到事务提交之后：同一批里后面的条目失败导致回滚时，
     * 这一条会回到待整理状态，{@code temp_local_path} 也跟着回来，文件必须还在。
     */
    private void cleanupDuplicateSource(PhotoUploadItemEntity item) {
        Long itemId = item.getId();
        String localPath = item.getTempLocalPath();
        String objectKey = item.getTempObjectKey();
        item.setTempLocalPath(null);
        afterCommit(() -> {
            if (localPath != null && !localPath.isBlank()) {
                try {
                    workspace.deleteBatchFile(workspace.resolveStoredPath(localPath));
                } catch (RuntimeException exception) {
                    log.warn("清理重复图片的本地临时文件失败: itemId={}, path={}",
                            itemId, localPath, exception);
                }
                return;
            }
            if (objectKey != null && !objectKey.isBlank()) {
                try {
                    storage.delete(objectKey);
                } catch (RuntimeException exception) {
                    log.warn("清理重复图片的临时对象失败: itemId={}, objectKey={}",
                            itemId, objectKey, exception);
                }
            }
        });
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private void refreshBatch(String batchId) {
        batchMapper.refreshCounters(batchId, LocalDateTime.now());
    }

    /**
     * 批次落在选题里（需求上传，或带 projectId 的图库上传）时，标签受该选题预设约束；
     * 直接传图库的批次不受限。在任何状态迁移之前校验，被拒时批次原样留在待整理状态。
     */
    private List<String> allowedTags(PhotoUploadBatchEntity batch, List<String> requested) {
        List<String> tags = PhotoTags.normalize(requested);
        // 上传链接开的批次不受预设限制：访客可以用预设以外的标签（AGENTS §2.21.3，2026-10 起），
        // 保留标签由 ProjectShareUploadService.guestTags 在进来之前就拒了。单张上传那条路
        // 本来就没有这道预设校验，ZIP 这条以前漏改，带着自定义标签的压缩包会整包被拒。
        // 开放项目上传页开的批次同理：上传者传的是自己的图，标签规则与上传链接同一份（PhotoTags.uploaderTags）。
        if (batch.getShareLinkId() == null && !Boolean.TRUE.equals(batch.getOpenProjectUpload())) {
            projectService.requireAllowedPhotoTags(batch.getProjectId(), tags);
        }
        return tags;
    }

    /**
     * 逐张标签：每张都过一遍与整批相同的校验，条目必须属于这个批次。不属于本批的 id
     * 一律拒绝而不是悄悄忽略——那意味着前端拿错了批次，落下去的标签全是错的。
     */
    private Map<Long, List<String>> allowedItemTags(PhotoUploadBatchEntity batch,
                                                    Map<Long, List<String>> requested) {
        if (requested == null || requested.isEmpty()) return Map.of();
        var own = itemMapper.itemIds(batch.getId());
        Map<Long, List<String>> result = new java.util.HashMap<>();
        requested.forEach((itemId, tags) -> {
            if (itemId == null || !own.contains(itemId)) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "图片不属于这个上传批次");
            }
            result.put(itemId, allowedTags(batch, tags));
        });
        return result;
    }

    private String titleFromFileName(String fileName) {
        String value = fileName == null ? "" : fileName.trim();
        int dot = value.lastIndexOf('.');
        if (dot > 0) value = value.substring(0, dot).trim();
        if (value.isEmpty()) value = "未命名图片";
        int[] codePoints = value.codePoints().limit(200).toArray();
        return new String(codePoints, 0, codePoints.length);
    }

    private void validateFile(FileSpec file) {
        if (file.size() <= 0 || file.size() > imageMaxBytes()) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE,
                    "单张图片不得超过 " + uploadLimits.describe(UploadLimit.PHOTO_IMAGE_MAX_BYTES));
        }
        boolean valid = ImageUploadPolicy.galleryFileNameMatchesContentType(file.fileName(), file.contentType());
        if (!valid) throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, "仅支持 JPG、PNG 和 GIF");
    }

    /**
     * 管理员设的单张上限。{@link UploadLimitService} 已经把它夹在
     * {@code storage.image-max-bytes} 和 {@link ImageUploadPolicy#MAX_IMAGE_BYTES} 之内。
     */
    private long imageMaxBytes() {
        return uploadLimits.value(UploadLimit.PHOTO_IMAGE_MAX_BYTES);
    }

    private BusinessException zipTooLarge() {
        return new BusinessException(ErrorCode.FILE_TOO_LARGE,
                "ZIP 不得超过 " + uploadLimits.describe(UploadLimit.PHOTO_ZIP_MAX_BYTES));
    }

    private PhotoUploadBatchEntity requireOwned(String id, AuthenticatedUser user) {
        PhotoUploadBatchEntity batch = batchMapper.selectById(id);
        if (batch == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "上传批次不存在");
        if (Boolean.TRUE.equals(batch.getOpenProjectUpload())) {
            // 站内批量上传可以从通讯录任选拍摄者；开放项目上传的批次只能记在开批次的本人名下，
            // 所以只能回到开放项目上传页继续，管理员也不例外。
            throw new BusinessException(ErrorCode.FORBIDDEN, "这个批次来自开放项目上传页，请在那里继续");
        }
        if (!batch.getCreatedBy().equals(user.id()) && !user.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问该上传批次");
        }
        PermissionCode requiredPermission = batch.getRequestId() == null
                ? PermissionCode.PHOTO_UPLOAD : PermissionCode.REQUEST_PHOTO_MANAGE;
        if (!user.hasPermission(requiredPermission)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "当前权限不能继续处理该上传批次");
        }
        if (batch.getRequestId() != null) {
            requestService.requireParticipantAccess(batch.getRequestId(), user);
        } else {
            requireGalleryUploadCampus(user);
        }
        return batch;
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
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权将批量上传图片加入项目相册");
        }
        if (projectService.getVisible(projectId, user).getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中项目可批量上传图片");
        }
    }

    private List<PhotoUploadItemEntity> items(String id) {
        return itemMapper.selectList(Wrappers.<PhotoUploadItemEntity>lambdaQuery()
                .eq(PhotoUploadItemEntity::getBatchId, id).orderByAsc(PhotoUploadItemEntity::getId));
    }

    private void transitionBatch(String id, BatchStatus expected, BatchStatus next) {
        if (batchMapper.transition(id, expected, next, LocalDateTime.now()) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "上传批次已被其他操作修改");
        }
    }

    private void transitionItem(Long id, BatchItemStatus expected, BatchItemStatus next) {
        if (itemMapper.transition(id, expected, next, LocalDateTime.now()) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "批次图片已被其他操作修改");
        }
    }

    /** 一条 SQL 迁移多个条目；只要有一条不在预期状态就整体冲突（事务回滚）。 */
    private void transitionItems(List<Long> ids, BatchItemStatus expected, BatchItemStatus next) {
        if (ids.isEmpty()) return;
        int updated = itemMapper.update(null, Wrappers.<PhotoUploadItemEntity>lambdaUpdate()
                .set(PhotoUploadItemEntity::getStatus, next)
                .set(PhotoUploadItemEntity::getUpdatedAt, LocalDateTime.now())
                .in(PhotoUploadItemEntity::getId, ids)
                .eq(PhotoUploadItemEntity::getStatus, expected));
        if (updated != ids.size()) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "批次图片已被其他操作修改");
        }
    }

    /**
     * 一次查出这些 SHA-256 在库里已有的照片（规则同 {@link #findExistingPhoto}），
     * 每个 hash 取 id 最小的那张，与逐张 {@code ORDER BY id LIMIT 1} 一致。
     */
    private Map<String, ExistingPhoto> existingPhotos(List<String> sha256s) {
        List<String> distinct = sha256s.stream().filter(java.util.Objects::nonNull).distinct().toList();
        Map<String, ExistingPhoto> found = new java.util.HashMap<>();
        for (int from = 0; from < distinct.size(); from += 500) {
            List<String> chunk = distinct.subList(from, Math.min(distinct.size(), from + 500));
            jdbc.sql("""
                    SELECT sha256, title FROM photo
                    WHERE sha256 IN (:sha256s) AND deleted=0
                      AND NOT (status='UPLOADING' AND failure_reason IS NOT NULL)
                    ORDER BY id
                    """).param("sha256s", chunk)
                    .query((rs, rowNum) -> {
                        found.putIfAbsent(rs.getString("sha256").toLowerCase(Locale.ROOT),
                                new ExistingPhoto(rs.getString("title")));
                        return null;
                    }).list();
        }
        return found;
    }

    private void insertProjectLinks(List<ProjectLink> links) {
        for (int from = 0; from < links.size(); from += 500) {
            List<ProjectLink> chunk = links.subList(from, Math.min(links.size(), from + 500));
            StringBuilder sql = new StringBuilder("INSERT INTO photo_project (photo_id, project_id) VALUES ");
            Map<String, Object> params = new java.util.HashMap<>();
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) sql.append(", ");
                sql.append("(:photo").append(i).append(", :project").append(i).append(')');
                params.put("photo" + i, chunk.get(i).photoId());
                params.put("project" + i, chunk.get(i).projectId());
            }
            jdbc.sql(sql.toString()).params(params).update();
        }
    }

    /** 整批落库的共享状态。 */
    private static final class BatchWrite {
        private final Map<String, ExistingPhoto> existing;
        private final List<ProjectLink> projectLinks = new ArrayList<>();
        private final List<Long> zipPhotoIds = new ArrayList<>();

        BatchWrite(Map<String, ExistingPhoto> existing) {
            this.existing = existing;
        }

        ExistingPhoto existing(String sha256) {
            return sha256 == null ? null : existing.get(sha256);
        }

        void remember(String sha256, String title) {
            if (sha256 != null) existing.putIfAbsent(sha256, new ExistingPhoto(title));
        }

        List<ProjectLink> projectLinks() {
            return projectLinks;
        }
    }

    private record ProjectLink(Long photoId, Long projectId) {}

    private BatchView view(PhotoUploadBatchEntity batch) {
        return new BatchView(batch, items(batch.getId()));
    }

    private record ExistingPhoto(String title) {}

    public record CreateBatch(BatchMode mode, Long requestId, Long projectId, String archiveFileName,
                              Long archiveSize, List<FileSpec> files) {}
    /** 中立的 ZIP 批次建立参数；{@code shareLinkId} 非空表示这是一条上传链接开的批次。 */
    public record ZipBatch(Long requestId, Long projectId, Long createdBy, Long shareLinkId,
                           String archiveFileName, Long archiveSize, boolean openProjectUpload) {
        public ZipBatch(Long requestId, Long projectId, Long createdBy, Long shareLinkId,
                        String archiveFileName, Long archiveSize) {
            this(requestId, projectId, createdBy, shareLinkId, archiveFileName, archiveSize, false);
        }
    }
    /**
     * 一个批次里所有照片共用的那份信息。拍摄者姓名/学号是快照，不落 contactId。
     *
     * @param itemTags 条目 id → 这张图自己的完整标签（替换 {@code tags}）；没列出的条目用 {@code tags}
     */
    public record PhotoSnapshot(String photographerStudentId, String photographerName, Long campusId,
                                Long uploadedBy, Long shareLinkId, LocalDateTime takenAt,
                                String description, List<String> tags, Map<Long, List<String>> itemTags) {
        public PhotoSnapshot(String photographerStudentId, String photographerName, Long campusId,
                             Long uploadedBy, Long shareLinkId, LocalDateTime takenAt,
                             String description, List<String> tags) {
            this(photographerStudentId, photographerName, campusId, uploadedBy, shareLinkId, takenAt,
                    description, tags, Map.of());
        }
    }
    public record FileSpec(String fileName, String contentType, long size, String sha256) {}
    /** @param publicPhoto 拍摄者选「公共照片」；为真时不看 {@code photographerContactId} */
    public record ItemMetadata(String title, String description, Long photographerContactId,
                               LocalDateTime takenAt, List<String> tags, Boolean publicPhoto) {
        public ItemMetadata(String title, String description, Long photographerContactId,
                            LocalDateTime takenAt, List<String> tags) {
            this(title, description, photographerContactId, takenAt, tags, false);
        }
    }
    /** @param itemTags 逐张标签，语义同 {@link PhotoSnapshot#itemTags()} */
    public record BatchMetadata(String description, Long photographerContactId,
                                LocalDateTime takenAt, List<String> tags, Boolean publicPhoto,
                                Map<Long, List<String>> itemTags) {
        public BatchMetadata(String description, Long photographerContactId,
                             LocalDateTime takenAt, List<String> tags, Boolean publicPhoto) {
            this(description, photographerContactId, takenAt, tags, publicPhoto, Map.of());
        }

        public BatchMetadata(String description, Long photographerContactId,
                             LocalDateTime takenAt, List<String> tags) {
            this(description, photographerContactId, takenAt, tags, false);
        }
    }
    public record ItemTicket(Long itemId, String fileName, String uploadUrl, String contentType,
                             java.time.Instant expiresAt) {}
    public record BatchTicket(String batchId, BatchMode mode, List<ItemTicket> tickets) {}
    public record BatchView(PhotoUploadBatchEntity batch, List<PhotoUploadItemEntity> items) {}
    public record BatchProgress(ProgressSummary batch, List<ProgressItem> items) {}
    public record ProgressSummary(String id, BatchMode mode, BatchStatus status, int totalCount,
                                  int successCount, int failureCount, String failureReason) {}
    public record ProgressItem(Long id, String originalFileName, String folderPath, BatchItemStatus status,
                               String failureReason) {}
}
