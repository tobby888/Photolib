package cn.photolib.auth;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.storage.consistency.MutableClock;
import cn.photolib.user.UserService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link IdpUserSync} 对着本地的假认证中心、写真实的（H2）账号表：资料以认证中心为准、学号按 PhotoLib 账号
 * 记下、单个账号失败不拖累整批、PhotoLib 删掉的账号不被建回来、认证中心连不上时保留上次的结果、
 * 打开账号管理页的刷新有节流。不是 {@code @Transactional} 的（同步按账号各走各的事务），夹具自己收拾。
 */
@SpringBootTest
class IdpUserSyncTests {
    private static final String SECRET = "s".repeat(40);

    @Autowired private UserService userService;
    @Autowired private JdbcClient jdbc;

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> clientHeader = new AtomicReference<>();
    private final AtomicReference<Reply> reply = new AtomicReference<>();
    private final MutableClock clock = new MutableClock(LocalDateTime.of(2026, 12, 6, 9, 0));
    private IdpUserSync sync;
    private IdpStudentIdDirectory directory;

    @BeforeEach
    void startIdp() throws IOException {
        cleanUp();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        String internal = "http://127.0.0.1:" + server.getAddress().getPort();
        sync = new IdpUserSync(userService, "https://idp.example.com/", internal, "photolib", SECRET, clock);
        directory = new IdpStudentIdDirectory("https://idp.example.com/", internal, "photolib", SECRET, clock);
        sync.setStudentIds(directory);
    }

    @AfterEach
    void stopIdp() {
        if (server != null) server.stop(0);
        cleanUp();
    }

    private void cleanUp() {
        jdbc.sql("DELETE FROM app_user WHERE idp_sub LIKE 'idpsync-%'").update();
    }

    private void handle(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        clientHeader.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                + exchange.getRequestHeaders().getFirst("X-Idp-Client-Id"));
        Reply current = reply.get();
        byte[] body = current.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(current.status(), body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void idpReturns(String... users) {
        reply.set(new Reply(200, "{\"code\":\"OK\",\"message\":\"success\",\"data\":[" + String.join(",", users) + "]}"));
    }

    private static String user(String key, String extra) {
        return "{\"id\":\"idpsync-" + key + "\",\"sub\":\"idpsync-" + key + "\",\"username\":\"idpsync-" + key
                + "\",\"admin\":false,\"enabled\":true" + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private Map<String, Object> row(String key) {
        return jdbc.sql("""
                        SELECT u.id, u.username, u.display_name, u.email, u.phone, u.wecom_userid, u.enabled,
                               g.code AS group_code
                        FROM app_user u JOIN permission_group g ON g.id = u.permission_group_id
                        WHERE u.idp_sub = ? AND u.deleted = FALSE""")
                .param("idpsync-" + key).query().singleRow();
    }

    private long countAll(String key) {
        return jdbc.sql("SELECT COUNT(*) FROM app_user WHERE idp_sub = ?").param("idpsync-" + key)
                .query(Long.class).single();
    }

    @Test
    void pullsAccountProfilesAndStudentIdsFromTheIdp() {
        idpReturns(user("a", "\"displayName\":\"李同学\",\"email\":\"a@example.com\",\"studentId\":\"S2023001\""),
                user("b", "\"displayName\":\"王同学\",\"studentId\":\"\""));

        IdpUserSync.Status first = sync.syncNow();

        assertThat(clientHeader.get()).isEqualTo("GET /api/v1/oauth/users photolib");
        assertThat(first.synced()).isEqualTo(2);
        assertThat(first.skipped()).isZero();
        assertThat(first.lastError()).isNull();
        assertThat(first.lastSyncedAt()).isEqualTo(clock.instant());
        assertThat(row("a")).containsEntry("display_name", "李同学").containsEntry("email", "a@example.com")
                .containsEntry("group_code", "NO_ACCESS");
        // 学号按 PhotoLib 账号 id 给账号管理页；没登记的不出现，但「认证中心开放了学号」是知道的。
        String idA = String.valueOf(row("a").get("id"));
        assertThat(first.studentIdReleased()).isTrue();
        assertThat(first.studentIds()).containsExactly(Map.entry(idA, "S2023001"));

        // 认证中心改了资料（含停用）：下一次同步原样覆盖过来，不会新建账号。
        idpReturns(user("a", "\"displayName\":\"李四\",\"email\":\"li4@example.com\",\"phone\":\"13800000000\","
                        + "\"wecomUserid\":\"LiSi\",\"studentId\":\"S2023009\",\"enabled\":false"),
                user("b", "\"displayName\":\"王同学\",\"studentId\":\"S2023002\""));
        clock.advance(Duration.ofMinutes(5));
        IdpUserSync.Status second = sync.syncNow();

        assertThat(countAll("a")).isEqualTo(1);
        assertThat(row("a")).containsEntry("display_name", "李四").containsEntry("email", "li4@example.com")
                .containsEntry("phone", "13800000000").containsEntry("wecom_userid", "LiSi")
                .containsEntry("enabled", false);
        assertThat(second.studentIds()).containsEntry(idA, "S2023009")
                .containsEntry(String.valueOf(row("b").get("id")), "S2023002");
        // 学号也进了学号目录的缓存：开放项目上传页不用再问一次认证中心。
        int before = requests.get();
        assertThat(directory.lookup("idpsync-a", false).studentId()).isEqualTo("S2023009");
        assertThat(requests.get()).isEqualTo(before);
    }

    @Test
    void reportsWhenTheIdpDoesNotReleaseStudentIdsToPhotoLib() {
        idpReturns(user("a", "\"displayName\":\"李同学\""));

        IdpUserSync.Status status = sync.syncNow();

        assertThat(status.synced()).isEqualTo(1);
        assertThat(status.studentIdReleased()).isFalse();
        assertThat(status.studentIds()).isEmpty();
    }

    @Test
    void oneBadAccountIsSkippedAndAccountsDeletedInPhotoLibStayDeleted() {
        idpReturns(user("a", "\"displayName\":\"甲\""), user("b", "\"displayName\":\"乙\",\"wecomUserid\":\"YiTongXue\""));
        sync.syncNow();
        Long idA = ((Number) row("a").get("id")).longValue();
        userService.delete(idA, -1L);

        // c 的企业微信 UserID 和 b 撞了：只跳过 c；a 在 PhotoLib 删掉了，不能被同步建回来（也不能撞唯一约束让整批失败）。
        idpReturns(user("a", "\"displayName\":\"甲\""), user("b", "\"displayName\":\"乙改\",\"wecomUserid\":\"YiTongXue\""),
                user("c", "\"displayName\":\"丙\",\"wecomUserid\":\"YiTongXue\""));
        clock.advance(Duration.ofMinutes(5));
        IdpUserSync.Status status = sync.syncNow();

        assertThat(status.synced()).isEqualTo(1);
        assertThat(status.skipped()).isEqualTo(1);
        assertThat(status.problems()).singleElement().asString().startsWith("idpsync-c：");
        assertThat(row("b")).containsEntry("display_name", "乙改");
        assertThat(countAll("c")).isZero();
        assertThat(countAll("a")).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM app_user WHERE idp_sub = 'idpsync-a' AND deleted = FALSE")
                .query(Long.class).single()).isZero();
        // 本人通过认证中心登录也一样：明确告诉他账号已删除，而不是撞唯一约束报内部错误。
        assertThatThrownBy(() -> userService.syncFromIdp(IdpUserSync.parseProfile(
                tools.jackson.databind.json.JsonMapper.builder().build().readTree(user("a", "")))))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.FORBIDDEN));
    }

    @Test
    void keepsTheLastGoodResultWhenTheIdpIsUnreachableAndThrottlesPageRefreshes() {
        idpReturns(user("a", "\"displayName\":\"甲\",\"studentId\":\"S1\""));
        IdpUserSync.Status good = sync.syncNow();

        reply.set(new Reply(502, "bad gateway"));
        clock.advance(Duration.ofMinutes(2));
        assertThatThrownBy(sync::syncNow).isInstanceOfSatisfying(BusinessException.class, ex -> {
            assertThat(ex.getCode()).isEqualTo(ErrorCode.RESOURCE_STATE_CONFLICT);
            assertThat(ex.getMessage()).contains("HTTP 502");
        });
        IdpUserSync.Status failed = sync.status();
        assertThat(failed.lastError()).contains("HTTP 502");
        assertThat(failed.lastAttemptAt()).isEqualTo(clock.instant());
        assertThat(failed.lastSyncedAt()).isEqualTo(good.lastSyncedAt());
        assertThat(failed.studentIds()).isEqualTo(good.studentIds());

        // 打开账号管理页：一分钟内刚试过就不再打认证中心；过了一分钟再试，失败也只记在状态里。
        int before = requests.get();
        assertThat(sync.refreshIfStale()).isSameAs(failed);
        assertThat(requests.get()).isEqualTo(before);
        clock.advance(Duration.ofSeconds(61));
        assertThat(sync.refreshIfStale().lastAttemptAt()).isEqualTo(clock.instant());
        assertThat(requests.get()).isEqualTo(before + 1);

        idpReturns(user("a", "\"displayName\":\"甲\",\"studentId\":\"S1\""));
        clock.advance(Duration.ofSeconds(61));
        IdpUserSync.Status recovered = sync.refreshIfStale();
        assertThat(recovered.lastError()).isNull();
        assertThat(recovered.lastSyncedAt()).isEqualTo(clock.instant());
    }

    @Test
    void staysQuietWhenNoIdpIsConfigured() {
        IdpUserSync off = new IdpUserSync(userService, "", "", "photolib", "", clock);

        assertThat(off.isEnabled()).isFalse();
        off.scheduledSync();
        assertThat(off.refreshIfStale().enabled()).isFalse();
        assertThatThrownBy(off::syncNow).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
        assertThat(requests.get()).isZero();
    }

    private record Reply(int status, String body) {}
}
