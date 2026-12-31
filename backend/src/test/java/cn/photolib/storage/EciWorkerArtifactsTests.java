package cn.photolib.storage;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.ObjectMetadata;
import org.junit.jupiter.api.Test;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class EciWorkerArtifactsTests {
    private final OSS client = spy(EciWorkerArtifacts.buildClient("cn-hangzhou", "test-id", "test-secret"));

    @Test
    void rejectsMissingMalformedOrMismatchedMetadata() {
        ObjectMetadata metadata = new ObjectMetadata();
        doReturn(metadata).when(client).getObjectMetadata(anyString(), anyString());
        try (var artifacts = new EciWorkerArtifacts(client, "test-bucket")) {
            assertThatThrownBy(artifacts::sign).isInstanceOf(IllegalStateException.class);
            metadata.addUserMetadata("sha256", "0".repeat(64) + "\n");
            assertThatThrownBy(artifacts::sign).isInstanceOf(IllegalStateException.class);
            metadata.addUserMetadata("sha256", "a".repeat(64));
            assertThatThrownBy(artifacts::sign).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void signsPrivateWorkerAndBothLibrariesByJarContent() throws Exception {
        doAnswer(call -> {
            String key = call.getArgument(1);
            ObjectMetadata metadata = new ObjectMetadata();
            metadata.addUserMetadata("sha256", key.contains("/native/") ? key.split("/")[4] : "a".repeat(64));
            return metadata;
        }).when(client).getObjectMetadata(anyString(), anyString());
        try (var artifacts = new EciWorkerArtifacts(client, "test-bucket")) {
            var downloads = artifacts.sign();
            String prefix = "https://test-bucket.oss-cn-hangzhou-internal.aliyuncs.com/deplyt/photolib/eci/";
            assertThat(downloads.worker().sha256()).isEqualTo("a".repeat(64));
            assertThat(downloads.worker().url()).startsWith(prefix + "photolib-eci-linux-amd64.tar.gz?");
            assertThat(downloads.vips().url()).startsWith(prefix + libraryKey("libvips-cpp.so.8.18.3") + "?");
            assertThat(downloads.processor().url()).startsWith(prefix + libraryKey("libphotolib-image.so") + "?");
            for (var download : List.of(downloads.worker(), downloads.vips(), downloads.processor())) {
                assertThat(download.url()).containsPattern("x-oss-expires=(59[0-9]|600)&")
                        .contains("x-oss-signature=").doesNotContain("test-secret").hasSizeLessThanOrEqualTo(512);
            }
            assertThat(downloads.toString()).doesNotContain("x-oss-signature");
        }
    }

    private String libraryKey(String name) throws Exception {
        try (var library = getClass().getResourceAsStream("/native/linux-x86_64/" + name)) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(library.readAllBytes());
            return "native/" + HexFormat.of().formatHex(digest) + "/" + name;
        }
    }
}
