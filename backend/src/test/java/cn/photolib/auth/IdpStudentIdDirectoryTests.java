package cn.photolib.auth;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link IdpStudentIdDirectory} 对着一个本地的假认证中心：请求的形状（路径、客户端凭证头、请求体）、
 * 「没登记」和「没开放学号」的区分、缓存和连不上时的回退、错误码的翻译。
 */
class IdpStudentIdDirectoryTests {
    private static final String SECRET = "s".repeat(40);

    private HttpServer server;
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final AtomicReference<Reply> reply = new AtomicReference<>();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-06T08:00:00Z"));
    private IdpStudentIdDirectory directory;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        directory = new IdpStudentIdDirectory("https://idp.example.com/", "http://127.0.0.1:" + server.getAddress().getPort(),
                "\"photolib\"", SECRET, clock);
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        requests.add(new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                exchange.getRequestHeaders().getFirst("X-Idp-Client-Id"),
                exchange.getRequestHeaders().getFirst("X-Idp-Client-Secret"),
                new String(body, StandardCharsets.UTF_8)));
        Reply current = reply.get();
        byte[] response = current.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(current.status(), response.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(response);
        }
    }

    private void answer(int status, String body) {
        reply.set(new Reply(status, body));
    }

    private static String ok(String data) {
        return "{\"code\":\"OK\",\"message\":\"success\",\"data\":" + data + "}";
    }

    private static void assertCode(Throwable thrown, ErrorCode code) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getCode()).isEqualTo(code);
    }

    @Test
    void readsTheStudentIdWithClientCredentialsOnTheInternalUrl() {
        answer(200, ok("{\"id\":\"u 1\",\"username\":\"li\",\"studentId\":\"S2023001\"}"));

        assertThat(directory.lookup("u 1", false).studentId()).isEqualTo("S2023001");

        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.path()).isEqualTo("/api/v1/oauth/users/u%201");
            assertThat(request.clientId()).isEqualTo("photolib");
            assertThat(request.secret()).isEqualTo(SECRET);
        });
    }

    @Test
    void anEmptyStudentIdMeansNotRegisteredButAMissingFieldIsAConfigurationProblem() {
        answer(200, ok("{\"id\":\"u1\",\"studentId\":\"\"}"));
        IdpStudentIdDirectory.StudentIdRecord record = directory.lookup("u1", true);
        assertThat(record.studentId()).isNull();
        assertThat(record.registered()).isFalse();

        answer(200, ok("{\"id\":\"u2\",\"username\":\"li\"}"));
        assertThatThrownBy(() -> directory.lookup("u2", true))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_STATE_CONFLICT))
                .hasMessageContaining("没有向 PhotoLib 开放学号");
    }

    @Test
    void cachedValuesAreReusedForFiveMinutesUnlessAFreshReadIsAskedFor() {
        answer(200, ok("{\"studentId\":\"S1\"}"));
        directory.lookup("u1", false);
        answer(200, ok("{\"studentId\":\"S2\"}"));

        assertThat(directory.lookup("u1", false).studentId()).isEqualTo("S1");
        assertThat(requests).hasSize(1);
        assertThat(directory.lookup("u1", true).studentId()).isEqualTo("S2");
        assertThat(requests).hasSize(2);

        answer(200, ok("{\"studentId\":\"S3\"}"));
        clock.advance(IdpStudentIdDirectory.CACHE_TTL.plusSeconds(1));
        assertThat(directory.lookup("u1", false).studentId()).isEqualTo("S3");
        assertThat(requests).hasSize(3);
    }

    @Test
    void refreshingAfterRegisteringAStudentIdDoesNotReuseACachedBlank() {
        answer(200, ok("{\"studentId\":\"\"}"));
        assertThat(directory.lookupForAccess("u1").registered()).isFalse();
        answer(200, ok("{\"studentId\":\"S2\"}"));
        assertThat(directory.lookupForAccess("u1").studentId()).isEqualTo("S2");
    }

    @Test
    void authorizingPersonalWorklogsNeverUsesAnExpiredOrRevokedIdentity() {
        answer(200, ok("{\"studentId\":\"S1\"}"));
        assertThat(directory.lookupForAccess("u1").studentId()).isEqualTo("S1");
        answer(503, "{}");
        assertThat(directory.lookupForAccess("u1").studentId()).isEqualTo("S1");
        clock.advance(IdpStudentIdDirectory.CACHE_TTL.plusSeconds(1));
        assertThatThrownBy(() -> directory.lookupForAccess("u1")).hasMessageContaining("暂时无法连接");
        assertThat(directory.lookup("u1", true).studentId()).isEqualTo("S1");
        answer(200, ok("{\"studentId\":\"S2\"}"));
        directory.lookupForAccess("u1");
        answer(403, "{}");
        assertThatThrownBy(() -> directory.lookup("u1", true)).hasMessageContaining("不允许");
        assertThatThrownBy(() -> directory.lookupForAccess("u1")).hasMessageContaining("不允许");
    }

    @Test
    void aProfileThatStopsSharingTheStudentIdInvalidatesTheWorklogIdentityImmediately() {
        ObjectMapper json = new ObjectMapper();
        directory.remember("u1", json.readTree("{\"id\":\"u1\",\"studentId\":\"S9\"}"));
        assertThat(directory.lookupForAccess("u1").studentId()).isEqualTo("S9");

        directory.remember("u1", json.readTree("{\"id\":\"u1\"}"));
        answer(200, ok("{\"id\":\"u1\"}"));
        assertThatThrownBy(() -> directory.lookupForAccess("u1")).hasMessageContaining("没有向 PhotoLib 开放学号");
        assertThat(requests).hasSize(1);
    }

    @Test
    void whenTheIdpIsDownAStaleValueIsUsedButNothingIsInvented() {
        answer(200, ok("{\"studentId\":\"S1\"}"));
        directory.lookup("u1", false);

        answer(503, "{\"code\":\"UNAVAILABLE\",\"message\":\"down\"}");
        assertThat(directory.lookup("u1", true).studentId()).isEqualTo("S1");
        assertThatThrownBy(() -> directory.lookup("u-never-seen", true))
                .hasMessageContaining("暂时无法连接统一认证中心");

        server.stop(0);
        server = null;
        assertThat(directory.lookup("u1", true).studentId()).isEqualTo("S1");
    }

    @Test
    void anExplicitRefusalIsNotMaskedByTheCache() {
        answer(200, ok("{\"studentId\":\"S1\"}"));
        directory.lookup("u1", false);

        answer(404, "{\"code\":\"NOT_FOUND\",\"message\":\"unknown user\"}");
        assertThatThrownBy(() -> directory.lookup("u1", true))
                .hasMessageContaining("找不到你的账号");
    }

    @Test
    void fillingPutsTheIdAndCachesWhatTheIdpStored() {
        answer(200, ok("{\"id\":\"u1\",\"studentId\":\"S2023002\"}"));

        assertThat(directory.fill("u1", "S2023002")).isEqualTo("S2023002");
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("PUT");
            assertThat(request.path()).isEqualTo("/api/v1/oauth/users/u1/student-id");
            assertThat(new ObjectMapper().readTree(request.body()).path("studentId").asText()).isEqualTo("S2023002");
        });
        // 写进缓存：接下来签票据不用再问一次。
        assertThat(directory.lookup("u1", false).studentId()).isEqualTo("S2023002");
        assertThat(requests).hasSize(1);
    }

    @Test
    void idpErrorsAreTranslatedWithTheirReasons() {
        answer(409, "{\"code\":\"CONFLICT\",\"message\":\"该学号已被其他账号使用\"}");
        assertThatThrownBy(() -> directory.fill("u1", "S1"))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.DUPLICATE_RESOURCE))
                .hasMessage("该学号已被其他账号使用");

        answer(400, "{\"code\":\"BAD_REQUEST\",\"message\":\"学号格式无效\"}");
        assertThatThrownBy(() -> directory.fill("u1", "S1"))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.VALIDATION_ERROR));

        answer(403, "{\"code\":\"FORBIDDEN\",\"message\":\"此应用不能补录学号\"}");
        assertThatThrownBy(() -> directory.fill("u1", "S1"))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_STATE_CONFLICT))
                .hasMessageContaining("此应用不能补录学号");

        answer(401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"bad secret\"}");
        assertThatThrownBy(() -> directory.lookup("u1", true))
                .hasMessageContaining("客户端凭证无效");
    }

    @Test
    void loginProfilesSeedTheCacheOnlyWhenTheyCarryTheField() {
        ObjectMapper json = new ObjectMapper();
        directory.remember("u1", json.readTree("{\"id\":\"u1\",\"studentId\":\"S9\"}"));
        directory.remember("u2", json.readTree("{\"id\":\"u2\"}"));

        assertThat(directory.lookup("u1", false).studentId()).isEqualTo("S9");
        assertThat(requests).isEmpty();
        answer(200, ok("{\"studentId\":\"S8\"}"));
        assertThat(directory.lookup("u2", false).studentId()).isEqualTo("S8");
        assertThat(requests).hasSize(1);
    }

    @Test
    void withoutAnIdpConfigurationNothingIsCalled() {
        IdpStudentIdDirectory unconfigured = new IdpStudentIdDirectory("", "", "photolib", "short", clock);

        assertThat(unconfigured.isEnabled()).isFalse();
        assertThatThrownBy(() -> unconfigured.lookup("u1", true)).hasMessageContaining("没有接入统一认证中心");
        assertThatThrownBy(() -> directory.lookup(" ", true)).hasMessageContaining("还没有关联统一认证中心");
        assertThat(requests).isEmpty();
    }

    private record Recorded(String method, String path, String clientId, String secret, String body) {
    }

    private record Reply(int status, String body) {
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("Asia/Shanghai");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
