package cn.photolib.photo;

import cn.photolib.admin.AdminAlertEntity;
import cn.photolib.admin.AdminAlertMapper;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.storage.ObjectStorageService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    @Scheduled(cron = "0 0 0 * * *", zone = "Asia/Shanghai")
    public void clean() {
        int cleaned = clean(LocalDateTime.now());
        if (cleaned > 0) {
            log.info("定时清理到期原图完成，共清理 {} 张", cleaned);
        }
    }

    int clean(LocalDateTime now) {
        int cleaned = 0;
        Set<Long> failedIds = new HashSet<>();
        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            LambdaQueryWrapper<PhotoEntity> query = Wrappers.<PhotoEntity>lambdaQuery()
                    .isNotNull(PhotoEntity::getOriginalObjectKey)
                    .le(PhotoEntity::getOriginalDeleteAfter, now)
                    .orderByAsc(PhotoEntity::getOriginalDeleteAfter, PhotoEntity::getId)
                    .last("LIMIT " + BATCH_SIZE);
            if (!failedIds.isEmpty()) {
                query.notIn(PhotoEntity::getId, failedIds);
            }
            List<PhotoEntity> candidates = photoMapper.selectList(query);
            if (candidates.isEmpty()) {
                break;
            }
            for (PhotoEntity photo : candidates) {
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
                    failedIds.add(photo.getId());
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
        Long existing = alertMapper.selectCount(Wrappers.<AdminAlertEntity>lambdaQuery()
                .eq(AdminAlertEntity::getType, ALERT_TYPE)
                .eq(AdminAlertEntity::getResourceType, "PHOTO")
                .eq(AdminAlertEntity::getResourceId, resourceId)
                .eq(AdminAlertEntity::getResolved, false));
        if (existing != null && existing > 0) {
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
