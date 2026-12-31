package cn.photolib.photo;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.Assert;

import java.net.URI;

@ConfigurationProperties("photolib.eci")
public record EciProperties(boolean enabled, String regionId, String vSwitchId, String securityGroupId,
                     String deploymentId, String image, String mainUrl, String bucket,
                     String accessKeyId, String accessKeySecret) {
    public EciProperties {
        if (enabled) {
            Assert.hasText(vSwitchId, "ECI 交换机不能为空");
            Assert.hasText(securityGroupId, "ECI 安全组不能为空");
            Assert.hasText(accessKeyId, "ECI AccessKey ID 不能为空");
            Assert.hasText(accessKeySecret, "ECI AccessKey Secret 不能为空");
            Assert.isTrue(regionId != null && regionId.matches("[a-z0-9-]+"), "ECI 地域无效");
            Assert.isTrue(deploymentId != null && deploymentId.matches("[a-z0-9][a-z0-9-]{0,62}[a-z0-9]"),
                    "ECI 部署标识须为 2 至 64 位小写字母、数字和连字符，首尾不能是连字符");
            Assert.isTrue(bucket != null && bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]"), "ECI 制品 Bucket 无效");
            Assert.isTrue(image != null && image.matches("([a-z0-9-]+-)?registry-vpc\\." + regionId
                    + "\\.(cr\\.)?aliyuncs\\.com/\\S+"), "ECI 镜像须使用同地域的 ACR 内网地址");
            Assert.hasText(mainUrl, "ECI 主站地址不能为空");
            URI uri = URI.create(mainUrl);
            Assert.isTrue(privateIpv4(uri.getHost()) && uri.getPort() > 0 && uri.getPort() <= 65535
                    && mainUrl.equals("http://" + uri.getHost() + ":" + uri.getPort()),
                    "ECI 主站地址须为 http://内网IPv4:端口");
        }
    }

    static boolean privateIpv4(String host) {
        if (host == null || !host.matches("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")) return false;
        String[] parts = host.split("\\.");
        int second = Integer.parseInt(parts[1]);
        if (second > 255 || Integer.parseInt(parts[2]) > 255 || Integer.parseInt(parts[3]) > 255) return false;
        return parts[0].equals("10") || parts[0].equals("172") && second >= 16 && second <= 31
                || parts[0].equals("192") && second == 168;
    }

    @Override
    public String toString() {
        return "EciProperties[deploymentId=" + deploymentId + "]";
    }
}
