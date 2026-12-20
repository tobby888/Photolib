package cn.photolib.doc.file;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.util.PublicId;
import cn.photolib.doc.DocAudience;
import cn.photolib.doc.DocReader;
import cn.photolib.doc.model.DocVisibility;
import cn.photolib.permission.PermissionCode;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static cn.photolib.doc.DocAudience.ResourceType.FILE_SHARE;

/** 链接的读者范围独立于文件库。成员鉴权、密码会话满足其一即可，每次签发预览和下载前都重新检查。 */
@Service
@RequiredArgsConstructor
public class DocFileShareService {
    private final JdbcClient jdbc;
    private final DocFileMapper mapper;
    private final ApplicationEventPublisher events;
    private final DocFileTickets tickets;
    private final DocFileTraffic traffic;
    private final DocAudience audience;
    private final PasswordEncoder passwords;
    private final Clock clock;

    @Transactional
    public Share create(long fileId, ShareRequest request, DocReader creator) {
        DocFileEntity file = manageable(fileId, creator);
        Settings settings = settings(file, request, null);
        String token = PublicId.next();
        jdbc.sql("""
                INSERT INTO doc_file_share(token, file_id, created_by, created_at, member_visibility,
                                           password_hash, allow_download, expires_at)
                VALUES (:token, :file, :creator, :now, :members, :hash, :download, :expires)
                """).param("token", token).param("file", fileId).param("creator", creator.userId())
                .param("now", traffic.now()).param("members", settings.members())
                .param("hash", settings.hash()).param("download", settings.download())
                .param("expires", request.expiresAt()).update();
        Link link = link(token, false);
        audience.replace(FILE_SHARE, link.id(), settings.grants());
        return link.view(settings.grants(), traffic.now());
    }

    @Transactional
    public Share update(long fileId, long shareId, ShareRequest request, DocReader creator) {
        DocFileEntity file = manageable(fileId, creator);
        Link previous = managedLink(fileId, shareId);
        if (request.version() == null) throw new BusinessException(ErrorCode.VALIDATION_ERROR, "缺少分享链接版本");
        if (request.version() != previous.version()) throw conflict();
        Settings settings = settings(file, request, previous.passwordHash());
        int updated = jdbc.sql("""
                UPDATE doc_file_share SET member_visibility=:members, password_hash=:hash,
                    allow_download=:download, expires_at=:expires, version=version+1
                WHERE id=:id AND file_id=:file AND version=:version
                """).param("members", settings.members()).param("hash", settings.hash())
                .param("download", settings.download()).param("id", shareId).param("file", fileId)
                .param("expires", request.expiresAt()).param("version", request.version()).update();
        if (updated != 1) throw conflict();
        audience.replace(FILE_SHARE, shareId, settings.grants());
        tickets.invalidate(shareId, previous.expired(traffic.now()) || request.password() != null
                || Boolean.TRUE.equals(request.removePassword()));
        events.publishEvent(new Changed(previous.token()));
        return link(previous.token(), false).view(settings.grants(), traffic.now());
    }

    private Settings settings(DocFileEntity file, ShareRequest request, String oldHash) {
        if (request.expiresAt() != null && !request.expiresAt().isAfter(traffic.now())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "过期时间必须晚于当前时间");
        }
        boolean remove = Boolean.TRUE.equals(request.removePassword());
        if (remove && request.password() != null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "不能同时设置和移除分享密码");
        }
        String hash = remove ? null : oldHash;
        if (request.password() != null) hash = passwords.encode(password(request.password()));
        DocVisibility members = request.memberVisibility();
        if (members == DocVisibility.PUBLIC || (members == null && hash == null)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请启用成员验证或分享密码");
        }
        DocAudience.Grants grants = audience.normalizeShare(members, request.groupIds(), request.userIds(),
                request.excludedUserIds());
        boolean download = Boolean.TRUE.equals(request.allowDownload()) || DocFileTickets.previewType(file.getFileName()) == null;
        return new Settings(members == null ? null : members.name(), hash, download, grants);
    }

    @Transactional(readOnly = true)
    public List<Share> list(long fileId, DocReader creator) {
        manageable(fileId, creator);
        List<Link> links = jdbc.sql("SELECT * FROM doc_file_share WHERE file_id=:file ORDER BY id DESC")
                .param("file", fileId).query(ROW).list();
        var grants = audience.loadFor(FILE_SHARE, links.stream()
                .filter(link -> link.members() == DocVisibility.RESTRICTED).map(Link::id).toList());
        LocalDateTime now = traffic.now();
        return links.stream().map(link -> link.view(grants.getOrDefault(link.id(), DocAudience.Grants.NONE), now)).toList();
    }

    @Transactional
    public void revoke(long fileId, long shareId, DocReader creator) {
        manageable(fileId, creator);
        Link link = managedLink(fileId, shareId);
        if (jdbc.sql("DELETE FROM doc_file_share WHERE id=:id AND file_id=:file")
                .param("id", shareId).param("file", fileId).update() != 1) throw unavailable();
        audience.replace(FILE_SHARE, shareId, DocAudience.Grants.NONE);
        events.publishEvent(new Changed(link.token()));
    }

    private Link managedLink(long fileId, long shareId) {
        return jdbc.sql("SELECT * FROM doc_file_share WHERE id=:id AND file_id=:file")
                .param("id", shareId).param("file", fileId).query(ROW).optional()
                .orElseThrow(DocFileShareService::unavailable);
    }

    private DocFileEntity manageable(long id, DocReader reader) {
        DocFileEntity file = mapper.selectById(id);
        if (file == null) throw unavailable();
        if (!reader.has(PermissionCode.FILE_UPLOAD) || !DocFileService.canManage(file, reader)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "没有分享这个文件的权限");
        }
        return file;
    }

    boolean currentVersion(String token, int version) {
        return jdbc.sql("""
                SELECT s.id FROM doc_file_share s JOIN doc_file f ON f.id=s.file_id AND f.deleted=FALSE
                WHERE s.token=:token AND s.version=:version
                  AND (s.expires_at IS NULL OR s.expires_at>:now)
                """).param("token", token).param("version", version).param("now", traffic.now())
                .query(Long.class).optional().isPresent();
    }

    @Transactional(readOnly = true)
    public Access inspect(String token, DocReader reader, String session) {
        Link link = link(token, false);
        DocFileEntity file = file(link);
        Grant grant = authorize(link, reader, session);
        return new Access(link.version(), link.expiresAt(), link.members() != null, link.passwordHash() != null, grant.byMember(),
                grant.allowed() ? new SharedFile(file.getTitle(), file.getFileName(), file.getSize(),
                        file.getDescription(), DocFileTickets.previewType(file.getFileName()), link.download()) : null);
    }

    @Transactional
    public DocFileTickets.Ticket unlock(String token, String password) {
        Link link = link(token, true);
        file(link);
        if (link.passwordHash() == null || !passwords.matches(password(password), link.passwordHash())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "分享密码不正确");
        }
        return tickets.passwordSession(link.fileId(), link.id(), deadline(link));
    }

    @Transactional
    public DocFileTickets.Ticket preview(String token, DocReader reader, String session, String address) {
        Link link = link(token, true);
        traffic.requireReaderAllowance(reader, address);
        Grant grant = authorize(link, reader, session);
        if (!grant.allowed()) throw denied();
        return tickets.preview(file(link), reader, link.id(), grant.expiresAtMs());
    }

    @Transactional
    public DocFileService.Download download(String token, DocReader reader, String session, String address) {
        Link link = link(token, true);
        traffic.requireReaderAllowance(reader, address);
        Grant grant = authorize(link, reader, session);
        if (!grant.allowed()) throw denied();
        if (!link.download()) throw new BusinessException(ErrorCode.FORBIDDEN, "分享者未允许下载");
        DocFileEntity file = file(link);
        DocFileTickets.Ticket ticket = tickets.download(file, reader, link.id(), grant.expiresAtMs());
        mapper.incrementDownloadCount(file.getId());
        return new DocFileService.Download("/api/v1/public/doc-files/downloads/" + ticket.token(),
                Instant.ofEpochMilli(ticket.expiresAtMs()), file.getFileName(), file.getSize());
    }

    private Grant authorize(Link link, DocReader reader, String session) {
        if (reader.authenticated() && link.members() != null) {
            DocAudience.Grants grants = link.members() == DocVisibility.RESTRICTED
                    ? audience.load(FILE_SHARE, link.id()) : DocAudience.Grants.NONE;
            if (DocAudience.allows(link.members(), grants, reader)) return new Grant(true, deadline(link));
        }
        Long expiry = link.passwordHash() == null ? null : tickets.sessionExpiry(link.id(), session);
        return new Grant(false, expiry == null ? null : Math.min(expiry, deadline(link)));
    }

    // 已签发的两小时会话也受后来缩短的链接有效期限制。
    private long deadline(Link link) {
        return link.expiresAt() == null ? Long.MAX_VALUE : link.expiresAt().atZone(clock.getZone()).toInstant().toEpochMilli();
    }

    // 签发票据前先锁住链接，避免修改权限清理完旧票据后并发请求又按旧权限签发新票据。
    private Link link(String token, boolean lock) {
        if (!token.matches("[0-9A-HJKMNP-TV-Z]{26}")) throw unavailable();
        Link link = jdbc.sql("SELECT * FROM doc_file_share WHERE token=:token" + (lock ? " FOR UPDATE" : ""))
                .param("token", token).query(ROW).optional().orElseThrow(DocFileShareService::unavailable);
        if (link.expired(traffic.now())) throw unavailable();
        return link;
    }

    private DocFileEntity file(Link link) {
        DocFileEntity file = mapper.selectById(link.fileId());
        if (file == null) throw unavailable();
        return file;
    }

    private static String password(String input) {
        String value = input == null ? "" : input.trim();
        if (value.length() < 6 || value.length() > 64 || value.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "分享密码需要 6 至 64 个字符，最多 72 字节");
        }
        return value;
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "分享链接已过期、已撤销或文件不存在");
    }

    private static BusinessException conflict() {
        return new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "分享权限已被修改，请重新打开后再编辑");
    }

    private static BusinessException denied() {
        return new BusinessException(ErrorCode.FORBIDDEN, "没有查看权限或验证已过期，请重新验证");
    }

    private static final RowMapper<Link> ROW = (rs, row) -> {
        String members = rs.getString("member_visibility");
        return new Link(rs.getLong("id"), rs.getString("token"), rs.getLong("file_id"),
                members == null ? null : DocVisibility.valueOf(members), rs.getString("password_hash"),
                rs.getBoolean("allow_download"), rs.getObject("created_at", LocalDateTime.class), rs.getInt("version"),
                rs.getObject("expires_at", LocalDateTime.class));
    };

    private record Link(long id, String token, long fileId, DocVisibility members, String passwordHash,
                        boolean download, LocalDateTime createdAt, int version, LocalDateTime expiresAt) {
        boolean expired(LocalDateTime now) {
            return expiresAt != null && !expiresAt.isAfter(now);
        }

        Share view(DocAudience.Grants grants, LocalDateTime now) {
            return new Share(id, token, members, grants.groupIds(), grants.userIds(), grants.excludedUserIds(),
                    passwordHash != null, download, createdAt, version, expiresAt, expired(now));
        }
    }

    private record Grant(boolean byMember, Long expiresAtMs) {
        boolean allowed() { return byMember || expiresAtMs != null; }
    }

    record Changed(String token) {}
    private record Settings(String members, String hash, boolean download, DocAudience.Grants grants) {}
    public record ShareRequest(DocVisibility memberVisibility, @Size(max = 50) Set<Long> groupIds,
                               Set<Long> userIds, Set<Long> excludedUserIds, @Size(max = 64) String password,
                               Boolean removePassword, Boolean allowDownload, Integer version, LocalDateTime expiresAt) {}
    public record Share(long id, String token, DocVisibility memberVisibility, Set<Long> readerGroupIds,
                        Set<Long> readerUserIds, Set<Long> excludedUserIds, boolean hasPassword, boolean allowDownload,
                        LocalDateTime createdAt, int version, LocalDateTime expiresAt, boolean expired) {}
    public record Access(int version, LocalDateTime expiresAt, boolean membersEnabled, boolean hasPassword,
                         boolean byMember, SharedFile file) {}
    public record SharedFile(String title, String fileName, long size, String description, String previewType,
                             boolean allowDownload) {}
}
