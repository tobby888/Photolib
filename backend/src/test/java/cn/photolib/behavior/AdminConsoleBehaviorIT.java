package cn.photolib.behavior;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 系统管理面板的只读接口。这些响应由大量 record 和不可变列表组成，是原生镜像里反射 / 数组类型注册
 * 最容易漏的地方（#214 之前管理面板指标在原生镜像里直接 500、JSON 被截断）。
 */
@ExtendWith(PhotoLibArtifactExtension.class)
class AdminConsoleBehaviorIT {
    private final PhotoLibArtifact app;
    private final Api api;

    AdminConsoleBehaviorIT(PhotoLibArtifact app) {
        this.app = app;
        this.api = app.api();
    }

    @Test
    void dashboardMetricsSerialiseCompletely() {
        Api.Response response = api.call("GET", "/admin-dashboard/metrics", app.adminToken(), null);
        assertThat(response.status()).as(response.text()).isEqualTo(200);
        JsonNode metrics = response.data();
        assertThat(metrics.path("generatedAt").asLong()).isPositive();
        assertThat(metrics.path("runtime").path("uptimeMs").asLong()).isPositive();
        assertThat(metrics.path("business").path("users").path("total").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(metrics.path("businessError").isNull() || metrics.path("businessError").isMissingNode())
                .as("业务统计不应出错：%s", metrics.path("businessError")).isTrue();
    }

    @Test
    void dashboardLayoutRoundTrips() {
        JsonNode layout = api.get("/admin-dashboard/layout", app.adminToken());
        assertThat(layout.isObject()).isTrue();
    }

    @Test
    void brandingAndUploadLimitsAreReadableBeforeLogin() {
        Api.Response branding = api.call("GET", "/branding", null, null);
        assertThat(branding.status()).as(branding.text()).isEqualTo(200);
        assertThat(branding.data().isObject()).isTrue();

        Api.Response limits = api.call("GET", "/upload-limits", null, null);
        assertThat(limits.status()).as(limits.text()).isEqualTo(200);
    }

    @Test
    void metadataOptionsAndAdminAlertsAreAvailable() {
        assertThat(api.call("GET", "/metadata/options", app.adminToken(), null).status()).isEqualTo(200);
        Api.Response alerts = api.call("GET", "/admin-alerts", app.adminToken(), null);
        assertThat(alerts.status()).as(alerts.text()).isEqualTo(200);
    }
}
