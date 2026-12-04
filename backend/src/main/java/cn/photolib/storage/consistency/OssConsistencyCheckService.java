package cn.photolib.storage.consistency;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.storage.ObjectStorageService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 管理员手动发起的 OSS 文件一致性核对：逐张核对图库记录的成品图（{@code photo.object_key}）在对象存储里
 * 是否真的存在。
 *
 * <p><b>省 HEAD 是这里的首要目标。</b>每次精确 HEAD 都是一次计费的 API 调用，所以：</p>
 * <ul>
 *   <li>增量模式（默认）：冷却期内、同一个 object_key、结论确定（存在 / 缺失）的照片直接用缓存，
 *       不发请求；只有没查过的、过了冷却期的、上次 HEAD 失败的才真正去问存储。</li>
 *   <li>强制模式：无视冷却期，全部重新 HEAD，结果同样写回缓存。</li>
 *   <li>缓存与进度都在数据库里（见 V85），重新部署不丢。核对中途应用重启，这次核对被标成
 *       {@code INTERRUPTED}；已经查过的照片结果都已落库，再发起一次增量核对就从断点续上，不会重复付费。</li>
 *   <li>连续 {@link #MAX_CONSECUTIVE_ERRORS} 次 HEAD 失败就中止：那是凭据、网络或 Bucket 配置出了问题，
 *       接着把全库问一遍只会白白增加请求。</li>
 * </ul>
 *
 * <p>这里<b>只读存储、只写自己的三张表</b>，不改动、不删除任何图片记录；据存储观测删除记录的仍然只有
 * {@code MissingObjectPhotoCleanupJob} 与 {@code MissingUploadObjectScanJob}。因此也不需要持
 * {@code PreviewMaintenanceLock}。</p>
 *
 * <p>同一时间只跑一次核对。「正在跑」以本进程内存为准，数据库里的 {@code RUNNING} 行在重启后被标成中断；
 * 与对账任务的水位线一样，这里按单实例部署设计。</p>
 */
@Slf4j
@Service
public class OssConsistencyCheckService {
    static final int CHUNK_SIZE = 200;
    static final int MAX_CONSECUTIVE_ERRORS = 50;
    /** 数据库里的 RUNNING 行超过这么久没更新进度，就当它的进程已经不在了。 */
    static final Duration STALE_RUN = Duration.ofMinutes(10);
    /** 保留最近这么多次核对记录；更早的、且结束时间已超过缓存保留时长的会被删掉。 */
    static final int KEEP_RUNS = 20;
    private static final String CANDIDATES = "deleted=0 AND status IN ('AVAILABLE', 'ARCHIVED')";
    private static final String RUN_COLUMNS = """
            r.id, r.run_mode, r.status, r.total_count, r.processed_count, r.cache_hit_count, r.head_count,
            r.exists_count, r.missing_count, r.error_count, r.message, r.started_by, u.display_name,
            r.started_at, r.updated_at, r.finished_at
            """;

    private final ObjectStorageService storage;
    private final JdbcClient jdbc;
    private final OssObjectCheckStore store;
    private final Executor runner;
    private final int concurrency;
    private final boolean evictionEnabled;
    private final Object startLock = new Object();
    private volatile Long activeRunId;

    @Autowired
    public OssConsistencyCheckService(ObjectStorageService storage, JdbcClient jdbc, OssObjectCheckStore store,
                                      @Value("${photolib.oss-consistency.concurrency:8}") int concurrency,
                                      @Value("${photolib.oss-consistency.eviction-enabled:true}")
                                      boolean evictionEnabled) {
        this(storage, jdbc, store, Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "oss-consistency-check");
            thread.setDaemon(true);
            return thread;
        }), concurrency, evictionEnabled);
    }

    /** 测试用：传 {@code Runnable::run} 让核对在调用线程上同步跑完。 */
    public OssConsistencyCheckService(ObjectStorageService storage, JdbcClient jdbc, OssObjectCheckStore store,
                                      Executor runner, int concurrency, boolean evictionEnabled) {
        if (concurrency < 1 || concurrency > 64) {
            throw new IllegalArgumentException("OSS_CONSISTENCY_CONCURRENCY 必须在 1 到 64 之间");
        }
        this.storage = storage;
        this.jdbc = jdbc;
        this.store = store;
        this.runner = runner;
        this.concurrency = concurrency;
        this.evictionEnabled = evictionEnabled;
    }

    /** 重启后：上一个进程没跑完的核对标为中断，并顺手清一次过期缓存。 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverAfterRestart() {
        try {
            int interrupted = interruptAbandonedRuns();
            if (interrupted > 0) {
                log.warn("应用启动时发现 {} 次未完成的 OSS 核对，已标为中断；已核对的结果均已保存", interrupted);
            }
            if (evictionEnabled) evictExpired();
        } catch (RuntimeException exception) {
            log.warn("启动时整理 OSS 核对记录失败，不影响其他功能", exception);
        }
    }

    @Scheduled(cron = "${photolib.oss-consistency.eviction-cron:0 25 * * * *}", zone = "Asia/Shanghai")
    public void scheduledEviction() {
        if (!evictionEnabled) return;
        try {
            evictExpired();
        } catch (RuntimeException exception) {
            log.warn("定时清理过期的 OSS 核对记录失败，下个周期重试", exception);
        }
    }

    /** 删除过期的核对记录与过旧的核对历史，返回删掉的核对记录条数。 */
    public int evictExpired() {
        int evicted = store.evictExpired();
        pruneRuns();
        if (evicted > 0) log.info("已删除 {} 条超过保留时长的 OSS 核对记录", evicted);
        return evicted;
    }

    /**
     * 发起一次核对，立即返回（核对在后台跑）。已经有一次在跑时拒绝。
     *
     * @param operatorId 发起人；系统发起时为 null
     */
    public RunView start(Mode mode, Long operatorId) {
        if (mode == null) throw new BusinessException(ErrorCode.VALIDATION_ERROR, "核对模式不能为空");
        long runId;
        synchronized (startLock) {
            if (activeRunId != null) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已有一次 OSS 核对正在进行，请等它结束");
            }
            LocalDateTime now = store.now();
            for (RunView running : runs("r.status='RUNNING'", 10)) {
                if (running.updatedAt() != null && running.updatedAt().isAfter(now.minus(STALE_RUN))) {
                    throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                            "已有一次 OSS 核对正在进行，请等它结束");
                }
                markInterrupted(running.id(), "超过 " + STALE_RUN.toMinutes() + " 分钟没有进度，视为已中断");
            }
            runId = insertRun(mode, operatorId, now);
            activeRunId = runId;
        }
        try {
            runner.execute(() -> execute(runId, mode));
        } catch (RejectedExecutionException exception) {
            finish(runId, Status.FAILED, new Counters(), "核对执行器已关闭");
            clearActive(runId);
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "应用正在关闭，无法发起核对");
        }
        return run(runId).orElseThrow();
    }

    public Optional<RunView> run(long runId) {
        List<RunView> found = runs("r.id=" + runId, 1);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.getFirst());
    }

    public Overview overview() {
        OssConsistencySettingsService.Settings settings = store.settings();
        List<RunView> active = runs("r.status='RUNNING'", 1);
        return new Overview(settings,
                new Limits(OssConsistencySettingsService.MIN_CACHE_TTL_MINUTES,
                        OssConsistencySettingsService.MAX_CACHE_TTL_MINUTES),
                store.counts(),
                active.isEmpty() ? null : active.getFirst(),
                runs("1=1", 10));
    }

    /** 把所有 RUNNING 行标为中断（仅在启动时调用：此刻本进程一定没有在跑的核对）。 */
    int interruptAbandonedRuns() {
        LocalDateTime now = store.now();
        return jdbc.sql("""
                        UPDATE oss_consistency_run
                        SET status='INTERRUPTED', message=:message, updated_at=:now, finished_at=:now
                        WHERE status='RUNNING'
                        """)
                .param("message", "应用重启时这次核对尚未完成；已核对的结果均已保存，再发起一次增量核对即可从断点继续")
                .param("now", now)
                .update();
    }

    private void execute(long runId, Mode mode) {
        Counters counters = new Counters();
        ExecutorService pool = concurrency > 1 ? newHeadPool() : null;
        try {
            if (evictionEnabled) evictExpired();
            OssConsistencySettingsService.Settings settings = store.settings();
            int total = jdbc.sql("SELECT COUNT(*) FROM photo WHERE " + CANDIDATES)
                    .query(Integer.class).single();
            jdbc.sql("UPDATE oss_consistency_run SET total_count=:total, updated_at=:now WHERE id=:id")
                    .param("total", total).param("now", store.now()).param("id", runId).update();

            long lastId = 0;
            int consecutiveErrors = 0;
            while (true) {
                List<Candidate> chunk = loadChunk(lastId);
                if (chunk.isEmpty()) break;
                lastId = chunk.getLast().photoId();

                LocalDateTime now = store.now();
                List<Candidate> toCheck = new ArrayList<>();
                for (Candidate candidate : chunk) {
                    if (mode != Mode.FORCE && OssObjectCheckStore.isCacheHit(candidate.cachedKey(),
                            candidate.cachedResult(), candidate.cachedAt(), candidate.objectKey(), settings, now)) {
                        counters.cacheHit(candidate.cachedResult());
                    } else {
                        toCheck.add(candidate);
                    }
                }
                // 每批只发并发数那么多个 HEAD，批间检查连续失败：存储整体不可用时最多多发
                // concurrency - 1 个请求就停下，而不是把一整块候选都问完。
                for (int from = 0; from < toCheck.size(); from += concurrency) {
                    List<Candidate> batch = toCheck.subList(from, Math.min(from + concurrency, toCheck.size()));
                    List<Outcome> outcomes = check(batch, pool);
                    for (int i = 0; i < batch.size(); i++) {
                        Candidate candidate = batch.get(i);
                        Outcome outcome = outcomes.get(i);
                        store.record(candidate.photoId(), candidate.objectKey(), outcome.result(), outcome.size(),
                                outcome.error());
                        counters.checked(outcome);
                        consecutiveErrors = outcome.result() == OssCheckResult.ERROR ? consecutiveErrors + 1 : 0;
                    }
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        saveProgress(runId, counters);
                        throw new IllegalStateException("连续 " + consecutiveErrors
                                + " 次 HEAD 失败，已中止以免继续产生无效请求。请检查 OSS 凭据、网络与 Bucket 配置。最近一次错误："
                                + outcomes.getLast().error());
                    }
                }
                saveProgress(runId, counters);
            }
            finish(runId, Status.SUCCEEDED, counters, null);
            log.info("OSS {}核对完成：共 {} 张，缓存命中 {} 张，HEAD {} 次；存在 {}，缺失 {}，HEAD 失败 {}",
                    mode == Mode.FORCE ? "强制" : "增量", counters.processed, counters.cacheHits, counters.heads,
                    counters.exists, counters.missing, counters.errors);
        } catch (RuntimeException exception) {
            log.error("OSS 核对失败：runId={}", runId, exception);
            finish(runId, Status.FAILED, counters, exception.getMessage());
        } finally {
            if (pool != null) pool.shutdownNow();
            clearActive(runId);
        }
    }

    private List<Candidate> loadChunk(long afterId) {
        return jdbc.sql("""
                        SELECT p.id, p.object_key, c.object_key AS cached_key, c.check_result, c.checked_at
                        FROM photo p
                        LEFT JOIN oss_object_check c ON c.photo_id=p.id
                        WHERE p.deleted=0 AND p.status IN ('AVAILABLE', 'ARCHIVED') AND p.id > :afterId
                        ORDER BY p.id
                        LIMIT :limit
                        """)
                .param("afterId", afterId)
                .param("limit", CHUNK_SIZE)
                .query((rs, rowNum) -> {
                    String result = rs.getString("check_result");
                    return new Candidate(
                            rs.getLong("id"),
                            rs.getString("object_key"),
                            rs.getString("cached_key"),
                            result == null ? null : OssCheckResult.valueOf(result),
                            rs.getObject("checked_at", LocalDateTime.class));
                })
                .list();
    }

    /** HEAD 阶段：只读存储，有界并发。结果顺序与 {@code candidates} 一致。 */
    private List<Outcome> check(List<Candidate> candidates, ExecutorService pool) {
        if (pool == null || candidates.size() <= 1) {
            return candidates.stream().map(this::head).toList();
        }
        List<CompletableFuture<Outcome>> futures = candidates.stream()
                .map(candidate -> CompletableFuture.supplyAsync(() -> head(candidate), pool))
                .toList();
        return futures.stream().map(CompletableFuture::join).toList();
    }

    private Outcome head(Candidate candidate) {
        if (!StringUtils.hasText(candidate.objectKey())) {
            // 没有 key 就没有文件可言，也不必为此发请求。
            return new Outcome(OssCheckResult.MISSING, null, "数据库记录没有 object_key", false);
        }
        try {
            return storage.find(candidate.objectKey())
                    .map(info -> new Outcome(OssCheckResult.EXISTS, info.size(), null, true))
                    .orElseGet(() -> new Outcome(OssCheckResult.MISSING, null, null, true));
        } catch (RuntimeException exception) {
            log.warn("OSS 核对 HEAD 失败：photoId={}, objectKey={}", candidate.photoId(), candidate.objectKey(),
                    exception);
            String message = exception.getMessage();
            return new Outcome(OssCheckResult.ERROR, null, exception.getClass().getSimpleName()
                    + (message == null ? "" : "：" + message), true);
        }
    }

    private ExecutorService newHeadPool() {
        AtomicInteger number = new AtomicInteger();
        return Executors.newFixedThreadPool(concurrency, runnable -> {
            Thread thread = new Thread(runnable, "oss-consistency-head-" + number.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    private long insertRun(Mode mode, Long operatorId, LocalDateTime now) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                        INSERT INTO oss_consistency_run (run_mode, status, started_by, started_at, updated_at)
                        VALUES (:mode, 'RUNNING', :operator, :now, :now)
                        """)
                .param("mode", mode.name())
                .param("operator", operatorId, java.sql.Types.BIGINT)
                .param("now", now)
                .update(keys, "id");
        return keys.getKeyAs(Number.class).longValue();
    }

    private void saveProgress(long runId, Counters counters) {
        jdbc.sql("""
                        UPDATE oss_consistency_run
                        SET processed_count=:processed, cache_hit_count=:hits, head_count=:heads,
                            exists_count=:exists, missing_count=:missing, error_count=:errors, updated_at=:now
                        WHERE id=:id
                        """)
                .param("processed", counters.processed)
                .param("hits", counters.cacheHits)
                .param("heads", counters.heads)
                .param("exists", counters.exists)
                .param("missing", counters.missing)
                .param("errors", counters.errors)
                .param("now", store.now())
                .param("id", runId)
                .update();
    }

    private void finish(long runId, Status status, Counters counters, String message) {
        try {
            saveProgress(runId, counters);
            LocalDateTime now = store.now();
            jdbc.sql("""
                            UPDATE oss_consistency_run
                            SET status=:status, message=:message, finished_at=:now, updated_at=:now
                            WHERE id=:id AND status='RUNNING'
                            """)
                    .param("status", status.name())
                    .param("message", clip(message), java.sql.Types.VARCHAR)
                    .param("now", now)
                    .param("id", runId)
                    .update();
        } catch (RuntimeException exception) {
            log.error("写入 OSS 核对结果失败：runId={}", runId, exception);
        }
    }

    private void markInterrupted(long runId, String message) {
        LocalDateTime now = store.now();
        jdbc.sql("""
                        UPDATE oss_consistency_run
                        SET status='INTERRUPTED', message=:message, finished_at=:now, updated_at=:now
                        WHERE id=:id AND status='RUNNING'
                        """)
                .param("message", message).param("now", now).param("id", runId).update();
    }

    private void clearActive(long runId) {
        synchronized (startLock) {
            if (activeRunId != null && activeRunId == runId) activeRunId = null;
        }
    }

    /** 保留最近 {@link #KEEP_RUNS} 次；更早的、结束时间已超过缓存保留时长的删掉。 */
    private void pruneRuns() {
        Long boundary = jdbc.sql("SELECT id FROM oss_consistency_run ORDER BY id DESC LIMIT 1 OFFSET :offset")
                .param("offset", KEEP_RUNS - 1)
                .query(Long.class).optional().orElse(null);
        if (boundary == null) return;
        jdbc.sql("""
                        DELETE FROM oss_consistency_run
                        WHERE id < :boundary AND status <> 'RUNNING' AND finished_at <= :cutoff
                        """)
                .param("boundary", boundary)
                .param("cutoff", store.now().minus(store.settings().cacheTtl()))
                .update();
    }

    private List<RunView> runs(String condition, int limit) {
        return jdbc.sql("SELECT " + RUN_COLUMNS + """
                         FROM oss_consistency_run r
                        LEFT JOIN app_user u ON u.id=r.started_by
                        WHERE\s""" + condition + " ORDER BY r.id DESC LIMIT " + limit)
                .query((rs, rowNum) -> new RunView(
                        rs.getLong("id"),
                        Mode.valueOf(rs.getString("run_mode")),
                        Status.valueOf(rs.getString("status")),
                        rs.getInt("total_count"),
                        rs.getInt("processed_count"),
                        rs.getInt("cache_hit_count"),
                        rs.getInt("head_count"),
                        rs.getInt("exists_count"),
                        rs.getInt("missing_count"),
                        rs.getInt("error_count"),
                        rs.getString("message"),
                        rs.getObject("started_by", Long.class),
                        rs.getString("display_name"),
                        rs.getObject("started_at", LocalDateTime.class),
                        rs.getObject("updated_at", LocalDateTime.class),
                        rs.getObject("finished_at", LocalDateTime.class)))
                .list();
    }

    private static String clip(String message) {
        if (message == null) return null;
        return message.length() > 500 ? message.substring(0, 500) : message;
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        if (runner instanceof ExecutorService service) {
            service.shutdownNow();
            service.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    public enum Mode {
        /** 冷却期内的结论直接用缓存。 */
        INCREMENTAL,
        /** 无视冷却期，全部重新 HEAD。 */
        FORCE
    }

    public enum Status {
        RUNNING, SUCCEEDED, FAILED, INTERRUPTED
    }

    private record Candidate(long photoId, String objectKey, String cachedKey, OssCheckResult cachedResult,
                             LocalDateTime cachedAt) {
    }

    /** {@code requested}：是否真的发出了 HEAD（没有 object_key 的记录不发）。 */
    private record Outcome(OssCheckResult result, Long size, String error, boolean requested) {
    }

    private static final class Counters {
        int processed;
        int cacheHits;
        int heads;
        int exists;
        int missing;
        int errors;

        void cacheHit(OssCheckResult result) {
            processed++;
            cacheHits++;
            tally(result);
        }

        void checked(Outcome outcome) {
            processed++;
            if (outcome.requested()) heads++;
            tally(outcome.result());
        }

        private void tally(OssCheckResult result) {
            switch (result) {
                case EXISTS -> exists++;
                case MISSING -> missing++;
                case ERROR -> errors++;
            }
        }
    }

    public record RunView(long id, Mode mode, Status status, int total, int processed, int cacheHits, int heads,
                          int exists, int missing, int errors, String message, Long startedBy,
                          String startedByName, LocalDateTime startedAt, LocalDateTime updatedAt,
                          LocalDateTime finishedAt) {
    }

    public record Limits(int minCacheTtlMinutes, int maxCacheTtlMinutes) {
    }

    public record Overview(OssConsistencySettingsService.Settings settings, Limits limits,
                           OssObjectCheckStore.Counts counts, RunView activeRun, List<RunView> recentRuns) {
    }
}
