package cn.photolib.photo.batch;

import cn.photolib.common.upload.SafeImageZipExtractor;
import cn.photolib.common.upload.SafeImageZipExtractor.ExtractedImage;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.uploadlimit.UploadLimitService;
import cn.photolib.common.upload.UploadFailureMessage;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.photo.PhotoProcessingWorkspace;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class BatchProcessingService {
    private final PhotoUploadBatchMapper batchMapper;
    private final PhotoUploadItemMapper itemMapper;
    private final ObjectStorageService storage;
    private final PhotoProcessingWorkspace workspace;
    private final SafeImageZipExtractor zipExtractor;
    private final TransactionTemplate transactions;
    private final UploadLimitService uploadLimits;

    @Async("batchProcessingExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onZipRequested(ZipProcessRequested event) {
        processZip(event.batchId());
    }

    // 调度器本身串行。直接调用也在同一把锁下重新读取状态，不能把另一轮正在解压的文件当作孤儿。
    public synchronized void processZip(String batchId) {
        requireNoActiveTransaction();
        PhotoUploadBatchEntity batch = batchMapper.selectById(batchId);
        if (batch == null || batch.getMode() != BatchMode.ZIP || batch.getStatus() != BatchStatus.PROCESSING
                || batch.getTotalCount() != 0 || batch.getArchiveObjectKey() == null) return;
        try {
            int removed = workspace.purgeInterruptedBatchFiles(batchId,
                    () -> batchMapper.countUnreferencedArchive(batchId) == 1);
            if (removed > 0) log.info("已清理中断解包遗留文件: batchId={}, count={}", batchId, removed);
        } catch (IOException | DirectoryIteratorException exception) {
            log.warn("清理中断解包遗留文件失败: batchId={}", batchId, exception);
        }
        List<ExtractedImage> extracted = List.of();
        try {
            try (InputStream source = storage.open(batch.getArchiveObjectKey())) {
                extracted = zipExtractor.extractKeepingNames(source,
                        extension -> workspace.createBatchFile(batchId, extension),
                        uploadLimits.galleryZipLimits());
            }
            persistExtracted(batchId, extracted);
        } catch (Exception ex) {
            if (!markFailed(batchId, failureReason(batchId, ex))) {
                // 可能已经提交，只是没收到数据库确认。此时条目仍可能引用刚解出的文件。
                throw new IllegalStateException("ZIP 解压状态未能确认，保留原文件: " + batchId, ex);
            }
            extracted.stream().map(ExtractedImage::localFile).forEach(this::cleanupFile);
        }
        cleanupArchive(batchId, batch.getArchiveObjectKey());
    }

    private void persistExtracted(String batchId, List<ExtractedImage> extracted) {
        transactions.executeWithoutResult(status -> {
            LocalDateTime now = LocalDateTime.now();
            for (ExtractedImage extractedItem : extracted) {
                PhotoUploadItemEntity item = new PhotoUploadItemEntity();
                item.setBatchId(batchId);
                item.setOriginalFileName(extractedItem.originalFileName());
                item.setFolderPath(extractedItem.folderPath());
                item.setTempObjectKey("temporary/batches/" + batchId + "/" + UUID.randomUUID()
                        + ImageUploadPolicy.extension(extractedItem.contentType()));
                item.setTempLocalPath(extractedItem.localFile().toString());
                item.setContentType(extractedItem.contentType());
                item.setSize(extractedItem.size());
                item.setSha256(extractedItem.sha256());
                item.setStatus(BatchItemStatus.WAITING_METADATA);
                item.setCreatedAt(now);
                item.setUpdatedAt(now);
                itemMapper.insert(item);
            }
            if (batchMapper.finishExtraction(batchId, extracted.size(), now) != 1) {
                throw new IllegalStateException("ZIP 批次状态已变化，无法提交解压结果");
            }
        });
    }

    private boolean markFailed(String batchId, String failureReason) {
        try {
            Boolean updated = transactions.execute(status -> batchMapper.failExtraction(
                    batchId, failureReason, LocalDateTime.now()) == 1);
            if (!Boolean.TRUE.equals(updated)) {
                log.warn("ZIP 解压失败但批次状态已变化，未覆盖当前状态: batchId={}", batchId);
                return false;
            }
            return true;
        } catch (RuntimeException exception) {
            log.error("记录 ZIP 解压失败状态时发生数据库异常: batchId={}", batchId, exception);
            return false;
        }
    }

    private void cleanupFile(Path file) {
        try {
            workspace.deleteBatchFile(file);
        } catch (RuntimeException exception) {
            log.warn("清理 ZIP 解压临时文件失败: {}", file, exception);
        }
    }

    private void cleanupArchive(String batchId, String archiveObjectKey) {
        if (archiveObjectKey == null) return;
        try {
            storage.delete(archiveObjectKey);
        } catch (RuntimeException exception) {
            log.warn("清理已处理的 ZIP 原始对象失败: batchId={}, objectKey={}",
                    batchId, archiveObjectKey, exception);
            return;
        }
        try {
            transactions.executeWithoutResult(status -> batchMapper.clearArchiveObjectKey(
                    batchId, archiveObjectKey, LocalDateTime.now()));
        } catch (RuntimeException exception) {
            log.warn("ZIP 原始对象已删除，但清空数据库对象键失败: batchId={}, objectKey={}",
                    batchId, archiveObjectKey, exception);
        }
    }

    private void requireNoActiveTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ZIP 文件读取与解压不能在数据库事务中执行");
        }
    }

    /**
     * 解包失败的原因，写进 {@code failure_reason} 之后会一路回到上传者的界面上
     * （站内的批量上传页，以及上传链接那条匿名通道）。所以只有"压缩包本身的毛病"
     * 照原样给出去，其余一律换成通用提示、原文进日志——理由见
     * {@link UploadFailureMessage}。
     */
    private String failureReason(String batchId, Throwable exception) {
        if (UploadFailureMessage.isInternal(exception)) {
            log.error("ZIP 解包因非校验类错误失败，对外只回通用提示: batchId={}", batchId, exception);
        }
        return UploadFailureMessage.forUploader(exception,
                "压缩包没能处理完成。请确认它是完整的 .zip 后重新上传；如果反复失败，请联系管理员。");
    }

    public record ZipProcessRequested(String batchId) {}
}
