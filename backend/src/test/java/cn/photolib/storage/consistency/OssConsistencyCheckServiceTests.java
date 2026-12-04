package cn.photolib.storage.consistency;

import cn.photolib.common.error.BusinessException;
import cn.photolib.storage.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * OSS 文件核对：缓存命中不发 HEAD、冷却期与强制模式、过期删除、重启后状态仍在、同一时间只跑一次。
 *
 * <p>存储用测试上下文里的本地磁盘实现外面套一层 Mockito spy，数 {@code find}（即精确 HEAD）被调了几次；
 * 时间用 {@link MutableClock} 往前拨。核对跑在调用线程上（{@code Runnable::run}），写库都落在测试事务里。</p>
 */
@SpringBootTest
@Transactional
class OssConsistencyCheckServiceTests {
    private static final long UPLOADER_ID = 93_099L;
    private static final String PRESENT_A = "photos/oss-check/present-a.jpg";
    private static final String PRESENT_B = "photos/oss-check/present-b.jpg";
    private static final String GONE = "photos/oss-check/gone.jpg";

    @Autowired
    private ObjectStorageService storage;
    @Autowired
    private JdbcClient jdbc;

    private MutableClock clock;
    private OssConsistencySettingsService settings;
    private OssObjectCheckStore store;
    private ObjectStorageService counting;

    @BeforeEach
    void setUp() {
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, enabled, must_change_password)
                VALUES (:id, 'oss-check-admin', 'hash', '核对管理员', 'ADMIN', true, false)
                """).param("id", UPLOADER_ID).update();
        // 核对按设计扫全库：先把已有照片藏起来，让计数可预期。随测试事务回滚。
        jdbc.sql("UPDATE photo SET deleted=1 WHERE deleted=0").update();
        jdbc.sql("DELETE FROM oss_object_check").update();
        jdbc.sql("DELETE FROM oss_consistency_run").update();

        clock = new MutableClock(LocalDateTime.of(2026, 12, 4, 10, 0));
        settings = new OssConsistencySettingsService(jdbc);
        settings.update(7 * 24 * 60, 24 * 60, UPLOADER_ID);
        store = new OssObjectCheckStore(jdbc, settings, clock);
        counting = spy(storage);

        putObject(PRESENT_A);
        putObject(PRESENT_B);
        storage.delete(GONE);
        insertPhoto(93_101L, PRESENT_A, "AVAILABLE");
        insertPhoto(93_102L, PRESENT_B, "ARCHIVED");
        insertPhoto(93_103L, GONE, "AVAILABLE");
    }

    @Test
    void firstRunHeadsEveryPhotoAndPersistsTheResults() {
        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        assertThat(run.status()).isEqualTo(OssConsistencyCheckService.Status.SUCCEEDED);
        assertThat(run.total()).isEqualTo(3);
        assertThat(run.processed()).isEqualTo(3);
        assertThat(run.heads()).isEqualTo(3);
        assertThat(run.cacheHits()).isZero();
        assertThat(run.exists()).isEqualTo(2);
        assertThat(run.missing()).isOne();
        assertThat(run.startedByName()).isEqualTo("核对管理员");
        verify(counting, times(3)).find(anyString());

        OssObjectCheckStore.CheckRecord gone = store.find(93_103L).orElseThrow();
        assertThat(gone.result()).isEqualTo(OssCheckResult.MISSING);
        assertThat(gone.objectKey()).isEqualTo(GONE);
        assertThat(gone.checkedAt()).isEqualTo(clock.localNow());
        assertThat(store.find(93_101L).orElseThrow().objectSize()).isEqualTo(PRESENT_A.length());
    }

    @Test
    void cachedResultsWithinTheRecheckIntervalAvoidHeadRequests() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        LocalDateTime firstCheck = clock.localNow();
        clearInvocations(counting);
        clock.advance(Duration.ofHours(23));

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        verify(counting, never()).find(anyString());
        assertThat(run.cacheHits()).isEqualTo(3);
        assertThat(run.heads()).isZero();
        // 缓存命中照样给出完整结论，缺失的那张不会因为没查而消失。
        assertThat(run.exists()).isEqualTo(2);
        assertThat(run.missing()).isOne();
        // 命中不刷新时间戳：冷却期从真正 HEAD 的那一刻算起。
        assertThat(store.find(93_101L).orElseThrow().checkedAt()).isEqualTo(firstCheck);
    }

    @Test
    void cachedResultsPastTheRecheckIntervalAreHeadedAgain() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        clearInvocations(counting);
        clock.advance(Duration.ofHours(25));

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        verify(counting, times(3)).find(anyString());
        assertThat(run.heads()).isEqualTo(3);
        assertThat(store.find(93_101L).orElseThrow().checkedAt()).isEqualTo(clock.localNow());
    }

    @Test
    void forceModeBypassesTheCooldown() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        clearInvocations(counting);
        clock.advance(Duration.ofMinutes(5));

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.FORCE,
                UPLOADER_ID);

        verify(counting, times(3)).find(anyString());
        assertThat(run.mode()).isEqualTo(OssConsistencyCheckService.Mode.FORCE);
        assertThat(run.cacheHits()).isZero();
        assertThat(run.heads()).isEqualTo(3);
        assertThat(store.find(93_103L).orElseThrow().checkedAt()).isEqualTo(clock.localNow());
    }

    @Test
    void aChangedObjectKeyInvalidatesTheCachedResult() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        clearInvocations(counting);
        // 照片重新处理过、换了成品图：旧 key 的结论不能套到新 key 上。
        String replacement = "photos/oss-check/gone-reprocessed.jpg";
        putObject(replacement);
        jdbc.sql("UPDATE photo SET object_key=:key WHERE id=93103").param("key", replacement).update();
        clock.advance(Duration.ofHours(1));

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        verify(counting, times(1)).find(replacement);
        verify(counting, times(1)).find(anyString());
        assertThat(run.cacheHits()).isEqualTo(2);
        assertThat(run.missing()).isZero();
        assertThat(store.find(93_103L).orElseThrow().result()).isEqualTo(OssCheckResult.EXISTS);
        storage.delete(replacement);
    }

    @Test
    void headFailuresAreRecordedButNeverServedFromTheCache() {
        doThrow(new IllegalStateException("OSS 限流")).when(counting).find(PRESENT_B);
        OssConsistencyCheckService.RunView first = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);
        assertThat(first.errors()).isOne();
        OssObjectCheckStore.CheckRecord failed = store.find(93_102L).orElseThrow();
        assertThat(failed.result()).isEqualTo(OssCheckResult.ERROR);
        assertThat(failed.errorMessage()).contains("OSS 限流");

        clearInvocations(counting);
        clock.advance(Duration.ofMinutes(10));
        OssConsistencyCheckService.RunView second = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        // 只有上次失败的那张再问一次，其余两张走缓存。
        verify(counting, times(1)).find(anyString());
        verify(counting).find(PRESENT_B);
        assertThat(second.cacheHits()).isEqualTo(2);
        assertThat(second.heads()).isOne();
    }

    @Test
    void consecutiveHeadFailuresAbortTheRunInsteadOfHammeringStorage() {
        for (long id = 93_200L; id < 93_200L + OssConsistencyCheckService.MAX_CONSECUTIVE_ERRORS + 5; id++) {
            insertPhoto(id, "photos/oss-check/broken-" + id + ".jpg", "AVAILABLE");
        }
        doThrow(new IllegalStateException("InvalidAccessKeyId")).when(counting).find(anyString());

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        assertThat(run.status()).isEqualTo(OssConsistencyCheckService.Status.FAILED);
        assertThat(run.message()).contains("连续").contains("InvalidAccessKeyId");
        assertThat(run.errors()).isEqualTo(OssConsistencyCheckService.MAX_CONSECUTIVE_ERRORS);
        verify(counting, times(OssConsistencyCheckService.MAX_CONSECUTIVE_ERRORS)).find(anyString());
    }

    @Test
    void boundedConcurrencyGivesTheSameResults() {
        OssConsistencyCheckService concurrent = new OssConsistencyCheckService(counting, jdbc, store, Runnable::run,
                4, true);

        OssConsistencyCheckService.RunView run = concurrent.start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        assertThat(run.heads()).isEqualTo(3);
        assertThat(run.exists()).isEqualTo(2);
        assertThat(run.missing()).isOne();
        assertThat(store.find(93_103L).orElseThrow().result()).isEqualTo(OssCheckResult.MISSING);
    }

    @Test
    void photosOutsideTheLibraryAreNotChecked() {
        insertPhoto(93_110L, "photos/oss-check/uploading.jpg", "UPLOADING");
        insertPhoto(93_111L, "photos/oss-check/processing.jpg", "PROCESSING");
        insertPhoto(93_112L, "photos/oss-check/deleted.jpg", "AVAILABLE");
        jdbc.sql("UPDATE photo SET deleted=1 WHERE id=93112").update();

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        assertThat(run.total()).isEqualTo(3);
        assertThat(run.heads()).isEqualTo(3);
        assertThat(store.find(93_110L)).isEmpty();
        assertThat(store.find(93_112L)).isEmpty();
    }

    @Test
    void entriesPastTheRetentionWindowAreDeleted() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        assertThat(checkRows()).isEqualTo(3);

        clock.advance(Duration.ofDays(7).minusMinutes(1));
        assertThat(store.evictExpired()).isZero();
        assertThat(checkRows()).isEqualTo(3);

        clock.advance(Duration.ofMinutes(1));
        assertThat(store.evictExpired()).isEqualTo(3);
        assertThat(checkRows()).isZero();
    }

    @Test
    void anExpiredEntryIsDeletedLazilyWhenItIsRead() {
        store.record(93_101L, PRESENT_A, OssCheckResult.EXISTS, 9L, null);
        assertThat(store.fresh(93_101L, PRESENT_A)).isPresent();

        clock.advance(Duration.ofDays(8));

        assertThat(store.fresh(93_101L, PRESENT_A)).isEmpty();
        assertThat(store.find(93_101L)).isEmpty();
    }

    @Test
    void aRunEvictsExpiredEntriesBeforeItStartsAndRefreshesThem() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        // 一张照片之后被删了：它的核对记录不会再被刷新，过期后必须被收走。
        jdbc.sql("UPDATE photo SET deleted=1 WHERE id=93103").update();
        clock.advance(Duration.ofDays(8));
        clearInvocations(counting);

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        assertThat(run.heads()).isEqualTo(2);
        assertThat(store.find(93_103L)).isEmpty();
        assertThat(store.find(93_101L).orElseThrow().checkedAt()).isEqualTo(clock.localNow());
    }

    @Test
    void shorteningTheRetentionExpiresExistingEntriesImmediately() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        clock.advance(Duration.ofHours(3));
        assertThat(store.evictExpired()).isZero();

        settings.update(120, 60, UPLOADER_ID);

        assertThat(store.evictExpired()).isEqualTo(3);
    }

    @Test
    void cachedStateAndSettingsSurviveARestart() {
        settings.update(3 * 24 * 60, 12 * 60, UPLOADER_ID);
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        clearInvocations(counting);
        clock.advance(Duration.ofHours(11));

        // 「重启」：重新创建所有组件，内存里什么都不带过来，只剩数据库。
        OssConsistencySettingsService reloadedSettings = new OssConsistencySettingsService(jdbc);
        OssObjectCheckStore reloadedStore = new OssObjectCheckStore(jdbc, reloadedSettings, clock);
        OssConsistencyCheckService restarted = new OssConsistencyCheckService(counting, jdbc, reloadedStore,
                Runnable::run, 1, true);
        restarted.recoverAfterRestart();

        assertThat(reloadedSettings.current().cacheTtlMinutes()).isEqualTo(3 * 24 * 60);
        assertThat(reloadedSettings.current().recheckIntervalMinutes()).isEqualTo(12 * 60);
        OssConsistencyCheckService.RunView run = restarted.start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);
        verify(counting, never()).find(anyString());
        assertThat(run.cacheHits()).isEqualTo(3);
        assertThat(run.missing()).isOne();
        assertThat(restarted.overview().recentRuns()).hasSize(2);
    }

    @Test
    void aRunCutShortByARestartIsMarkedInterruptedAndResumesFromTheCache() {
        // 上一个进程查完两张就被重新部署打断了。
        store.record(93_101L, PRESENT_A, OssCheckResult.EXISTS, 9L, null);
        store.record(93_102L, PRESENT_B, OssCheckResult.EXISTS, 9L, null);
        jdbc.sql("""
                INSERT INTO oss_consistency_run (run_mode, status, total_count, processed_count, started_at, updated_at)
                VALUES ('INCREMENTAL', 'RUNNING', 3, 2, :now, :now)
                """).param("now", clock.localNow()).update();

        OssConsistencyCheckService restarted = service();
        restarted.recoverAfterRestart();

        assertThat(jdbc.sql("SELECT status FROM oss_consistency_run WHERE processed_count=2")
                .query(String.class).single()).isEqualTo("INTERRUPTED");
        assertThat(restarted.overview().activeRun()).isNull();
        clearInvocations(counting);

        OssConsistencyCheckService.RunView resumed = restarted.start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        verify(counting, times(1)).find(GONE);
        verify(counting, times(1)).find(anyString());
        assertThat(resumed.cacheHits()).isEqualTo(2);
        assertThat(resumed.status()).isEqualTo(OssConsistencyCheckService.Status.SUCCEEDED);
    }

    @Test
    void onlyOneRunAtATime() {
        List<Runnable> queued = new ArrayList<>();
        Executor deferred = queued::add;
        OssConsistencyCheckService service = new OssConsistencyCheckService(counting, jdbc, store, deferred, 1, true);

        OssConsistencyCheckService.RunView started = service.start(OssConsistencyCheckService.Mode.FORCE,
                UPLOADER_ID);
        assertThat(started.status()).isEqualTo(OssConsistencyCheckService.Status.RUNNING);
        assertThat(service.overview().activeRun().id()).isEqualTo(started.id());
        assertThatThrownBy(() -> service.start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("正在进行");

        queued.removeFirst().run();

        assertThat(service.run(started.id()).orElseThrow().status())
                .isEqualTo(OssConsistencyCheckService.Status.SUCCEEDED);
        assertThat(service.start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID).status())
                .isEqualTo(OssConsistencyCheckService.Status.RUNNING);
    }

    @Test
    void aRunningRowFromAnotherProcessBlocksUntilItGoesStale() {
        jdbc.sql("""
                INSERT INTO oss_consistency_run (run_mode, status, started_at, updated_at)
                VALUES ('INCREMENTAL', 'RUNNING', :startedAt, :updatedAt)
                """)
                .param("startedAt", clock.localNow().minusMinutes(30))
                .param("updatedAt", clock.localNow().minusMinutes(1))
                .update();
        assertThatThrownBy(() -> service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID))
                .isInstanceOf(BusinessException.class);

        clock.advance(OssConsistencyCheckService.STALE_RUN);

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);
        assertThat(run.status()).isEqualTo(OssConsistencyCheckService.Status.SUCCEEDED);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM oss_consistency_run WHERE status='INTERRUPTED'")
                .query(Long.class).single()).isOne();
    }

    @Test
    void overviewCountsTheLibraryAndTheExpectedHeadsOfTheNextIncrementalRun() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        insertPhoto(93_104L, "photos/oss-check/new-upload.jpg", "AVAILABLE");

        OssObjectCheckStore.Counts counts = service().overview().counts();
        assertThat(counts.total()).isEqualTo(4);
        assertThat(counts.exists()).isEqualTo(2);
        assertThat(counts.missing()).isOne();
        assertThat(counts.unchecked()).isOne();
        assertThat(counts.dueForRecheck()).isZero();

        clock.advance(Duration.ofHours(25));
        assertThat(service().overview().counts().dueForRecheck()).isEqualTo(3);
    }

    @Test
    void recordsListOnlyCurrentResultsAndDefaultsToProblems() {
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);

        var problems = store.page(OssObjectCheckStore.RecordFilter.PROBLEM, 1, 20);
        assertThat(problems.total()).isOne();
        OssObjectCheckStore.RecordView missing = problems.items().getFirst();
        assertThat(missing.photoId()).isEqualTo(93_103L);
        assertThat(missing.result()).isEqualTo(OssCheckResult.MISSING);
        assertThat(missing.recheckAfter()).isEqualTo(clock.localNow().plusDays(1));
        assertThat(missing.expiresAt()).isEqualTo(clock.localNow().plusDays(7));

        assertThat(store.page(OssObjectCheckStore.RecordFilter.ALL, 1, 2).items()).hasSize(2);
        assertThat(store.page(OssObjectCheckStore.RecordFilter.ALL, 1, 2).totalPages()).isEqualTo(2);
        assertThat(store.page(OssObjectCheckStore.RecordFilter.EXISTS, 1, 20).total()).isEqualTo(2);

        // 照片换了成品图：旧结论不再列出。
        jdbc.sql("UPDATE photo SET object_key='photos/oss-check/other.jpg' WHERE id=93103").update();
        assertThat(store.page(OssObjectCheckStore.RecordFilter.PROBLEM, 1, 20).total()).isZero();
    }

    @Test
    void settingsAreValidatedAndReportWhatChanged() {
        assertThatThrownBy(() -> settings.update(30, 0, UPLOADER_ID)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> settings.update(91 * 24 * 60, 0, UPLOADER_ID))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> settings.update(120, 121, UPLOADER_ID))
                .hasMessageContaining("复查间隔");
        assertThatThrownBy(() -> settings.update(120, -1, UPLOADER_ID)).isInstanceOf(BusinessException.class);

        var changes = settings.update(7 * 24 * 60, 0, UPLOADER_ID);
        assertThat(changes).containsOnlyKeys("recheckIntervalMinutes");
        assertThat(changes.get("recheckIntervalMinutes").from()).isEqualTo(24 * 60);
        assertThat(settings.current().updatedBy()).isEqualTo(UPLOADER_ID);
    }

    @Test
    void aZeroRecheckIntervalDisablesCacheHitsButKeepsRecords() {
        settings.update(7 * 24 * 60, 0, UPLOADER_ID);
        service().start(OssConsistencyCheckService.Mode.INCREMENTAL, UPLOADER_ID);
        clearInvocations(counting);

        OssConsistencyCheckService.RunView run = service().start(OssConsistencyCheckService.Mode.INCREMENTAL,
                UPLOADER_ID);

        verify(counting, times(3)).find(anyString());
        assertThat(run.cacheHits()).isZero();
        assertThat(checkRows()).isEqualTo(3);
    }

    private OssConsistencyCheckService service() {
        return new OssConsistencyCheckService(counting, jdbc, store, Runnable::run, 1, true);
    }

    private long checkRows() {
        return jdbc.sql("SELECT COUNT(*) FROM oss_object_check").query(Long.class).single();
    }

    private void putObject(String key) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        storage.put(key, new ByteArrayInputStream(bytes), bytes.length, "image/jpeg");
    }

    private void insertPhoto(long id, String objectKey, String status) {
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     taken_at, size, content_type, object_key, sha256, status, version, deleted)
                VALUES
                    (:id, 'oss check', 'test', '测试拍摄者', :uploaderId, CURRENT_TIMESTAMP,
                     1000, 'image/jpeg', :objectKey, :sha256, :status, 1, false)
                """)
                .param("id", id)
                .param("uploaderId", UPLOADER_ID)
                .param("objectKey", objectKey)
                .param("sha256", "c".repeat(64))
                .param("status", status)
                .update();
    }
}
