package cn.photolib.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Locale;

/**
 * 独立统一邮件服务（PhotolibMail）连接配置（{@code photolib.mail-service.*}）。
 *
 * <p>同时填写 {@code baseUrl}（同机推荐 {@code http://127.0.0.1:8092}）和 {@code token} 后，
 * PhotoLib 的全部发信与邮件模板读取将自动切换为由 PhotolibMail 统一托管；未配置时保持原有本地 SMTP 行为。</p>
 */
@ConfigurationProperties(prefix = "photolib.mail-service")
public record MailServiceProperties(String baseUrl, String publicUrl, String token,
                                    Duration connectTimeout, Duration readTimeout,
                                    Duration templateCacheTtl) {
    public MailServiceProperties {
        connectTimeout = connectTimeout == null || connectTimeout.isNegative() || connectTimeout.isZero()
                ? Duration.ofSeconds(5) : connectTimeout;
        readTimeout = readTimeout == null || readTimeout.isNegative() || readTimeout.isZero()
                ? Duration.ofSeconds(90) : readTimeout;
        templateCacheTtl = templateCacheTtl == null || templateCacheTtl.isNegative()
                ? Duration.ofSeconds(30) : templateCacheTtl;
    }

    public boolean enabled() {
        return normalizedBaseUrl() != null && normalizedToken() != null;
    }

    public String normalizedBaseUrl() {
        String cleanBase = normalizeUrl(baseUrl);
        return cleanBase != null ? cleanBase : normalizeUrl(publicUrl);
    }

    public String normalizedPublicUrl() {
        String cleanPublic = normalizeUrl(publicUrl);
        return cleanPublic != null ? cleanPublic : normalizeUrl(baseUrl);
    }

    /**
     * 规范化 API 访问令牌：
     * <ul>
     *   <li>兼容 {@code .env} 中带单/双引号的写法（Spring {@code .properties} 解析不会自动剥离引号）；</li>
     *   <li>兼容误带了 {@code Bearer } 前缀的令牌值。</li>
     * </ul>
     */
    public String normalizedToken() {
        String cleaned = stripQuotes(token);
        if (cleaned.isEmpty()) return null;
        if (cleaned.length() > 7 && cleaned.regionMatches(true, 0, "Bearer ", 0, 7)) {
            cleaned = stripQuotes(cleaned.substring(7));
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    static String normalizeUrl(String raw) {
        String cleaned = stripQuotes(raw);
        if (cleaned.isEmpty()) return null;
        int hashIdx = cleaned.indexOf('#');
        if (hashIdx >= 0) {
            cleaned = cleaned.substring(0, hashIdx);
        }
        cleaned = trimTrailingSlashes(cleaned);
        if (cleaned.isEmpty()) return null;
        if (!cleaned.contains("://")) {
            String lower = cleaned.toLowerCase(Locale.ROOT);
            boolean local = isLocalHost(lower);
            cleaned = (local ? "http://" : "https://") + cleaned;
        }
        cleaned = trimTrailingSlashes(cleaned);
        if (cleaned.length() > 7 && cleaned.regionMatches(true, cleaned.length() - 7, "/api/v1", 0, 7)) {
            cleaned = trimTrailingSlashes(cleaned.substring(0, cleaned.length() - 7));
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    static String stripQuotes(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        while (trimmed.length() >= 2
                && ((trimmed.startsWith("\"") && trimmed.endsWith("\""))
                || (trimmed.startsWith("'") && trimmed.endsWith("'")))) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private static String trimTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') end--;
        return value.substring(0, end);
    }

    private static boolean isLocalHost(String lower) {
        return lower.equals("localhost")
                || lower.startsWith("localhost:")
                || lower.startsWith("localhost/")
                || lower.equals("127.0.0.1")
                || lower.startsWith("127.0.0.1:")
                || lower.startsWith("127.0.0.1/")
                || lower.equals("[::1]")
                || lower.startsWith("[::1]:")
                || lower.startsWith("[::1]/");
    }
}
