package cn.photolib.photo;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** 每个数据库队列最多向执行器提交一个任务。任务完成后按相同优先级重新排队。 */
@Slf4j
final class UploadQueueWorker {
    private final String name;
    private final Supplier<CompletableFuture<Boolean>> submit;
    private boolean active;
    private boolean requested;

    UploadQueueWorker(String name, Supplier<CompletableFuture<Boolean>> submit) {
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
            log.error("{}任务异常，下次唤醒后继续处理队列", name, failure);
        } else if (Boolean.TRUE.equals(processed) || requested) {
            wake();
        }
    }
}
