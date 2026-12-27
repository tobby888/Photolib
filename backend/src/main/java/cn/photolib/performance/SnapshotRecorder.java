package cn.photolib.performance;

import cn.photolib.common.system.LinuxMemoryMetrics;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.File;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 性能快照的记录端：快照开着的时候，SQL、存储操作、图片处理、HTTP 请求都会以 {@link Event} 的形式
 * 交到这里，另外按固定间隔采一次 CPU / 内存 / 连接池 / 图片队列。
 *
 * <p><b>业务线程只做一件事：把事件放进有界队列</b>，不等数据库。单独一个后台线程每秒批量写库；
 * 队列满了（写库跟不上）就丢弃并计数，丢了多少会写进快照记录和 CSV 文件名旁边，开发拿到数据时
 * 知道它不完整。那个后台线程自己的 INSERT 在 {@link PerformanceContext#silently} 里执行，
 * 不会被再记成事件。</p>
 *
 * <p>系统采样单独定时，只投递有界的样本队列。慢 SQL 批次不会推迟采样，采样自身变慢也不会
 * 在恢复后连续补采。两种队列共用一个写库线程，不额外占用数据库连接。</p>
 *
 * <p>快照关着的时候 {@link #active()} 是一次 volatile 读，数据源和存储的包装层看到 false
 * 就直接走原对象，不产生任何额外开销。</p>
 */
@Slf4j
@Component
public class SnapshotRecorder {
    public static final String CATEGORY_HTTP = "HTTP";
    public static final String CATEGORY_SQL = "SQL";
    public static final String CATEGORY_STORAGE = "STORAGE";
    public static final String CATEGORY_IMAGE = "IMAGE";
    public static final String CATEGORY_STAGE = "STAGE";
    public static final String CATEGORY_MARK = "MARK";
    static final String SAMPLE_DROPPED = "SAMPLE_DROPPED";
    static final String SNAPSHOT_FLUSH_SLOW = "SNAPSHOT_FLUSH_SLOW";

    /** 阶段可与 SQL 等事件嵌套。只允许固定操作名，不能夹带口令、令牌或异常消息。 */
    public enum Stage { DB_ACQUIRE, DB_COMMIT, SHARE_PASSWORD, AUDIT_WRITE, PHOTO_QUEUE }

    @FunctionalInterface
    public interface StageAction<T, E extends Throwable> {
        T run() throws E;
    }

    private static final int BATCH_SIZE = 2000;
    private static final int MAX_TARGET_LENGTH = 16000;
    private static final int SAMPLE_CAPACITY = 300;

    /**
     * @param atMillis  结束时刻（epoch 毫秒）
     * @param category  HTTP / SQL / STORAGE / IMAGE / STAGE / MARK
     * @param operation SQL 是 SELECT/INSERT/…，存储是 put/open/…，图片是 THUMBNAIL/COMPRESS，HTTP 是方法
     * @param micros    耗时（微秒）
     * @param target    SQL 原文 / 对象 key / 路由模板
     * @param amount    SQL 影响或返回的行数、存储传输的字节数、HTTP 状态码
     */
    public record Event(long atMillis, String category, String operation, long micros, boolean success,
                        String target, Long amount, String context, String requestId, String thread,
                        String error) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final PerformanceProperties properties;
    private final DataSource dataSource;
    private final ObjectProvider<ThreadPoolTaskExecutor> photoExecutor;

    /** 每次激活用独立的队列和计数器。即使旧 JDBC 调用超时才返回，也不会动到新快照。 */
    private static final class Recording {
        final String id;
        final Object generation = new Object();
        final BlockingQueue<Event> events;
        final BlockingQueue<SystemSample> pendingSamples = new ArrayBlockingQueue<>(SAMPLE_CAPACITY);
        final AtomicLong written;
        final AtomicLong samples;
        final AtomicLong dropped;
        final AtomicLong lostSamples = new AtomicLong();
        // 以下只由写库线程更新。
        boolean limitSignalled;
        Event slowFlush;

        Recording(String id, int capacity, long written, long samples, long dropped) {
            this.id = id;
            this.events = new ArrayBlockingQueue<>(capacity);
            this.written = new AtomicLong(written);
            this.samples = new AtomicLong(samples);
            this.dropped = new AtomicLong(dropped);
        }

        void offer(Event event) {
            if (!events.offer(event)) dropped.incrementAndGet();
        }
    }

    private final long sampleMillis;
    private volatile Recording active;
    private volatile Recording latest; // 停止后导出仍要读取最终计数。
    private volatile Consumer<String> limitListener = id -> { };
    private ScheduledExecutorService writer;
    private ScheduledExecutorService sampler;
    private ScheduledFuture<?> flushTask;

    public SnapshotRecorder(JdbcTemplate jdbc, Clock clock, PerformanceProperties properties, DataSource dataSource,
                            @Qualifier("photoProcessingExecutor") ObjectProvider<ThreadPoolTaskExecutor> photoExecutor) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.properties = properties;
        this.dataSource = dataSource;
        this.photoExecutor = photoExecutor;
        this.sampleMillis = Math.max(1000, properties.snapshotSampleInterval().toMillis());
        if (dataSource instanceof TimedDataSource timed) timed.attach(this);
    }

    public boolean active() {
        return active != null;
    }

    public String sessionId() {
        Recording run = active;
        return run == null ? null : run.id;
    }

    public long writtenEvents() {
        return latest == null ? 0 : latest.written.get();
    }

    public long writtenSamples() {
        return latest == null ? 0 : latest.samples.get();
    }

    public long droppedEvents() {
        return latest == null ? 0 : latest.dropped.get();
    }

    public int queuedEvents() {
        Recording run = active;
        return run == null ? 0 : run.events.size();
    }

    /** 事件数到上限时回调（参数是快照 id），由 {@link PerformanceSnapshotService} 接去停止快照。 */
    void onLimitReached(Consumer<String> listener) {
        this.limitListener = listener;
    }

    /**
     * 开始往 {@code id} 这次快照里记。{@code alreadyWritten} 等是重启后续记时库里已有的数，
     * 新开的快照都传 0。
     */
    synchronized void activate(String id, long alreadyWritten, long alreadySampled, long alreadyDropped) {
        if (active != null) throw new IllegalStateException("已有性能快照在记录");
        Recording run = new Recording(id, Math.max(1000, properties.snapshotQueueCapacity()),
                alreadyWritten, alreadySampled, alreadyDropped);
        writer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("perf-snapshot-writer").factory());
        sampler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("perf-snapshot-sampler").factory());
        latest = run;
        active = run;
        flushTask = writer.scheduleWithFixedDelay(() -> flushQuietly(run), 1, 1, TimeUnit.SECONDS);
        sampler.scheduleWithFixedDelay(() -> sampleQuietly(run), 0, sampleMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * 停止记录：先不再接新事件，再把队列里剩下的全部写完。返回时库里就是这次快照的全部数据。
     */
    synchronized void deactivate() {
        Recording run = active;
        if (run == null) return;
        active = null;
        flushTask.cancel(false);
        sampler.shutdown();
        try {
            // 不再调度下一次采集。给已经在读系统指标的任务留出入队时间。
            if (!sampler.awaitTermination(5, TimeUnit.SECONDS)) {
                sampler.shutdownNow();
                log.warn("性能快照 {} 停止时系统指标采集未及时结束", run.id);
            }
            // 最后一轮在写库线程上跑，和正在进行的那一批串行，不会两个线程同时写。
            writer.submit(() -> drain(run, Integer.MAX_VALUE)).get(5, TimeUnit.MINUTES);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("性能快照 {} 停止时写库失败，剩余 {} 条事件、{} 个系统样本",
                    run.id, run.events.size(), run.pendingSamples.size(), failure);
            run.dropped.addAndGet(run.events.size());
            run.events.clear();
            run.pendingSamples.clear();
        } finally {
            sampler.shutdownNow();
            writer.shutdownNow();
        }
    }

    @PreDestroy
    void shutdown() {
        // 应用正常关闭：把已收到的事件写完，快照记录保持 RECORDING，下次启动时续记或收尾。
        deactivate();
    }

    public void record(Event event) {
        Recording run = active;
        if (run != null) run.offer(event);
    }

    public <T, E extends Throwable> T measure(Stage stage, StageAction<T, E> action) throws E {
        Recording run = active;
        if (run == null || PerformanceContext.silent()) return action.run();
        long start = System.nanoTime();
        boolean success = false;
        try {
            T result = action.run();
            success = true;
            return result;
        } finally {
            if (run == active) {
                long micros = (System.nanoTime() - start) / 1_000;
                stage(run, stage, micros, success, PerformanceContext.operation(), PerformanceContext.requestId());
            }
        }
    }

    /** 只跨线程带走脱敏路由和请求 ID，不保留 servlet 请求。跨快照的任务不计入新快照。 */
    public Runnable photoQueueTimer() {
        Recording run = active;
        if (run == null || PerformanceContext.silent()) return () -> {};
        Object generation = run.generation; // 排队任务不能把整次快照的缓冲区一起留住。
        String route = PerformanceContext.operation();
        String requestId = PerformanceContext.requestId();
        long start = System.nanoTime();
        return () -> {
            Recording current = active;
            if (current != null && current.generation == generation) {
                stage(current, Stage.PHOTO_QUEUE, (System.nanoTime() - start) / 1_000, true, route, requestId);
            }
        };
    }

    private void stage(Recording run, Stage stage, long micros, boolean success, String route, String requestId) {
        run.offer(new Event(clock.millis(), CATEGORY_STAGE, stage.name(), micros,
                success, null, null, route, requestId, Thread.currentThread().getName(), null));
    }

    /** 加一条标记事件（快照开始、应用重启后续记等），方便在 CSV 里对齐时间线。 */
    void mark(String operation, String detail) {
        record(new Event(clock.millis(), CATEGORY_MARK, operation, 0, true, detail, null, null, null,
                Thread.currentThread().getName(), null));
    }

    void sql(String operation, String sql, long micros, boolean success, Long rows, String error) {
        Recording run = active;
        if (run == null || PerformanceContext.silent()) return;
        String text = sql;
        int max = Math.max(200, properties.snapshotMaxSqlLength());
        if (text != null && text.length() > max) text = text.substring(0, max) + "…（共 " + sql.length() + " 字）";
        run.offer(new Event(clock.millis(), CATEGORY_SQL, operation, micros, success, text, rows,
                PerformanceContext.operation(), PerformanceContext.requestId(), Thread.currentThread().getName(),
                error));
    }

    void storage(String operation, String objectKey, long micros, boolean success, Long bytes, String error) {
        Recording run = active;
        if (run == null || PerformanceContext.silent()) return;
        run.offer(new Event(clock.millis(), CATEGORY_STORAGE, operation, micros, success, objectKey, bytes,
                PerformanceContext.operation(), PerformanceContext.requestId(), Thread.currentThread().getName(),
                error));
    }

    // ------------------------------------------------------------------ 写库线程

    private void flushQuietly(Recording run) {
        try {
            drain(run, 50);
        } catch (RuntimeException failure) {
            log.warn("性能快照事件写库失败，下轮重试", failure);
        }
    }

    /** 最多写 {@code maxBatches} 批；写库失败时这一批放弃并计入丢弃数，不让队列卡死。 */
    private void drain(Recording run, int maxBatches) {
        List<Event> batch = new ArrayList<>(BATCH_SIZE);
        for (int round = 0; round < maxBatches; round++) {
            // 事件很多时也在两批之间写入样本，避免它们排在数万条事件之后。
            drainSamples(run);
            // 正常记录期间让慢写入标记搭下一批事件。只有停录时才需要为它单独收尾。
            if (run.events.isEmpty() && run.lostSamples.get() == 0 && active == run) return;
            batch.clear();
            long lost = run.lostSamples.getAndSet(0);
            if (lost > 0) {
                batch.add(new Event(clock.millis(), CATEGORY_MARK, SAMPLE_DROPPED, 0, false,
                        "本次未保存的系统采样数", lost, null, null, Thread.currentThread().getName(), null));
            }
            if (run.slowFlush != null) batch.add(run.slowFlush);
            int eventCount = run.events.drainTo(batch, BATCH_SIZE - batch.size());
            if (batch.isEmpty()) return;
            long start = System.nanoTime();
            try {
                PerformanceContext.silently(() -> insertEvents(run.id, batch));
                run.written.addAndGet(batch.size());
            } catch (RuntimeException failure) {
                run.dropped.addAndGet(eventCount);
                run.lostSamples.addAndGet(lost);
                throw failure;
            }
            long elapsed = System.nanoTime() - start;
            // 用下一批带出慢写入的计时。纯诊断批次不再生成标记，以免慢库下停不下来。
            run.slowFlush = eventCount > 0 && elapsed >= TimeUnit.MILLISECONDS.toNanos(sampleMillis)
                    ? new Event(clock.millis(), CATEGORY_MARK, SNAPSHOT_FLUSH_SLOW, elapsed / 1_000, true,
                            "快照事件批量写入", (long) batch.size(), null, null, Thread.currentThread().getName(), null)
                    : null;
            if (!run.limitSignalled && run.written.get() >= properties.snapshotMaxEvents()) {
                run.limitSignalled = true;
                limitListener.accept(run.id);
            }
        }
    }

    private void insertEvents(String id, List<Event> batch) {
        jdbc.batchUpdate("""
                        INSERT INTO perf_snapshot_event
                            (session_id, occurred_at, category, operation, duration_micros, success, target, amount,
                             context, request_id, thread_name, error)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, batch, batch.size(), (PreparedStatement ps, Event event) -> {
                    ps.setString(1, id);
                    ps.setTimestamp(2, timestamp(event.atMillis()));
                    ps.setString(3, event.category());
                    ps.setString(4, clip(event.operation(), 64));
                    ps.setLong(5, event.micros());
                    ps.setBoolean(6, event.success());
                    ps.setString(7, clip(event.target(), MAX_TARGET_LENGTH));
                    setLong(ps, 8, event.amount());
                    ps.setString(9, clip(event.context(), 300));
                    ps.setString(10, clip(event.requestId(), 64));
                    ps.setString(11, clip(event.thread(), 100));
                    ps.setString(12, clip(event.error(), 500));
                });
    }

    private void sampleQuietly(Recording run) {
        if (active != run) return;
        try {
            SystemSample sample = SystemSample.capture(clock, dataSource, photoExecutor.getIfAvailable());
            if (!run.pendingSamples.offer(sample) && run.lostSamples.incrementAndGet() == 1) {
                log.warn("性能快照 {} 系统采样缓冲区已满，开始丢弃样本", run.id);
            }
        } catch (RuntimeException failure) {
            run.lostSamples.incrementAndGet();
            log.warn("性能快照系统指标采集失败", failure);
        }
    }

    private void drainSamples(Recording run) {
        // 仅处理本轮已有的样本，持续的慢写入不能让事件队列永远等不到机会。
        for (int count = run.pendingSamples.size(); count > 0; count--) {
            SystemSample sample = run.pendingSamples.poll();
            if (sample == null) break;
            try {
                PerformanceContext.silently(() -> insertSample(run.id, sample));
                run.samples.incrementAndGet();
            } catch (RuntimeException failure) {
                run.lostSamples.incrementAndGet();
                log.warn("性能快照 {} 系统采样写库失败，丢弃该样本", run.id, failure);
            }
        }
    }

    private void insertSample(String id, SystemSample s) {
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO perf_snapshot_sample
                        (session_id, sampled_at, process_cpu, system_cpu, load_average, processors, heap_used,
                         heap_committed, heap_max, non_heap_used, memory_total, memory_free, threads, gc_count,
                         gc_time_ms, db_active, db_idle, db_waiting, db_total, image_queue, image_active,
                         disk_usable, process_rss, memory_available, file_cache, swap_total, swap_free, process_swap)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """);
            ps.setString(1, id);
            ps.setTimestamp(2, timestamp(s.atMillis()));
            setDouble(ps, 3, s.processCpu());
            setDouble(ps, 4, s.systemCpu());
            setDouble(ps, 5, s.loadAverage());
            ps.setInt(6, s.processors());
            ps.setLong(7, s.heapUsed());
            ps.setLong(8, s.heapCommitted());
            ps.setLong(9, s.heapMax());
            ps.setLong(10, s.nonHeapUsed());
            setLong(ps, 11, s.memoryTotal());
            setLong(ps, 12, s.memoryFree());
            ps.setInt(13, s.threads());
            ps.setLong(14, s.gcCount());
            ps.setLong(15, s.gcTimeMs());
            setInt(ps, 16, s.dbActive());
            setInt(ps, 17, s.dbIdle());
            setInt(ps, 18, s.dbWaiting());
            setInt(ps, 19, s.dbTotal());
            setInt(ps, 20, s.imageQueue());
            setInt(ps, 21, s.imageActive());
            ps.setLong(22, s.diskUsable());
            LinuxMemoryMetrics linux = s.linuxMemory();
            setLong(ps, 23, linux.processRss());
            setLong(ps, 24, linux.memoryAvailable());
            setLong(ps, 25, linux.fileCache());
            setLong(ps, 26, linux.swapTotal());
            setLong(ps, 27, linux.swapFree());
            setLong(ps, 28, linux.processSwap());
            return ps;
        });
    }

    private Timestamp timestamp(long millis) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), clock.getZone()));
    }

    private static String clip(String value, int max) {
        if (value == null || value.length() <= max) return value;
        return value.substring(0, max);
    }

    private static void setLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) ps.setNull(index, Types.BIGINT);
        else ps.setLong(index, value);
    }

    private static void setInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) ps.setNull(index, Types.INTEGER);
        else ps.setInt(index, value);
    }

    private static void setDouble(PreparedStatement ps, int index, Double value) throws SQLException {
        if (value == null) ps.setNull(index, Types.DOUBLE);
        else ps.setDouble(index, value);
    }

    /** 一次系统指标采样。取不到的项（非 HotSpot JVM、非 Hikari 连接池）为 null。 */
    record SystemSample(long atMillis, Double processCpu, Double systemCpu, Double loadAverage, int processors,
                        long heapUsed, long heapCommitted, long heapMax, long nonHeapUsed,
                        Long memoryTotal, Long memoryFree, int threads, long gcCount, long gcTimeMs,
                        Integer dbActive, Integer dbIdle, Integer dbWaiting, Integer dbTotal,
                        Integer imageQueue, Integer imageActive, long diskUsable, LinuxMemoryMetrics linuxMemory) {

        static SystemSample capture(Clock clock, DataSource dataSource, ThreadPoolTaskExecutor photoExecutor) {
            MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
            OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
            Double processCpu = null;
            Double systemCpu = null;
            Long memoryTotal = null;
            Long memoryFree = null;
            if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
                processCpu = ratio(sun.getProcessCpuLoad());
                systemCpu = ratio(sun.getCpuLoad());
                memoryTotal = sun.getTotalMemorySize();
                memoryFree = sun.getFreeMemorySize();
            }
            double load = os.getSystemLoadAverage();
            long gcCount = 0;
            long gcTime = 0;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                gcCount += Math.max(0, gc.getCollectionCount());
                gcTime += Math.max(0, gc.getCollectionTime());
            }
            Integer dbActive = null;
            Integer dbIdle = null;
            Integer dbWaiting = null;
            Integer dbTotal = null;
            HikariPoolMXBean pool = hikariPool(dataSource);
            if (pool != null) {
                dbActive = pool.getActiveConnections();
                dbIdle = pool.getIdleConnections();
                dbWaiting = pool.getThreadsAwaitingConnection();
                dbTotal = pool.getTotalConnections();
            }
            Integer imageQueue = null;
            Integer imageActive = null;
            if (photoExecutor != null) {
                try {
                    imageQueue = photoExecutor.getThreadPoolExecutor().getQueue().size();
                    imageActive = photoExecutor.getActiveCount();
                } catch (IllegalStateException notInitialized) {
                    // 执行器还没初始化（极早期或测试里），留空。
                }
            }
            return new SystemSample(clock.millis(), processCpu, systemCpu, load >= 0 ? load : null,
                    os.getAvailableProcessors(), heap.getUsed(), heap.getCommitted(),
                    heap.getMax() > 0 ? heap.getMax() : heap.getCommitted(), nonHeap.getUsed(),
                    memoryTotal, memoryFree, ManagementFactory.getThreadMXBean().getThreadCount(),
                    gcCount, gcTime, dbActive, dbIdle, dbWaiting, dbTotal, imageQueue, imageActive,
                    new File(".").getAbsoluteFile().getUsableSpace(), LinuxMemoryMetrics.read());
        }

        private static HikariPoolMXBean hikariPool(DataSource dataSource) {
            try {
                DataSource target = dataSource instanceof TimedDataSource timed ? timed.getTargetDataSource() : dataSource;
                if (target != null && target.isWrapperFor(HikariDataSource.class)) {
                    return target.unwrap(HikariDataSource.class).getHikariPoolMXBean();
                }
            } catch (SQLException | RuntimeException ignored) {
                // 不是 Hikari 或池还没启动，连接池几项留空。
            }
            return null;
        }

        private static Double ratio(double value) {
            return value >= 0 && Double.isFinite(value) ? value : null;
        }
    }
}
