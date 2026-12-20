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
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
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
    private final DocFileService files;
    private final DocFileTickets tickets;
    private final DocFileTraffic traffic;
    private final DocAudience audience;
    private final PasswordEncoder passwords;

    @Transactional
    public Share create(long fileId, CreateRequest request, DocReader creator) {
        DocFileEntity file = manageable(fileId, creator);
        DocVisibility members = request.memberVisibility();
        if (members == DocVisibility.PUBLIC || (members == null && request.password() == null)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请启用成员验证或分享密码");
        }
        DocAudience.Grants grants = audience.normalizeShare(members, request.groupIds(), request.userIds(),
                request.excludedUserIds());
        String hash = request.password() == null ? null : passwords.encode(password(request.password()));
        boolean download = Boolean.TRUE.equals(request.allowDownload()) || DocFileTickets.previewType(file.getFileName()) == null;
        String token = PublicId.next();
        jdbc.sql("""
                INSERT INTO doc_file_share(token, file_id, created_by, created_at, member_visibility,
                                           password_hash, allow_download)
                VALUES (:token, :file, :creator, :now, :members, :hash, :download)
                """).param("token", token).param("file", fileId).param("creator", creator.userId())
                .param("now", traffic.now()).param("members", members == null ? null : members.name())
                .param("hash", hash).param("download", download).update();
        Link link = link(token);
        audience.replace(FILE_SHARE, link.id(), grants);
        return link.view(grants);
    }

    public List<Share> list(long fileId, DocReader creator) {
        manageable(fileId, creator);
        List<Link> links = jdbc.sql("SELECT * FROM doc_file_share WHERE file_id=:file ORDER BY id DESC")
                .param("file", fileId).query(ROW).list();
        var grants = audience.loadFor(FILE_SHARE, links.stream()
                .filter(link -> link.members() == DocVisibility.RESTRICTED).map(Link::id).toList());
        return links.stream().map(link -> link.view(grants.getOrDefault(link.id(), DocAudience.Grants.NONE))).toList();
    }

    @Transactional
    public void revoke(long fileId, long shareId, DocReader creator) {
        manageable(fileId, creator);
        if (jdbc.sql("DELETE FROM doc_file_share WHERE id=:id AND file_id=:file")
                .param("id", shareId).param("file", fileId).update() != 1) throw unavailable();
        audience.replace(FILE_SHARE, shareId, DocAudience.Grants.NONE);
    }

    private DocFileEntity manageable(long id, DocReader reader) {
        DocFileEntity file = mapper.selectById(id);
        if (file == null) throw unavailable();
        if (!reader.has(PermissionCode.FILE_UPLOAD) || !DocFileService.canManage(file, reader)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "没有分享这个文件的权限");
        }
        return file;
    }

    public Access inspect(String token, DocReader reader, String session) {
        Link link = link(token);
        DocFileEntity file = file(link);
        Grant grant = authorize(link, reader, session);
        return new Access(link.members() != null, link.passwordHash() != null, grant.byMember(),
                grant.allowed() ? new SharedFile(file.getTitle(), file.getFileName(), file.getSize(),
                        file.getDescription(), DocFileTickets.previewType(file.getFileName()), link.download()) : null);
    }

    @Transactional
    public DocFileTickets.Ticket unlock(String token, String password) {
        Link link = link(token);
        file(link);
        if (link.passwordHash() == null || !passwords.matches(password(password), link.passwordHash())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "分享密码不正确");
        }
        return tickets.passwordSession(link.fileId(), link.id());
    }

    @Transactional
    public DocFileTickets.Ticket preview(String token, DocReader reader, String session, String address) {
        traffic.requireReaderAllowance(reader, address);
        Link link = link(token);
        Grant grant = authorize(link, reader, session);
        if (!grant.allowed()) throw denied();
        return tickets.preview(file(link), reader, link.id(), grant.sessionExpiry());
    }

    @Transactional
    public DocFileService.Download download(String token, DocReader reader, String session, String address) {
        traffic.requireReaderAllowance(reader, address);
        Link link = link(token);
        if (!authorize(link, reader, session).allowed()) throw denied();
        if (!link.download()) throw new BusinessException(ErrorCode.FORBIDDEN, "分享者未允许下载");
        return files.issueDownload(file(link), reader);
    }

    private Grant authorize(Link link, DocReader reader, String session) {
        if (reader.authenticated() && link.members() != null) {
            DocAudience.Grants grants = link.members() == DocVisibility.RESTRICTED
                    ? audience.load(FILE_SHARE, link.id()) : DocAudience.Grants.NONE;
            if (DocAudience.allows(link.members(), grants, reader)) return new Grant(true, null);
        }
        return new Grant(false, link.passwordHash() == null ? null : tickets.sessionExpiry(link.id(), session));
    }

    private Link link(String token) {
        if (!token.matches("[0-9A-HJKMNP-TV-Z]{26}")) throw unavailable();
        return jdbc.sql("SELECT * FROM doc_file_share WHERE token=:token")
                .param("token", token).query(ROW).optional().orElseThrow(DocFileShareService::unavailable);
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
        return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "分享链接已撤销或文件不存在");
    }

    private static BusinessException denied() {
        return new BusinessException(ErrorCode.FORBIDDEN, "没有查看权限或验证已过期，请重新验证");
    }

    private static final RowMapper<Link> ROW = (rs, row) -> {
        String members = rs.getString("member_visibility");
        return new Link(rs.getLong("id"), rs.getString("token"), rs.getLong("file_id"),
                members == null ? null : DocVisibility.valueOf(members), rs.getString("password_hash"),
                rs.getBoolean("allow_download"), rs.getObject("created_at", LocalDateTime.class));
    };

    private record Link(long id, String token, long fileId, DocVisibility members, String passwordHash,
                        boolean download, LocalDateTime createdAt) {
        Share view(DocAudience.Grants grants) {
            return new Share(id, token, members, grants.groupIds(), grants.userIds(), grants.excludedUserIds(),
                    passwordHash != null, download, createdAt);
        }
    }

    private record Grant(boolean byMember, Long sessionExpiry) {
        boolean allowed() { return byMember || sessionExpiry != null; }
    }

    public record CreateRequest(DocVisibility memberVisibility, @Size(max = 50) Set<Long> groupIds,
                                Set<Long> userIds, Set<Long> excludedUserIds, @Size(max = 64) String password,
                                Boolean allowDownload) {}
    public record Share(long id, String token, DocVisibility memberVisibility, Set<Long> readerGroupIds,
                        Set<Long> readerUserIds, Set<Long> excludedUserIds, boolean hasPassword, boolean allowDownload,
                        LocalDateTime createdAt) {}
    public record Access(boolean membersEnabled, boolean hasPassword, boolean byMember, SharedFile file) {}
    public record SharedFile(String title, String fileName, long size, String description, String previewType,
                             boolean allowDownload) {}
}
