package cn.photolib.doc.file;

import cn.photolib.audit.AuditAction;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.ApiResponse;
import cn.photolib.common.ratelimit.RateLimitAddress;
import cn.photolib.doc.DocReader;
import cn.photolib.share.ShareAccessRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/public/doc-file-shares/{token}")
@RequiredArgsConstructor
public class DocFileShareController {
    private static final String SESSION = "X-File-Session";
    private final DocFileShareService service;
    private final ShareAccessRateLimiter limiter;

    @GetMapping
    ApiResponse<DocFileShareService.Access> inspect(@PathVariable String token,
            @RequestHeader(value = SESSION, required = false) String session,
            @AuthenticationPrincipal AuthenticatedUser user, HttpServletRequest request) {
        limiter.requireAllowed(ShareAccessRateLimiter.Action.BROWSE, token, RateLimitAddress.of(request));
        return ApiResponse.ok(service.inspect(token, DocReader.of(user), session));
    }

    @AuditAction("验证文件分享密码")
    @PostMapping("/session")
    ApiResponse<DocFileTickets.Ticket> unlock(@PathVariable String token, @Valid @RequestBody Password body,
                                             HttpServletRequest request) {
        limiter.requireAllowed(ShareAccessRateLimiter.Action.PASSWORD, token, RateLimitAddress.of(request));
        return ApiResponse.ok(service.unlock(token, body.password()));
    }

    @AuditAction("预览分享文件")
    @PostMapping("/preview")
    ApiResponse<DocFileTickets.Ticket> preview(@PathVariable String token,
            @RequestHeader(value = SESSION, required = false) String session,
            @AuthenticationPrincipal AuthenticatedUser user, HttpServletRequest request) {
        return ApiResponse.ok(service.preview(token, DocReader.of(user), session, RateLimitAddress.of(request)));
    }

    @AuditAction("下载分享文件")
    @PostMapping("/download")
    ApiResponse<DocFileService.Download> download(@PathVariable String token,
            @RequestHeader(value = SESSION, required = false) String session,
            @AuthenticationPrincipal AuthenticatedUser user, HttpServletRequest request) {
        return ApiResponse.ok(service.download(token, DocReader.of(user), session, RateLimitAddress.of(request)));
    }

    record Password(@NotBlank @Size(max = 64) String password) {}
}
