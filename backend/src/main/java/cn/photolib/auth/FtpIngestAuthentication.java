package cn.photolib.auth;

import cn.photolib.permission.PermissionGroupService;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 只在相机接入路由使用。服务令牌不能兑换站内会话，也不能按用户名代入其他账号。 */
@Component
final class FtpIngestAuthentication {
    static final String AUTHORITY = "FTP_INGEST";
    private final byte[] secret;
    private final UserMapper users;
    private final PermissionGroupService permissions;

    FtpIngestAuthentication(@Value("${photolib.ftp.token:}") String token, UserMapper users,
                            PermissionGroupService permissions) {
        String configured = token.strip();
        if (!configured.isEmpty() && configured.length() < 32) {
            throw new IllegalArgumentException("PHOTOLIB_FTP_TOKEN 至少需要 32 个字符");
        }
        this.secret = configured.getBytes(StandardCharsets.UTF_8);
        this.users = users;
        this.permissions = permissions;
    }

    boolean accepts(String token) {
        return secret.length > 0 && token != null
                && MessageDigest.isEqual(secret, token.getBytes(StandardCharsets.UTF_8));
    }

    AuthenticatedUser resolve(String subject) {
        if (subject == null || subject.isBlank() || subject.length() > 64) return null;
        UserEntity account = users.selectOne(Wrappers.<UserEntity>lambdaQuery()
                .eq(UserEntity::getIdpSub, subject).eq(UserEntity::getEnabled, true));
        // MySQL 排序规则可能忽略大小写或尾部空格。IdP 的不可变标识必须完全一致。
        if (account == null || !subject.equals(account.getIdpSub())) return null;
        AuthenticatedUser user = permissions.toPrincipal(account);
        return user.hasSystemAccess() && !user.mustChangePassword() && !user.mfa().enrollmentRequired()
                ? user : null;
    }
}
