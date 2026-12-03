package cn.photolib.salary;

import cn.photolib.audit.AuditAction;
import cn.photolib.audit.AuditSkip;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工资计算（统计面板「工资计算」）：按选题计算、查看明细、导出 XLSX。见 API.md §12.7。
 * 只有持 {@code SALARY_CALCULATE} 的全局账号（默认管理员组、部长组）能用。
 */
@RestController
@RequestMapping("/salary-calculations")
@RequiredArgsConstructor
public class SalaryCalculationController {
    private final SalaryCalculationService salaries;

    @GetMapping
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ApiResponse<List<SalaryCalculationService.CalculationSummary>> list(
            @RequestParam(defaultValue = "50") int limit, @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(salaries.list(limit, principal));
    }

    @AuditAction("计算工资")
    @PostMapping
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ApiResponse<SalaryCalculationService.CalculationSummary> calculate(@Valid @RequestBody CalculateRequest request,
                                                                      @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(salaries.calculate(request.from(), request.to(), request.formula(),
                request.projectFormulaMap(), principal));
    }

    /** 计算前按选题设置公式用：这一期会结算的选题（与计算同一口径）。只读。 */
    @GetMapping("/projects")
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ApiResponse<List<SalaryCalculationService.ProjectOption>> projects(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(salaries.projectOptions(from, to, principal));
    }

    /** 公式编辑器：可用的字段、函数，默认公式和最近一次计算用的公式。 */
    @GetMapping("/formula")
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ApiResponse<SalaryCalculationService.FormulaReference> formula(@AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(salaries.formulaReference(principal));
    }

    /** 检查公式并用示例值试算。只读，POST 只是因为公式放在请求体里更省事（不用转义）。 */
    @AuditSkip("只读校验，不落库；编辑器每改一次都会请求")
    @PostMapping("/formula/check")
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ApiResponse<SalaryCalculationService.FormulaCheck> check(@Valid @RequestBody FormulaRequest request,
                                                             @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(salaries.check(request.formula(), principal));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ApiResponse<SalaryCalculationService.Detail> detail(@PathVariable long id,
                                                        @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(salaries.detail(id, principal));
    }

    @AuditAction("导出工资明细")
    @GetMapping(value = "/{id}/export", produces = SalaryWorkbook.CONTENT_TYPE)
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ResponseEntity<byte[]> export(@PathVariable long id, @AuthenticationPrincipal AuthenticatedUser principal) {
        SalaryCalculationService.Detail detail = salaries.detail(id, principal);
        return ResponseEntity.ok()
                // 文件名带中文，走 RFC 5987 编码。
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(SalaryWorkbook.fileName(detail.calculation()), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(SalaryWorkbook.CONTENT_TYPE))
                .body(SalaryWorkbook.write(detail));
    }

    @AuditAction("删除工资计算")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('SALARY_CALCULATE')")
    ApiResponse<Void> delete(@PathVariable long id, @AuthenticationPrincipal AuthenticatedUser principal) {
        salaries.delete(id, principal);
        return ApiResponse.ok();
    }

    /** 一次计算里最多给多少个选题单独设置公式（一期几十到几百个选题，留足余量）。 */
    static final int MAX_PROJECT_FORMULAS = 2000;

    /**
     * {@code formula} 是统一公式，为空时用默认公式；{@code projectFormulas} 是个别选题单独设置的公式，
     * {@code key} 是选题分组键（{@code p:<id>} / {@code c:<名字>}），同一个键出现多次时以最后一个为准。
     */
    record CalculateRequest(@NotNull LocalDate from, @NotNull LocalDate to,
                            @Size(max = SalaryFormula.MAX_LENGTH) String formula,
                            @Size(max = MAX_PROJECT_FORMULAS, message = "单独设置公式的选题最多 " + MAX_PROJECT_FORMULAS + " 个")
                            List<@Valid @NotNull ProjectFormulaRequest> projectFormulas) {
        Map<String, String> projectFormulaMap() {
            Map<String, String> result = new LinkedHashMap<>();
            if (projectFormulas != null) projectFormulas.forEach(item -> result.put(item.key(), item.formula()));
            return result;
        }
    }

    /** 自定义选题的名字最长 200，分组键再加 {@code c:} 前缀。 */
    record ProjectFormulaRequest(@NotBlank(message = "选题标识不能为空") @Size(max = 210) String key,
                                 @Size(max = SalaryFormula.MAX_LENGTH) String formula) {}

    record FormulaRequest(@Size(max = SalaryFormula.MAX_LENGTH) String formula) {}
}
