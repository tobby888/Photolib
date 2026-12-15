package cn.photolib.mail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PhotolibMail 统一邮件服务客户端。
 *
 * <p>启用后负责：
 * <ol>
 *   <li>转发全部外发邮件到 PhotolibMail 统一发信接口 {@code POST /api/v1/send}（复用其多发信服务商顺延池与统一流水）；</li>
 *   <li>支持按模板码（如 {@code photolib.worklog.submitted}）直接提交变量由 PhotolibMail 渲染投递；</li>
 *   <li>按短 TTL 缓存拉取 PhotolibMail 托管的公共版式与业务模板，确保清算单预览、PDF 导出与站内信快照与模板中心一致，
 *       远程服务短暂不可用时自动优雅降级回本地缓存或内置默认模板。</li>
 * </ol>
 * </p>
 */
@Slf4j
@Component
@EnableConfigurationProperties(MailServiceProperties.class)
public class RemoteMailServiceClient {
    private static final long STATUS_CACHE_SECONDS = 15;
    private static final Map<String, String> REMOTE_TEMPLATE_CODES = Map.of(
            "SHARED_LAYOUT", "SHARED_LAYOUT",
            "WORKLOG_SUBMITTED", "photolib.worklog.submitted",
            "WORKLOG_APPROVED", "photolib.worklog.approved",
            "SETTLEMENT", "photolib.settlement",
            "STATISTICS_EXPORT", "photolib.statistics.export"
    );

    private final MailServiceProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    private volatile CachedStatus cachedStatus;
    private final Map<String, CachedTemplate> templateCache = new ConcurrentHashMap<>();

    @Autowired
    public RemoteMailServiceClient(MailServiceProperties properties) {
        this(properties, new ObjectMapper());
    }

    RemoteMailServiceClient(MailServiceProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean enabled() {
        return properties.enabled();
    }

    public String publicUrl() {
        return properties.normalizedPublicUrl();
    }

    public RemoteStatus status() {
        if (!enabled()) return new RemoteStatus(false, false, null, 0, "未配置 PhotolibMail 服务地址或访问令牌");
        CachedStatus cached = cachedStatus;
        Instant now = Instant.now();
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.status();
        }
        return fetchStatus(now);
    }

    /** 绕过短缓存实时探测 PhotolibMail 连接、鉴权与发信服务商状态（用于管理页查看与手动刷新）。 */
    public RemoteStatus refreshStatus() {
        cachedStatus = null;
        if (!enabled()) return new RemoteStatus(false, false, null, 0, "未配置 PhotolibMail 服务地址或访问令牌");
        return fetchStatus(Instant.now());
    }

    private RemoteStatus fetchStatus(Instant now) {
        String baseUrl = properties.normalizedBaseUrl();
        try {
            HttpRequest req = authorizedRequest("/api/v1/send/status")
                    .GET()
                    .timeout(properties.connectTimeout())
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = res.statusCode();
            if (code == 200) {
                JsonNode root = parseQuietly(res.body());
                if (root != null && root.isObject() && "OK".equals(root.path("code").asText())) {
                    JsonNode data = root.path("data");
                    boolean configured = data.path("configured").asBoolean(false);
                    String from = textOrNull(data.path("fromAddress"));
                    int count = data.path("providerCount").asInt(0);
                    RemoteStatus latest = new RemoteStatus(true, configured, from, count, null);
                    cachedStatus = new CachedStatus(latest, now.plusSeconds(STATUS_CACHE_SECONDS));
                    return latest;
                }
                String err = "PhotolibMail 状态接口返回非预期内容（请检查 MAIL_SERVICE_URL 是否指向服务根地址而非前端路由）";
                log.warn(err);
                cachedStatus = null;
                return new RemoteStatus(false, false, null, 0, err);
            }
            String err = describeHttpFailure(code, res);
            log.warn("查询 PhotolibMail 发信状态异常：{}", err);
            cachedStatus = null;
            return new RemoteStatus(false, false, null, 0, err);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            String detail = ex.getMessage();
            if (detail == null || detail.isBlank()) detail = ex.getClass().getSimpleName();
            String err = "无法连接 PhotolibMail（" + baseUrl + "）：" + detail;
            log.warn("查询 PhotolibMail 发信状态失败：{}", err);
            cachedStatus = null;
            return new RemoteStatus(false, false, null, 0, err);
        }
    }

    public void send(OutgoingMail mail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", "sync");
        payload.put("to", mail.to());
        if (mail.toName() != null && !mail.toName().isBlank()) payload.put("toName", mail.toName());
        if (mail.fromName() != null && !mail.fromName().isBlank()) payload.put("fromName", mail.fromName());
        payload.put("subject", mail.subject());
        payload.put("html", mail.html());
        if (mail.plainText() != null) payload.put("plainText", mail.plainText());
        payload.put("wrapLayout", false);
        payload.put("useBrandLogo", false);
        if (!mail.inlineImages().isEmpty()) {
            List<Map<String, String>> images = mail.inlineImages().stream()
                    .map(img -> Map.of(
                            "contentId", img.contentId(),
                            "contentType", img.contentType() == null ? "image/png" : img.contentType(),
                            "dataBase64", Base64.getEncoder().encodeToString(img.bytes())))
                    .toList();
            payload.put("inlineImages", images);
        }
        postSend(payload);
    }

    public void sendTemplate(String localCode, Map<String, String> variables, String to, String toName,
                             String fromName, String idempotencyKey, boolean async) {
        String remoteCode = REMOTE_TEMPLATE_CODES.getOrDefault(localCode, localCode);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", async ? "async" : "sync");
        if (idempotencyKey != null && !idempotencyKey.isBlank()) payload.put("idempotencyKey", idempotencyKey);
        payload.put("to", to);
        if (toName != null && !toName.isBlank()) payload.put("toName", toName);
        if (fromName != null && !fromName.isBlank()) payload.put("fromName", fromName);
        payload.put("templateCode", remoteCode);
        payload.put("variables", variables == null ? Map.of() : variables);
        postSend(payload);
    }

    public Optional<MailTemplateStore.Template> fetchTemplate(String localCode) {
        if (!enabled()) return Optional.empty();
        String remoteCode = REMOTE_TEMPLATE_CODES.get(localCode);
        if (remoteCode == null) return Optional.empty();
        Instant now = Instant.now();
        CachedTemplate cached = templateCache.get(remoteCode);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return Optional.of(cached.template());
        }
        try {
            String encoded = URLEncoder.encode(remoteCode, StandardCharsets.UTF_8);
            HttpRequest req = authorizedRequest("/api/v1/templates/" + encoded)
                    .GET()
                    .timeout(properties.connectTimeout())
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() == 200) {
                JsonNode root = parseQuietly(res.body());
                if (root != null && root.isObject() && "OK".equals(root.path("code").asText())) {
                    JsonNode data = root.path("data");
                    String subject = data.path("subject").asText("");
                    String html = data.path("html").asText("");
                    boolean customized = data.path("customized").asBoolean(false);
                    int version = data.path("version").asInt(0);
                    if (!"SHARED_LAYOUT".equals(remoteCode)) {
                        String layoutHtml = data.path("layoutHtml").asText("");
                        if (!layoutHtml.isBlank()) {
                            int layoutVer = data.path("layoutVersion").asInt(0);
                            templateCache.put("SHARED_LAYOUT", new CachedTemplate(
                                    new MailTemplateStore.Template("", layoutHtml, layoutVer > 0, null, "PhotolibMail", layoutVer),
                                    now.plus(properties.templateCacheTtl())));
                        }
                    }
                    if (!html.isBlank()) {
                        MailTemplateStore.Template tpl = new MailTemplateStore.Template(
                                subject, html, customized, null, "PhotolibMail", version);
                        templateCache.put(remoteCode, new CachedTemplate(tpl, now.plus(properties.templateCacheTtl())));
                        return Optional.of(tpl);
                    }
                }
            }
            log.warn("从 PhotolibMail 拉取模板 {} 失败：HTTP {}", remoteCode, res.statusCode());
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("从 PhotolibMail 拉取模板 {} 异常（将降级使用缓存/默认模板）：{}", remoteCode, ex.getMessage());
        }
        return cached != null ? Optional.of(cached.template()) : Optional.empty();
    }

    public void invalidateCache() {
        cachedStatus = null;
        templateCache.clear();
    }

    private void postSend(Map<String, Object> payload) {
        if (!enabled()) {
            throw new MailDeliveryException("未配置 PhotolibMail 统一邮件服务");
        }
        try {
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest req = authorizedRequest("/api/v1/send")
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .timeout(properties.readTimeout())
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = parseQuietly(res.body());
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                if (root != null && root.isObject() && "OK".equals(root.path("code").asText())) {
                    return;
                }
                throw new MailDeliveryException("PhotolibMail 发信接口返回非预期内容（请检查 MAIL_SERVICE_URL 是否指向服务根地址）", null, true);
            }
            String errMsg = describeHttpFailure(res.statusCode(), res, root);
            boolean fallbackAllowed = res.statusCode() >= 500 || res.statusCode() == 409 || (res.statusCode() >= 300 && res.statusCode() < 400);
            throw new MailDeliveryException(errMsg, null, fallbackAllowed);
        } catch (MailDeliveryException ex) {
            throw ex;
        } catch (IllegalArgumentException ex) {
            throw new MailDeliveryException("PhotolibMail 地址或请求配置无效：" + ex.getMessage(), ex, true);
        } catch (IOException ex) {
            String detail = ex.getMessage() == null || ex.getMessage().isBlank() ? ex.getClass().getSimpleName() : ex.getMessage();
            throw new MailDeliveryException("无法连接 PhotolibMail 邮件服务：" + detail, ex, true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new MailDeliveryException("调用 PhotolibMail 邮件服务被中断", ex, true);
        }
    }

    private String describeHttpFailure(int code, HttpResponse<String> res) {
        return describeHttpFailure(code, res, parseQuietly(res.body()));
    }

    private String describeHttpFailure(int code, HttpResponse<String> res, JsonNode root) {
        String msg = root != null ? textOrNull(root.path("message")) : null;
        if (code >= 300 && code < 400) {
            String loc = res.headers().firstValue("Location").orElse(null);
            return "PhotolibMail 地址返回重定向（HTTP " + code + "），请将 MAIL_SERVICE_URL 直接设为最终地址"
                    + (loc != null && !loc.isBlank() ? "：" + loc : "");
        }
        if (code == 401 || code == 403) {
            return "PhotolibMail 鉴权失败（HTTP " + code + "）："
                    + (msg != null ? msg : "请检查 MAIL_SERVICE_TOKEN 是否有效或是否已在 PhotolibMail 控制台启用");
        }
        if (msg != null && !msg.isBlank()) {
            return msg;
        }
        return "PhotolibMail 邮件服务返回异常（HTTP " + code + "）";
    }

    private HttpRequest.Builder authorizedRequest(String path) {
        return HttpRequest.newBuilder()
                .uri(URI.create(properties.normalizedBaseUrl() + path))
                .header("Authorization", "Bearer " + properties.normalizedToken());
    }

    private JsonNode parseQuietly(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            return objectMapper.readTree(body);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String text = node.asText();
        return text == null || text.isBlank() ? null : text;
    }

    public record RemoteStatus(boolean connected, boolean configured, String fromAddress, int providerCount, String error) {
        public RemoteStatus(boolean configured, String fromAddress, int providerCount) {
            this(true, configured, fromAddress, providerCount, null);
        }
    }

    private record CachedStatus(RemoteStatus status, Instant expiresAt) {}

    private record CachedTemplate(MailTemplateStore.Template template, Instant expiresAt) {}
}
