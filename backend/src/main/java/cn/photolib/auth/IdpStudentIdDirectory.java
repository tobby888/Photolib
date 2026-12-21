package cn.photolib.auth;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * 成员学号的唯一来源是统一认证中心（PhotolibIdp）：PhotoLib 不存学号，需要时按账号的 {@code idp_sub}
 * 现查，只在内存里缓存几分钟。
 *
 * <ul>
 *   <li>读：{@code GET /api/v1/oauth/users/{sub}}，客户端凭证鉴权。认证中心按「给 PhotoLib 下发哪些信息」
 *       决定返回内容；勾选了学号时，没登记的账号也会带上 {@code "studentId": ""}，所以字段缺失说明
 *       认证中心那边没给 PhotoLib 开放学号，这是配置问题，要明确报出来而不是当成「没登记」。</li>
 *   <li>写：{@code PUT /api/v1/oauth/users/{sub}/student-id}。只在认证中心还没有学号时写得进去（已登记的
 *       只能由认证中心管理员改），唯一性也由认证中心判。PhotoLib 只替「当前登录的本人」调用它。</li>
 *   <li>登录（令牌兑换）和管理员同步账号时，认证中心返回的资料里本来就带着学号，顺手记进缓存
 *       （{@link #remember}），省掉一次查询。</li>
 * </ul>
 *
 * <p>缓存只是为了不让每次签上传票据都打一次认证中心：页面打开时（{@link #lookup} 传 {@code fresh}）
 * 总是重新读一次，管理员在认证中心改过的学号最晚几分钟后生效。认证中心暂时连不上时，有旧值就用旧值。</p>
 */
@Component
public class IdpStudentIdDirectory {
    static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final long MAX_CACHE_ENTRIES = 4_096;
    private static final Duration STALE_FALLBACK_RETENTION = Duration.ofHours(24);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);

    private final String internalUrl;
    private final String clientId;
    private final String clientSecret;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();
    private final Cache<String, Cached> cache = Caffeine.newBuilder()
            .maximumSize(MAX_CACHE_ENTRIES)
            .expireAfterWrite(STALE_FALLBACK_RETENTION)
            .recordStats()
            .build();
    private volatile Duration cacheTtl = CACHE_TTL;
    private volatile boolean cacheEnabled = true;
    private HttpClient httpClient;

    @Autowired
    public IdpStudentIdDirectory(@Value("${IDP_PUBLIC_URL:}") String publicUrl,
                                 @Value("${IDP_INTERNAL_URL:}") String internalUrl,
                                 @Value("${IDP_CLIENT_ID:photolib}") String clientId,
                                 @Value("${IDP_CLIENT_SECRET:}") String clientSecret,
                                 Clock clock) {
        String publicOrigin = origin(publicUrl);
        String internalOrigin = origin(internalUrl);
        this.internalUrl = internalOrigin.isEmpty() ? publicOrigin : internalOrigin;
        String cleanedId = DeplytAuthorizationController.stripQuotes(clientId);
        this.clientId = cleanedId.isEmpty() ? "photolib" : cleanedId;
        this.clientSecret = DeplytAuthorizationController.stripQuotes(clientSecret);
        this.clock = clock;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    void setHttpClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Autowired(required = false)
    void setCacheRegistry(AppCacheRegistry registry) {
        if (registry == null) return;
        this.cacheTtl = registry.properties().idpStudentIdTtl();
        this.cacheEnabled = registry.properties().isEnabled();
        registry.register("idp-student-id", cache::invalidateAll, () -> {
            CacheStats stats = cache.stats();
            return new TransactionalCache.CacheStatsSnapshot(
                    "idp-student-id", cacheEnabled, cache.estimatedSize(),
                    stats.hitCount(), stats.missCount(), stats.hitRate(), stats.evictionCount());
        });
    }

    /** 与 {@code IdpAuthController.isEnabled} 同一个判定：配了地址和足够长的客户端密钥。 */
    public boolean isEnabled() {
        return !internalUrl.isEmpty() && clientSecret.length() >= 32;
    }

    /**
     * 这个账号在认证中心登记的学号；没登记时 {@code studentId} 为 {@code null}。
     *
     * @param fresh 为真时不用缓存，重新问一次认证中心（问不到再退回缓存里的旧值）
     */
    public StudentIdRecord lookup(String sub, boolean fresh) {
        return lookup(sub, fresh, true);
    }

    /** 按学号读取其他账号提交的记录时，只接受有效期内的身份，不能用故障时的过期缓存授权。 */
    public StudentIdRecord lookupForAccess(String sub) {
        return lookup(sub, false, false);
    }

    private StudentIdRecord lookup(String sub, boolean fresh, boolean allowStale) {
        requireUsable(sub);
        Cached cached = cacheEnabled ? cache.getIfPresent(sub) : null;
        // 个人工时页提示补录后应能立即刷新，不让空学号在缓存里挡住刚完成的登记。
        if (!fresh && cached != null && (allowStale || cached.studentId() != null)
                && cached.fetchedAt().plus(cacheTtl).isAfter(clock.instant())) {
            return new StudentIdRecord(cached.studentId());
        }
        try {
            HttpResponse<String> response = send(HttpRequest.newBuilder(userUri(sub, ""))
                    .header("Accept", "application/json")
                    .GET());
            JsonNode data = okData(response, "读取学号");
            if (!data.has("studentId")) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                        "统一认证中心没有向 PhotoLib 开放学号，请联系管理员在统一认证中心为 PhotoLib 勾选「学号」");
            }
            return new StudentIdRecord(store(sub, data.path("studentId").asText("")));
        } catch (IdpUnavailable ex) {
            // 只在连不上时退回旧值；认证中心明确回答的（没开放学号、找不到账号）照实报出来。
            if (allowStale && cached != null) return new StudentIdRecord(cached.studentId());
            throw ex;
        } catch (BusinessException ex) {
            // 认证中心明确拒绝后，不能让下次按学号鉴权重新命中旧值。
            cache.invalidate(sub);
            throw ex;
        }
    }

    /**
     * 替本人补录学号：认证中心只在还没登记时接受，已登记的不同学号、被别人占用的学号都会被拒（409）。
     * 返回认证中心最终记下的学号（已规范化）。
     */
    public String fill(String sub, String studentId) {
        requireUsable(sub);
        String body;
        try {
            body = json.writeValueAsString(Map.of("studentId", studentId));
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "学号格式无效");
        }
        HttpResponse<String> response = send(HttpRequest.newBuilder(userUri(sub, "/student-id"))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)));
        JsonNode data = okData(response, "登记学号");
        String stored = data.path("studentId").asText("");
        if (stored.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "统一认证中心没有记下学号，请稍后重试");
        }
        return store(sub, stored);
    }

    /** 登录或同步的资料不再包含学号时，清除旧值，下次访问须重新核对。 */
    public void remember(String sub, JsonNode user) {
        if (!StringUtils.hasText(sub) || user == null) return;
        if (!user.has("studentId")) {
            cache.invalidate(sub);
            return;
        }
        store(sub, user.path("studentId").asText(""));
    }

    private String store(String sub, String studentId) {
        String value = StringUtils.hasText(studentId) ? studentId.strip() : null;
        if (cacheEnabled) {
            cache.put(sub, new Cached(value, clock.instant()));
        }
        return value;
    }

    private void requireUsable(String sub) {
        if (!isEnabled()) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "站点没有接入统一认证中心，无法读取学号，请联系管理员");
        }
        if (!StringUtils.hasText(sub)) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "你的账号还没有关联统一认证中心，请退出后通过统一认证中心登录一次");
        }
    }

    private URI userUri(String sub, String suffix) {
        // 这是路径段：URLEncoder 按表单编码把空格写成 +，认证中心会把它当成字面的加号，所以换回 %20。
        return URI.create(internalUrl + "/api/v1/oauth/users/"
                + URLEncoder.encode(sub, StandardCharsets.UTF_8).replace("+", "%20") + suffix);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) {
        HttpRequest request = builder.timeout(REQUEST_TIMEOUT)
                .header("X-Idp-Client-Id", clientId)
                .header("X-Idp-Client-Secret", clientSecret)
                .build();
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (Exception ex) {
            throw unavailable();
        }
    }

    /** 2xx 且信封是 OK 时返回 {@code data}；其余按认证中心的状态码翻译成本站的错误，并带上它给的原因。 */
    private JsonNode okData(HttpResponse<String> response, String action) {
        JsonNode root;
        try {
            root = json.readTree(response.body() == null ? "" : response.body());
        } catch (Exception ex) {
            root = null;
        }
        String message = root == null ? "" : root.path("message").asText("");
        int status = response.statusCode();
        if (status == 200 && root != null && "OK".equals(root.path("code").asText())) {
            return root.path("data");
        }
        String reason = StringUtils.hasText(message) ? message : "HTTP " + status;
        throw switch (status) {
            case 400 -> new BusinessException(ErrorCode.VALIDATION_ERROR, reason);
            case 401 -> new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "PhotoLib 的统一认证中心客户端凭证无效，无法" + action + "，请联系管理员");
            case 403 -> new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "统一认证中心不允许 PhotoLib " + action + "：" + reason);
            case 404 -> new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "统一认证中心找不到你的账号，请联系管理员");
            case 409 -> new BusinessException(ErrorCode.DUPLICATE_RESOURCE, reason);
            default -> unavailable();
        };
    }

    private static BusinessException unavailable() {
        return new IdpUnavailable();
    }

    /** 认证中心连不上或回了 5xx：与「它明确拒绝了」区分开，前者可以退回缓存里的旧值。 */
    private static final class IdpUnavailable extends BusinessException {
        IdpUnavailable() {
            super(ErrorCode.RESOURCE_STATE_CONFLICT, "暂时无法连接统一认证中心读取学号，请稍后重试");
        }
    }

    private static String origin(String value) {
        String cleaned = DeplytAuthorizationController.stripQuotes(value).trim();
        while (cleaned.endsWith("/")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        return cleaned;
    }

    /** 认证中心登记的学号；{@code null} 表示还没有登记。 */
    public record StudentIdRecord(String studentId) {
        public boolean registered() {
            return studentId != null;
        }
    }

    private record Cached(String studentId, Instant fetchedAt) {
    }
}
