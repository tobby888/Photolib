package cn.photolib.storage;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.common.auth.DefaultCredentialProvider;
import com.aliyun.oss.common.comm.SignVersion;

import java.time.Instant;
import java.util.Date;

/** 单独签发 Deplyt 私有制品的内网下载地址，避免使用图库对浏览器开放的签名端点。 */
public class EciWorkerArtifacts implements AutoCloseable {
    private static final String KEY = "deplyt/photolib/eci/photolib-eci-linux-amd64";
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

    public Download sign() {
        String sha256 = oss.getObjectMetadata(bucket, KEY).getUserMetadata().get("sha256");
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
            throw new IllegalStateException("ECI 制品缺少有效的 SHA-256 元数据");
        }
        return new Download(oss.generatePresignedUrl(bucket, KEY, Date.from(Instant.now().plusSeconds(600)))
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
