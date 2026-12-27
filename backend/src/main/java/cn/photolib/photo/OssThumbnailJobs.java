package cn.photolib.photo;

import cn.photolib.photo.mapper.PhotoMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

@Component
@RequiredArgsConstructor
@Slf4j
class OssThumbnailJobs {
    private final OssAvifPreview encoder;
    private final PhotoMapper photos;
    private final PreviewProfilePolicy profiles;
    private final TransactionTemplate transactions;
    private final ExecutorService workers = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("oss-avif-", 0).factory());
    private final Semaphore queued = new Semaphore(256);

    /**
     * Start conversion from a server-written ZIP entry or the uploaded finished image.
     * A browser PUT key can still be overwritten after validation and must never be used here.
     * Only the virtual thread waits for the database commit before attaching the result.
     */
    Pending beginFromStored(long photoId, Source source, PreviewProfilePolicy.CommitPermit permit) {
        Pending pending = new Pending(new CompletableFuture<>());
        if (!queued.tryAcquire()) return pending; // Reconciliation can repair the absent preview.
        try {
            workers.execute(() -> {
                try {
                    generate(photoId, source, permit, pending);
                } finally {
                    queued.release();
                }
            });
        } catch (RejectedExecutionException shuttingDown) {
            queued.release();
        }
        return pending;
    }

    private void generate(long photoId, Source source,
                          PreviewProfilePolicy.CommitPermit permit, Pending pending) {
        String key = OssAvifPreview.key("uploads", photoId);
        OssAvifPreview.Thumbnail saved = null;
        boolean attached = false;
        try {
            if (source.eligible()) {
                try {
                    saved = encoder.generate(photoId, source.key(), source.contentType(), source.size(), key);
                } catch (OssAvifPreview.UnusableImage unsupportedOriginal) {
                    // A ZIP original may become eligible after finished-image compression.
                }
            }
            Source finished = pending.committed().get();
            if (finished == null) return;
            if (saved == null) {
                if (!finished.eligible() || finished.key().equals(source.key())) return;
                saved = encoder.generate(photoId, finished.key(), finished.contentType(), finished.size(), key);
            }
            long previewSize = saved.size();
            attached = Boolean.TRUE.equals(transactions.execute(status ->
                    profiles.lockAndValidateForCommit(permit)
                            && photos.attachCloudThumbnail(photoId, finished.key(), key, previewSize, LocalDateTime.now()) == 1));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            log.warn("OSS 缩略图生成或挂接失败，继续使用成品图，photoId={}，错误类型={}",
                    photoId, failure.getClass().getSimpleName());
        } finally {
            if (saved != null && !attached) encoder.delete(saved.key());
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }

    record Source(String key, String contentType, long size) {
        boolean eligible() {
            return key != null && !key.isBlank() && size > 0 && size <= OssAvifPreview.MAX_SOURCE_BYTES;
        }
    }

    record Pending(CompletableFuture<Source> committed) {
        void publish(Source finished) { committed.complete(finished); }
        void discard() { committed.complete(null); }
    }
}
