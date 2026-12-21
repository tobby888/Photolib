package cn.photolib.worklog;

import cn.photolib.audit.AuditAction;
import cn.photolib.audit.AuditInterceptor;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.common.api.PageResponse;
import cn.photolib.worklog.model.WorklogEntity;
import cn.photolib.worklog.model.WorklogSource;
import cn.photolib.worklog.model.WorklogStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class WorklogController {
    private final WorklogService service;
    private final MyWorklogService myWorklogs;

    @AuditAction("填写工时")
    @PostMapping("/requests/{requestId}/worklogs")
    @PreAuthorize("hasAuthority('WORKLOG_SUBMIT')")
    ApiResponse<WorklogEntity> create(@PathVariable Long requestId, @Valid @RequestBody WorklogRequest request,
                                      @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.create(requestId, request.command(), user));
    }

    /** 不关联需求、只写自定义选题地填报（任意校区通讯录选人）。权限见 WorklogService.createWithoutRequest。 */
    @AuditAction("填写工时")
    @PostMapping("/worklogs")
    @PreAuthorize("hasAuthority('WORKLOG_SUBMIT')")
    ApiResponse<WorklogEntity> createWithoutRequest(@Valid @RequestBody WorklogRequest request,
                                                    @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.createWithoutRequest(request.command(), user));
    }

    @GetMapping("/worklogs")
    @PreAuthorize("hasAnyAuthority('WORKLOG_SUBMIT','WORKLOG_CONFIRM','WORKLOG_EXPORT')")
    ApiResponse<PageResponse<WorklogEntity>> list(
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            @RequestParam(required = false) Long requestId,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) WorklogStatus status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long campusId,
            @RequestParam(required = false) @Size(max = 100) String keyword,
            @RequestParam(required = false) WorklogSource source,
            @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.list(page, pageSize, new WorklogService.ListFilter(
                requestId, projectId, campusId, userId, status, from, to, keyword, source), user));
    }

    @GetMapping("/worklogs/mine")
    @PreAuthorize("isAuthenticated()")
    ApiResponse<MyWorklogService.Result> mine(@Valid @ModelAttribute MyWorklogService.Filter filter,
                                               @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(myWorklogs.list(user, filter));
    }

    @GetMapping("/worklogs/mine/availability")
    @PreAuthorize("isAuthenticated()")
    ApiResponse<Boolean> mineAvailable(@AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(myWorklogs.available(user));
    }

    /** 工时记录页搜索提示：列出当前账号可见的全部工时成员（学号 + 姓名）配对。 */
    @GetMapping("/worklogs/members")
    @PreAuthorize("hasAnyAuthority('WORKLOG_SUBMIT','WORKLOG_CONFIRM','WORKLOG_EXPORT')")
    ApiResponse<List<WorklogService.WorklogMemberPair>> members(@AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.memberPairs(user));
    }

    @AuditAction("修改工时")
    @PutMapping("/worklogs/{id}")
    @PreAuthorize("hasAuthority('WORKLOG_SUBMIT')")
    ApiResponse<WorklogEntity> update(@PathVariable Long id, @Valid @RequestBody WorklogRequest request,
                                      @RequestParam @Min(1) int version,
                                      @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.update(id, request.command(), version, user));
    }

    /**
     * 管理员直接修改工时（姓名、学号、日期、时长、说明、状态、关联需求、自定义选题）。
     * 审计只看得到路径，改了哪些字段、从什么改成什么记进详情，事后能查到原值。
     */
    @AuditAction("直接修改已报工时")
    @PutMapping("/worklogs/{id}/correction")
    @PreAuthorize("hasRole('ADMIN')")
    ApiResponse<WorklogEntity> correct(@PathVariable Long id, @Valid @RequestBody CorrectionRequest request,
                                       @AuthenticationPrincipal AuthenticatedUser user,
                                       HttpServletRequest http) {
        WorklogService.Correction correction = service.correct(id, request.command(), request.version(), user);
        http.setAttribute(AuditInterceptor.DETAIL_ATTRIBUTE, Map.of("changes", correction.changes()));
        return ApiResponse.ok(correction.worklog());
    }

    @AuditAction("提交工时")
    @PostMapping("/worklogs/{id}/submit")
    @PreAuthorize("hasAuthority('WORKLOG_SUBMIT')")
    ApiResponse<WorklogEntity> submit(@PathVariable Long id, @Valid @RequestBody VersionRequest request,
                                      @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.submit(id, request.version(), user));
    }

    @AuditAction("确认工时")
    @PostMapping("/worklogs/{id}/confirm")
    @PreAuthorize("hasAuthority('WORKLOG_CONFIRM')")
    ApiResponse<WorklogEntity> confirm(@PathVariable Long id, @Valid @RequestBody VersionRequest request,
                                       @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.confirm(id, request.version(), user));
    }

    @AuditAction("退回工时")
    @PostMapping("/worklogs/{id}/reject")
    @PreAuthorize("hasAuthority('WORKLOG_CONFIRM')")
    ApiResponse<WorklogEntity> reject(@PathVariable Long id, @Valid @RequestBody RejectRequest request,
                                      @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(service.reject(id, request.reason(), request.version(), user));
    }

    @AuditAction("删除工时")
    @DeleteMapping("/worklogs/{id}")
    @PreAuthorize("hasAnyAuthority('WORKLOG_SUBMIT','WORKLOG_CONFIRM')")
    ApiResponse<Void> delete(@PathVariable Long id, @AuthenticationPrincipal AuthenticatedUser user) {
        service.delete(id, user);
        return ApiResponse.ok();
    }

    record WorklogRequest(@NotNull @PastOrPresent LocalDate workDate,
                          @NotNull Long memberContactId,
                          @Min(0) @Max(1440) int shootingMinutes,
                          @Min(0) @Max(1440) int retouchingMinutes,
                          @Size(max = 1000) String remark,
                          @NotNull WorklogStatus status,
                          // 可选：手写的自定义选题，填了就按它归属选题（WorklogProjectSql）。
                          @Size(max = 200) String customProjectTitle) {
        WorklogService.WorklogCommand command() {
            return new WorklogService.WorklogCommand(
                    workDate, memberContactId,
                    shootingMinutes, retouchingMinutes, remark, status, customProjectTitle);
        }
    }

    record CorrectionRequest(@NotBlank @Size(max = 100) String memberName,
                             @NotBlank @Size(max = 64) String memberStudentId,
                             @NotNull @PastOrPresent LocalDate workDate,
                             @Min(0) @Max(1440) int shootingMinutes,
                             @Min(0) @Max(1440) int retouchingMinutes,
                             @Size(max = 1000) String remark,
                             @Min(1) int version,
                             // 以下几项不传就保持原样，见 WorklogService.correct。
                             WorklogStatus status,
                             Long requestId,
                             Boolean clearRequest,
                             @Size(max = 200) String customProjectTitle,
                             @Size(max = 500) String rejectReason) {
        WorklogService.CorrectionCommand command() {
            return new WorklogService.CorrectionCommand(memberName, memberStudentId, workDate,
                    shootingMinutes, retouchingMinutes, remark, status, requestId,
                    Boolean.TRUE.equals(clearRequest), customProjectTitle, rejectReason);
        }
    }

    record VersionRequest(@Min(1) int version) {
    }

    record RejectRequest(@NotBlank @Size(max = 500) String reason, @Min(1) int version) {
    }
}
