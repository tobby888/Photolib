package cn.photolib.behavior;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import tools.jackson.databind.JsonNode;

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
        assertThat(index.text()).contains("<div id=\"root\"");

        Matcher script = SCRIPT_ASSET.matcher(index.text());
        assertThat(script.find()).as("index.html 应引用打包进制品的 /assets/*.js").isTrue();
        Api.Response asset = api.fetch(script.group(1));
        assertThat(asset.status()).isEqualTo(200);
        assertThat(asset.header("Content-Type")).contains("javascript");
        assertThat(asset.body().length).isGreaterThan(1000);

        assertThat(api.fetch("/assets/definitely-missing-0000.js").status()).isEqualTo(404);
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
