package cn.photolib.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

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
        return notBlank(baseUrl) && notBlank(token);
    }

    public String normalizedBaseUrl() {
        if (!notBlank(baseUrl)) return null;
        return baseUrl.trim().replaceAll("/+$", "");
    }

    public String normalizedPublicUrl() {
        String raw = notBlank(publicUrl) ? publicUrl : baseUrl;
        if (!notBlank(raw)) return null;
        return raw.trim().replaceAll("/+$", "");
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
