package cn.photolib.auth;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.user.UserService;
import cn.photolib.user.model.UserEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把统一认证中心（PhotolibIdp）的账号资料拉进 PhotoLib：登录账号、姓名、邮箱、手机、企业微信和
 * 能否使用 PhotoLib 都以认证中心为准，PhotoLib 只管权限组和授权校区。
 *
 * <p>以前只有管理员在账号管理里点「从认证中心同步账号」才拉一次，认证中心那边改了资料，PhotoLib 的
 * 账号列表要等有人想起来点按钮（或者本人重新登录）才变。现在三处会拉：</p>
 * <ul>
 *   <li>定时：默认每 5 分钟一次（{@code photolib.idp.user-sync-delay-ms}）；</li>
 *   <li>管理员打开账号管理时（{@link #refreshIfStale}），距上次拉取超过一分钟就再拉一次；</li>
 *   <li>管理员点「立即同步」（{@link #syncNow}）。</li>
 * </ul>
 *
 * <p>学号只存在认证中心（见 {@link IdpStudentIdDirectory}），同步时顺手记进它的缓存，并按 PhotoLib
 * 账号 id 留一份给账号管理页显示，不落库。</p>
 *
 * <p>一个账号同步失败（比如企业微信 UserID 和 PhotoLib 里另一个账号撞了）只跳过它，其他账号照常同步；
 * 已在 PhotoLib 删除的账号不会被同步重新建出来。</p>
 */
@Component
public class IdpUserSync {
    private static final Logger log = LoggerFactory.getLogger(IdpUserSync.class);
    /** 打开账号管理页时，距上次拉取（成功或失败）超过这么久才再拉，免得来回切页反复打认证中心。 */
    static final Duration PAGE_REFRESH_AFTER = Duration.ofMinutes(1);
    private static final int MAX_PROBLEMS = 20;

    private final UserService userService;
    private final String internalUrl;
    private final String clientId;
    private final String clientSecret;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();
    private HttpClient httpClient;
    private IdpStudentIdDirectory studentIds;
    private volatile Status status;

    @Value("${photolib.idp.user-sync-enabled:true}")
    private boolean scheduledSyncEnabled = true;

    @Autowired
    public IdpUserSync(UserService userService,
                       @Value("${IDP_PUBLIC_URL:}") String publicUrl,
                       @Value("${IDP_INTERNAL_URL:}") String internalUrl,
                       @Value("${IDP_CLIENT_ID:photolib}") String clientId,
                       @Value("${IDP_CLIENT_SECRET:}") String clientSecret,
                       Clock clock) {
        this.userService = userService;
        String publicOrigin = origin(publicUrl);
        String internalOrigin = origin(internalUrl);
        this.internalUrl = internalOrigin.isEmpty() ? publicOrigin : internalOrigin;
        String cleanedId = DeplytAuthorizationController.stripQuotes(clientId);
        this.clientId = cleanedId.isEmpty() ? "photolib" : cleanedId;
        this.clientSecret = DeplytAuthorizationController.stripQuotes(clientSecret);
        this.clock = clock;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.status = Status.never(isEnabled());
    }

    void setHttpClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Autowired(required = false)
    void setStudentIds(IdpStudentIdDirectory studentIds) {
        this.studentIds = studentIds;
    }

    /** 与 {@code IdpAuthController.isEnabled} 同一个判定：配了地址和足够长的客户端密钥。 */
    public boolean isEnabled() {
        return !internalUrl.isEmpty() && clientSecret.length() >= 32;
    }

    public Status status() {
        return status;
    }

    @Scheduled(fixedDelayString = "${photolib.idp.user-sync-delay-ms:300000}",
            initialDelayString = "${photolib.idp.user-sync-initial-delay-ms:60000}")
    public void scheduledSync() {
        if (!scheduledSyncEnabled || !isEnabled()) return;
        try {
            syncNow();
        } catch (BusinessException ex) {
            log.warn("定时同步统一认证中心账号失败，下一轮重试：{}", ex.getMessage());
        }
    }

    /** 账号管理页打开时调用：上次拉取不到一分钟就直接返回现状，否则再拉一次；拉不到只记在状态里，不报错。 */
    public Status refreshIfStale() {
        if (!isEnabled()) return status;
        Instant last = status.lastAttemptAt();
        if (last != null && last.plus(PAGE_REFRESH_AFTER).isAfter(clock.instant())) return status;
        try {
            return syncNow();
        } catch (BusinessException ex) {
            return status;
        }
    }

    /**
     * 从认证中心拉全部账号并逐个写进 PhotoLib。整批拉不下来（连不上、凭证不对、格式不对）时抛错，
     * 并把错误记进 {@link #status()}，上次成功的结果保留。
     */
    public synchronized Status syncNow() {
        if (!isEnabled()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "PhotoLib 尚未配置统一认证中心 (PhotolibIdp)");
        }
        Instant started = clock.instant();
        JsonNode users;
        try {
            users = fetchUsers();
        } catch (BusinessException ex) {
            status = status.failed(started, ex.getMessage());
            throw ex;
        }
        Set<String> removed = userService.removedIdpSubs();
        int synced = 0;
        int skipped = 0;
        List<String> problems = new ArrayList<>();
        boolean studentIdReleased = false;
        Map<String, String> studentIdsByUser = new LinkedHashMap<>();
        for (JsonNode item : users) {
            UserService.IdpUserProfile profile = parseProfile(item);
            if (!StringUtils.hasText(profile.username())) continue;
            // 管理员在 PhotoLib 删掉的账号不再建回来：删除只在 PhotoLib 里生效，认证中心的账号还在。
            if (StringUtils.hasText(profile.sub()) && removed.contains(profile.sub().trim())) continue;
            UserEntity user;
            try {
                user = userService.syncFromIdp(profile);
            } catch (BusinessException | DataAccessException ex) {
                skipped++;
                String reason = ex instanceof BusinessException ? ex.getMessage()
                        : "登录账号、邮箱或企业微信 UserID 与 PhotoLib 里的其他账号重复";
                if (problems.size() < MAX_PROBLEMS) problems.add(profile.username() + "：" + reason);
                log.warn("同步统一认证中心账号 {} 失败：{}", profile.username(), ex.getMessage());
                continue;
            }
            synced++;
            if (studentIds != null) studentIds.remember(profile.sub(), item);
            if (item.has("studentId")) {
                studentIdReleased = true;
                String studentId = item.path("studentId").asText("").strip();
                if (!studentId.isEmpty()) studentIdsByUser.put(String.valueOf(user.getId()), studentId);
            }
        }
        status = new Status(true, started, started, null, synced, skipped, List.copyOf(problems),
                studentIdReleased, Map.copyOf(studentIdsByUser));
        if (skipped > 0) log.warn("统一认证中心账号同步完成：{} 个成功，{} 个跳过", synced, skipped);
        return status;
    }

    private JsonNode fetchUsers() {
        HttpResponse<String> res;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(internalUrl + "/api/v1/oauth/users"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/json")
                    .header("X-Idp-Client-Id", clientId)
                    .header("X-Idp-Client-Secret", clientSecret)
                    .GET()
                    .build();
            res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unreachable();
        } catch (Exception ex) {
            throw unreachable();
        }
        if (res.statusCode() != 200) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "无法从统一认证中心拉取账号列表（HTTP " + res.statusCode() + "）");
        }
        JsonNode root;
        try {
            root = json.readTree(res.body());
        } catch (Exception ex) {
            root = null;
        }
        if (root == null || !"OK".equals(root.path("code").asText()) || !root.path("data").isArray()) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "统一认证中心返回的账号列表格式无效");
        }
        return root.path("data");
    }

    private static BusinessException unreachable() {
        return new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "无法连接统一认证中心同步账号");
    }

    /** 认证中心下发的账号资料（登录兑换和同步列表是同一个形状）。 */
    static UserService.IdpUserProfile parseProfile(JsonNode node) {
        String sub = node.path("sub").asText("");
        if (sub.isEmpty()) sub = node.path("id").asText("");
        String username = node.path("username").asText("");
        String displayName = node.path("displayName").asText(username);
        String email = node.path("email").asText(null);
        String phone = node.path("phone").asText(null);
        String wecom = node.path("wecomUserid").asText(null);
        boolean admin = node.path("admin").asBoolean(false);
        boolean enabled = !node.has("enabled") || node.path("enabled").asBoolean(true);
        return new UserService.IdpUserProfile(sub, username, displayName, email, phone, wecom, admin, enabled);
    }

    private static String origin(String value) {
        String trimmed = DeplytAuthorizationController.stripQuotes(value).trim();
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        return trimmed;
    }

    /**
     * 同步状态，给账号管理页显示。
     *
     * @param lastAttemptAt     上次拉取的时间，成功失败都算
     * @param lastSyncedAt      上次成功拉下来的时间
     * @param lastError         上次拉取失败的原因；成功后清空
     * @param studentIdReleased 认证中心有没有把学号开放给 PhotoLib（没开放时列表里根本没有这个字段）
     * @param studentIds        PhotoLib 账号 id → 认证中心登记的学号（没登记的不在里面）
     */
    public record Status(boolean enabled, Instant lastAttemptAt, Instant lastSyncedAt, String lastError,
                         int synced, int skipped, List<String> problems,
                         boolean studentIdReleased, Map<String, String> studentIds) {
        static Status never(boolean enabled) {
            return new Status(enabled, null, null, null, 0, 0, List.of(), false, Map.of());
        }

        Status failed(Instant at, String error) {
            return new Status(enabled, at, lastSyncedAt, error, synced, skipped, problems,
                    studentIdReleased, studentIds);
        }
    }
}
