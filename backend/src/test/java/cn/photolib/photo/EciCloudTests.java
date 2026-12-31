package cn.photolib.photo;

import cn.photolib.storage.EciWorkerArtifacts;
import com.aliyuncs.IAcsClient;
import com.aliyuncs.auth.BasicCredentials;
import com.aliyuncs.auth.Signer;
import com.aliyuncs.eci.model.v20180808.CreateContainerGroupRequest;
import com.aliyuncs.eci.model.v20180808.CreateContainerGroupResponse;
import com.aliyuncs.eci.model.v20180808.DeleteContainerGroupRequest;
import com.aliyuncs.eci.model.v20180808.DescribeContainerGroupsRequest;
import com.aliyuncs.eci.model.v20180808.DescribeContainerGroupsResponse;
import com.aliyuncs.eci.model.v20180808.DescribeContainerGroupsResponse.ContainerGroup;
import com.aliyuncs.exceptions.ClientException;
import com.aliyuncs.http.FormatType;
import com.aliyuncs.http.MethodType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Base64;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EciCloudTests {
    private static final String IMAGE = "registry-vpc.cn-hangzhou.aliyuncs.com/test/ubuntu:22.04";
    private static final String URL = "https://test-bucket.oss-cn-hangzhou-internal.aliyuncs.com/worker?"
            + "x-oss-signature=" + "a".repeat(250);
    private final IAcsClient client = mock(IAcsClient.class);
    private final EciWorkerArtifacts artifacts = mock(EciWorkerArtifacts.class);
    private final EciCloud cloud = new EciCloud(config("http://10.0.0.1:8080"), client, artifacts);

    private static EciProperties config(String url) {
        return new EciProperties(true, "cn-hangzhou", "vsw-test", "sg-test", "test-prod", IMAGE,
                url, "test-bucket", "test-id", "test-secret");
    }

    @Test
    void defaultsToDisabledAndBindsRuntimeConfiguration() {
        var context = new ApplicationContextRunner().withUserConfiguration(EciCloud.class);
        context.run(ctx -> assertThat(ctx.getBean(EciCloud.class).enabled()).isFalse());
        context.withPropertyValues("photolib.eci.enabled=true", "photolib.eci.region-id=cn-hangzhou",
                "photolib.eci.v-switch-id=vsw-test", "photolib.eci.security-group-id=sg-test",
                "photolib.eci.deployment-id=test-prod", "photolib.eci.image=" + IMAGE,
                "photolib.eci.main-url=http://10.0.0.1:8080", "photolib.eci.bucket=test-bucket",
                "photolib.eci.access-key-id=test-id", "photolib.eci.access-key-secret=test-secret")
                .run(ctx -> assertThat(ctx).hasSingleBean(EciCloud.class).getBean(EciProperties.class)
                        .isEqualTo(config("http://10.0.0.1:8080")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://8.8.8.8:80", "http://172.32.0.1:80", "http://localhost:8080",
            "http://10.0.0.1:8080@evil.com", "http://10.0.0.1:8080/foo", "http://010.0.0.1:8080",
            "http://10.0.0.1:70000", "http://10.0.0.300:80", "http://100.100.100.200:80"})
    void rejectsNonPrivateOrAmbiguousUrls(String url) {
        assertThatThrownBy(() -> config(url)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    void sendsPrivateGroupWithVerifiedBootstrapAndNoSecretsInRpcUrl(int workers) throws Exception {
        var response = new CreateContainerGroupResponse();
        response.setContainerGroupId("eci-test");
        when(client.getAcsResponse(any(CreateContainerGroupRequest.class))).thenReturn(response);
        when(artifacts.sign()).thenReturn(new EciWorkerArtifacts.Download(URL, "f".repeat(64)));
        assertThat(cloud.create("client-id", "test-token", workers)).isEqualTo("eci-test");
        var captor = ArgumentCaptor.forClass(CreateContainerGroupRequest.class);
        verify(client).getAcsResponse(captor.capture());
        var request = captor.getValue();
        assertThat(request.getAutoCreateEip()).isFalse();
        assertThat(request.getSecurityGroupId()).isEqualTo("sg-test");
        assertThat(request.getVSwitchId()).isEqualTo("vsw-test");
        assertThat(request.getCpu()).isEqualTo(2f * workers);
        assertThat(request.getMemory()).isEqualTo(4f * workers);
        assertThat(request.getClientToken()).isEqualTo("client-id");
        assertThat(request.getTags().getFirst().getValue()).isEqualTo("test-prod");
        var container = request.getContainers().getFirst();
        assertThat(container.getEnvironmentVarHide()).isTrue();
        assertThat(container.getEnvironmentVars()).allMatch(env -> env.getValue().length() <= 256);
        assertThat(container.getCommands()).containsExactly("/bin/sh");
        assertThat(container.getArgs()).containsExactly("/bootstrap/user-data.sh");

        var credentials = new BasicCredentials("test-id", "test-secret");
        request.setSysRegionId("cn-hangzhou");
        var signed = request.signRequest(Signer.getSigner(credentials), credentials,
                FormatType.JSON, request.getSysProductDomain());
        assertThat(signed.getSysMethod()).isEqualTo(MethodType.POST);
        assertThat(signed.getSysHeaders()).containsEntry("Content-Type", "application/x-www-form-urlencoded");
        assertThat(signed.getSysUrl()).startsWith("https://eci-vpc.cn-hangzhou.aliyuncs.com/")
                .doesNotContain("test-token", "x-oss-signature", "test-secret");
        assertThat(new String(signed.getHttpContent(), UTF_8)).contains("test-token", "x-oss-signature");
        String data = request.getSysBodyParameters().get("Volume.1.ConfigFileVolume.ConfigFileToPath.1.Content");
        assertThat(new String(Base64.getDecoder().decode(data), UTF_8))
                .containsSubsequence("fetch -o photolib-eci", "libvips-cpp", "libphotolib-image",
                        "sha256sum -c", "f".repeat(64), "exec ./photolib-eci")
                .doesNotContain("test-token", "x-oss-signature", "test-secret");
    }

    @Test
    void followsPaginationAndRechecksOwnershipBeforeReturningInstances() throws Exception {
        var first = page("other-deployment");
        first.setNextToken("next");
        when(client.getAcsResponse(any(DescribeContainerGroupsRequest.class))).thenReturn(first, page("test-prod"));
        assertThat(cloud.list()).containsExactly(new EciCloud.Instance("eci-test-prod", "Running"));
    }

    @Test
    void failedDeleteOnlySucceedsIfInstanceAlreadyDisappeared() throws Exception {
        when(client.getAcsResponse(any(DeleteContainerGroupRequest.class))).thenThrow(new ClientException("failed"));
        when(client.getAcsResponse(any(DescribeContainerGroupsRequest.class)))
                .thenReturn(page("test-prod"), page("other-deployment"));
        assertThatThrownBy(() -> cloud.delete("eci-test-prod")).isInstanceOf(ClientException.class);
        cloud.delete("eci-test-prod");
    }

    private static DescribeContainerGroupsResponse page(String deployment) {
        var tag = new ContainerGroup.Label();
        tag.setKey("photolib-eci-deployment");
        tag.setValue(deployment);
        var group = new ContainerGroup();
        group.setContainerGroupId("eci-" + deployment);
        group.setStatus("Running");
        group.setTags(List.of(tag));
        var response = new DescribeContainerGroupsResponse();
        response.setContainerGroups(List.of(group));
        return response;
    }
}
