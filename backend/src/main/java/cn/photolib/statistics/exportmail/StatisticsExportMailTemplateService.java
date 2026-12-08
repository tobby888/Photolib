package cn.photolib.statistics.exportmail;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.mail.MailTemplateStore;
import cn.photolib.mail.MailTemplateStore.Template;
import cn.photolib.mail.MailTemplateStore.View;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class StatisticsExportMailTemplateService {
    public static final String CODE = "STATISTICS_EXPORT";
    static final String DEFAULT_SUBJECT = "【{{siteName}}】统计导出报告（{{periodFrom}} 至 {{periodTo}}）";
    private static final String RESOURCE = "statistics-export-default.html";

    private final MailTemplateStore store;

    public Template current() {
        return store.current(CODE, DEFAULT_SUBJECT, RESOURCE);
    }

    public View view() {
        return new View(current(), DEFAULT_SUBJECT, defaultHtml(), StatisticsExportMailRenderer.VARIABLES);
    }

    @Transactional
    public View save(String subject, String html, int version, AuthenticatedUser user) {
        store.save(CODE, subject, html, version, user);
        return view();
    }

    @Transactional
    public View reset() {
        store.reset(CODE);
        return view();
    }

    String defaultHtml() {
        return store.defaultHtml(RESOURCE);
    }
}
