package cn.photolib;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Lets React Router own browser routes while REST endpoints remain under /api/v1.
 *
 * <p>清单必须和 {@code src/App.tsx} 里的 {@code <Route path=...>} 一一对应：前端用的是
 * HashRouter，路径式深链靠 {@code src/deepLink.ts} 在启动时搬进 hash，而那一步只有在
 * 后端先把该路径 forward 到 index.html 时才有机会执行——漏掉一条，直接访问就是 404
 * 而不是应用。新增前端路由时，这里和 {@code SecurityConfig} 的 permitAll 清单要同步补。
 */
@Controller
public class SpaForwardController {

    @GetMapping({
            // 未登录可达的页面
            "/login",
            "/register",
            "/initial-password",
            "/recruitment",
            "/docs",
            "/docs/{publicId}",
            "/share/{token}",
            "/upload/{token}",
            // 工作台内的页面
            "/projects",
            "/projects/{id}",
            "/requests",
            "/requests/{id}",
            "/photos",
            "/photos/batch-upload",
            "/photos/{photoId}",
            "/favorites",
            "/favorites/{photoId}",
            "/worklogs",
            "/my-worklogs",
            "/directory",
            "/featured",
            "/featured/{collectionId}",
            "/notifications",
            "/notifications/{id}",
            "/statistics",
            "/manager-campuses",
            "/recruitments",
            "/recruitments/{id}",
            "/recruitments/{id}/applications/{applicationId}",
            "/recruitment-applications/{id}",
            "/documents",
            "/documents/{publicId}",
            "/teaching",
            "/teaching/{publicId}",
            // MCP 客户端的批准页。链接由客户端打印在终端里，成员多半是复制到浏览器
            // 地址栏直接打开的，所以这条路径式深链必须能 forward 到应用。
            "/mcp/authorize",
            "/deplyt/authorize",
            "/auth/callback",
            // 两步验证的绑定 / 建议页。登录后由前端跳过去，路径式深链同样要能落到应用。
            "/two-factor",
            // 管理员面板：数据面板在 /admin，各项管理功能各占一页。
            "/admin",
            "/admin/{section}"
    })
    String forwardToApplication() {
        return "forward:/index.html";
    }

    /**
     * 站点图标只有 {@code favicon.svg}（前端 {@code public/}，打包后在 static 根目录）。
     * 不读 {@code <link rel="icon">} 的客户端仍会直接请求 {@code /favicon.ico}，转过去而不是回 404。
     */
    @GetMapping("/favicon.ico")
    String favicon() {
        return "redirect:/favicon.svg";
    }
}
