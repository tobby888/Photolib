package cn.photolib.photo;

import cn.photolib.photo.batch.BatchProcessingService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.CompletableFuture;

/**
 * 数据库保存待办。无论有多少人同时上传，解包和压图各只向执行器提交一个任务。
 * 每处理一张就重新按 BATCH 优先级排队，单张上传仍可优先执行。
 */
@Component
class ZipUploadDispatcher {
    private final UploadQueueWorker archives;
    private final UploadQueueWorker photos;

    ZipUploadDispatcher(@Qualifier("batchProcessingExecutor") ThreadPoolTaskExecutor executor,
                        BatchProcessingService batches, NativeImageTaskPool tasks,
                        PhotoProcessingService processing) {
        archives = new UploadQueueWorker("ZIP 解包",
                () -> CompletableFuture.supplyAsync(batches::processNextArchive, executor));
        photos = new UploadQueueWorker("ZIP 压图",
                () -> tasks.submit(processing::processNextZipPhoto, ProcessingPriority.BATCH));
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
}
