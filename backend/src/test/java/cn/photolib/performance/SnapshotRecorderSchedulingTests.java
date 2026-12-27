package cn.photolib.performance;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** 真正运行定时器，用闩锁控制写库和采集各自的延迟。 */
class SnapshotRecorderSchedulingTests {
    private final TestJdbc jdbc = new TestJdbc();
    private final AtomicInteger captures = new AtomicInteger();
    private Runnable onCapture = () -> {};
    private final SnapshotRecorder recorder = new SnapshotRecorder(jdbc, Clock.systemUTC(),
            new PerformanceProperties(Duration.ofDays(35), Duration.ofMinutes(1), 1000,
                    Duration.ofHours(1), Duration.ofSeconds(1), 1000, 100_000, 1000),
            new DriverManagerDataSource(), new ObjectProvider<>() {
                @Override
                public ThreadPoolTaskExecutor getIfAvailable() {
                    captures.incrementAndGet();
                    onCapture.run();
                    return null;
                }
            });

    @AfterEach
    void stop() {
        recorder.deactivate();
    }

    @Test
    void blockedEventBatchDoesNotDelaySamplesAndStopFlushesBothQueues() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch twoFurtherSamples = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        jdbc.onBatch = () -> {
            writing.countDown();
            await(release);
        };
        onCapture = () -> {
            if (writing.getCount() == 0) twoFurtherSamples.countDown();
        };
        recorder.activate("blocked", 0, 0, 0);
        try {
            recorder.mark("START", "test");
            assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(twoFurtherSamples.await(6, TimeUnit.SECONDS)).isTrue();
            recorder.mark("STOP", "test");
        } finally {
            release.countDown();
            recorder.deactivate();
        }
        assertThat(recorder.writtenSamples()).isEqualTo(captures.get()).isGreaterThanOrEqualTo(2);
        assertThat(jdbc.sampleWrites).isEqualTo(captures.get());
        assertThat(jdbc.events).extracting(SnapshotRecorder.Event::operation)
                .containsExactly("START", "SNAPSHOT_FLUSH_SLOW", "STOP");
        assertThat(jdbc.events.get(1).micros()).isGreaterThanOrEqualTo(1_000_000L);
        assertThat(jdbc.events.get(1).amount()).isEqualTo(1L);
        assertThat(recorder.queuedEvents()).isZero();
        assertThat(recorder.droppedEvents()).isZero();
        assertThat(jdbc.allSilent).isTrue();
    }

    @Test
    void aLongCaptureDoesNotTriggerAnImmediateCatchUpSample() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        AtomicLong firstFinished = new AtomicLong();
        AtomicLong gap = new AtomicLong();
        onCapture = () -> {
            if (captures.get() == 1) {
                firstStarted.countDown();
                await(release);
                firstFinished.set(System.nanoTime());
            } else if (captures.get() == 2) {
                gap.set(System.nanoTime() - firstFinished.get());
                secondStarted.countDown();
            }
        };
        recorder.activate("slow-sample", 0, 0, 0);
        try {
            assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(1_100); // 让第一次采集跨过原本的下一次触发点。
        } finally {
            release.countDown();
        }
        assertThat(secondStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(gap.get()).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(900));
    }

    @Test
    void sampleWriteFailureIsReportedSeparatelyAndDoesNotLeakToAResumedRecording() {
        CountDownLatch captured = new CountDownLatch(1);
        onCapture = captured::countDown;
        jdbc.failFirstSample = true;
        recorder.activate("resume", 0, 0, 0);
        Runnable oldTimer = recorder.photoQueueTimer();
        await(captured);
        recorder.deactivate();
        assertThat(jdbc.events).singleElement().satisfies(event -> {
            assertThat(event.operation()).isEqualTo("SAMPLE_DROPPED");
            assertThat(event.amount()).isEqualTo(1L);
        });
        assertThat(recorder.droppedEvents()).isZero();

        CountDownLatch resumed = new CountDownLatch(1);
        onCapture = resumed::countDown;
        recorder.activate("resume", 12, 10, 3);
        oldTimer.run();
        recorder.mark("RESUME", "test");
        await(resumed);
        recorder.deactivate();
        assertThat(recorder.writtenEvents()).isEqualTo(13);
        assertThat(recorder.writtenSamples()).isGreaterThanOrEqualTo(11);
        assertThat(recorder.droppedEvents()).isEqualTo(3);
        assertThat(jdbc.events).extracting(SnapshotRecorder.Event::operation)
                .containsExactly("SAMPLE_DROPPED", "RESUME");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("等待测试闩锁超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static class TestJdbc extends JdbcTemplate {
        final List<SnapshotRecorder.Event> events = new ArrayList<>();
        Runnable onBatch = () -> {};
        boolean allSilent = true;
        boolean failFirstSample;
        int sampleWrites;

        @Override
        public <T> int[][] batchUpdate(String sql, Collection<T> rows, int size,
                                       ParameterizedPreparedStatementSetter<T> setter) {
            allSilent &= PerformanceContext.silent();
            onBatch.run();
            rows.forEach(row -> events.add((SnapshotRecorder.Event) row));
            return new int[0][];
        }

        @Override
        public int update(PreparedStatementCreator creator) {
            allSilent &= PerformanceContext.silent();
            if (++sampleWrites == 1 && failFirstSample) throw new IllegalStateException("模拟样本写入失败");
            return 1;
        }
    }
}
