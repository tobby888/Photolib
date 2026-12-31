package cn.photolib.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

@Component
@RequiredArgsConstructor
public class AccessTokenFilter extends OncePerRequestFilter {
    /** 当前请求所属会话的 id，供敏感操作再验证（{@code StepUpInterceptor}）读取。 */
    public static final String SESSION_ID_ATTRIBUTE = "photolib.sessionId";

    private final AuthService authService;
    @Autowired(required = false)
    private FtpIngestAuthentication ftp;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // ECI 使用本次实例专有的凭据，由 SecurityConfig 校验，不查询用户会话。
        if (applicationPath(request).startsWith("/api/v1/internal/eci/")) {
            chain.doFilter(request, response);
            return;
        }
        // 仅在此路径信任 FTP 服务传来的 IdP 主体。普通 Bearer 和服务凭据不能互换。
        if (applicationPath(request).startsWith("/api/v1/ftp/")) {
            if (ftp != null && ftp.accepts(request.getHeader("X-PhotoLib-FTP-Token"))) {
                AuthenticatedUser user = ftp.resolve(request.getHeader("X-PhotoLib-Subject"));
                if (user == null) {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"FORBIDDEN\",\"message\":\"请先登录 PhotoLib 主站并确认账号已启用且具备访问权限\"}");
                    return;
                }
                authenticate(user, List.of(new SimpleGrantedAuthority(FtpIngestAuthentication.AUTHORITY)));
            }
            chain.doFilter(request, response);
            return;
        }
        // 选题分享链接的访客通道整条不看令牌：能力完全由"链接 + 密码"换来的分享会话
        // 决定，浏览器里恰好存着的那份登录令牌与它无关。不这样早退的话，未改初始密码
        // 或尚未分配权限组的会话会在下面被 403 顶掉——一个成员点开同事发来的分享链接，
        // 反而比一个登出的访客更打不开。
        if (isAnonymousShare(request)) {
            chain.doFilter(request, response);
            return;
        }
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            AuthService.SessionAuthentication authenticated =
                    authService.authenticate(authorization.substring(7));
            if (authenticated != null) {
                AuthenticatedUser user = authenticated.user();
                request.setAttribute(SESSION_ID_ATTRIBUTE, authenticated.sessionId());
                // 未改初始密码的会话在"登出的人也能读"的接口上退回匿名继续，
                // 而不是拿到 403——否则它比一个登出的访客还差，浏览器里存着令牌
                // 反而打不开公开文档。但它也不算成员：初始密码还没换掉的账号
                // 不该看到仅限成员的内容，所以是"不设置 principal"，
                // 而不是"放行并认证"。
                if ((user.mustChangePassword() || user.mfa().enrollmentRequired())
                        && isAnonymousReadableDocs(request)) {
                    chain.doFilter(request, response);
                    return;
                }
                // 尚未分配权限组（或权限组被移除）的账号读文档时算“已登录的成员”：
                // 它确实登录成功了，"要求登录才能看"的文档正是给这类刚入部、还没被
                // 分配权限的同学准备的。放行的方式是设置一个不带任何 authority 的
                // principal——身份足以让 DocService 收到 authenticated=true，
                // 而空权限保证它碰不到任何要权限码的接口（这里只对文档读接口生效，
                // 其余路径照旧在下面被 403 挡住）。
                if (!user.hasSystemAccess() && isAnonymousReadableDocs(request)) {
                    authenticate(user, List.of());
                    if (authenticated.renewalDue()) authService.touch(authenticated.sessionId());
                    chain.doFilter(request, response);
                    return;
                }
                // 被强制两步验证却还没绑定：会话只能走绑定流程。排在首次改密之前——
                // 重置过密码的账号设备已被清空，必须先绑定、再设置新密码。
                if (user.mfa().enrollmentRequired() && !isAllowedBeforeMfaEnrollment(applicationPath(request))) {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"MFA_ENROLLMENT_REQUIRED\",\"message\":\"请先绑定两步验证设备\",\"details\":[]}");
                    return;
                }
                if (user.mustChangePassword() && !isAllowedBeforePasswordChange(applicationPath(request))) {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"FORBIDDEN\",\"message\":\"首次登录必须先修改密码\",\"details\":[]}");
                    return;
                }
                if (!user.hasSystemAccess() && !isAllowedWithoutSystemAccess(request)) {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"FORBIDDEN\",\"message\":\"账号尚未分配可用权限组\",\"details\":[]}");
                    return;
                }
                var authorities = new ArrayList<SimpleGrantedAuthority>();
                if ("ADMIN".equals(user.permissionGroupCode())
                        || "MINISTER".equals(user.permissionGroupCode())
                        || "CAMPUS_MANAGER".equals(user.permissionGroupCode())) {
                    authorities.add(new SimpleGrantedAuthority("ROLE_" + user.permissionGroupCode()));
                }
                user.permissions().forEach(permission ->
                        authorities.add(new SimpleGrantedAuthority(permission.name())));
                authenticate(user, authorities);
                if (authenticated.renewalDue()) authService.touch(authenticated.sessionId());
            }
        }
        chain.doFilter(request, response);
    }

    private void authenticate(AuthenticatedUser user,
                              Collection<? extends SimpleGrantedAuthority> authorities) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, authorities));
    }

    private boolean isAllowedBeforePasswordChange(String path) {
        return path.equals("/api/v1/auth/me")
                || path.equals("/api/v1/auth/idp/config")
                || path.equals("/api/v1/auth/initial-password")
                || path.equals("/api/v1/auth/logout")
                || isMfaSelfService(path)
                || isPublicBranding(path);
    }

    private boolean isAllowedBeforeMfaEnrollment(String path) {
        return path.equals("/api/v1/auth/me")
                || path.equals("/api/v1/auth/logout")
                || isMfaSelfService(path)
                || isPublicBranding(path);
    }

    /**
     * 去掉上下文路径后的请求路径。不用 {@code getServletPath()}：它取决于 Servlet 的映射方式，
     * 在 MockMvc 里恒为空串，写在它上面的放行清单在测试里根本验不到。
     */
    private static String applicationPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        return context != null && !context.isEmpty() && uri.startsWith(context) ? uri.substring(context.length()) : uri;
    }

    /** 成员自己的两步验证接口（{@code MfaController}）。 */
    private boolean isMfaSelfService(String path) {
        return path.equals("/api/v1/auth/mfa") || path.startsWith("/api/v1/auth/mfa/");
    }

    private boolean isAllowedWithoutSystemAccess(HttpServletRequest request) {
        String path = applicationPath(request);
        // 外链申报人完成首次改密和两步验证后，可按本人学号查工时。只放行两个只读接口。
        return ("GET".equals(request.getMethod())
                && (path.equals("/api/v1/worklogs/mine") || path.equals("/api/v1/worklogs/mine/availability")))
                || path.equals("/api/v1/auth/me")
                || path.equals("/api/v1/auth/idp/config")
                || path.equals("/api/v1/auth/initial-password")
                || path.equals("/api/v1/auth/password")
                || path.equals("/api/v1/auth/logout")
                || isPublicBranding(path);
    }

    // Branding is anonymous-readable, so a restricted session must not be worse
    // off than a logged-out visitor: these screens still show the product identity.
    private boolean isPublicBranding(String path) {
        return path.equals("/api/v1/branding") || path.equals("/api/v1/branding/icon")
                // 占位图的读取路径。只认 /{id}/image 结尾，管理接口（上传、删除）
                // 落在 /branding/placeholder-images 及 /{id} 上，不会被这条放行。
                || (path.startsWith("/api/v1/branding/placeholder-images/") && path.endsWith("/image"));
    }

    /** 分享链接的访客接口，见 {@code ProjectSharePublicController}。 */
    private boolean isAnonymousShare(HttpServletRequest request) {
        return request.getServletPath().startsWith("/api/v1/public/shares/");
    }

    /**
     * 文档中心的阅读接口，未登录也能调：文档目录 / 正文 / 插图 / PDF（只认 GET），
     * 以及文件库的列表、分享验证、预览和下载。写接口在 {@code /docs/**}、{@code /doc-files/**} 下，
     * 要权限码，绝不能因为这条降级而被受限会话摸到。
     */
    private boolean isAnonymousReadableDocs(HttpServletRequest request) {
        String path = applicationPath(request);
        String method = request.getMethod();
        if (path.startsWith("/api/v1/public/doc-file-shares/")) {
            return "GET".equals(method) || "POST".equals(method);
        }
        if (path.startsWith("/api/v1/public/doc-files/previews/")
                || path.startsWith("/api/v1/public/doc-files/downloads/")) {
            return "GET".equals(method) || "HEAD".equals(method);
        }
        if ("GET".equals(method)) {
            return path.startsWith("/api/v1/public/docs") || path.equals("/api/v1/public/doc-files");
        }
        return "POST".equals(method) && path.startsWith("/api/v1/public/doc-files/")
                && (path.endsWith("/download") || path.endsWith("/preview"));
    }
}
