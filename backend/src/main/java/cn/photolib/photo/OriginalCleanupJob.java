package cn.photolib.photo;

import cn.photolib.admin.AdminAlertEntity;
import cn.photolib.admin.AdminAlertMapper;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.storage.ObjectStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class OriginalCleanupJob {
    static final int BATCH_SIZE = 500;
    static final int MAX_BATCHES_PER_RUN = 50;
    private static final String ALERT_TYPE = "ORIGINAL_CLEANUP_FAILED";

    private final PhotoMapper photoMapper;
    private final ObjectStorageService storage;
    private final AdminAlertMapper alertMapper;

    @Value("${photolib.photo.original-cleanup-enabled:true}")
    private boolean enabled = true;

    @Scheduled(cron = "0 0 0 * * *", zone = "Asia/Shanghai")
    public void clean() {
        if (!enabled) return;
        int cleaned = clean(LocalDateTime.now());
        if (cleaned > 0) {
            log.info("定时清理到期原图完成，共清理 {} 张", cleaned);
        }
    }

    int clean(LocalDateTime now) {
        int cleaned = 0;
        long afterId = 0L;
        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            // 使用显式 SQL 与主键游标分页：既避免 MyBatis-Plus LambdaQueryWrapper 的
            // SerializedLambda / OGNL 集合反射风险（GraalVM Native Image 友好），
            // 又避免单条删除失败时重复命中同一批行造成死循环。
            List<PhotoEntity> candidates = photoMapper.findExpiredOriginals(now, afterId, BATCH_SIZE);
            if (candidates.isEmpty()) {
                break;
            }
            for (PhotoEntity photo : candidates) {
                if (photo.getId() != null && photo.getId() > afterId) {
                    afterId = photo.getId();
                }
                String originalKey = photo.getOriginalObjectKey();
                if (originalKey == null) {
                    continue;
                }
                try {
                    storage.delete(originalKey);
                    // MyBatis-Plus 默认 FieldStrategy.NOT_NULL，updateById 会忽略 null 字段，
                    // 必须使用显式 SQL 把 original_object_key / original_delete_after 置空。
                    if (photoMapper.clearOriginalObject(photo.getId(), originalKey, now) > 0) {
                        cleaned++;
                    }
                } catch (Exception ex) {
                    recordAlertIfAbsent(photo.getId(), ex, now);
                }
            }
            if (candidates.size() < BATCH_SIZE) {
                break;
            }
        }
        return cleaned;
    }

    private void recordAlertIfAbsent(Long photoId, Exception ex, LocalDateTime now) {
        String resourceId = String.valueOf(photoId);
        if (alertMapper.countUnresolved(ALERT_TYPE, "PHOTO", resourceId) > 0) {
            return;
        }
        AdminAlertEntity alert = new AdminAlertEntity();
        alert.setType(ALERT_TYPE);
        String message = "原图清理失败：" + ex.getMessage();
        alert.setMessage(message.length() > 1000 ? message.substring(0, 1000) : message);
        alert.setResourceType("PHOTO");
        alert.setResourceId(resourceId);
        alert.setResolved(false);
        alert.setCreatedAt(now);
        alertMapper.insert(alert);
    }
}
