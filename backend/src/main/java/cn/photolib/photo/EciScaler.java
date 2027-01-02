package cn.photolib.photo;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.photo.mapper.EciScheduleMapper;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.storage.EciWorkerArtifacts;
import cn.photolib.storage.StorageProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/** 单主站。只有定时任务操作云资源，管理接口可在准备制品期间取消申请。 */
@Component
@RequiredArgsConstructor
@Slf4j
class EciScaler {
    private final PhotoMapper photos;
    private final EciCloud cloud;
    private final EciSession session;
    private final Clock clock;
    private final StorageProperties storage;
    private final EciScheduleMapper schedule;
    private final EciPhotoController leases;

    private String instance;
    private int workers;
    private Instant startedAt;
    private Integer waiting;
    private boolean paused;
    private boolean preparing;
    private boolean retiring;
    private boolean force;
    private boolean closing;
    private Instant pendingUntil = Instant.MIN;
    private Instant reconcileAt = Instant.MIN;
    private Instant retryAt = Instant.MIN;
    private String error;
    private String pauseReason;

    @PostConstruct
    void load() {
        if (!cloud.enabled()) return;
        paused = schedule.paused();
        pendingUntil = Instant.ofEpochMilli(schedule.pendingUntil());
    }

    @Scheduled(fixedDelay = 5000)
    void tick() {
        if (!cloud.enabled()) return;
        try {
            if (!shouldPrepare()) return;
            var downloads = cloud.prepare();
            // 制品准备期间仍可暂停。发送前再确认没有运行中或正在删除的旧实例。
            if (!reconcile()) return;
            synchronized (this) {
                if (!closing && !paused) create(downloads);
            }
        } catch (Exception failure) {
            synchronized (this) {
                retryAt = clock.instant().plusSeconds(30);
                error = retiring ? "释放尚未确认，将自动重试。" : "调度失败，主站继续本地处理，将自动重试。";
                // SDK 的异常详情可能包含签名请求或启动凭据。
                log.warn("图片处理 ECI 调度失败，错误类型={}", failure.getClass().getSimpleName());
            }
        } finally {
            synchronized (this) {
                preparing = false;
            }
        }
    }

    private synchronized boolean shouldPrepare() throws Exception {
        if (closing) return false;
        if (instance != null) {
            manageInstance();
            return false;
        }
        if (clock.instant().isBefore(retryAt)) return false;
        boolean unknown = clock.instant().isBefore(pendingUntil);
        if (!clock.instant().isBefore(reconcileAt)) {
            boolean clear = reconcile();
            reconcileAt = clock.instant().plusSeconds(unknown || !clear ? 30 : 300);
            if (!clear) return false;
        }
        waiting = photos.countEciPhotos(storage.imageTargetBytes());
        error = null;
        preparing = !paused && !unknown && waiting > 10;
        return preparing;
    }

    private void create(EciWorkerArtifacts.Downloads downloads) throws Exception {
        waiting = photos.countEciPhotos(storage.imageTargetBytes());
        if (waiting <= 10) return;
        int count = waiting <= 30 ? 1 : waiting <= 100 ? 2 : 4;
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        String token = HexFormat.of().formatHex(secret);
        // 先落库再发请求。响应丢失（含进程退出）时，列表暂时查空不能证明未创建。
        Instant until = clock.instant().plusSeconds(EciCloud.LIFETIME_SECONDS);
        schedule.setPendingUntil(until.toEpochMilli());
        pendingUntil = until;
        reconcileAt = Instant.MIN;
        String id = cloud.create(UUID.randomUUID().toString(), token, count, downloads);
        if (id == null || id.isBlank()) throw new IllegalStateException("未返回实例 ID");
        instance = id;
        workers = count;
        startedAt = clock.instant();
        reconcileAt = startedAt.plusSeconds(60);
        session.start(token, count);
        log.info("已申请图片处理 ECI，待处理 {} 张，并发 {}", waiting, count);
    }

    // 已知实例的释放和重试必须优先于数据库及其它实例的对账。
    private void manageInstance() throws Exception {
        if (!retiring) {
            Instant result = session.lastResult();
            Instant progress = result == null ? startedAt : result;
            if (!clock.instant().isBefore(startedAt.plusSeconds(EciCloud.LIFETIME_SECONDS))) {
                retire();
            } else if (!clock.instant().isBefore(progress.plusSeconds(300))) {
                paused = true;
                pauseReason = "连续 5 分钟未收到有效成品，已暂停调度。请检查工作进程和内网连接后恢复。";
                retire();
                try {
                    schedule.setPaused(true);
                } finally {
                    // 即使暂停状态写入失败，也必须尝试删除已知实例。
                    release();
                }
                return;
            } else {
                try {
                    waiting = photos.countEciPhotos(storage.imageTargetBytes());
                } catch (RuntimeException failure) {
                    // 无法确认需求时停止领取，允许已有租约完成。
                    waiting = null;
                    error = "无法读取队列，停止领取并等待回传。";
                }
                if (session.shouldStop(paused || waiting == null ? 0 : waiting)) retire();
            }
        }
        if (retiring) {
            if (!clock.instant().isBefore(retryAt)) release();
        } else if (!clock.instant().isBefore(reconcileAt)) {
            reconcileAt = clock.instant().plusSeconds(30);
            reconcile();
            reconcileAt = clock.instant().plusSeconds(300);
            if (waiting != null) error = null;
        }
    }

    private boolean reconcile() throws Exception {
        boolean clear = true;
        for (var group : cloud.list()) {
            if (group.id().equals(instance) || group.stopped()) continue;
            clear = false;
            cloud.delete(group.id(), false);
        }
        return clear;
    }

    private void retire() {
        retiring = true;
        retryAt = Instant.MIN;
        session.revoke();
        leases.abandon();
    }

    private void release() throws Exception {
        cloud.delete(instance, force);
        log.info("已提交图片处理 ECI 释放请求，实例 {}", instance);
        instance = null;
        workers = 0;
        startedAt = null;
        retiring = force = false;
        error = null;
        retryAt = reconcileAt = Instant.MIN;
        schedule.setPendingUntil(0);
        pendingUntil = Instant.MIN;
    }

    synchronized Status pause(boolean value) {
        requireEnabled();
        schedule.setPaused(value);
        paused = value;
        if (value && instance != null && !retiring && session.shouldStop(0)) retire();
        if (!value) pauseReason = null;
        return status();
    }

    synchronized Status forceRelease(String id) {
        requireEnabled();
        if (instance == null || !instance.equals(id)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "实例已变更，请刷新后重试");
        }
        schedule.setPaused(true);
        paused = force = true;
        error = null;
        retire();
        return status();
    }

    private void requireEnabled() {
        if (!cloud.enabled()) throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "服务器未启用 ECI");
    }

    record Status(boolean enabled, boolean paused, String state, Integer waiting, String instanceId,
                  int workers, int inFlight, Instant startedAt, Instant lastContact, Instant lastResult,
                  Instant retryAt, String error, long targetBytes) {}

    synchronized Status status() {
        Instant now = clock.instant();
        String state;
        if (!cloud.enabled()) state = "DISABLED";
        else if (retiring) state = "RELEASING";
        else if (instance != null) state = session.draining() ? "DRAINING" : session.contacted() ? "RUNNING" : "STARTING";
        else if (now.isBefore(pendingUntil)) state = "UNKNOWN";
        else if (paused) state = "PAUSED";
        else if (now.isBefore(retryAt)) state = "COOLDOWN";
        else state = preparing ? "PREPARING" : "IDLE";
        return new Status(cloud.enabled(), paused, state, waiting, instance, workers, session.inFlight(),
                startedAt, instance != null && session.contacted() ? session.lastContact() : null,
                instance != null ? session.lastResult() : null,
                now.isBefore(retryAt) ? retryAt : "UNKNOWN".equals(state) ? pendingUntil : null,
                error == null ? pauseReason : error, storage.imageTargetBytes());
    }

    @PreDestroy
    synchronized void shutdown() {
        closing = true;
        if (!cloud.enabled()) return;
        try {
            if (instance != null) {
                retire();
                release();
            } else if (clock.instant().isBefore(pendingUntil)) {
                reconcile();
            }
        } catch (Exception failure) {
            log.warn("关机释放 ECI 失败，下次启动时清理，错误类型={}", failure.getClass().getSimpleName());
        }
    }
}
