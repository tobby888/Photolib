package cn.photolib.photo;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.stream.IntStream;

/** 只在处理线程空闲时出队。积压留在数据库，便于 ECI 领取和服务重启后继续处理。 */
@Component
class PhotoUploadDispatcher {
    private final List<UploadQueueWorker> workers;

    PhotoUploadDispatcher(NativeImageTaskPool tasks, PhotoProcessingService processing,
                          PhotoProcessingProperties properties) {
        workers = IntStream.range(0, properties.threads())
                .mapToObj(i -> new UploadQueueWorker("图库压图",
                        () -> tasks.submit(processing::processNextPhoto, ProcessingPriority.BATCH)))
                .toList();
    }

    @TransactionalEventListener(classes = {PhotoProcessingService.PhotoProcessRequested.class,
            PhotoProcessingService.ZipPhotosReady.class})
    public void photosReady() {
        workers.forEach(UploadQueueWorker::wake);
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void resume() {
        workers.forEach(UploadQueueWorker::wake);
    }
}
