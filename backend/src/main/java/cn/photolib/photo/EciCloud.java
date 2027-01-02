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
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

@Component
@EnableConfigurationProperties(EciProperties.class)
class EciCloud {
    static final int LIFETIME_SECONDS = 3600;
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

    EciWorkerArtifacts.Downloads prepare() throws Exception {
        var downloads = artifacts.sign();
        // 在记录申请保护期之前完成所有制品检查。ECI 每个环境变量最多 256 字符。
        String prefix = "https://" + properties.bucket() + ".oss-" + properties.regionId() + "-internal.aliyuncs.com/";
        for (var file : List.of(downloads.worker(), downloads.vips(), downloads.processor())) {
            if (!file.url().startsWith(prefix) || file.url().length() > 512) {
                throw new IllegalArgumentException("ECI 制品内网签名地址无效");
            }
        }
        return downloads;
    }

    String create(String clientToken, String token, int workers, EciWorkerArtifacts.Downloads downloads)
            throws ClientException {
        var vars = new ArrayList<Container.EnvironmentVar>();
        vars.add(env("PHOTOLIB_URL", properties.mainUrl()));
        vars.add(env("PHOTOLIB_TOKEN", token));
        vars.add(env("PHOTOLIB_WORKERS", String.valueOf(workers)));
        addUrl(vars, "WORKER", downloads.worker().url());
        addUrl(vars, "VIPS", downloads.vips().url());
        addUrl(vars, "PROCESSOR", downloads.processor().url());

        Container container = new Container();
        container.setName("photolib-eci");
        container.setImage("registry-vpc." + properties.regionId() + ".aliyuncs.com/eci_open/centos:7");
        var security = new Container.SecurityContext();
        security.setRunAsUser(65534L);
        container.setSecurityContext(security);
        container.setEnvironmentVarHide(true);
        container.setEnvironmentVars(vars);

        // ECI 没有 ECS 的 UserData 参数，通过只读配置卷注入同等的 Base64 启动脚本。
        var script = new Volume.ConfigFileVolumeConfigFileToPath();
        script.setPath("user-data.sh");
        script.setContent(Base64.getEncoder().encodeToString(userData(downloads).getBytes(StandardCharsets.UTF_8)));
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
        request.setActiveDeadlineSeconds(LIFETIME_SECONDS);
        var tag = new CreateContainerGroupRequest.Tag();
        tag.setKey(OWNER_TAG);
        tag.setValue(properties.deploymentId());
        request.setTags(List.of(tag));
        request.setContainers(List.of(container));
        request.setVolumes(List.of(volume));
        return send(request).getContainerGroupId();
    }

    void delete(String id, boolean force) throws ClientException {
        var request = new DeleteContainerGroupRequest();
        request.setContainerGroupId(id);
        // SDK 1.5.7 未提供 Force 的 setter。
        if (force) request.putQueryParameter("Force", true);
        try {
            send(request);
        } catch (ClientException failure) {
            // 标签列表中消失不等于已删除。仅针对曾经确认归属的 ID 验证重试结果。
            var lookup = new DescribeContainerGroupsRequest();
            lookup.setContainerGroupIds("[\"" + id + "\"]");
            // RAM 权限不足时查询也可能返回空列表，只有明确的终态可视为已停止计费。
            if (send(lookup).getContainerGroups().stream().noneMatch(group ->
                    id.equals(group.getContainerGroupId()) && terminal(group.getStatus()))) throw failure;
        }
    }

    private static boolean terminal(String status) {
        return "Succeeded".equals(status) || "Failed".equals(status) || "Expired".equals(status)
                || "ScheduleFailed".equals(status);
    }

    record Instance(String id, String status) {
        boolean stopped() { return terminal(status); }
    }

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

    private static void addUrl(List<Container.EnvironmentVar> vars, String key, String url) {
        vars.add(env(key + "_FIRST", url.substring(0, url.length() / 2)));
        vars.add(env(key + "_LAST", url.substring(url.length() / 2)));
    }

    // 官方基础镜像只负责下载、校验和解包。用随程序发布的加载器和运行库执行，避开旧系统的 glibc。
    private static String userData(EciWorkerArtifacts.Downloads downloads) {
        return """
                set -eu
                umask 077
                work=$(mktemp -d)
                cd "$work"
                # 镜像内的 curl 7.29 需要 HOME，容器的非特权 UID 没有 passwd 记录。
                export HOME="$work"
                fetch() {
                    curl -q -fsS --noproxy '*' --connect-timeout 5 --max-time 90 --retry 2 -o "$1" "$2"
                }
                fetch worker.tar.gz "$WORKER_FIRST$WORKER_LAST"
                fetch libvips-cpp.so.8.18.3 "$VIPS_FIRST$VIPS_LAST"
                fetch libphotolib-image.so "$PROCESSOR_FIRST$PROCESSOR_LAST"
                unset WORKER_FIRST WORKER_LAST VIPS_FIRST VIPS_LAST PROCESSOR_FIRST PROCESSOR_LAST
                sha256sum -c - <<'CHECKSUMS'
                %s  worker.tar.gz
                %s  libvips-cpp.so.8.18.3
                %s  libphotolib-image.so
                CHECKSUMS
                tar -xzf worker.tar.gz
                chmod 700 ld-linux-x86-64.so.2 photolib-eci
                exec ./ld-linux-x86-64.so.2 --library-path . ./photolib-eci
                """.formatted(downloads.worker().sha256(), downloads.vips().sha256(), downloads.processor().sha256());
    }

    @PreDestroy
    void close() {
        if (!enabled()) return;
        client.shutdown();
        artifacts.close();
    }
}
