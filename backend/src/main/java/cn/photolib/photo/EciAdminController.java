package cn.photolib.photo;

import cn.photolib.audit.AuditAction;
import cn.photolib.auth.mfa.RequiresStepUp;
import cn.photolib.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/eci")
@PreAuthorize("hasRole('ADMIN')")
@RequiresStepUp
@RequiredArgsConstructor
public class EciAdminController {
    private final EciScaler scaler;

    @GetMapping
    ApiResponse<EciScaler.Status> status() {
        return ApiResponse.ok(scaler.status());
    }

    @PostMapping("/pause")
    @AuditAction("暂停 ECI 调度")
    ApiResponse<EciScaler.Status> pause() {
        return ApiResponse.ok(scaler.pause(true));
    }

    @PostMapping("/resume")
    @AuditAction("恢复 ECI 调度")
    ApiResponse<EciScaler.Status> resume() {
        return ApiResponse.ok(scaler.pause(false));
    }

    record ReleaseRequest(@NotBlank String instanceId) {}

    @PostMapping("/release")
    @AuditAction("暂停调度并强制释放 ECI")
    ApiResponse<EciScaler.Status> release(@Valid @RequestBody ReleaseRequest request) {
        return ApiResponse.ok(scaler.forceRelease(request.instanceId()));
    }
}
