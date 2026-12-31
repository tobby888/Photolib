package cn.photolib.photo;

import cn.photolib.storage.EciWorkerArtifacts;
import com.aliyuncs.AcsRequest;
import com.aliyuncs.AcsResponse;
import com.aliyuncs.DefaultAcsClient;
import com.aliyuncs.IAcsClient;
import com.aliyuncs.eci.model.v20180808.CreateContainerGroupRequest;
import com.aliyuncs.eci.model.v20180808.CreateContainerGroupRequest.Container;
import com.aliyuncs.eci.model.v20180808.CreateContainerGroupRequest.Volume;
import com.aliyuncs.eci.model.v20180808.DeleteContainerGroupRequest;
import com.aliyuncs.eci.model.v20180808.DescribeContainerGroupsRequest;
import com.aliyuncs.exceptions.ClientException;
import com.aliyuncs.http.FormatType;
import com.aliyuncs.http.MethodType;
import com.aliyuncs.http.ProtocolType;
import com.aliyuncs.profile.DefaultProfile;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

@Component
@EnableConfigurationProperties(EciProperties.class)
class EciCloud {
    static final String VIPS_RESOURCE = "/native/linux-x86_64/libvips-cpp.so.8.18.3";
    static final String PROCESSOR_RESOURCE = "/native/linux-x86_64/libphotolib-image.so";
    private static final String OWNER_TAG = "photolib-eci-deployment";
    private final EciProperties properties;
    private final IAcsClient client;
    private final EciWorkerArtifacts artifacts;

    @Autowired
    EciCloud(EciProperties properties) {
        this(properties, properties.enabled() ? new DefaultAcsClient(DefaultProfile.getProfile(
                        properties.regionId(), properties.accessKeyId(), properties.accessKeySecret())) : null,
                properties.enabled() ? new EciWorkerArtifacts(properties.regionId(), properties.bucket(),
                        properties.accessKeyId(), properties.accessKeySecret()) : null);
    }

    EciCloud(EciProperties properties, IAcsClient client, EciWorkerArtifacts artifacts) {
        this.properties = properties;
        this.client = client;
        this.artifacts = artifacts;
    }

    boolean enabled() {
        return properties.enabled();
    }

    String create(String clientToken, String token, int workers) throws Exception {
        EciWorkerArtifacts.Download download = artifacts.sign();
        String url = download.url();
        // ECI 每个环境变量值最多 256 字符，V4 签名 URL 分两段传递，脚本不拼接外部输入。
        if (!url.startsWith("https://" + properties.bucket() + ".oss-" + properties.regionId()
                + "-internal.aliyuncs.com/") || url.length() > 512) {
            throw new IllegalArgumentException("ECI 制品内网签名地址无效");
        }
        Container container = new Container();
        container.setName("photolib-eci");
        container.setImage(properties.image());
        container.setEnvironmentVarHide(true);
        container.setEnvironmentVars(List.of(
                env("PHOTOLIB_URL", properties.mainUrl()), env("PHOTOLIB_TOKEN", token),
                env("PHOTOLIB_WORKERS", String.valueOf(workers)),
                env("OSS_FIRST", url.substring(0, url.length() / 2)),
                env("OSS_LAST", url.substring(url.length() / 2))));

        // ECI 没有 ECS 的 UserData 参数，通过只读配置卷注入同等的 Base64 启动脚本。
        var script = new Volume.ConfigFileVolumeConfigFileToPath();
        script.setPath("user-data.sh");
        script.setContent(Base64.getEncoder().encodeToString(userData(download.sha256()).getBytes(StandardCharsets.UTF_8)));
        Volume volume = new Volume();
        volume.setName("bootstrap");
        volume.setType("ConfigFileVolume");
        volume.setConfigFileVolumeConfigFileToPaths(List.of(script));
        var mount = new Container.VolumeMount();
        mount.setName(volume.getName());
        mount.setMountPath("/bootstrap");
        mount.setReadOnly(true);
        container.setVolumeMounts(List.of(mount));
        container.setCommands(List.of("/bin/sh"));
        container.setArgs(List.of("/bootstrap/user-data.sh"));

        // RPC SDK 默认拼进 URL；脚本与令牌只放进签名的 POST 表单，避免暴露在请求行。
        var request = new CreateContainerGroupRequest() {
            @Override
            protected void putQueryParameter(String key, String value) {
                if (key.contains(".EnvironmentVar.") || key.endsWith(".Content")) putBodyParameter(key, value);
                else super.putQueryParameter(key, value);
            }
        };
        request.setHttpContentType(FormatType.FORM);
        request.setContainerGroupName("photolib-eci-" + properties.deploymentId());
        request.setClientToken(clientToken);
        request.setSecurityGroupId(properties.securityGroupId());
        request.setVSwitchId(properties.vSwitchId());
        request.setAutoCreateEip(false);
        request.setCpu(2f * workers);
        request.setMemory(4f * workers);
        request.setRestartPolicy("Never");
        request.setActiveDeadlineSeconds(3600);
        var tag = new CreateContainerGroupRequest.Tag();
        tag.setKey(OWNER_TAG);
        tag.setValue(properties.deploymentId());
        request.setTags(List.of(tag));
        request.setContainers(List.of(container));
        request.setVolumes(List.of(volume));
        return send(request).getContainerGroupId();
    }

    void delete(String id) throws ClientException {
        var request = new DeleteContainerGroupRequest();
        request.setContainerGroupId(id);
        try {
            send(request);
        } catch (ClientException failure) {
            // 例如上次请求超时，但实例已删除。仍在本部署列表中则交由调度器重试。
            if (list().stream().anyMatch(instance -> instance.id().equals(id))) throw failure;
        }
    }

    record Instance(String id, String status) {}

    List<Instance> list() throws ClientException {
        var tag = new DescribeContainerGroupsRequest.Tag();
        tag.setKey(OWNER_TAG);
        tag.setValue(properties.deploymentId());
        List<Instance> instances = new ArrayList<>();
        String next = null;
        do {
            var request = new DescribeContainerGroupsRequest();
            request.setTags(List.of(tag));
            request.setNextToken(next);
            var page = send(request);
            for (var group : page.getContainerGroups()) {
                // 清理前再对返回的标签做一次精确匹配，不能误删同地域的其他容器。
                if (group.getTags() != null && group.getTags().stream().anyMatch(label ->
                        OWNER_TAG.equals(label.getKey()) && properties.deploymentId().equals(label.getValue()))) {
                    instances.add(new Instance(group.getContainerGroupId(), group.getStatus()));
                }
            }
            next = page.getNextToken();
        } while (next != null && !next.isBlank());
        return instances;
    }

    private <T extends AcsResponse> T send(AcsRequest<T> request) throws ClientException {
        request.setSysProtocol(ProtocolType.HTTPS);
        request.setSysMethod(MethodType.POST);
        request.setSysEndpoint("eci-vpc." + properties.regionId() + ".aliyuncs.com");
        request.setSysConnectTimeout(3000);
        request.setSysReadTimeout(10000);
        return client.getAcsResponse(request);
    }

    private static Container.EnvironmentVar env(String key, String value) {
        var env = new Container.EnvironmentVar();
        env.setKey(key);
        env.setValue(value);
        return env;
    }

    private static String userData(String sha256) throws Exception {
        return """
                set -eu
                umask 077
                work=$(mktemp -d)
                cd "$work"
                fetch() {
                    curl -q -fsS --noproxy '*' --connect-timeout 5 --max-time 90 --retry 2 "$@"
                }
                fetch -o photolib-eci "$OSS_FIRST$OSS_LAST"
                unset OSS_FIRST OSS_LAST
                native="$PHOTOLIB_URL/api/v1/internal/eci/native"
                auth="Authorization: Bearer $PHOTOLIB_TOKEN"
                fetch -H "$auth" -o libvips-cpp.so.8.18.3 "$native/vips"
                fetch -H "$auth" -o libphotolib-image.so "$native/processor"
                sha256sum -c - <<'CHECKSUMS'
                %s  photolib-eci
                %s  libvips-cpp.so.8.18.3
                %s  libphotolib-image.so
                CHECKSUMS
                chmod 700 photolib-eci
                exec ./photolib-eci
                """.formatted(sha256, sha256(VIPS_RESOURCE), sha256(PROCESSOR_RESOURCE));
    }

    private static String sha256(String resource) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(new ClassPathResource(resource).getInputStream(), hash)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    @PreDestroy
    void close() {
        if (!enabled()) return;
        client.shutdown();
        artifacts.close();
    }
}
