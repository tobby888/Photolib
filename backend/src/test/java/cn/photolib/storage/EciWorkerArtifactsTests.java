package cn.photolib.storage;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.ObjectMetadata;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class EciWorkerArtifactsTests {
    @Test
    void signsOnlyPrivateInternalWorkerObjectAndRequiresSha256() {
        OSS client = spy(EciWorkerArtifacts.buildClient("cn-hangzhou", "test-id", "test-secret"));
        ObjectMetadata metadata = new ObjectMetadata();
        doReturn(metadata).when(client).getObjectMetadata(anyString(), anyString());
        try (var artifacts = new EciWorkerArtifacts(client, "test-bucket")) {
            assertThatThrownBy(artifacts::sign).isInstanceOf(IllegalStateException.class);
            metadata.addUserMetadata("sha256", "0".repeat(64) + "\n");
            assertThatThrownBy(artifacts::sign).isInstanceOf(IllegalStateException.class);
            metadata.addUserMetadata("sha256", "a".repeat(64));
            var download = artifacts.sign();
            assertThat(download.url())
                    .startsWith("https://test-bucket.oss-cn-hangzhou-internal.aliyuncs.com/deplyt/photolib/eci/photolib-eci-linux-amd64?")
                    .containsPattern("x-oss-expires=(59[0-9]|600)&")
                    .contains("x-oss-signature=")
                    .doesNotContain("test-secret");
            assertThat(download.sha256()).isEqualTo("a".repeat(64));
            assertThat(download.toString()).doesNotContain("x-oss-signature");
        }
    }
}
