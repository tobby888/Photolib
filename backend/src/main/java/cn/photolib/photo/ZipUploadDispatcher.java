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

/** 压缩包解包独占一个工作线程，解包后的照片交给统一图片队列。 */
@Component
class ZipUploadDispatcher {
    private final UploadQueueWorker archives;

    ZipUploadDispatcher(@Qualifier("batchProcessingExecutor") ThreadPoolTaskExecutor executor,
                        BatchProcessingService batches) {
        archives = new UploadQueueWorker("ZIP 解包",
                () -> CompletableFuture.supplyAsync(batches::processNextArchive, executor));
    }

    @TransactionalEventListener
    public void archiveReady(BatchProcessingService.ZipProcessRequested event) {
        archives.wake();
    }

    /** 重启或提交后通知丢失时仍能继续。定时线程只负责唤醒，不处理文件。 */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void resume() {
        archives.wake();
    }
}
