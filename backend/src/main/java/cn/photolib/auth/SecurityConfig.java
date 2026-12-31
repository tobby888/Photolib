package cn.photolib.auth;

import cn.photolib.photo.EciSession;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableMethodSecurity
@RequiredArgsConstructor
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {
    private final AccessTokenFilter accessTokenFilter;

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectProvider<EciSession> eci) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> {})
                // 仅允许同源页面内嵌已授权的文件预览。其余响应保留 Spring Security 默认的 DENY。
                .headers(headers -> headers.frameOptions(frame -> frame.disable())
                        .addHeaderWriter((request, response) -> response.setHeader("X-Frame-Options",
                                request.getRequestURI().startsWith(request.getContextPath() + "/api/v1/public/doc-files/previews/")
                                        && "application/pdf".equals(response.getContentType()) ? "SAMEORIGIN" : "DENY")))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/internal/eci/**").access((authentication, context) -> {
                            EciSession session = eci.getIfAvailable();
                            return new AuthorizationDecision(session != null && session.accepts(context.getRequest()));
                        })
                        .requestMatchers("/api/v1/ftp/**").hasAuthority(FtpIngestAuthentication.AUTHORITY)
                        // 前端路由的 permitAll 只表示"匿名也能拿到 index.html"，
                        // 页面里的数据依旧要过 /api/v1/** 的鉴权。清单要和
                        // SpaForwardController（以及 src/App.tsx 的 <Route>）保持一致，
                        // 否则深链会被 401 的 JSON 顶掉而不是渲染成应用。
                        .requestMatchers("/", "/index.html", "/assets/**", "/favicon.ico", "/favicon.svg",
                                "/login", "/register", "/initial-password", "/projects/**", "/requests/**",
                                "/photos", "/photos/**", "/favorites", "/favorites/**",
                                "/worklogs", "/my-worklogs", "/directory", "/featured", "/featured/**",
                                "/notifications/**", "/statistics", "/manager-campuses", "/admin", "/admin/*",
                                "/recruitment", "/recruitments/**", "/recruitment-applications/**",
                                "/docs", "/docs/**", "/documents", "/documents/**",
                                "/teaching", "/teaching/**",
                                "/share/**", "/upload/**", "/mcp/authorize", "/deplyt/authorize", "/auth/callback", "/two-factor",
                                "/api", "/api/",
                                "/api/v1/auth/login", "/api/v1/auth/refresh",
                                "/api/v1/auth/idp/config", "/api/v1/auth/idp/start", "/api/v1/auth/idp/exchange",
                                // 登录第二步：凭据是密码登录换来的一次性票据，此时还没有会话。
                                "/api/v1/auth/login/mfa", "/api/v1/auth/login/mfa/webauthn-options",
                                // MCP 客户端的配对通道。三条都由"还没有身份"的客户端调用，
                                // 凭据是它自己持有的 deviceCode / 刷新令牌，不是登录会话；
                                // 查看与批准两条接口不在这里，它们要求浏览器里的登录身份。
                                // 详见 cn.photolib.mcp.McpAuthorizationService。
                                "/api/v1/auth/mcp/authorizations",
                                "/api/v1/auth/mcp/token",
                                "/api/v1/auth/mcp/token/refresh",
                                "/api/v1/auth/mcp/token/revoke",
                                "/api/v1/actuator/health",
                                "/api/v1/local-storage/objects/**",
                                "/api/v1/branding/icon").permitAll()
                        // The login and public recruitment pages must render the
                        // administrator's branding before anyone is authenticated.
                        .requestMatchers(HttpMethod.GET,
                                "/api/v1/branding",
                                "/api/v1/branding/scheduled-icons/*/icon",
                                "/api/v1/branding/placeholder-images/*/image").permitAll()
                        // 选题上传链接、公开招募的访客页面按管理员设的上传限额做提示和预检；
                        // 只放行这一个只读端点，/upload-limits/settings 和 PUT 仍要管理员。
                        .requestMatchers(HttpMethod.GET, "/api/v1/upload-limits").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/deplyt/token").permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/api/v1/public/recruitments",
                                "/api/v1/public/recruitments/*/drafts/*/batches/*").permitAll()
                        // 文档中心的阅读接口。permitAll 只表示"不带令牌也能调用"，
                        // 而不是"返回的都是公开内容"：需要登录的文档由 DocService
                        // 按 principal 是否为空再判一次，带令牌来的请求这里同样放行，
                        // AccessTokenFilter 会照常把 principal 填好。
                        .requestMatchers(HttpMethod.GET,
                                "/api/v1/public/docs",
                                "/api/v1/public/docs/*",
                                "/api/v1/public/docs/assets/*",
                                "/api/v1/public/docs/*/file",
                                // 文件库列表。同样只是"不带令牌也能调"，能看到哪些文件由
                                // DocFileService 按读者身份判定。
                                "/api/v1/public/doc-files",
                                "/api/v1/public/doc-files/previews/*",
                                "/api/v1/public/doc-files/downloads/*",
                                "/api/v1/public/doc-file-shares/*/changes",
                                "/api/v1/public/doc-file-shares/*").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/v1/public/doc-files/previews/*",
                                "/api/v1/public/doc-files/downloads/*").permitAll()
                        // 文件库下载：签一个短命直链。谁能下载、每天匿名流量多少，都在
                        // DocFileService / DocFileTraffic 里判，这里只放行"不带令牌也能调"。
                        .requestMatchers(HttpMethod.POST, "/api/v1/public/doc-files/*/download",
                                "/api/v1/public/doc-files/*/preview",
                                "/api/v1/public/doc-file-shares/*/session",
                                "/api/v1/public/doc-file-shares/*/preview",
                                "/api/v1/public/doc-file-shares/*/download").permitAll()
                        // 选题分享链接的访客通道。permitAll 同样只表示"不带令牌也能调用"：
                        // 每个方法都要一个通过密码换来的分享会话，能力由链接上的开关决定，
                        // 判定在 ProjectShareService，见那里的类注释。
                        .requestMatchers(
                                "/api/v1/public/shares/*",
                                "/api/v1/public/shares/*/**").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/public/recruitments/*/drafts",
                                "/api/v1/public/recruitments/*/drafts/*/submit",
                                "/api/v1/public/recruitments/*/drafts/*/files",
                                "/api/v1/public/recruitments/*/drafts/*/batches",
                                "/api/v1/public/recruitments/*/drafts/*/batches/*/complete").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, ex) -> {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.setCharacterEncoding("UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"UNAUTHORIZED\",\"message\":\"未登录或令牌失效\",\"details\":[]}");
                }).accessDeniedHandler((request, response, ex) -> {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.setCharacterEncoding("UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"FORBIDDEN\",\"message\":\"无权执行该操作\",\"details\":[]}");
                }))
                .addFilterBefore(accessTokenFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
