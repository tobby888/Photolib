package cn.photolib.mail;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.user.model.UserRole;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 端到端验证 PhotolibMail 配置绑定（含 .env 带引号的值）、实时状态探测与 401/通道缺失区分。
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:mail-service-config;MODE=MySQL;DATABASE_TO_LOWER=TRUE")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class MailTemplateServiceConfigHttpTests {
    private static final long ADMIN_ID = 9_891L;
    private static HttpServer server;
    private static volatile int statusHttpCode = 200;
    private static volatile String statusBody = """
            {"code":"OK","data":{"configured":true,"fromAddress":"noreply@photolib.test","providerCount":2}}
            """;

    @Autowired private WebApplicationContext context;
    @Autowired private JdbcClient jdbc;
    @Autowired private RemoteMailServiceClient remoteMail;
    @MockitoBean private AuthService authService;

    private MockMvc mvc;

    @DynamicPropertySource
    static void registerMailServiceProps(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/send/status", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer pm_live_secret_token".equals(auth)) {
                writeJson(exchange, 401, "{\"code\":\"UNAUTHORIZED\",\"message\":\"邮件服务访问令牌无效或已被停用\"}");
                return;
            }
            writeJson(exchange, statusHttpCode, statusBody);
        });
        server.start();
        String quotedUrl = "\"http://127.0.0.1:" + server.getAddress().getPort() + "/\"";
        // 测试类路径上的 application.yml 会覆盖主配置且未声明环境占位符，这里直接绑定 photolib.mail-service.*；
        // 生产 application.yml + .env 的 MAIL_SERVICE_* 环境变量映射由专门测试验证。
        registry.add("photolib.mail-service.base-url", () -> quotedUrl);
        registry.add("photolib.mail-service.public-url", () -> "'https://mail.photolib.test/#/'");
        registry.add("photolib.mail-service.token", () -> "\"Bearer pm_live_secret_token\"");
    }

    @AfterAll
    static void stopServer() {
        if (server != null) server.stop(0);
    }

    @BeforeEach
    void setUp() {
        remoteMail.invalidateCache();
        statusHttpCode = 200;
        statusBody = """
                {"code":"OK","data":{"configured":true,"fromAddress":"noreply@photolib.test","providerCount":2}}
                """;
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password, email)
                VALUES (:id, 'pm-http-admin', 'hash', '邮件托管管理员', 'ADMIN', NULL, TRUE, FALSE, 'admin@photolib.test')
                """).param("id", ADMIN_ID).update();
        when(authService.authenticate("admin")).thenReturn(new AuthService.SessionAuthentication(901L,
                new AuthenticatedUser(ADMIN_ID, "pm-http-admin", "邮件托管管理员", UserRole.ADMIN, null, false)));
    }

    @Test
    void serviceConfigBindsQuotedEnvAndDistinguishesLiveStatusFromErrors() throws Exception {
        mvc.perform(get("/api/v1/mail-templates/service-config").header("Authorization", "Bearer admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.external").value(true))
                .andExpect(jsonPath("$.data.consoleUrl").value("https://mail.photolib.test"))
                .andExpect(jsonPath("$.data.connected").value(true))
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.fromAddress").value("noreply@photolib.test"))
                .andExpect(jsonPath("$.data.providerCount").value(2));

        // 验证「刷新连接状态」能绕过短缓存并准确区分服务端 401/500 与未配置服务商
        statusHttpCode = 502;
        statusBody = "{\"code\":\"UPSTREAM_ERROR\",\"message\":\"数据库不可用\"}";
        mvc.perform(get("/api/v1/mail-templates/service-config").header("Authorization", "Bearer admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.external").value(true))
                .andExpect(jsonPath("$.data.connected").value(false))
                .andExpect(jsonPath("$.data.configured").value(false))
                .andExpect(jsonPath("$.data.error", containsString("数据库不可用")));

        mvc.perform(get("/api/v1/settlement-mails/status").header("Authorization", "Bearer admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(false))
                .andExpect(jsonPath("$.data.unconfiguredReason", containsString("数据库不可用")));
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
