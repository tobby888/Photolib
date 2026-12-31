package cn.photolib.photo;

import cn.photolib.photo.mapper.PhotoMapper;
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

/** 主站单实例。云端只维护一台临时助手，所有云调用都在上传事务和本地处理池以外。 */
@Component
@RequiredArgsConstructor
@Slf4j
class EciScaler {
    private final PhotoMapper photos;
    private final EciCloud cloud;
    private final EciSession session;
    private final Clock clock;
    private String instance;
    private boolean retiring;
    private Instant reconcileAt = Instant.MIN;
    private Instant retryAfter = Instant.MIN;

    @Scheduled(fixedDelay = 5000)
    synchronized void tick() {
        if (!cloud.enabled() || clock.instant().isBefore(retryAfter)) return;
        try {
            if (!clock.instant().isBefore(reconcileAt)) {
                // 重启或创建请求超时后，旧实例的令牌已失效。只清理本部署专属标签下的资源。
                for (var group : cloud.list()) {
                    if (!group.id().equals(instance)) cloud.delete(group.id());
                }
                // 再核对延迟出现的实例，避免创建超时后重复计费。
                reconcileAt = clock.instant().plusSeconds(300);
            }
            int waiting = photos.countEciPhotos();
            if (instance != null) {
                if (retiring || session.shouldStop(waiting)) {
                    retiring = true;
                    cloud.delete(instance);
                    log.info("已释放图片处理 ECI，待处理 {} 张", waiting);
                    instance = null;
                    retiring = false;
                }
            } else if (waiting > 10) {
                int workers = waiting <= 30 ? 1 : waiting <= 100 ? 2 : 4;
                byte[] secret = new byte[32];
                new SecureRandom().nextBytes(secret);
                String token = HexFormat.of().formatHex(secret);
                reconcileAt = Instant.MIN;
                instance = cloud.create(UUID.randomUUID().toString(), token, workers);
                reconcileAt = clock.instant().plusSeconds(60);
                session.start(token, workers);
                log.info("已申请图片处理 ECI，待处理 {} 张，并发 {}", waiting, workers);
            }
        } catch (Exception failure) {
            retryAfter = clock.instant().plusSeconds(30);
            // SDK 的异常详情可能包含签名请求或启动凭据。
            log.warn("图片处理 ECI 调度失败，本地继续处理，30 秒后重试，错误类型={}", failure.getClass().getSimpleName());
        }
    }

    @PreDestroy
    synchronized void shutdown() {
        if (instance == null) return;
        try {
            cloud.delete(instance);
        } catch (Exception failure) {
            log.warn("关机释放 ECI 失败，下次启动时清理，错误类型={}", failure.getClass().getSimpleName());
        }
    }
}
