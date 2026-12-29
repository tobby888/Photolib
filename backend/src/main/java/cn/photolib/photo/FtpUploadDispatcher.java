package cn.photolib.photo;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/** 相机连拍只增加数据库待办。每处理一张就让出处理池，供网页上传和编辑优先执行。 */
@Component
class FtpUploadDispatcher {
    private final UploadQueueWorker photos;

    FtpUploadDispatcher(NativeImageTaskPool tasks, PhotoProcessingService processing) {
        photos = new UploadQueueWorker("FTP 压图",
                () -> tasks.submit(processing::processNextFtpPhoto, ProcessingPriority.BATCH));
    }

    @TransactionalEventListener
    public void photosReady(PhotoProcessingService.FtpPhotosReady event) {
        photos.wake();
    }

    /** 启动、执行器拒收或提交后通知丢失时补唤醒。 */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
    public void resume() {
        photos.wake();
    }
}
