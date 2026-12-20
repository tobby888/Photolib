package cn.photolib.behavior;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static cn.photolib.behavior.Api.body;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 平台层行为：启动、Actuator、前端静态资源、认证边界、中文错误信息。
 * 这些都是原生镜像历史上和 JAR 表现不同的地方（AOT 固化端点、漏打资源、Locale / 字符集缺失）。
 */
@ExtendWith(PhotoLibArtifactExtension.class)
class PlatformBehaviorIT {
    private static final Pattern SCRIPT_ASSET = Pattern.compile("(?:src|href)=\"(/assets/[^\"]+\\.js)\"");

    private final PhotoLibArtifact app;
    private final Api api;

    PlatformBehaviorIT(PhotoLibArtifact app) {
        this.app = app;
        this.api = app.api();
    }

    @Test
    void fileShareAllowsInlinePreviewWithoutGrantingDownloads() {
        String boundary = "photolib-test-boundary";
        byte[] form = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"guide.pdf\""
                + "\r\nContent-Type: application/pdf\r\n\r\n%PDF-1.4\r\n--" + boundary + "--\r\n")
                .getBytes(StandardCharsets.UTF_8);
        String admin = app.adminToken();
        JsonNode file = api.send("POST", api.api("/doc-files"), admin, form,
                "multipart/form-data; boundary=" + boundary).data();
        String shares = "/doc-files/" + file.path("id").asString() + "/shares";
        JsonNode link = api.post(shares, admin, body("memberVisibility", "MEMBERS", "allowDownload", false));
        assertThat(link.path("expiresAt").isNull()).isTrue();
        String path = "/public/doc-file-shares/" + link.path("token").asString();
        assertThat(api.status("POST", path + "/preview", null, null)).isEqualTo(403);
        assertThat(api.status("POST", path + "/download", admin, null)).isEqualTo(403);
        String ticket = api.post(path + "/preview", admin, null).path("token").asString();
        String stream = "/api/v1/public/doc-files/previews/" + ticket;
        Api.Response preview = api.fetch(stream);
        assertThat(preview.header("Content-Type")).startsWith("application/pdf");
        assertThat(preview.text()).isEqualTo("%PDF-1.4");
        String manage = shares + "/" + link.path("id").asString();
        String expiresAt = LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusDays(1).withNano(0)
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        JsonNode changed = api.put(manage, admin, body("memberVisibility", "MEMBERS", "allowDownload", true,
                "version", link.path("version").asInt(), "expiresAt", expiresAt));
        assertThat(changed.path("token").asString()).isEqualTo(link.path("token").asString());
        assertThat(api.get(path, admin).path("expiresAt").asString()).isEqualTo(expiresAt);
        assertThat(api.get(path + "/changes?version=1", null).asBoolean()).isTrue();
        assertThat(api.fetch(stream).status()).isEqualTo(404);
        String download = api.post(path + "/download", admin, null).path("downloadUrl").asString();
        assertThat(api.fetch(download).text()).isEqualTo("%PDF-1.4");
        api.ok("DELETE", manage, admin, null);
        assertThat(api.fetch(download).status()).isEqualTo(404);
    }

    @Test
    void healthReportsUpAfterFlywayMigratedAnEmptyDatabase() {
        Api.Response health = api.fetch("/api/v1/actuator/health");
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.json().path("status").asString()).isEqualTo("UP");

        assertThat(api.fetch("/api/v1/actuator/info", app.adminToken()).status()).isEqualTo(200);
    }

    @Test
    void actuatorExposureIsDecidedAtRuntimeNotFrozenAtBuildTime() {
        // MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE 只在运行时给出；原生镜像构建期若固化了端点，这里会 404。
        Api.Response tasks = api.fetch("/api/v1/actuator/scheduledtasks", app.adminToken());
        assertThat(tasks.status()).as(tasks.text()).isEqualTo(200);
        assertThat(tasks.json().path("cron").isArray()).isTrue();
        assertThat(tasks.text()).contains("cn.photolib");

        assertThat(api.fetch("/api/v1/actuator/env", app.adminToken()).status())
                .as("未暴露的端点仍然不可访问").isEqualTo(404);
    }

    @Test
    void servesTheSpaShellAndItsHashedAssetsFromTheArtifact() {
        Api.Response index = api.fetch("/");
        assertThat(index.status()).isEqualTo(200);
        assertThat(index.header("Content-Type")).startsWith("text/html");
        assertThat(index.header("Cross-Origin-Opener-Policy")).isEqualTo("same-origin");
        assertThat(index.header("Cross-Origin-Embedder-Policy")).isEqualTo("credentialless");
        assertThat(index.text()).contains("<div id=\"root\"");

        Matcher script = SCRIPT_ASSET.matcher(index.text());
        assertThat(script.find()).as("index.html 应引用打包进制品的 /assets/*.js").isTrue();
        Api.Response asset = api.fetch(script.group(1));
        assertThat(asset.status()).isEqualTo(200);
        assertThat(asset.header("Content-Type")).contains("javascript");
        assertThat(asset.body().length).isGreaterThan(1000);

        // 顺着实际产物里的懒加载路径找 Worker 和 libvips，不能依赖构建目录或外部 CDN。
        String detail = api.fetch("/assets/" + match(asset.text(), "PhotoDetailPage-[\\w-]+\\.js")).text();
        Api.Response worker = api.fetch(match(detail, "/assets/analysis\\.worker-[\\w-]+\\.js"));
        assertThat(worker.status()).isEqualTo(200);
        assertThat(worker.header("Cross-Origin-Embedder-Policy")).isEqualTo("credentialless");
        String dir = match(detail, "/assets/vips-[0-9a-f]{16}/");
        Api.Response loader = api.fetch(dir + "vips-es6.js");
        assertThat(loader.header("Content-Type")).contains("javascript");
        assertThat(loader.header("Cross-Origin-Embedder-Policy")).isEqualTo("credentialless");
        for (String file : List.of("vips.wasm", "vips-heif.wasm", "vips-jxl.wasm", "vips-resvg.wasm")) {
            Api.Response wasm = api.fetch(dir + file);
            assertThat(wasm.status()).as(file).isEqualTo(200);
            assertThat(wasm.header("Content-Type")).startsWith("application/wasm");
            assertThat(wasm.body()).startsWith(0, 0x61, 0x73, 0x6d);
        }
        assertThat(api.fetch("/assets/definitely-missing-0000.js").status()).isEqualTo(404);
    }

    private static String match(String source, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(source);
        assertThat(matcher.find()).as("找不到打包资源 %s", pattern).isTrue();
        return matcher.group();
    }

    @Test
    void protectsApisAndRejectsBadCredentials() {
        assertThat(api.status("GET", "/users", null, null)).isEqualTo(401);
        Api.Response wrongPassword = api.call("POST", "/auth/login", null,
                body("username", PhotoLibArtifact.ADMIN_USERNAME, "password", "definitely-wrong"));
        assertThat(wrongPassword.status()).isEqualTo(401);
        assertThat(wrongPassword.json().path("message").asString()).isNotBlank();
    }

    @Test
    void bootstrapAdminMustReplaceTheInitialPasswordExactlyOnce() {
        PhotoLibArtifact.AdminSession admin = app.admin();
        assertThat(admin.initialLogin().path("mustChangePassword").asBoolean()).isTrue();
        assertThat(admin.initialLogin().path("user").path("role").asString()).isEqualTo("ADMIN");
        assertThat(admin.wrongInitialPasswordStatus()).isEqualTo(401);
        assertThat(admin.passwordChanged().path("mustChangePassword").asBoolean()).isFalse();

        assertThat(api.status("PUT", "/auth/initial-password", admin.token(),
                body("initialPassword", PhotoLibArtifact.ADMIN_INITIAL_PASSWORD, "newPassword", "Another-2026!Qx")))
                .as("初始密码只能改一次").isEqualTo(409);
        assertThat(api.get("/auth/me", admin.token()).path("username").asString())
                .isEqualTo(PhotoLibArtifact.ADMIN_USERNAME);
    }

    @Test
    void errorsAreJsonEnvelopesWithChineseMessages() {
        Api.Response missing = api.call("GET", "/definitely-missing-endpoint", app.adminToken(), null);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.header("Content-Type")).contains("application/json");
        assertThat(missing.json().path("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(missing.json().path("message").asString()).isEqualTo("资源不存在");

        Api.Response invalid = api.call("POST", "/users", app.adminToken(),
                body("username", "x", "displayName", "非法账号", "role", "MINISTER", "email", "bad-email"));
        assertThat(invalid.status()).isEqualTo(400);
        JsonNode error = invalid.json();
        assertThat(error.path("message").asString()).as(invalid.text()).containsPattern("\\p{IsHan}");
    }
}
