package cn.photolib.mail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class RemoteMailServiceClientTests {
    private HttpServer server;
    private String baseUrl;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastSendBody = new AtomicReference<>();
    private volatile int sendStatusCode = 200;
    private volatile String sendResponseBody = """
            {"code":"OK","data":{"id":"10","status":"SENT","fromAddress":"noreply@example.test","providerName":"主邮箱"}}
            """;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/send/status", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            writeJson(exchange, 200, """
                    {"code":"OK","data":{"configured":true,"fromAddress":"noreply@example.test","providerCount":2}}
                    """);
        });
        server.createContext("/api/v1/send", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastSendBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(exchange, sendStatusCode, sendResponseBody);
        });
        server.createContext("/api/v1/templates/photolib.settlement", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            writeJson(exchange, 200, """
                    {"code":"OK","data":{"code":"photolib.settlement","subject":"远程清算单主题","html":"<tr><td>远程清算单模板</td></tr>","customized":true,"version":3}}
                    """);
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void smtpMailSenderDelegatesToPhotolibMailWhenEnabled() throws Exception {
        var props = new MailServiceProperties(baseUrl, "https://mail.example.test", "pm_secret_token",
                Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(30));
        var remote = new RemoteMailServiceClient(props, mapper);
        var smtpProps = new SmtpProperties(null, null, null, null, null, null, null, null,
                null, null, null, null, null, null);
        var sender = new SmtpMailSender(smtpProps, mock(SmtpAccountService.class), remote);

        assertThat(sender.configured()).isTrue();
        assertThat(sender.fromAddress()).isEqualTo("noreply@example.test");
        assertThat(lastAuth.get()).isEqualTo("Bearer pm_secret_token");

        sender.send(new OutgoingMail("u@example.test", "张三", "PhotoLib", "测试主题",
                "<p>正文</p>", "正文",
                List.of(new OutgoingMail.InlineImage("brand-logo", new byte[]{1, 2, 3}, "image/png"))));

        JsonNode sent = mapper.readTree(lastSendBody.get());
        assertThat(sent.path("mode").asText()).isEqualTo("sync");
        assertThat(sent.path("to").asText()).isEqualTo("u@example.test");
        assertThat(sent.path("subject").asText()).isEqualTo("测试主题");
        assertThat(sent.path("inlineImages")).hasSize(1);
        assertThat(sent.path("inlineImages").get(0).path("contentId").asText()).isEqualTo("brand-logo");
    }

    @Test
    void sendTemplateAndPropagateDeliveryErrorMessage() throws Exception {
        var props = new MailServiceProperties(baseUrl, null, "pm_secret_token",
                Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(30));
        var remote = new RemoteMailServiceClient(props, mapper);

        remote.sendTemplate("WORKLOG_SUBMITTED", Map.of("recipientName", "李四", "projectTitle", "运动会"),
                "li@example.test", "李四", "PhotoLib", "photolib-worklog-1", true);

        JsonNode sent = mapper.readTree(lastSendBody.get());
        assertThat(sent.path("mode").asText()).isEqualTo("async");
        assertThat(sent.path("templateCode").asText()).isEqualTo("photolib.worklog.submitted");
        assertThat(sent.path("idempotencyKey").asText()).isEqualTo("photolib-worklog-1");
        assertThat(sent.path("variables").path("recipientName").asText()).isEqualTo("李四");

        sendStatusCode = 502;
        sendResponseBody = """
                {"code":"MAIL_DELIVERY_FAILED","message":"全部 2 个发信服务商均未能发出"}
                """;
        assertThatThrownBy(() -> remote.send(new OutgoingMail("u@example.test", null, "PhotoLib", "s", "<p>h</p>", "p", List.of())))
                .isInstanceOf(MailDeliveryException.class)
                .hasMessageContaining("全部 2 个发信服务商均未能发出");
    }

    @Test
    void mailTemplateStorePrefersRemoteTemplateAndFallsBackGracefully() {
        var props = new MailServiceProperties(baseUrl, null, "pm_secret_token",
                Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(30));
        var remote = new RemoteMailServiceClient(props, mapper);
        var store = new MailTemplateStore(mock(JdbcClient.class), null, remote);

        MailTemplateStore.Template tpl = store.current("SETTLEMENT", "默认主题", "settlement-default.html");
        assertThat(tpl.subject()).isEqualTo("远程清算单主题");
        assertThat(tpl.html()).contains("远程清算单模板");
        assertThat(tpl.customized()).isTrue();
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
