package cn.photolib.photo;

import cn.photolib.photo.batch.BatchProcessingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 数据库保存待办。无论有多少人同时上传，解包和压图各只向执行器提交一个任务。
 * 每处理一张就重新按 BATCH 优先级排队，单张上传仍可优先执行。
 */
@Component
@Slf4j
class ZipUploadDispatcher {
    private final Worker archives;
    private final Worker photos;

    ZipUploadDispatcher(@Qualifier("batchProcessingExecutor") ThreadPoolTaskExecutor executor,
                        BatchProcessingService batches, NativeImageTaskPool tasks,
                        PhotoProcessingService processing) {
        archives = new Worker("解包", () -> CompletableFuture.supplyAsync(batches::processNextArchive, executor));
        photos = new Worker("压图", () -> tasks.submit(processing::processNextZipPhoto, ProcessingPriority.BATCH));
    }

    @TransactionalEventListener
    public void archiveReady(BatchProcessingService.ZipProcessRequested event) {
        archives.wake();
    }

    @TransactionalEventListener
    public void photosReady(PhotoProcessingService.ZipPhotosReady event) {
        photos.wake();
    }

    /** 重启或提交后通知丢失时仍能继续。定时线程只负责唤醒，不处理文件。 */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void resume() {
        archives.wake();
        photos.wake();
    }

    static final class Worker {
        private final String name;
        private final Supplier<CompletableFuture<Boolean>> submit;
        private boolean active;
        private boolean requested;

        Worker(String name, Supplier<CompletableFuture<Boolean>> submit) {
            this.name = name;
            this.submit = submit;
        }

        synchronized void wake() {
            // 查询已经返回空、回调还没运行的空隙里，也不能错过新提交。
            if (active) {
                requested = true;
                return;
            }
            active = true;
            requested = false;
            try {
                submit.get().whenComplete(this::completed);
            } catch (RuntimeException rejected) {
                completed(null, rejected);
            }
        }

        private synchronized void completed(Boolean processed, Throwable failure) {
            active = false;
            if (failure != null) {
                log.error("ZIP {}任务异常，待办保留在数据库，稍后继续", name, failure);
            } else if (Boolean.TRUE.equals(processed) || requested) {
                wake();
            }
        }
    }
}
