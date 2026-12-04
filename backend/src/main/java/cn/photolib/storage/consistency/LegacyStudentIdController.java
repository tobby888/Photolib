package cn.photolib.storage.consistency;

import cn.photolib.audit.AuditAction;
import cn.photolib.audit.AuditInterceptor;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.mfa.RequiresStepUp;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理员面板 → OSS 文件核对 → 迁移学号修正（{@link LegacyStudentIdService}）。
 * 和核对页其余接口一样只对系统管理员开放并要求两步验证；改学号的写接口进审计，详情里记改之前的值。
 */
@RestController
@RequestMapping("/oss-consistency/legacy-student-ids")
@RequiredArgsConstructor
public class LegacyStudentIdController {
    private final LegacyStudentIdService service;

    @GetMapping("/summary")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<LegacyStudentIdService.Summary> summary() {
        return ApiResponse.ok(service.summary());
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<PageResponse<LegacyStudentIdService.LegacyPhoto>> page(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String photographerName,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "页码必须从 1 开始，每页 1 到 100 条");
        }
        return ApiResponse.ok(service.page(keyword, photographerName, page, pageSize));
    }

    /** 「选中全部筛选结果」用：按同样的筛选返回图片 id。 */
    @GetMapping("/ids")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<List<Long>> ids(@RequestParam(required = false) String keyword,
                                @RequestParam(required = false) String photographerName) {
        return ApiResponse.ok(service.ids(keyword, photographerName));
    }

    @AuditAction("修正迁移图片的拍摄者学号")
    @PostMapping("/reassign")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<LegacyStudentIdService.Reassignment> reassign(
            @RequestBody LegacyStudentIdService.ReassignCommand request,
            HttpServletRequest http,
            @AuthenticationPrincipal AuthenticatedUser user) {
        LegacyStudentIdService.Reassignment result = service.reassign(request, user);
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("source", result.source());
        if (request.contactId() != null) audit.put("contactId", request.contactId());
        audit.put("studentId", result.studentId());
        audit.put("photographerName", result.photographerName());
        audit.put("photoCount", result.photoCount());
        audit.put("changedCount", result.changedCount());
        audit.put("adoptionsUpdated", result.adoptionsUpdated());
        audit.put("previous", result.previous());
        http.setAttribute(AuditInterceptor.DETAIL_ATTRIBUTE, audit);
        return ApiResponse.ok(result);
    }
}
