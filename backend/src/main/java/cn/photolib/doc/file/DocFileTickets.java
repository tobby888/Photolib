package cn.photolib.doc.file;

import cn.photolib.auth.TokenSupport;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.doc.DocReader;
import cn.photolib.uploadlimit.UploadLimit;
import cn.photolib.uploadlimit.UploadLimitService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;

/** 浏览器原生媒体标签不能带登录令牌。单独签发短期只读票据，绝不把登录令牌或密码会话放进 URL。 */
@Component
@RequiredArgsConstructor
public class DocFileTickets {
    private final JdbcClient jdbc;
    private final Clock clock;
    private final DocFileTraffic traffic;
    private final UploadLimitService limits;

    static String previewType(String name) {
        if (!name.contains(".")) return null;
        return switch (name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
            case "mp4" -> "video/mp4";
            case "mp3" -> "audio/mpeg";
            case "pdf" -> "application/pdf";
            default -> null;
        };
    }

    Ticket passwordSession(long fileId, long shareId) {
        return issue("PASSWORD", fileId, shareId, clock.millis() + Duration.ofHours(2).toMillis());
    }

    Long sessionExpiry(long shareId, String token) {
        if (token == null || token.length() != 43) return null;
        return jdbc.sql("""
                SELECT expires_at_ms FROM doc_file_ticket WHERE token_hash=:hash AND purpose='PASSWORD'
                  AND share_id=:share AND expires_at_ms>:now
                """).param("hash", TokenSupport.hash(token)).param("share", shareId)
                .param("now", clock.millis()).query(Long.class).optional().orElse(null);
    }

    // 一个预览只记一次流量，拖动进度时的 Range 请求不重复扣额度，也不增加文件的下载次数。
    Ticket preview(DocFileEntity file, DocReader reader, Long shareId, Long sessionExpiry) {
        if (previewType(file.getFileName()) == null) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, "此文件不支持在线预览");
        }
        return contentTicket("PREVIEW", file, reader, shareId, sessionExpiry);
    }

    Ticket download(DocFileEntity file, DocReader reader, long shareId, Long sessionExpiry) {
        return contentTicket("DOWNLOAD", file, reader, shareId, sessionExpiry);
    }

    private Ticket contentTicket(String purpose, DocFileEntity file, DocReader reader, Long shareId, Long sessionExpiry) {
        traffic.recordDownload(reader, file.getSize());
        long expiry = clock.millis() + 1000 * limits.value(UploadLimit.FILE_DOWNLOAD_LINK_TTL_SECONDS);
        return issue(purpose, file.getId(), shareId, sessionExpiry == null ? expiry : Math.min(expiry, sessionExpiry));
    }

    void invalidate(long shareId, boolean includePassword) {
        jdbc.sql("DELETE FROM doc_file_ticket WHERE share_id=:id AND (purpose<>'PASSWORD' OR :reset)")
                .param("id", shareId).param("reset", includePassword).update();
    }

    private Ticket issue(String purpose, long fileId, Long shareId, long expiry) {
        String token = TokenSupport.randomToken();
        jdbc.sql("""
                INSERT INTO doc_file_ticket(token_hash, purpose, file_id, share_id, expires_at_ms)
                VALUES (:hash, :purpose, :file, :share, :expiry)
                """).param("hash", TokenSupport.hash(token)).param("purpose", purpose)
                .param("file", fileId).param("share", shareId).param("expiry", expiry).update();
        return new Ticket(token, expiry);
    }

    Content resolve(String token, boolean download) {
        return jdbc.sql("""
                SELECT f.object_key, f.file_name, f.size FROM doc_file_ticket t
                JOIN doc_file f ON f.id=t.file_id AND f.deleted=FALSE
                WHERE t.token_hash=:hash AND t.purpose=:purpose AND t.expires_at_ms>:now
                """).param("hash", TokenSupport.hash(token)).param("now", clock.millis())
                .param("purpose", download ? "DOWNLOAD" : "PREVIEW")
                .query((rs, row) -> new Content(rs.getString(1), rs.getString(2), rs.getLong(3)))
                .optional().orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "文件不存在或访问凭证已失效"));
    }

    public record Ticket(String token, long expiresAtMs) {}
    record Content(String objectKey, String fileName, long size) {}
}
