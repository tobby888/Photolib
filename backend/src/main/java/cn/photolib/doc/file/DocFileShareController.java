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
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/public/doc-file-shares/{token}")
@RequiredArgsConstructor
public class DocFileShareController {
    private static final String SESSION = "X-File-Session";
    private final DocFileShareService service;
    private final ShareAccessRateLimiter limiter;
    private final ConcurrentHashMap<DeferredResult<ApiResponse<Boolean>>, String> waiting = new ConcurrentHashMap<>();

    @GetMapping
    ApiResponse<DocFileShareService.Access> inspect(@PathVariable String token,
            @RequestHeader(value = SESSION, required = false) String session,
            @AuthenticationPrincipal AuthenticatedUser user, HttpServletRequest request) {
        limiter.requireAllowed(ShareAccessRateLimiter.Action.BROWSE, token, RateLimitAddress.of(request));
        return ApiResponse.ok(service.inspect(token, DocReader.of(user), session));
    }

    /** 只通知权限有变化，访客必须重新鉴权。先登记再核对版本，避免错过两次请求之间的修改。 */
    @GetMapping("/changes")
    DeferredResult<ApiResponse<Boolean>> changes(@PathVariable String token, @RequestParam int version,
                                                  HttpServletRequest request) {
        limiter.requireAllowed(ShareAccessRateLimiter.Action.FILE_CHANGES, token, RateLimitAddress.of(request));
        var result = new DeferredResult<ApiResponse<Boolean>>(25_000L, ApiResponse.ok(false));
        result.onCompletion(() -> waiting.remove(result));
        waiting.put(result, token);
        try {
            if (!service.currentVersion(token, version)) result.setResult(ApiResponse.ok(true));
        } catch (RuntimeException e) {
            waiting.remove(result);
            throw e;
        }
        return result;
    }

    @TransactionalEventListener
    public void changed(DocFileShareService.Changed event) {
        waiting.forEach((result, token) -> {
            if (token.equals(event.token())) result.setResult(ApiResponse.ok(true));
        });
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
