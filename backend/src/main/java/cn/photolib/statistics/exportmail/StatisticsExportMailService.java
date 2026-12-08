package cn.photolib.statistics.exportmail;

import cn.photolib.admin.BrandSnapshotService;
import cn.photolib.admin.BrandSnapshotService.BrandSnapshot;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.mail.MailDeliveryException;
import cn.photolib.mail.MailLayoutService;
import cn.photolib.mail.MailSender;
import cn.photolib.mail.MailTemplateStore;
import cn.photolib.mail.OutgoingMail;
import cn.photolib.mail.SmtpProperties;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Candidate;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.CandidatePayload;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Report;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Summary;
import cn.photolib.statistics.exportmail.StatisticsExportMailRenderer.ExcelLinks;
import cn.photolib.statistics.exportmail.StatisticsExportMailRenderer.Rendered;
import cn.photolib.statistics.exportmail.StatisticsExportMailRenderer.Target;
import cn.photolib.statistics.exportmail.StatisticsExportWorkbook.FileKind;
import cn.photolib.storage.ObjectStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 统计导出信息邮件服务：按用户自定义的时间范围与成员范围生成统计报告与 6 份 Excel（完整汇总 + 5 项分表），
 * 上传至对象存储并将含表格下载链接的邮件发送到触发者本人邮箱。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StatisticsExportMailService {
    private static final Duration TOKEN_DOWNLOAD_TTL = Duration.ofDays(30);
    private static final Duration DIRECT_PRESIGN_TTL = Duration.ofDays(7);
    private static final Duration TEST_PRESIGN_TTL = Duration.ofHours(24);
    private static final int DEFAULT_PREVIEW_SAMPLE_LIMIT = 200;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final StatisticsExportMailDataService data;
    private final StatisticsExportMailTemplateService templates;
    private final MailLayoutService layouts;
    private final BrandSnapshotService brands;
    private final MailSender mailSender;
    private final SmtpProperties smtp;
    private final ObjectStorageService storage;

    public Status status(AuthenticatedUser principal) {
        requireGlobal(principal);
        return new Status(mailSender.configured(), mailSender.fromAddress(),
                findOwnEmail(principal.id()), smtp.siteUrl() != null);
    }

    public CandidatePayload candidates(LocalDate from, LocalDate to, AuthenticatedUser principal) {
        requireGlobal(principal);
        return data.candidates(from, to);
    }

    /**
     * 预览统计导出邮件（不上传对象存储、不落库）。
     * {@code subject} / {@code html} 仅管理员可传（模板编辑器实时预览）；
     * {@code userIds} 为空时自动取全部在用成员（最多 200 人）作为预览样本。
     */
    public Rendered preview(LocalDate from, LocalDate to, List<Long> userIds, String subject, String html,
                            AuthenticatedUser principal) {
        requireGlobal(principal);
        Report report = buildReportOrDefaultSample(from, to, userIds);
        MailTemplateStore.Template template = templates.current();
        LocalDateTime now = LocalDateTime.now();
        Duration ttl = siteOrigin() != null ? TOKEN_DOWNLOAD_TTL : DIRECT_PRESIGN_TTL;
        return StatisticsExportMailRenderer.render(
                subject != null ? subject : template.subject(),
                MailLayoutService.settlement(layouts.current().html(), html != null ? html : template.html()),
                report, brands.current(), principal.displayName(), findOwnEmail(principal.id()),
                smtp.siteUrl(), ExcelLinks.preview(now.plus(ttl)), now, Target.PREVIEW);
    }

    /**
     * 管理员在「邮件模板」编辑器里发一封测试邮件给自己，附带可真实下载的临时 Excel 链接（24 小时有效）。
     */
    public String sendTest(LocalDate from, LocalDate to, List<Long> userIds, String subject, String html,
                           AuthenticatedUser principal) {
        requireGlobal(principal);
        requireConfigured();
        String ownEmail = requireOwnEmail(principal.id());
        Report report = buildReportOrDefaultSample(from, to, userIds);
        LocalDateTime now = LocalDateTime.now();
        String prefix = "exports/statistics-mails/test-" + UUID.randomUUID();
        uploadAllWorkbooks(prefix, report, principal.displayName(), now);
        ExcelLinks links = presignedLinks(prefix, report.from(), report.to(), TEST_PRESIGN_TTL, now.plus(TEST_PRESIGN_TTL));

        BrandSnapshot brand = brands.current();
        MailTemplateStore.Template template = templates.current();
        Rendered rendered = StatisticsExportMailRenderer.render(
                subject != null ? subject : template.subject(),
                MailLayoutService.settlement(layouts.current().html(), html != null ? html : template.html()),
                report, brand, principal.displayName(), ownEmail, smtp.siteUrl(), links, now, Target.EMAIL);
        try {
            mailSender.send(new OutgoingMail(ownEmail, principal.displayName(), brand.title(),
                    "[测试] " + rendered.subject(), rendered.html(), rendered.plainText(), rendered.inlineImages()));
        } catch (MailDeliveryException ex) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, ex.getMessage());
        }
        return ownEmail;
    }

    /**
     * 生成统计报告、上传 Excel 工作簿并发送到当前用户邮箱，同时记录发送历史。
     */
    public RecordView send(LocalDate from, LocalDate to, List<Long> userIds, AuthenticatedUser principal) {
        requireGlobal(principal);
        requireConfigured();
        String ownEmail = requireOwnEmail(principal.id());
        Report report = data.buildReport(from, to, userIds);
        Summary summary = report.summary();
        LocalDateTime now = LocalDateTime.now();
        String origin = siteOrigin();
        LocalDateTime expiresAt = now.plus(origin != null ? TOKEN_DOWNLOAD_TTL : DIRECT_PRESIGN_TTL);
        String token = generateDownloadToken();

        String objectPrefix = "exports/statistics-mails/" + UUID.randomUUID();
        uploadAllWorkbooks(objectPrefix, report, principal.displayName(), now);
        ExcelLinks links = origin != null
                ? publicTokenLinks(origin, token, expiresAt)
                : presignedLinks(objectPrefix, from, to, DIRECT_PRESIGN_TTL, expiresAt);

        BrandSnapshot brand = brands.current();
        MailTemplateStore.Template template = templates.current();
        Rendered rendered = StatisticsExportMailRenderer.render(
                template.subject(),
                MailLayoutService.settlement(layouts.current().html(), template.html()),
                report, brand, principal.displayName(), ownEmail, smtp.siteUrl(), links, now, Target.EMAIL);

        String status;
        String errorMessage = null;
        LocalDateTime sentAt = null;
        try {
            mailSender.send(new OutgoingMail(ownEmail, principal.displayName(), brand.title(),
                    rendered.subject(), rendered.html(), rendered.plainText(), rendered.inlineImages()));
            status = "SENT";
            sentAt = LocalDateTime.now();
        } catch (MailDeliveryException ex) {
            status = "FAILED";
            errorMessage = clip(ex.getMessage());
            insertRecord(status, from, to, principal, ownEmail, summary, objectPrefix, token, expiresAt,
                    rendered.subject(), errorMessage, now, null);
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, ex.getMessage());
        } catch (RuntimeException ex) {
            log.error("发送统计导出邮件失败: operator={}, from={}, to={}", principal.id(), from, to, ex);
            status = "FAILED";
            errorMessage = clip("发送统计导出邮件时出错：" + ex.getMessage());
            insertRecord(status, from, to, principal, ownEmail, summary, objectPrefix, token, expiresAt,
                    rendered.subject(), errorMessage, now, null);
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, errorMessage);
        }

        long id = insertRecord(status, from, to, principal, ownEmail, summary, objectPrefix, token, expiresAt,
                rendered.subject(), errorMessage, now, sentAt);
        return recordById(id);
    }

    public List<RecordView> records(int limit, AuthenticatedUser principal) {
        requireGlobal(principal);
        int size = Math.max(1, Math.min(50, limit));
        if (principal.isAdministrator()) {
            return jdbc.sql(RECORD_SELECT + " ORDER BY id DESC LIMIT :limit")
                    .param("limit", size)
                    .query(StatisticsExportMailService::mapRecord)
                    .list();
        }
        return jdbc.sql(RECORD_SELECT + " WHERE created_by=:userId ORDER BY id DESC LIMIT :limit")
                .param("userId", principal.id())
                .param("limit", size)
                .query(StatisticsExportMailService::mapRecord)
                .list();
    }

    /** 邮件里的 Excel 下载链接入口（无需登录，凭 256 位随机令牌与有效期鉴权）。 */
    public DownloadFile openDownloadByToken(String token, String fileKey) {
        if (token == null || token.isBlank()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "下载链接无效或已过期");
        }
        FileKind kind = FileKind.fromKey(fileKey);
        RecordRow row = jdbc.sql("""
                SELECT id, created_by, from_date, to_date, object_prefix, download_expires_at
                FROM statistics_export_mail WHERE download_token=:token
                """).param("token", token.trim())
                .query((rs, n) -> new RecordRow(rs.getLong(1), rs.getLong(2),
                        rs.getObject(3, LocalDate.class), rs.getObject(4, LocalDate.class),
                        rs.getString(5), rs.getObject(6, LocalDateTime.class)))
                .optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "下载链接无效或已过期"));
        if (row.expiresAt() == null || row.expiresAt().isBefore(LocalDateTime.now())) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "下载链接已过期，请登录系统在发送记录中下载");
        }
        return openStoredFile(row, kind);
    }

    /** 站内「发送记录」下载：本人或管理员可随时下载。 */
    public DownloadFile openDownloadByRecord(long recordId, String fileKey, AuthenticatedUser principal) {
        requireGlobal(principal);
        FileKind kind = FileKind.fromKey(fileKey);
        RecordRow row = jdbc.sql("""
                SELECT id, created_by, from_date, to_date, object_prefix, download_expires_at
                FROM statistics_export_mail WHERE id=:id
                """).param("id", recordId)
                .query((rs, n) -> new RecordRow(rs.getLong(1), rs.getLong(2),
                        rs.getObject(3, LocalDate.class), rs.getObject(4, LocalDate.class),
                        rs.getString(5), rs.getObject(6, LocalDateTime.class)))
                .optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "发送记录不存在"));
        if (row.createdBy() != principal.id() && !principal.isAdministrator()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权下载其他人的统计导出表格");
        }
        return openStoredFile(row, kind);
    }

    private DownloadFile openStoredFile(RecordRow row, FileKind kind) {
        String objectKey = row.objectPrefix() + "/" + kind.objectFileName();
        ObjectStorageService.ObjectInfo info = storage.find(objectKey)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "导出文件不存在或已被清理"));
        return new DownloadFile(storage.open(objectKey), info.size(),
                kind.downloadFileName(row.from(), row.to()), StatisticsExportWorkbook.CONTENT_TYPE);
    }

    private Report buildReportOrDefaultSample(LocalDate from, LocalDate to, List<Long> userIds) {
        if (userIds != null && !userIds.isEmpty()) {
            return data.buildReport(from, to, userIds);
        }
        StatisticsExportMailDataService.validateRange(from, to);
        List<Candidate> all = data.candidates(from, to).candidates();
        List<Candidate> sample = all.size() > DEFAULT_PREVIEW_SAMPLE_LIMIT
                ? all.subList(0, DEFAULT_PREVIEW_SAMPLE_LIMIT) : all;
        return data.assembleReport(from, to, sample);
    }

    private void uploadAllWorkbooks(String objectPrefix, Report report, String operatorName, LocalDateTime now) {
        for (FileKind kind : FileKind.values()) {
            byte[] bytes = StatisticsExportWorkbook.build(kind, report, operatorName, now);
            storage.put(objectPrefix + "/" + kind.objectFileName(),
                    new ByteArrayInputStream(bytes), bytes.length, StatisticsExportWorkbook.CONTENT_TYPE);
        }
    }

    private ExcelLinks publicTokenLinks(String origin, String token, LocalDateTime expiresAt) {
        String base = origin + "/api/v1/public/statistics-export-mails/" + token + "/";
        return new ExcelLinks(
                base + FileKind.ALL.key(),
                base + FileKind.WORKLOG_RANKING.key(),
                base + FileKind.ADOPTION_RANKING.key(),
                base + FileKind.WITH_RECORDS.key(),
                base + FileKind.WITHOUT_RECORDS.key(),
                base + FileKind.WITHOUT_WORKLOG.key(),
                expiresAt);
    }

    private ExcelLinks presignedLinks(String objectPrefix, LocalDate from, LocalDate to,
                                      Duration ttl, LocalDateTime expiresAt) {
        Map<FileKind, String> urls = new EnumMap<>(FileKind.class);
        for (FileKind kind : FileKind.values()) {
            String key = objectPrefix + "/" + kind.objectFileName();
            urls.put(kind, storage.presignDirectGet(key, kind.downloadFileName(from, to), ttl).url().toString());
        }
        return new ExcelLinks(
                urls.get(FileKind.ALL),
                urls.get(FileKind.WORKLOG_RANKING),
                urls.get(FileKind.ADOPTION_RANKING),
                urls.get(FileKind.WITH_RECORDS),
                urls.get(FileKind.WITHOUT_RECORDS),
                urls.get(FileKind.WITHOUT_WORKLOG),
                expiresAt);
    }

    private long insertRecord(String status, LocalDate from, LocalDate to, AuthenticatedUser principal,
                              String recipientEmail, Summary summary, String objectPrefix, String token,
                              LocalDateTime expiresAt, String subject, String errorMessage,
                              LocalDateTime createdAt, LocalDateTime sentAt) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO statistics_export_mail(status, from_date, to_date, created_by, created_by_name,
                    recipient_email, selected_count, with_records_count, without_records_count,
                    without_worklog_count, worklog_ranked_count, adoption_ranked_count,
                    total_confirmed_minutes, total_adopted_photos, object_prefix, download_token,
                    download_expires_at, subject, error_message, created_at, sent_at)
                VALUES (:status, :fromDate, :toDate, :createdBy, :createdByName, :recipientEmail,
                    :selectedCount, :withRecordsCount, :withoutRecordsCount, :withoutWorklogCount,
                    :worklogRankedCount, :adoptionRankedCount, :totalConfirmedMinutes, :totalAdoptedPhotos,
                    :objectPrefix, :downloadToken, :downloadExpiresAt, :subject, :errorMessage,
                    :createdAt, :sentAt)
                """)
                .param("status", status)
                .param("fromDate", from)
                .param("toDate", to)
                .param("createdBy", principal.id())
                .param("createdByName", principal.displayName())
                .param("recipientEmail", recipientEmail)
                .param("selectedCount", summary.selectedCount())
                .param("withRecordsCount", summary.withRecordsCount())
                .param("withoutRecordsCount", summary.withoutRecordsCount())
                .param("withoutWorklogCount", summary.withoutWorklogCount())
                .param("worklogRankedCount", summary.worklogRankedCount())
                .param("adoptionRankedCount", summary.adoptionRankedCount())
                .param("totalConfirmedMinutes", summary.totalConfirmedMinutes())
                .param("totalAdoptedPhotos", summary.totalAdoptedPhotos())
                .param("objectPrefix", objectPrefix)
                .param("downloadToken", token)
                .param("downloadExpiresAt", expiresAt)
                .param("subject", subject.length() > 200 ? subject.substring(0, 200) : subject)
                .param("errorMessage", errorMessage)
                .param("createdAt", createdAt)
                .param("sentAt", sentAt)
                .update(keys, "id");
        Number id = keys.getKeyAs(Number.class);
        return id == null ? 0L : id.longValue();
    }

    private RecordView recordById(long id) {
        return jdbc.sql(RECORD_SELECT + " WHERE id=:id").param("id", id)
                .query(StatisticsExportMailService::mapRecord).single();
    }

    private static final String RECORD_SELECT = """
            SELECT id, status, from_date, to_date, created_by_name, recipient_email,
                   selected_count, with_records_count, without_records_count, without_worklog_count,
                   worklog_ranked_count, adoption_ranked_count, total_confirmed_minutes,
                   total_adopted_photos, subject, error_message, download_expires_at, created_at, sent_at
            FROM statistics_export_mail""";

    private static RecordView mapRecord(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new RecordView(
                rs.getLong(1),
                rs.getString(2),
                rs.getObject(3, LocalDate.class),
                rs.getObject(4, LocalDate.class),
                rs.getString(5),
                rs.getString(6),
                rs.getInt(7),
                rs.getInt(8),
                rs.getInt(9),
                rs.getInt(10),
                rs.getInt(11),
                rs.getInt(12),
                rs.getInt(13),
                rs.getInt(14),
                rs.getString(15),
                rs.getString(16),
                rs.getObject(17, LocalDateTime.class),
                rs.getObject(18, LocalDateTime.class),
                rs.getObject(19, LocalDateTime.class));
    }

    private String findOwnEmail(long userId) {
        String email = jdbc.sql("SELECT email FROM app_user WHERE id=:id AND deleted=0")
                .param("id", userId).query(String.class).optional().orElse(null);
        return email == null || email.isBlank() ? null : email.trim();
    }

    private String requireOwnEmail(long userId) {
        String email = findOwnEmail(userId);
        if (email == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "你的账号没有填写邮箱，无法接收统计导出邮件，请先补全邮箱");
        }
        return email;
    }

    private void requireConfigured() {
        if (!mailSender.configured()) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "邮件服务未配置：请在「系统管理 → 邮件模板 → 发信邮箱」添加可用的 SMTP 邮箱，"
                            + "或在服务器 .env 中填写 SMTP_HOST、SMTP_USERNAME 和 SMTP_PASSWORD");
        }
    }

    static void requireGlobal(AuthenticatedUser principal) {
        if (principal.isCampusScoped()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "统计导出汇总全部校区的记录，校区范围的账号不能使用");
        }
    }

    String siteOrigin() {
        String raw = smtp.siteBaseUrl();
        if (raw == null || raw.isBlank()) return null;
        String url = raw.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        int hash = url.indexOf('#');
        if (hash >= 0) url = url.substring(0, hash);
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url.isBlank() ? null : url;
    }

    private static String generateDownloadToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String clip(String value) {
        if (value == null) return null;
        return value.length() > 1000 ? value.substring(0, 1000) : value;
    }

    private record RecordRow(long id, long createdBy, LocalDate from, LocalDate to,
                             String objectPrefix, LocalDateTime expiresAt) {}

    public record Status(boolean configured, String fromAddress, String recipientEmail, boolean siteUrlConfigured) {}

    public record RecordView(long id, String status, LocalDate from, LocalDate to, String createdByName,
                             String recipientEmail, int selectedCount, int withRecordsCount,
                             int withoutRecordsCount, int withoutWorklogCount, int worklogRankedCount,
                             int adoptionRankedCount, int totalConfirmedMinutes, int totalAdoptedPhotos,
                             String subject, String errorMessage, LocalDateTime downloadExpiresAt,
                             LocalDateTime createdAt, LocalDateTime sentAt) {}

    public record DownloadFile(InputStream stream, long size, String fileName, String contentType) {}
}
