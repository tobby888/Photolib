package cn.photolib.photo;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ZipUploadDispatcherTests {
    @Test
    void coalescesBurstsAndDoesNotLoseASignalRacingTheLastEmptyQuery() {
        List<CompletableFuture<Boolean>> submitted = new ArrayList<>();
        var worker = new ZipUploadDispatcher.Worker("测试", () -> {
            var job = new CompletableFuture<Boolean>();
            submitted.add(job);
            return job;
        });
        for (int i = 0; i < 10_000; i++) worker.wake();
        assertThat(submitted).hasSize(1);
        submitted.getFirst().complete(false);
        assertThat(submitted).hasSize(2);
        submitted.get(1).complete(true);
        assertThat(submitted).hasSize(3);
        submitted.get(2).complete(false);
        assertThat(submitted).hasSize(3);
        worker.wake();
        assertThat(submitted).hasSize(4);
    }

    @Test
    void bothKindsOfRejectionLeaveTheWorkerReadyForTheNextWakeupWithoutSpinning() {
        var attempts = new AtomicInteger();
        var worker = new ZipUploadDispatcher.Worker("测试", () -> switch (attempts.incrementAndGet()) {
            case 1 -> throw new RejectedExecutionException("full");
            case 2 -> CompletableFuture.failedFuture(new RejectedExecutionException("full"));
            default -> CompletableFuture.completedFuture(false);
        });
        for (int i = 1; i <= 3; i++) {
            worker.wake();
            assertThat(attempts).hasValue(i);
        }
    }
}
