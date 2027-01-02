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
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EciCloudTests {
    private static final String URL = "https://test-bucket.oss-cn-hangzhou-internal.aliyuncs.com/worker?"
            + "x-oss-signature=" + "a".repeat(250);
    private final IAcsClient client = mock(IAcsClient.class);
    private final EciWorkerArtifacts artifacts = mock(EciWorkerArtifacts.class);
    private final EciCloud cloud = new EciCloud(config("http://10.0.0.1:8080"), client, artifacts);

    private static EciProperties config(String url) {
        return new EciProperties(true, "cn-hangzhou", "vsw-test", "sg-test", "test-prod",
                url, "test-bucket", "test-id", "test-secret");
    }

    @Test
    void defaultsToDisabledAndBindsRuntimeConfiguration() {
        var context = new ApplicationContextRunner().withUserConfiguration(EciCloud.class);
        context.run(ctx -> assertThat(ctx.getBean(EciCloud.class).enabled()).isFalse());
        context.withPropertyValues("photolib.eci.enabled=true", "photolib.eci.region-id=cn-hangzhou",
                "photolib.eci.v-switch-id=vsw-test", "photolib.eci.security-group-id=sg-test",
                "photolib.eci.deployment-id=test-prod",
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
        when(artifacts.sign()).thenReturn(new EciWorkerArtifacts.Downloads(
                new EciWorkerArtifacts.Download(URL, "f".repeat(64)),
                new EciWorkerArtifacts.Download(URL.replace("worker", "vips"), "a".repeat(64)),
                new EciWorkerArtifacts.Download(URL.replace("worker", "processor"), "b".repeat(64))));
        assertThat(cloud.create("client-id", "test-token", workers, cloud.prepare())).isEqualTo("eci-test");
        var captor = ArgumentCaptor.forClass(CreateContainerGroupRequest.class);
        verify(client).getAcsResponse(captor.capture());
        var request = captor.getValue();
        assertThat(request.getAutoCreateEip()).isFalse();
        assertThat(request.getRestartPolicy()).isEqualTo("Never");
        assertThat(request.getActiveDeadlineSeconds()).isEqualTo(3600);
        assertThat(request.getSecurityGroupId()).isEqualTo("sg-test");
        assertThat(request.getVSwitchId()).isEqualTo("vsw-test");
        assertThat(request.getCpu()).isEqualTo(2f * workers);
        assertThat(request.getMemory()).isEqualTo(4f * workers);
        assertThat(request.getClientToken()).isEqualTo("client-id");
        assertThat(request.getTags().getFirst().getValue()).isEqualTo("test-prod");
        var container = request.getContainers().getFirst();
        assertThat(container.getImage()).isEqualTo("registry-vpc.cn-hangzhou.aliyuncs.com/eci_open/centos:7");
        assertThat(container.getSecurityContext().getRunAsUser()).isEqualTo(65534L);
        assertThat(container.getEnvironmentVarHide()).isTrue();
        var env = container.getEnvironmentVars().stream().collect(Collectors.toMap(v -> v.getKey(), v -> v.getValue()));
        assertThat(env.get("WORKER_FIRST") + env.get("WORKER_LAST")).isEqualTo(URL);
        assertThat(env.get("VIPS_FIRST") + env.get("VIPS_LAST")).isEqualTo(URL.replace("worker", "vips"));
        assertThat(env.get("PROCESSOR_FIRST") + env.get("PROCESSOR_LAST")).isEqualTo(URL.replace("worker", "processor"));
        assertThat(container.getEnvironmentVars()).allMatch(v -> v.getValue().length() <= 256);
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
                .containsSubsequence("export HOME=\"$work\"", "fetch worker.tar.gz", "$WORKER_FIRST$WORKER_LAST", "$VIPS_FIRST$VIPS_LAST",
                        "$PROCESSOR_FIRST$PROCESSOR_LAST", "unset WORKER_FIRST", "sha256sum -c",
                        "f".repeat(64) + "  worker.tar.gz", "a".repeat(64) + "  libvips-cpp.so.8.18.3",
                        "b".repeat(64) + "  libphotolib-image.so", "tar -xzf worker.tar.gz",
                        "exec ./ld-linux-x86-64.so.2 --library-path . ./photolib-eci")
                .doesNotContain("test-token", "x-oss-signature", "test-secret", "PHOTOLIB_URL", "PHOTOLIB_TOKEN");
    }

    @Test
    void neverCreatesBillableGroupForMissingOrPublicArtifacts() throws Exception {
        var valid = new EciWorkerArtifacts.Download(URL, "a".repeat(64));
        var invalid = new EciWorkerArtifacts.Download(URL.replace("-internal", ""), "b".repeat(64));
        when(artifacts.sign()).thenThrow(new IllegalStateException())
                .thenReturn(new EciWorkerArtifacts.Downloads(valid, valid, invalid));
        assertThatThrownBy(() -> cloud.create("id", "token", 1, cloud.prepare())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cloud.create("id", "token", 1, cloud.prepare())).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(client);
    }

    @Test
    void followsPaginationAndRechecksOwnershipBeforeReturningInstances() throws Exception {
        var first = page("other-deployment");
        first.setNextToken("next");
        when(client.getAcsResponse(any(DescribeContainerGroupsRequest.class))).thenReturn(first, page("test-prod"));
        assertThat(cloud.list()).containsExactly(new EciCloud.Instance("eci-test-prod", "Running"));
    }

    @Test
    void failedDeleteRequiresExplicitTerminalStateForThisInstance() throws Exception {
        when(client.getAcsResponse(any(DeleteContainerGroupRequest.class))).thenThrow(new ClientException("failed"));
        var empty = new DescribeContainerGroupsResponse();
        empty.setContainerGroups(List.of());
        var stopped = page("test-prod");
        stopped.getContainerGroups().getFirst().setStatus("Failed");
        when(client.getAcsResponse(any(DescribeContainerGroupsRequest.class)))
                .thenReturn(empty, page("other-deployment"), stopped);
        assertThatThrownBy(() -> cloud.delete("eci-test-prod", false)).isInstanceOf(ClientException.class);
        assertThatThrownBy(() -> cloud.delete("eci-test-prod", false)).isInstanceOf(ClientException.class);
        cloud.delete("eci-test-prod", false);
    }

    @Test
    void forceDeleteVerifiesTheKnownIdEvenIfTheLabelDisappeared() throws Exception {
        var running = page("test-prod");
        running.getContainerGroups().getFirst().setTags(List.of());
        when(client.getAcsResponse(any(DeleteContainerGroupRequest.class))).thenThrow(new ClientException("failed"));
        when(client.getAcsResponse(any(DescribeContainerGroupsRequest.class))).thenReturn(running);
        assertThatThrownBy(() -> cloud.delete("eci-test-prod", true)).isInstanceOf(ClientException.class);
        var deletion = ArgumentCaptor.forClass(DeleteContainerGroupRequest.class);
        verify(client).getAcsResponse(deletion.capture());
        assertThat(deletion.getValue().getSysQueryParameters()).containsEntry("Force", "true");
        var lookup = ArgumentCaptor.forClass(DescribeContainerGroupsRequest.class);
        verify(client).getAcsResponse(lookup.capture());
        assertThat(lookup.getValue().getContainerGroupIds()).isEqualTo("[\"eci-test-prod\"]");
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
