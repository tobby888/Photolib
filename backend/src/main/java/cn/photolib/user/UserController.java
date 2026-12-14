package cn.photolib.user;

import cn.photolib.audit.AuditAction;
import cn.photolib.audit.AuditInterceptor;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpAuthController;
import cn.photolib.auth.mfa.RequiresStepUp;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.common.api.PageResponse;
import cn.photolib.user.model.UserRole;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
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

import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/users")
@RequiredArgsConstructor
public class UserController {
    /** 企业微信通讯录对 userid 的约束：数字、字母和 {@code _-@.} 四种半角符号，1~64 字节。 */
    private static final String WECOM_USERID_PATTERN = "^[A-Za-z0-9_@.-]{0,64}$";
    private static final String WECOM_USERID_MESSAGE =
            "企业微信 UserID 只能包含字母、数字和 _-@. ，且不超过 64 个字符";

    private final UserService userService;
    private final IdpAuthController idpAuth;

    @AuditAction("新建账号")
    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<UserService.CreatedUser> create(@Valid @RequestBody CreateRequest request) {
        idpAuth.requireLocalAccountManagement();
        return ApiResponse.ok(userService.create(new UserService.CreateUser(
                request.username(), request.displayName(), request.role(), request.campusId(),
                request.phone(), request.email(), request.wecomUserid(),
                request.permissionGroupId(), request.campusIds())));
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<PageResponse<UserService.UserView>> list(
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) UserRole role,
            @RequestParam(required = false) Long permissionGroupId,
            @RequestParam(required = false) Long campusId,
            @RequestParam(required = false) Boolean enabled) {
        return ApiResponse.ok(userService.list(page, pageSize, keyword, role,
                permissionGroupId, campusId, enabled));
    }

    @GetMapping("/message-recipients")
    @PreAuthorize("hasAuthority('MESSAGE_SEND')")
    ApiResponse<List<UserService.RecipientView>> messageRecipients() {
        return ApiResponse.ok(userService.messageRecipients());
    }

    @GetMapping("/campus-assignable")
    @PreAuthorize("hasAuthority('MANAGER_CAMPUS_ASSIGN')")
    ApiResponse<List<UserService.CampusAssignmentView>> campusAssignable(
            @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(userService.campusAssignableUsers(user));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN') or #id == authentication.principal.id()")
    ApiResponse<UserService.UserView> get(@PathVariable Long id) {
        return ApiResponse.ok(userService.get(id));
    }

    @AuditAction("修改账号信息")
    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<UserService.UserView> update(@PathVariable Long id, @Valid @RequestBody UpdateRequest request,
                                             HttpServletRequest http) {
        idpAuth.requireLocalAccountManagement();
        UserService.Updated updated = userService.updateTracked(id, new UserService.UpdateUser(
                request.displayName(), request.role(), request.campusId(), request.phone(),
                request.email(), request.wecomUserid(), request.enabled(), request.version(),
                request.permissionGroupId(), request.campusIds(), request.username()));
        // 审计日志按 operator_id 现查用户名，改名后就看不出原来叫什么，所以在详情里留一份。
        if (updated.previousUsername() != null) {
            http.setAttribute(AuditInterceptor.DETAIL_ATTRIBUTE, Map.of("username", Map.of(
                    "from", updated.previousUsername(), "to", updated.user().username())));
        }
        return ApiResponse.ok(updated.user());
    }

    @AuditAction("修改账号权限")
    @PutMapping("/{id}/authorization")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<UserService.UserView> updateAuthorization(
            @PathVariable Long id, @Valid @RequestBody AuthorizationRequest request) {
        return ApiResponse.ok(userService.updateAuthorization(id, request.permissionGroupId(),
                request.campusIds(), request.version()));
    }

    @AuditAction("修改账号校区")
    @PutMapping("/{id}/campus")
    @PreAuthorize("hasAuthority('MANAGER_CAMPUS_ASSIGN')")
    ApiResponse<UserService.UserView> updateCampus(
            @PathVariable Long id, @Valid @RequestBody UpdateCampusRequest request,
            @AuthenticationPrincipal AuthenticatedUser user) {
        return ApiResponse.ok(userService.updateCampus(id, request.campusId(), request.version(), user));
    }

    @AuditAction("重置账号密码")
    @PutMapping("/{id}/password")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<ResetPasswordResponse> resetPassword(@PathVariable Long id) {
        idpAuth.requireLocalAccountManagement();
        return ApiResponse.ok(new ResetPasswordResponse(userService.resetPassword(id)));
    }

    @AuditAction("启用账号")
    @PostMapping("/{id}/enable")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<UserService.UserView> enable(@PathVariable Long id) {
        idpAuth.requireLocalAccountManagement();
        return ApiResponse.ok(userService.setEnabled(id, true));
    }

    @AuditAction("停用账号")
    @PostMapping("/{id}/disable")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<UserService.UserView> disable(@PathVariable Long id) {
        idpAuth.requireLocalAccountManagement();
        return ApiResponse.ok(userService.setEnabled(id, false));
    }

    @AuditAction("删除账号")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @RequiresStepUp
    ApiResponse<Void> delete(@PathVariable Long id, @AuthenticationPrincipal AuthenticatedUser current) {
        idpAuth.requireLocalAccountManagement();
        userService.delete(id, current.id());
        return ApiResponse.ok();
    }

    record CreateRequest(
            @NotBlank @Pattern(regexp = UserService.USERNAME_PATTERN) String username,
            @NotBlank @Size(max = 100) String displayName,
            UserRole role,
            Long campusId,
            Long permissionGroupId,
            Set<@NotNull Long> campusIds,
            @Size(max = 32) String phone,
            @Email @Size(max = 255) String email,
            @Pattern(regexp = WECOM_USERID_PATTERN, message = WECOM_USERID_MESSAGE)
            String wecomUserid) {
    }

    record UpdateRequest(
            /* 不传表示不改登录账号。 */
            @Pattern(regexp = UserService.USERNAME_PATTERN, message = "登录账号须为 3-64 位字母、数字或 ._-")
            String username,
            @NotBlank @Size(max = 100) String displayName,
            UserRole role,
            Long campusId,
            Long permissionGroupId,
            Set<@NotNull Long> campusIds,
            @Size(max = 32) String phone,
            @Email @Size(max = 255) String email,
            @Pattern(regexp = WECOM_USERID_PATTERN, message = WECOM_USERID_MESSAGE)
            String wecomUserid,
            boolean enabled,
            @Min(1) int version) {
    }

    record UpdateCampusRequest(@NotNull Long campusId, @Min(1) int version) {
    }

    record AuthorizationRequest(@NotNull Long permissionGroupId,
                                @NotNull Set<@NotNull Long> campusIds,
                                @Min(1) int version) {
    }

    record ResetPasswordResponse(String initialPassword) {
    }
}
