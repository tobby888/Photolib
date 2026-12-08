package cn.photolib.statistics.exportmail;

import cn.photolib.audit.AuditAction;
import cn.photolib.audit.AuditSkip;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.mfa.RequiresStepUp;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.mail.MailTemplateStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * 统计导出信息邮件（数据统计面板「发送导出信息」）与模板管理（管理员面板「邮件模板 → 统计导出」）。
 */
@RestController
@RequestMapping("/statistics-export-mails")
@RequiredArgsConstructor
public class StatisticsExportMailController {
    private final StatisticsExportMailService service;
    private final StatisticsExportMailTemplateService templates;
    private final StatisticsExportMailSettingService settings;

    @GetMapping("/status")
    @PreAuthorize("hasAuthority('STATISTICS_EXPORT_MAIL_SEND')")
    ApiResponse<StatisticsExportMailService.Status> status(@AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(service.status(principal));
    }

    @GetMapping("/candidates")
    @PreAuthorize("hasAuthority('STATISTICS_EXPORT_MAIL_SEND')")
    ApiResponse<StatisticsExportMailDataService.CandidatePayload> candidates(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(service.candidates(from, to, principal));
    }

    @AuditSkip("只读预览统计导出邮件，不发信、不落库")
    @PostMapping("/preview")
    @PreAuthorize("hasAuthority('STATISTICS_EXPORT_MAIL_SEND')")
    ApiResponse<PreviewResponse> preview(@Valid @RequestBody PreviewRequest request,
                                         @AuthenticationPrincipal AuthenticatedUser principal) {
        if ((request.subject() != null || request.html() != null) && !principal.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "只有管理员可以预览自定义模板");
        }
        StatisticsExportMailRenderer.Rendered rendered = service.preview(
                request.from(), request.to(), request.userIds(), request.subject(), request.html(), principal);
        return ApiResponse.ok(new PreviewResponse(rendered.subject(), rendered.html()));
    }

    @AuditAction("发送统计导出邮件")
    @PostMapping("/send")
    @PreAuthorize("hasAuthority('STATISTICS_EXPORT_MAIL_SEND')")
    ApiResponse<StatisticsExportMailService.RecordView> send(@Valid @RequestBody SendRequest request,
                                                             @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(service.send(request.from(), request.to(), request.userIds(), principal));
    }

    @GetMapping("/records")
    @PreAuthorize("hasAuthority('STATISTICS_EXPORT_MAIL_SEND')")
    ApiResponse<List<StatisticsExportMailService.RecordView>> records(
            @RequestParam(defaultValue = "20") int limit,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(service.records(limit, principal));
    }

    @AuditAction("下载统计导出邮件表格")
    @GetMapping("/records/{id}/files/{fileKey}")
    @PreAuthorize("hasAuthority('STATISTICS_EXPORT_MAIL_SEND')")
    ResponseEntity<InputStreamResource> download(@PathVariable long id, @PathVariable String fileKey,
                                                 @AuthenticationPrincipal AuthenticatedUser principal) {
        StatisticsExportMailService.DownloadFile file = service.openDownloadByRecord(id, fileKey, principal);
        return ResponseEntity.ok()
                .contentLength(file.size())
                .contentType(MediaType.parseMediaType(file.contentType()))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
                .body(new InputStreamResource(file.stream()));
    }

    @GetMapping("/settings")
    @PreAuthorize("hasRole('ADMIN')")
    ApiResponse<StatisticsExportMailSettingService.SettingView> settings() {
        return ApiResponse.ok(settings.current());
    }

    @AuditAction("修改统计导出链接有效期")
    @PutMapping("/settings")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<StatisticsExportMailSettingService.SettingView> saveSettings(
            @Valid @RequestBody SettingsRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(settings.update(request.downloadTtlMinutes(), principal));
    }

    @GetMapping("/template")
    @PreAuthorize("hasRole('ADMIN')")
    ApiResponse<MailTemplateStore.View> template() {
        return ApiResponse.ok(templates.view());
    }

    @AuditAction("修改统计导出邮件模板")
    @PutMapping("/template")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<MailTemplateStore.View> saveTemplate(@Valid @RequestBody TemplateRequest request,
                                                     @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(templates.save(request.subject(), request.html(),
                request.version() == null ? 0 : request.version(), principal));
    }

    @AuditAction("恢复默认统计导出邮件模板")
    @DeleteMapping("/template")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<MailTemplateStore.View> resetTemplate() {
        return ApiResponse.ok(templates.reset());
    }

    @AuditAction("发送统计导出测试邮件")
    @PostMapping("/template/test")
    @PreAuthorize("hasRole('ADMIN')")
    ApiResponse<TestResponse> sendTest(@Valid @RequestBody PreviewRequest request,
                                       @AuthenticationPrincipal AuthenticatedUser principal) {
        return ApiResponse.ok(new TestResponse(service.sendTest(
                request.from(), request.to(), request.userIds(), request.subject(), request.html(), principal)));
    }

    record PreviewRequest(@NotNull LocalDate from, @NotNull LocalDate to,
                          @Size(max = StatisticsExportMailDataService.MAX_SELECTED_USERS) List<@NotNull Long> userIds,
                          @Size(max = MailTemplateStore.MAX_SUBJECT) String subject,
                          @Size(max = MailTemplateStore.MAX_HTML) String html) {}

    record PreviewResponse(String subject, String html) {}

    record SendRequest(@NotNull LocalDate from, @NotNull LocalDate to,
                       @NotEmpty @Size(max = StatisticsExportMailDataService.MAX_SELECTED_USERS) List<@NotNull Long> userIds) {}

    record SettingsRequest(@NotNull Integer downloadTtlMinutes) {}

    record TemplateRequest(@NotNull String subject, @NotNull String html, Integer version) {}

    record TestResponse(String email) {}
}
