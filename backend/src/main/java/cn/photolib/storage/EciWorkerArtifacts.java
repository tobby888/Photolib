package cn.photolib.storage;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.common.auth.DefaultCredentialProvider;
import com.aliyun.oss.common.comm.SignVersion;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;

/** 单独签发 Deplyt 私有制品的内网下载地址，避免使用图库对浏览器开放的签名端点。 */
public class EciWorkerArtifacts implements AutoCloseable {
    private static final String PREFIX = "deplyt/photolib/eci/";
    private final OSS oss;
    private final String bucket;

    public EciWorkerArtifacts(String region, String bucket, String keyId, String secret) {
        this(buildClient(region, keyId, secret), bucket);
    }

    EciWorkerArtifacts(OSS oss, String bucket) {
        this.oss = oss;
        this.bucket = bucket;
    }

    static OSS buildClient(String region, String keyId, String secret) {
        ClientBuilderConfiguration config = new ClientBuilderConfiguration();
        config.setSignatureVersion(SignVersion.V4);
        config.setConnectionTimeout(3000);
        config.setSocketTimeout(5000);
        config.setMaxErrorRetry(1);
        return OSSClientBuilder.create()
                .endpoint("https://oss-" + region + "-internal.aliyuncs.com")
                .region(region)
                .credentialsProvider(new DefaultCredentialProvider(keyId, secret))
                .clientConfiguration(config)
                .build();
    }

    public record Downloads(Download worker, Download vips, Download processor) {}

    public Downloads sign() throws IOException, NoSuchAlgorithmException {
        return new Downloads(sign(PREFIX + "photolib-eci-linux-amd64.tar.gz", null),
                library("libvips-cpp.so.8.18.3"), library("libphotolib-image.so"));
    }

    // Deplyt 从已校验的 JAR 提取库。回滚时仍使用本 JAR 对应的内容，避免混用不同版本。
    private Download library(String name) throws IOException, NoSuchAlgorithmException {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        var resource = new ClassPathResource("native/linux-x86_64/" + name);
        try (var input = new DigestInputStream(resource.getInputStream(), hash)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        String digest = HexFormat.of().formatHex(hash.digest());
        return sign(PREFIX + "native/" + digest + "/" + name, digest);
    }

    private Download sign(String key, String expected) {
        // 如果 Deplyt 尚未发布完依赖，在申请计费实例之前退出，本地队列继续运行。
        String sha256 = oss.getObjectMetadata(bucket, key).getUserMetadata().get("sha256");
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}") || expected != null && !expected.equals(sha256)) {
            throw new IllegalStateException("ECI 制品的 SHA-256 元数据缺失或不匹配");
        }
        return new Download(oss.generatePresignedUrl(bucket, key, Date.from(Instant.now().plusSeconds(600)))
                .toExternalForm(), sha256);
    }

    public record Download(String url, String sha256) {
        @Override
        public String toString() {
            return "Download[sha256=" + sha256 + "]";
        }
    }

    @Override
    public void close() {
        oss.shutdown();
    }
}
