package cn.photolib.storage;

import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public interface ObjectStorageService {
    /**
     * Ensures that the backing store is ready for use. Implementations must make
     * this operation idempotent because it is invoked on every application start.
     */
    void initialize();

    /**
     * Returns the objects that really exist in the backing store.
     */
    List<StoredObject> list(String prefix);

    SignedUrl presignPut(String objectKey, String contentType, Duration ttl);

    default SignedUrl presignGet(String objectKey, String downloadName, Duration ttl) {
        return presignGet(objectKey, downloadName, ttl, null);
    }

    /**
     * @param cacheControl when non-null, the {@code Cache-Control} the response
     *                     must carry. It is applied at signing time rather than
     *                     at upload time so it also reaches objects that are
     *                     already in the bucket, and so it always reflects the
     *                     current TTL instead of whatever was configured when
     *                     the object happened to be written.
     */
    SignedUrl presignGet(String objectKey, String downloadName, Duration ttl, String cacheControl);

    /**
     * Signs a GET URL directly against the backing object store, bypassing any
     * CDN front-end. Use for sensitive downloads (such as database backups and
     * performance snapshots) that must never traverse or be cached by a CDN.
     */
    default SignedUrl presignDirectGet(String objectKey, String downloadName, Duration ttl) {
        return presignGet(objectKey, downloadName, ttl, null);
    }

    /**
     * Signs a one-shot GET URL with exact expiry {@code now + ttl} (without
     * {@link SignatureWindow} quantisation so short administrator-configured
     * TTLs are never shortened). Routes through CDN when enabled, or directly
     * through OSS / local storage otherwise.
     */
    default SignedUrl presignExactGet(String objectKey, String downloadName, Duration ttl) {
        return presignGet(objectKey, downloadName, ttl, null);
    }

    ObjectInfo stat(String objectKey);

    /**
     * Looks up one exact key without enumerating its whole prefix. Backends
     * should only return empty for a confirmed not-found response and propagate
     * permission or connectivity failures.
     */
    Optional<ObjectInfo> find(String objectKey);

    InputStream open(String objectKey);

    /** 复制闭区间 [start, end]。本地文件可直接跳转，远程存储应向上游请求对应范围。 */
    default long copyRange(String objectKey, long start, long end, OutputStream output) throws IOException {
        try (InputStream input = open(objectKey)) {
            return StreamUtils.copyRange(input, output, start, end);
        }
    }

    default void put(String objectKey, InputStream input, long size, String contentType) {
        put(objectKey, input, size, contentType, Map.of());
    }

    void put(String objectKey, InputStream input, long size, String contentType,
             Map<String, String> userMetadata);

    /** 复制同一存储内的已验证对象，保留内容类型。返回 false 时调用方继续用本地文件上传。 */
    default boolean tryCopy(String sourceKey, String destinationKey) {
        return false;
    }

    void delete(String objectKey);

    /** Validates the credentials against the active bucket without changing bucket state. */
    default void checkAccess() {}

    /** Renders and persists an AVIF preview within the backing store. */
    default void saveAvifPreview(String sourceKey, String destinationKey) {
        throw new UnsupportedOperationException("当前存储不支持 AVIF 转存");
    }

    record SignedUrl(URL url, String method, java.time.Instant expiresAt) {
    }

    record ObjectInfo(long size, String contentType, Map<String, String> userMetadata) {
        public ObjectInfo {
            userMetadata = normalizeUserMetadata(userMetadata);
        }

        public ObjectInfo(long size, String contentType) {
            this(size, contentType, Map.of());
        }

        private static Map<String, String> normalizeUserMetadata(Map<String, String> metadata) {
            if (metadata == null || metadata.isEmpty()) {
                return Map.of();
            }
            Map<String, String> normalized = new LinkedHashMap<>();
            metadata.forEach((key, value) -> {
                String normalizedKey = Objects.requireNonNull(key, "user metadata key")
                        .toLowerCase(Locale.ROOT);
                String normalizedValue = Objects.requireNonNull(value,
                        "user metadata value for " + normalizedKey);
                if (normalized.putIfAbsent(normalizedKey, normalizedValue) != null) {
                    throw new IllegalArgumentException(
                            "Duplicate user metadata key ignoring case: " + normalizedKey);
                }
            });
            return Map.copyOf(normalized);
        }
    }

    record StoredObject(String objectKey, long size) {
    }
}
