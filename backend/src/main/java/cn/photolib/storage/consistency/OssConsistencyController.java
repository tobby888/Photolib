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
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;
import java.util.Map;

/**
 * 管理员面板 → OSS 文件核对。全部接口只对系统管理员开放并要求两步验证；两个写接口进审计。
 */
@RestController
@RequestMapping("/oss-consistency")
@RequiredArgsConstructor
@ImportRuntimeHints(OssConsistencyController.Hints.class)
public class OssConsistencyController {
    private final OssConsistencyCheckService checks;
    private final OssConsistencySettingsService settings;
    private final OssObjectCheckStore store;

    /** 设置、核对概况、正在进行的核对与最近几次核对。页面在核对进行中轮询它。 */
    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<OssConsistencyCheckService.Overview> overview() {
        return ApiResponse.ok(checks.overview());
    }

    /** {@code result}：PROBLEM（缺失 + HEAD 失败，默认）、MISSING、ERROR、EXISTS、ALL。 */
    @GetMapping("/records")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<PageResponse<OssObjectCheckStore.RecordView>> records(
            @RequestParam(defaultValue = "PROBLEM") String result,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "页码必须从 1 开始，每页 1 到 100 条");
        }
        return ApiResponse.ok(store.page(parseFilter(result), page, pageSize));
    }

    @GetMapping("/runs/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<OssConsistencyCheckService.RunView> run(@PathVariable long id) {
        return ApiResponse.ok(checks.run(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "核对记录不存在")));
    }

    /** 发起一次核对：{@code force=false} 按冷却期使用缓存，{@code force=true} 全部重新 HEAD。 */
    @AuditAction("发起 OSS 文件核对")
    @PostMapping("/runs")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<OssConsistencyCheckService.RunView> start(@RequestBody(required = false) StartRequest request,
                                                          @AuthenticationPrincipal AuthenticatedUser user) {
        boolean force = request != null && Boolean.TRUE.equals(request.force());
        return ApiResponse.ok(checks.start(force
                ? OssConsistencyCheckService.Mode.FORCE : OssConsistencyCheckService.Mode.INCREMENTAL, user.id()));
    }

    @AuditAction("修改 OSS 核对缓存设置")
    @PutMapping("/settings")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<OssConsistencySettingsService.Settings> updateSettings(
            @Valid @RequestBody SettingsRequest request,
            @AuthenticationPrincipal AuthenticatedUser user,
            HttpServletRequest http) {
        Map<String, OssConsistencySettingsService.Change> changes = settings.update(
                request.cacheTtlMinutes(), request.recheckIntervalMinutes(), user.id());
        // 审计日志只看得到路径；把改了哪项、从多少改成多少（分钟）记进详情。
        http.setAttribute(AuditInterceptor.DETAIL_ATTRIBUTE, Map.of("changes", changes));
        return ApiResponse.ok(settings.current());
    }

    private static OssObjectCheckStore.RecordFilter parseFilter(String value) {
        try {
            return OssObjectCheckStore.RecordFilter.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未知的核对结果筛选：" + value);
        }
    }

    record StartRequest(Boolean force) {
    }

    record SettingsRequest(@NotNull Integer cacheTtlMinutes, @NotNull Integer recheckIntervalMinutes) {
    }

    /** {@link AuditInterceptor} 使用 Jackson 2 序列化放入请求属性的变更记录。 */
    static final class Hints implements RuntimeHintsRegistrar {
        @Override
        public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
            hints.reflection().registerType(OssConsistencySettingsService.Change.class,
                    MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.INVOKE_DECLARED_METHODS,
                    MemberCategory.ACCESS_DECLARED_FIELDS);
        }
    }
}
