package cn.photolib.admin;

import cn.photolib.audit.AuditAction;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.mfa.RequiresStepUp;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.request.model.RequestStatus;
import cn.photolib.storage.OssAccessMonitor;
import cn.photolib.uploadlimit.UploadLimit;
import cn.photolib.uploadlimit.UploadLimitService;
import cn.photolib.user.model.UserRole;
import cn.photolib.worklog.model.WorklogStatus;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class AdminController {
    private final AdminAlertMapper alertMapper;
    private final UploadLimitService uploadLimits;

    @GetMapping("/metadata/options")
    @PreAuthorize("isAuthenticated()")
    ApiResponse<Map<String, Object>> options() {
        return ApiResponse.ok(Map.of(
                "roles", UserRole.values(),
                "projectStatuses", ProjectStatus.values(),
                "requestStatuses", RequestStatus.values(),
                "photoStatuses", PhotoStatus.values(),
                "worklogStatuses", WorklogStatus.values(),
                "allowedImageTypes", List.of("image/jpeg", "image/png", "image/gif", ImageUploadPolicy.RAW),
                "singleImageMaxBytes", uploadLimits.value(UploadLimit.PHOTO_IMAGE_MAX_BYTES),
                "batchImageMaxCount", uploadLimits.count(UploadLimit.PHOTO_ZIP_MAX_IMAGES),
                "zipMaxBytes", uploadLimits.value(UploadLimit.PHOTO_ZIP_MAX_BYTES),
                "batchDownloadMaxCount", 200
        ));
    }

    @GetMapping("/admin-alerts")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<List<AdminAlertEntity>> alerts(@RequestParam(defaultValue = "false") boolean resolved) {
        return ApiResponse.ok(alertMapper.selectList(Wrappers.<AdminAlertEntity>lambdaQuery()
                .eq(AdminAlertEntity::getResolved, resolved)
                .orderByDesc(AdminAlertEntity::getCreatedAt).last("LIMIT 500")));
    }

    @GetMapping("/admin-alerts/oss")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<List<AdminAlertEntity>> ossAlerts() {
        return ApiResponse.ok(alertMapper.selectList(Wrappers.<AdminAlertEntity>lambdaQuery()
                .eq(AdminAlertEntity::getResolved, false)
                .in(AdminAlertEntity::getType, OssAccessMonitor.CREDENTIAL_ALERT, OssAccessMonitor.CONVERSION_ALERT)
                .orderByDesc(AdminAlertEntity::getCreatedAt)));
    }

    @AuditAction("处理系统告警")
    @PostMapping("/admin-alerts/{id}/resolve")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<Void> resolve(@PathVariable Long id, @AuthenticationPrincipal AuthenticatedUser user) {
        AdminAlertEntity alert = alertMapper.selectById(id);
        if (alert != null) {
            alert.setResolved(true);
            alert.setResolvedAt(LocalDateTime.now());
            alert.setResolvedBy(user.id());
            alertMapper.updateById(alert);
        }
        return ApiResponse.ok();
    }
}
