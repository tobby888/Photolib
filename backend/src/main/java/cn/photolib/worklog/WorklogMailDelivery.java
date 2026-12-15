package cn.photolib.worklog;

import cn.photolib.admin.BrandSnapshotService;
import cn.photolib.mail.MailRendering;
import cn.photolib.mail.MailSender;
import cn.photolib.mail.OutgoingMail;
import cn.photolib.mail.RemoteMailServiceClient;
import cn.photolib.mail.WorklogMailTemplates;
import cn.photolib.mail.WorklogMailTemplates.Details;
import cn.photolib.mail.WorklogMailTemplates.Kind;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDate;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Slf4j
@Component
class WorklogMailDelivery {
    private final JdbcClient jdbc;
    private final BrandSnapshotService brands;
    private final MailSender sender;
    private final WorklogMailTemplates templates;
    private final Executor executor;
    private final RemoteMailServiceClient remoteMail;

    WorklogMailDelivery(JdbcClient jdbc, BrandSnapshotService brands, MailSender sender, WorklogMailTemplates templates,
                        Executor executor) {
        this(jdbc, brands, sender, templates, executor, null);
    }

    @Autowired
    WorklogMailDelivery(JdbcClient jdbc, BrandSnapshotService brands, MailSender sender, WorklogMailTemplates templates,
                        @Qualifier("applicationTaskExecutor") Executor executor,
                        @Nullable RemoteMailServiceClient remoteMail) {
        this.jdbc = jdbc;
        this.brands = brands;
        this.sender = sender;
        this.templates = templates;
        this.executor = executor;
        this.remoteMail = remoteMail;
    }

    @TransactionalEventListener
    public void enqueue(Event event) {
        try {
            if ((remoteMail != null && remoteMail.enabled()) || sender.configured()) {
                executor.execute(() -> deliver(event));
            }
        } catch (RejectedExecutionException ex) {
            log.warn("工时邮件未入队：worklogId={}, kind={}", event.worklogId(), event.kind());
        }
    }

    void deliver(Event event) {
        try {
            if (event.memberName() == null || event.memberName().isBlank()) return;
            String name = event.memberName().strip();
            var matches = jdbc.sql("""
                    SELECT TRIM(display_name), email FROM app_user
                    WHERE deleted=0 AND enabled=TRUE AND TRIM(display_name)=:name
                    LIMIT 2
                    """).param("name", name).query((rs, row) -> new Recipient(rs.getString(1), rs.getString(2))).list();
            if (matches.size() != 1 || !name.equals(matches.getFirst().name())) return;
            Recipient recipient = matches.getFirst();
            if (recipient.email() == null || recipient.email().isBlank()) return;

            var project = jdbc.sql("SELECT " + WorklogProjectSql.title("w", "p")
                            + " FROM worklog w " + WorklogProjectSql.joins()
                            + " WHERE w.id=:id AND w.deleted=0 AND w.member_name=:name")
                    .param("id", event.worklogId()).param("name", event.memberName())
                    .query((rs, row) -> new ProjectTitle(rs.getString(1))).optional();
            if (project.isEmpty()) return;
            var brand = brands.current();
            var details = new Details(recipient.name(), project.get().value(), event.workDate(), event.shootingMinutes(),
                    event.retouchingMinutes(), event.reason(), event.submitIp(), event.userAgent(), event.reviewerName());
            if (remoteMail != null && remoteMail.enabled()) {
                RemoteMailServiceClient.RemoteStatus st = remoteMail.status();
                if (!st.connected() || !st.configured()) {
                    log.warn("工时邮件跳过发送：worklogId={}, kind={}, reason={}", event.worklogId(), event.kind(),
                            st.error() != null ? st.error() : "PhotolibMail 尚未配置发信服务商");
                    return;
                }
                var vars = templates.variablesMap(event.kind(), details);
                String idemKey = idempotencyKey(event);
                remoteMail.sendTemplate(event.kind().name(), vars, recipient.email().strip(), recipient.name(),
                        brand.title(), idemKey, true);
                return;
            }
            var rendered = templates.render(event.kind(), details, brand, false, null, null, null);
            sender.send(new OutgoingMail(recipient.email().strip(), recipient.name(), brand.title(), rendered.subject(),
                    rendered.html(), rendered.plainText(), MailRendering.images(brand)));
        } catch (RuntimeException ex) {
            log.warn("工时邮件发送失败：worklogId={}, kind={}, error={}", event.worklogId(), event.kind(), ex.getMessage());
        }
    }

    /**
     * 统一邮件服务按这个键去重。键落到审核流水那一行上：同一条工时被再次确认（退回后重交、管理员更正改回已确认）
     * 是新的一次，要再发；只有同一次事件重复投递才算重复。
     */
    static String idempotencyKey(Event event) {
        return "photolib-worklog-" + event.kind().name().toLowerCase(Locale.ROOT) + "-" + event.worklogId()
                + "-r" + event.reviewLogId();
    }

    record Event(Kind kind, Long worklogId, long reviewLogId, String memberName, LocalDate workDate, int shootingMinutes,
                 int retouchingMinutes, String reason, String submitIp, String userAgent, String reviewerName) {}

    private record Recipient(String name, String email) {}

    private record ProjectTitle(String value) {}
}
