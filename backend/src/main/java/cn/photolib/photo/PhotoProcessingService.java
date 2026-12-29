package cn.photolib.photo;

import cn.photolib.audit.AuditLogEntity;
import cn.photolib.audit.AuditLogMapper;
import cn.photolib.common.upload.ImageSignature;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.common.upload.UnprocessableImageException;
import cn.photolib.common.upload.UploadFailureMessage;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.photo.batch.*;
import cn.photolib.statistics.StatisticsCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.storage.StorageProperties;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.util.StringUtils;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

@Service
@RequiredArgsConstructor
@Slf4j
public class PhotoProcessingService {
    static final String PROCESSING_FAILED_AUDIT_ACTION = "PHOTO_PROCESSING_FAILED";
    static final String PROCESSING_FAILED_AUDIT_NAME = "图片处理失败";
    private static final ObjectMapper AUDIT_JSON = new ObjectMapper();
    private static final int AUDIT_ERROR_MESSAGE_MAX = 500;
    private static final int AUDIT_RESOURCE_NAME_MAX = 255;

    private final PhotoMapper photoMapper;
    private final UserMapper userMapper;
    private final ObjectStorageService storage;
    private final StorageProperties properties;
    private final NativeImageTaskPool nativeTasks;
    private final PhotoProcessingWorkspace workspace;
    private final PhotoUploadItemMapper batchItemMapper;
    private final PhotoUploadBatchMapper batchMapper;
    private final PreviewProfilePolicy previewProfiles;
    private final TransactionTemplate transactions;
    private final OssThumbnailJobs ossThumbnails;
    private volatile AuditLogMapper auditLogMapper;
    private volatile PhotoFilterCache photoFilterCache;
    private volatile StatisticsCache statisticsCache;

    @Autowired(required = false)
    void setAuditLogMapper(AuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    @Autowired(required = false)
    void setPhotoFilterCache(PhotoFilterCache photoFilterCache) {
        this.photoFilterCache = photoFilterCache;
    }

    @Autowired(required = false)
    void setStatisticsCache(StatisticsCache statisticsCache) {
        this.statisticsCache = statisticsCache;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRequested(PhotoProcessRequested event) {
        submit(event.photoId(), event.priority()).exceptionally(exception -> {
            log.error("提交的图片处理任务异常结束: photoId={}", event.photoId(), exception);
            return null;
        });
    }

    /**
     * 本进程提交了、还没跑完的照片（排队中或正在处理）。
     *
     * <p>{@link StalledProcessingRecoveryJob} 靠它区分"真的卡住了"和"只是在排队"：处理池的
     * 队列能放 1000 个任务，活动当天积压超过任何固定阈值都很正常，单看 {@code updated_at}
     * 会把排着队的照片再提交一遍。JVM 重启后这个集合是空的，于是留在 {@code PROCESSING} 的
     * 行（排除仍在 ZIP 和 FTP 队列中的）都成了恢复对象。前提是单实例部署（README）；多实例时
     * 别的实例的在途任务不在这里，只剩时间阈值一道保护。</p>
     */
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

    boolean processNextZipPhoto(ImageCompressor compressor) {
        PhotoUploadItemEntity item = batchItemMapper.nextZipPhoto();
        if (item == null) return false;
        return processQueuedPhoto(item.getPhotoId(), compressor, item.getId() == null ? null : item,
                batchItemMapper::claimZipPhoto);
    }

    boolean processNextFtpPhoto(ImageCompressor compressor) {
        Long photoId = photoMapper.nextFtpPhoto();
        return photoId != null && processQueuedPhoto(photoId, compressor, null, photoMapper::claimFtpPhoto);
    }

    /** 工作线程就绪才领取。只有删除队列行成功者可处理原件，领取后崩溃由卡单恢复任务接手。 */
    private boolean processQueuedPhoto(Long photoId, ImageCompressor compressor, PhotoUploadItemEntity item,
                                       ToIntFunction<Long> claim) {
        // 先登记再删除队列行，卡单恢复任务始终能在两处之一看到它。
        if (!inFlight.add(photoId)) return false;
        try {
            if (claim.applyAsInt(photoId) == 1) {
                process(photoId, compressor, item);
            }
            return true;
        } finally {
            inFlight.remove(photoId);
        }
    }

    /** 不知道来源时（恢复任务重提交）：属于某个批次就按批量排队，否则按单张。 */
    CompletableFuture<Void> submit(Long photoId) {
        return submit(photoId, batchItemMapper.findForProcessing(photoId) == null
                ? ProcessingPriority.INTERACTIVE : ProcessingPriority.BATCH);
    }

    CompletableFuture<Void> submit(Long photoId, ProcessingPriority priority) {
        inFlight.add(photoId);
        CompletableFuture<Void> task = nativeTasks.submit(compressor -> {
            process(photoId, compressor, batchItemMapper.findForProcessing(photoId));
            return null;
        }, priority);
        // 被执行器拒绝（队列满）时 future 立刻以异常结束，同样要放掉，让恢复任务之后接手。
        return task.whenComplete((ignored, failure) -> inFlight.remove(photoId));
    }

    /** 这张照片是否已经在本进程的处理池里（排队或正在跑）。 */
    boolean isInFlight(Long photoId) {
        return inFlight.contains(photoId);
    }

    private void process(Long photoId, ImageCompressor compressor, PhotoUploadItemEntity batchItem) {
        PhotoEntity photo = photoMapper.selectById(photoId);
        if (photo == null) {
            finishDeletedItem(batchItem);
            return;
        }
        if (photo.getStatus() != PhotoStatus.PROCESSING) return;
        Path batchSource = null;
        Path taskDirectory = null;
        OssThumbnailJobs.Pending pending = null;
        Error fatal = null;
        try {
            taskDirectory = workspace.createTaskDirectory(photoId);
            Path source;
            String downloadedHash = null;
            if (batchItem != null && batchItem.getTempLocalPath() != null) {
                batchSource = workspace.resolveStoredPath(batchItem.getTempLocalPath());
                source = batchSource;
            } else {
                source = workspace.taskFile(taskDirectory, "source" + ImageUploadPolicy.extension(photo.getContentType()));
                downloadedHash = downloadOriginal(photo, source);
            }
            long sourceSize = Files.size(source);
            if (sourceSize <= 0 || sourceSize > properties.imageMaxBytes()) {
                throw new IllegalArgumentException("图片超过 100 MiB");
            }
            validateMagic(source, photo.getContentType());
            if (!"0".repeat(64).equals(photo.getSha256())) {
                String actualHash = downloadedHash == null ? sha256(source) : downloadedHash;
                if (!actualHash.equalsIgnoreCase(photo.getSha256())) {
                    throw new IllegalArgumentException("图片 SHA-256 校验失败");
                }
            }
            if (batchSource != null) {
                upload(photo.getOriginalObjectKey(), source, sourceSize, photo.getContentType());
            }

            boolean raw = ImageUploadPolicy.RAW.equals(photo.getContentType());
            Path processedPath = workspace.taskFile(taskDirectory,
                    "processed" + ImageUploadPolicy.extension(ImageUploadPolicy.finishedType(photo.getContentType())));
            // 动图（GIF、APNG）原样保存，不压缩，也不受成品目标体积约束：见 AnimatedImages。
            AnimatedImages.Info animation = AnimatedImages.inspect(source, photo.getContentType());
            photo.setAnimated(animation.animated());
            PreviewProfilePolicy.CommitPermit cloudPermit = properties.usesOss()
                    ? previewProfiles.permitForNewPreview() : null;
            boolean cloudPreview = cloudPermit != null && cloudPermit.profile().cloud();
            // OSS 图片处理不认相机 RAW。即使来自 ZIP，也等 JPEG 成品就绪再触发预览。
            if (cloudPreview && batchSource != null && !raw) {
                // ZIP 只给整个压缩包签过 PUT，单张原片由服务端校验后写入，浏览器不能覆盖它。
                pending = ossThumbnails.beginFromStored(photoId, new OssThumbnailJobs.Source(
                        photo.getOriginalObjectKey(), photo.getContentType(), sourceSize), cloudPermit);
            }
            // 两种来源都是任务独占的本地文件。无需重编码时直接上传这份经校验的内容。
            ImageCompressor.FileResult result = compressor.prepareUpload(source, processedPath,
                    photo.getContentType(), properties.imageTargetBytes(), animation);
            if (!animation.keepAsIs() && result.size() > properties.imageTargetBytes()) {
                throw new IllegalArgumentException("图片无法在保留最低可用尺寸的同时压缩至 10 MiB");
            }
            boolean copiedInBucket = batchSource != null && batchSource.equals(result.path())
                    && properties.usesOss()
                    && storage.tryCopy(photo.getOriginalObjectKey(), photo.getObjectKey());
            if (!copiedInBucket) {
                upload(photo.getObjectKey(), result.path(), result.size(), result.contentType());
            }
            var finished = new OssThumbnailJobs.Source(photo.getObjectKey(), result.contentType(), result.size());
            if (cloudPreview && (batchSource == null || raw)) {
                // 单图原片的浏览器 PUT 仍可能有效。只用服务端写好的成品，省去再上传一份校验副本。
                pending = ossThumbnails.beginFromStored(photoId, finished, cloudPermit);
            }

            PreviewProfilePolicy.CommitPermit previewPermit = cloudPermit == null
                    ? previewProfiles.permitForNewPreview() : cloudPermit;
            PreviewProfile previewProfile = previewPermit.profile();
            String thumbnailKey = null;
            ImageCompressor.FileResult thumbnail = null;
            if (!properties.usesOss()) try {
                Path thumbnailPath = workspace.taskFile(taskDirectory,
                        "thumbnail" + ImageCompressor.PREVIEW_EXTENSION);
                thumbnail = compressor.thumbnail(
                        result.path(), thumbnailPath, result.contentType(), 480,
                        previewProfile.compressionRatio().doubleValue());
                String candidateKey = "thumbnails/generations/uploads/" + photo.getId()
                        + ImageCompressor.PREVIEW_EXTENSION;
                String thumbnailSha256 = sha256(thumbnail.path());
                upload(candidateKey, thumbnail.path(), thumbnail.size(), thumbnail.contentType(),
                        previewProfile.objectMetadata(thumbnail.contentType(), thumbnailSha256));
                thumbnailKey = candidateKey;
            } catch (Exception previewFailure) {
                // The finished object is already uploaded, so the photo is
                // usable. Publish it without a preview reference: the gallery
                // falls back to the finished object and the reconciliation job
                // requests a targeted repair on its next pass.
                thumbnail = null;
                log.error("预览图生成失败，该照片将回退为直接使用成品图展示: photoId={}",
                        photo.getId(), previewFailure);
            }
            UserEntity uploader = userMapper.selectById(photo.getUploadedBy());
            String extension = ImageUploadPolicy.extension(result.contentType()).substring(1);
            LocalDateTime originalDeleteAfter =
                    LocalDateTime.now().plus(properties.originalRetention());
            PhotoTechnicalInfo info = PhotoMetadataReader.uploaded(source, sourceSize, photo.getContentType(),
                    result, animation);
            // FTP 未解码 RAW，票据时间是主站接收时间。网页上传由用户确认过的拍摄时间不能覆盖。
            if (raw && photo.hasCameraSource() && info.capture() != null) {
                photo.setTakenAt(PhotoMetadataReader.cameraTime(info.capture().dateTimeOriginal(), photo.getTakenAt()));
            }
            String storedFileName = fileName(uploader.getDisplayName(),
                    photo.getPhotographerName(), photo.getTakenAt(), extension);
            completeProcessing(photo, batchItem, result, thumbnail, thumbnailKey, storedFileName,
                    originalDeleteAfter, previewPermit, info);
            if (pending != null) pending.publish(finished);
        } catch (Exception ex) {
            photo = markProcessingFailed(photo, batchItem, ex);
        } catch (Error error) {
            // 以前只接 Exception：一个 Error（原生组件抛出的 LinkageError、断言、栈溢出……）
            // 会让照片永远停在 PROCESSING。先照常标失败、更新批次，再原样抛出去——
            // 吞掉 Error 会掩盖真正的故障。标失败本身也失败的话（比如 OOM），
            // 这一行仍停在 PROCESSING，由 StalledProcessingRecoveryJob 接手。
            fatal = error;
            photo = markProcessingFailed(photo, batchItem, error);
        } finally {
            if (pending != null) pending.discard();
            // 事务没能提交时原片是恢复任务唯一可靠的输入，不能随任务目录一起删。
            if (photo.getStatus() != PhotoStatus.PROCESSING) cleanupBatchSource(batchItem);
            cleanupTaskDirectory(taskDirectory);
        }
        if (fatal != null) throw fatal;
    }

    /**
     * 把一张卡在 {@code PROCESSING} 的照片标成处理失败，并把它所在批次的计数和状态一并
     * 更新。按观察到的 version 做 CAS：期间照片被别的路径推进过，就什么都不做并返回 false。
     * 给 {@link StalledProcessingRecoveryJob} 用，失败原因原样写给上传者。
     */
    boolean failStalled(Long photoId, int observedVersion, String failureReason) {
        int failed = photoMapper.failProcessing(photoId, observedVersion, failureReason,
                LocalDateTime.now());
        if (failed != 1) return false;
        PhotoEntity photo = photoMapper.selectById(photoId);
        if (photo != null) {
            recordProcessingFailureAudit(photo, failureReason, null, "STALLED_PROCESSING");
            finishBatchItem(batchItemMapper.findForProcessing(photoId), BatchItemStatus.FAILED, failureReason);
        }
        return true;
    }

    void completeProcessing(PhotoEntity photo, PhotoUploadItemEntity batchItem,
                            ImageCompressor.FileResult result,
                            ImageCompressor.FileResult thumbnail,
                            String thumbnailKey,
                            String storedFileName,
                            LocalDateTime originalDeleteAfter,
                            PreviewProfilePolicy.CommitPermit permit, PhotoTechnicalInfo info) {
        PreviewProfile target = permit.profile();
        // A null pair means preview encoding failed for this source. The photo
        // still publishes; the gallery renders the finished object instead.
        String previewKey = thumbnail == null ? null : thumbnailKey;
        Long previewSize = thumbnail == null ? null : thumbnail.size();
        Integer updated = transactions.execute(status -> {
            if (!previewProfiles.lockAndValidateForCommit(permit)) return 0;
            int saved = photoMapper.completeProcessingWithProfileGuard(
                    photo.getId(), photo.getVersion(), storedFileName, info.toJson(), result.contentType(), photo.getTakenAt(),
                    result.size(), result.width(), result.height(),
                    Boolean.TRUE.equals(photo.getAnimated()),
                    previewKey, previewSize, originalDeleteAfter,
                    target.compressionRatio(), target.generatorFingerprint(),
                    permit.bootstrappingFlag(), permit.observedDatabaseProfileFlag(),
                    permit.observedCompressionRatioOrTarget(),
                    permit.observedGeneratorFingerprintOrTarget(), LocalDateTime.now());
            if (saved == 1) finishBatchItem(batchItem, BatchItemStatus.SUCCEEDED, null);
            return saved;
        });
        if (updated == null || updated != 1) {
            throw new IllegalStateException(
                    "预览图 profile 或图片状态在处理期间已变化，请重新上传后重试");
        }

        photo.setVersion(photo.getVersion() + 1);
        photo.setStoredFileName(storedFileName);
        photo.setContentType(result.contentType());
        photo.setSize(result.size());
        photo.setWidth(result.width());
        photo.setHeight(result.height());
        photo.setThumbnailObjectKey(previewKey);
        photo.setThumbnailSize(previewSize);
        photo.setOriginalDeleteAfter(originalDeleteAfter);
        photo.setStatus(PhotoStatus.AVAILABLE);
        photo.setFailureReason(null);
        PhotoFilterCache filterCache = this.photoFilterCache;
        if (filterCache != null) filterCache.invalidateAll();
        StatisticsCache statsCache = this.statisticsCache;
        if (statsCache != null) statsCache.invalidateAll();
    }

    /**
     * 失败原因会回到上传者的界面上（图库、批量上传页，以及上传链接那条匿名通道），
     * 所以只有"图片本身的毛病"照原样给出去，其余换成通用提示、原文进日志，
     * 理由见 {@link UploadFailureMessage}。
     */
    PhotoEntity markProcessingFailed(PhotoEntity photo, PhotoUploadItemEntity batchItem, Throwable exception) {
        if (UploadFailureMessage.isInternal(exception)) {
            log.error("图片处理因非校验类错误失败，对外只回通用提示: photoId={}", photo.getId(), exception);
        } else {
            // 图片本身的毛病不算事故，但排查"一直卡着"的上传时要能在日志里按 photoId 找到。
            log.warn("图片处理因图片本身的问题失败: photoId={}, reason={}",
                    photo.getId(), exception.getMessage());
        }
        String failureReason = UploadFailureMessage.forUploader(exception,
                "这张图片没能处理完成。请确认是完整的 JPG / PNG / GIF / RAW 后重新上传；如果反复失败，请联系管理员。");
        Boolean failed = transactions.execute(status -> {
            if (photoMapper.failProcessing(photo.getId(), photo.getVersion(),
                    failureReason, LocalDateTime.now()) != 1) return false;
            finishBatchItem(batchItem, BatchItemStatus.FAILED, failureReason);
            return true;
        });
        if (Boolean.TRUE.equals(failed)) {
            photo.setVersion(photo.getVersion() + 1);
            photo.setStatus(PhotoStatus.UPLOADING);
            photo.setFailureReason(failureReason);
            String errorCode = UploadFailureMessage.isInternal(exception)
                    ? "INTERNAL_PROCESSING_ERROR" : "UNPROCESSABLE_IMAGE";
            recordProcessingFailureAudit(photo, failureReason, exception, errorCode);
            return photo;
        }

        PhotoEntity current = photoMapper.selectById(photo.getId());
        if (current == null) finishDeletedItem(batchItem);
        log.warn("图片处理失败后状态已并发变化，未覆盖当前记录: photoId={}", photo.getId());
        return current == null ? photo : current;
    }

    /**
     * 把图片异步处理失败的原因写进管理员面板的「操作日志」（audit_log），
     * 方便管理员不用翻服务端日志文件就能按「图片处理失败」或关键词直接查到是谁、哪张图、为什么失败。
     * 写审计日志本身失败只打警告，绝不干扰原有的失败标记流程。
     */
    private void recordProcessingFailureAudit(PhotoEntity photo, String failureReason,
                                              Throwable exception, String errorCode) {
        AuditLogMapper mapper = this.auditLogMapper;
        if (mapper == null) return;
        try {
            AuditLogEntity entry = new AuditLogEntity();
            entry.setOperatorId(photo.getUploadedBy());
            entry.setAction(PROCESSING_FAILED_AUDIT_ACTION);
            entry.setActionName(PROCESSING_FAILED_AUDIT_NAME);
            entry.setResourceType("PHOTOS");
            entry.setResourceId(String.valueOf(photo.getId()));
            entry.setResourceName(clipText(
                    StringUtils.hasText(photo.getTitle()) ? photo.getTitle() : photo.getStoredFileName(),
                    AUDIT_RESOURCE_NAME_MAX));
            entry.setSuccess(false);
            entry.setErrorCode(errorCode);
            entry.setErrorMessage(clipText(failureReason, AUDIT_ERROR_MESSAGE_MAX));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("photoId", photo.getId());
            if (photo.getProjectId() != null) detail.put("projectId", photo.getProjectId());
            if (photo.getRequestId() != null) detail.put("requestId", photo.getRequestId());
            if (StringUtils.hasText(photo.getPhotographerName())) {
                detail.put("photographerName", photo.getPhotographerName());
            }
            if (StringUtils.hasText(photo.getContentType())) detail.put("contentType", photo.getContentType());
            if (photo.getSize() != null) detail.put("size", photo.getSize());
            detail.put("failureReason", failureReason);
            if (exception != null) {
                detail.put("exceptionType", exception.getClass().getSimpleName());
                if (exception instanceof UnprocessableImageException unprocessable
                        && StringUtils.hasText(unprocessable.nativeDetail())) {
                    detail.put("nativeDetail", unprocessable.nativeDetail());
                } else if (StringUtils.hasText(exception.getMessage())
                        && !exception.getMessage().equals(failureReason)) {
                    detail.put("internalReason", clipText(exception.getMessage(), AUDIT_ERROR_MESSAGE_MAX));
                }
            }
            entry.setDetailJson(AUDIT_JSON.writeValueAsString(detail));
            entry.setCreatedAt(LocalDateTime.now());
            mapper.insert(entry);
        } catch (Exception auditFailure) {
            log.warn("写入图片处理失败审计日志出错: photoId={}", photo.getId(), auditFailure);
        }
    }

    private static String clipText(String value, int maxLength) {
        if (value == null) return null;
        String trimmed = value.strip();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength - 1) + "…" : trimmed;
    }

    /** 软删除不会触发外键级联，也不会被卡单恢复扫到。用户删除后仍要结束对应的批次条目。 */
    private void finishDeletedItem(PhotoUploadItemEntity item) {
        if (item == null || item.getStatus() != BatchItemStatus.PROCESSING) return;
        transactions.executeWithoutResult(tx ->
                finishBatchItem(item, BatchItemStatus.FAILED, "照片在处理完成前已被删除"));
        cleanupBatchSource(item);
    }

    /** 与照片 CAS 同事务。否则照片一旦离开 PROCESSING，重启后卡单恢复就不再看它。 */
    private void finishBatchItem(PhotoUploadItemEntity item, BatchItemStatus status, String failureReason) {
        if (item == null) return;
        LocalDateTime now = LocalDateTime.now();
        int success = status == BatchItemStatus.SUCCEEDED ? 1 : 0;
        boolean advanced = batchMapper.advanceZipProgress(item.getBatchId(), success, 1 - success, now) == 1;
        if (!advanced && batchMapper.lockForItemUpdate(item.getBatchId()) == null) {
            throw new IllegalStateException("批次已不存在，无法提交图片处理结果");
        }
        if (batchItemMapper.finish(item.getId(), status, failureReason, now) != 1) {
            throw new IllegalStateException("批次或条目状态已变化，无法提交图片处理结果");
        }
        if (!advanced && batchMapper.refreshCounters(item.getBatchId(), now) != 1) {
            throw new IllegalStateException("无法核准批次处理结果");
        }
    }

    private String fileName(String uploader, String photographer, LocalDateTime takenAt, String extension) {
        return sanitize(uploader) + "-" + sanitize(photographer) + "-"
                + takenAt.format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")) + "." + extension;
    }

    private String sanitize(String value) {
        return value.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
    }

    private String downloadOriginal(PhotoEntity photo, Path destination) throws Exception {
        ObjectStorageService.ObjectInfo info = storage.stat(photo.getOriginalObjectKey());
        if (info.size() <= 0 || info.size() > properties.imageMaxBytes()) {
            throw new IllegalArgumentException("图片超过 100 MiB");
        }
        // 在限量落盘的同一次读取中校验字节，避免把相机原图从磁盘再读一遍。
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new DigestInputStream(storage.open(photo.getOriginalObjectKey()), digest);
             OutputStream output = Files.newOutputStream(destination)) {
            copyLimited(input, output, properties.imageMaxBytes());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private void upload(String objectKey, Path source, long size, String contentType) throws Exception {
        upload(objectKey, source, size, contentType, Map.of());
    }

    private void upload(String objectKey, Path source, long size, String contentType,
                        Map<String, String> userMetadata) throws Exception {
        try (InputStream input = Files.newInputStream(source)) {
            storage.put(objectKey, input, size, contentType, userMetadata);
        }
    }

    private void copyLimited(InputStream input, OutputStream output, long limit) throws Exception {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) continue;
            total += read;
            if (total > limit) throw new IllegalArgumentException("图片超过 100 MiB");
            output.write(buffer, 0, read);
        }
    }

    /** 包内可见：选片页的编辑保存（{@link PhotoImageEditService}）走同一道魔数校验。 */
    static void validateMagic(Path source, String contentType) throws Exception {
        if (!ImageSignature.matches(source, contentType)) {
            throw new IllegalArgumentException("文件真实格式与声明类型不一致");
        }
    }

    /** 包内可见：编辑保存要用同一套哈希算法复核浏览器提交的 SHA-256。 */
    static String sha256(Path source) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new DigestInputStream(Files.newInputStream(source), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    void cleanupStalledSource(long photoId) {
        PhotoUploadItemEntity item = batchItemMapper.findForProcessing(photoId);
        if (item != null && item.getStatus() == BatchItemStatus.FAILED) cleanupBatchSource(item);
    }

    private void cleanupBatchSource(PhotoUploadItemEntity item) {
        if (item == null || !StringUtils.hasText(item.getTempLocalPath())) return;
        try {
            workspace.deleteBatchFile(workspace.resolveStoredPath(item.getTempLocalPath()));
            batchItemMapper.clearTempLocalPath(item.getId(), LocalDateTime.now());
        } catch (RuntimeException exception) {
            log.warn("清理 ZIP 本地文件或路径失败: itemId={}", item.getId(), exception);
        }
    }

    private void cleanupTaskDirectory(Path directory) {
        if (directory == null) return;
        try {
            workspace.deleteRecursively(directory);
        } catch (RuntimeException exception) {
            log.warn("清理图片处理辅助目录失败: {}", directory, exception);
        }
    }

    public record ZipPhotosReady() {}

    public record FtpPhotosReady() {}

    /** @param priority 在处理池里的排队优先级，见 {@link ProcessingPriority} */
    public record PhotoProcessRequested(Long photoId, ProcessingPriority priority) {
        public PhotoProcessRequested(Long photoId) {
            this(photoId, ProcessingPriority.INTERACTIVE);
        }

        public PhotoProcessRequested {
            if (priority == null) priority = ProcessingPriority.INTERACTIVE;
        }
    }
}
