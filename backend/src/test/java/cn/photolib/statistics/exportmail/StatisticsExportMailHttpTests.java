package cn.photolib.statistics.exportmail;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.mail.MailSender;
import cn.photolib.mail.OutgoingMail;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.net.URI;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@Transactional
class StatisticsExportMailHttpTests {
    private static final long ADMIN_ID = 9_851L;
    private static final long MINISTER_ID = 9_852L;
    private static final long STATS_ONLY_ID = 9_853L;

    private MockMvc mvc;

    @Autowired private WebApplicationContext context;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private AuthService authService;
    @MockitoBean private MailSender mailSender;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        when(mailSender.configured()).thenReturn(true);
        when(mailSender.fromAddress()).thenReturn("noreply@photolib.test");

        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password, email)
                VALUES (:a, 'sem-http-admin', 'hash', '导出接口管理员', 'ADMIN', NULL, TRUE, FALSE, 'a-sem@example.cn'),
                       (:m, 'sem-http-minister', 'hash', '导出接口部长', 'MINISTER', NULL, TRUE, FALSE, 'm-sem@example.cn'),
                       (:u, 'sem-http-member', 'hash', '导出接口统计员', 'MINISTER', NULL, TRUE, FALSE, 'u-sem@example.cn')
                """).param("a", ADMIN_ID).param("m", MINISTER_ID).param("u", STATS_ONLY_ID).update();

        when(authService.authenticate("admin")).thenReturn(new AuthService.SessionAuthentication(1L,
                new AuthenticatedUser(ADMIN_ID, "sem-http-admin", "导出接口管理员", UserRole.ADMIN, null, false)));
        when(authService.authenticate("minister")).thenReturn(new AuthService.SessionAuthentication(2L,
                new AuthenticatedUser(MINISTER_ID, "sem-http-minister", "导出接口部长", UserRole.MINISTER, null, false,
                        2L, "MINISTER", "部长", DataScope.GLOBAL,
                        Set.of(PermissionCode.STATISTICS_DOWNLOAD, PermissionCode.STATISTICS_EXPORT_MAIL_SEND), Set.of())));
        when(authService.authenticate("statsOnly")).thenReturn(new AuthService.SessionAuthentication(3L,
                new AuthenticatedUser(STATS_ONLY_ID, "sem-http-member", "导出接口统计员", UserRole.MINISTER, null, false,
                        13L, "STATS_ONLY", "只看统计", DataScope.GLOBAL,
                        Set.of(PermissionCode.STATISTICS_DOWNLOAD), Set.of())));
    }

    @Test
    void enforcesExportMailPermissionAndAdminTemplateBoundary() throws Exception {
        mvc.perform(as("statsOnly", get("/api/v1/statistics-export-mails/status")))
                .andExpect(status().isForbidden());
        mvc.perform(as("statsOnly", get("/api/v1/statistics-export-mails/candidates")
                        .param("from", "2026-10-01").param("to", "2026-10-31")))
                .andExpect(status().isForbidden());
        mvc.perform(as("statsOnly", post("/api/v1/statistics-export-mails/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"from\":\"2026-10-01\",\"to\":\"2026-10-31\",\"userIds\":[" + MINISTER_ID + "]}")))
                .andExpect(status().isForbidden());

        mvc.perform(as("minister", get("/api/v1/statistics-export-mails/status")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.recipientEmail").value("m-sem@example.cn"))
                .andExpect(jsonPath("$.data.downloadTtlMinutes").value(1440));
        mvc.perform(as("minister", get("/api/v1/statistics-export-mails/settings")))
                .andExpect(status().isForbidden());
        mvc.perform(as("minister", put("/api/v1/statistics-export-mails/settings")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"downloadTtlMinutes\":720}")))
                .andExpect(status().isForbidden());
        mvc.perform(as("admin", get("/api/v1/statistics-export-mails/settings")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadTtlMinutes").value(1440))
                .andExpect(jsonPath("$.data.minTtlMinutes").value(5));
        mvc.perform(as("admin", put("/api/v1/statistics-export-mails/settings")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"downloadTtlMinutes\":720}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadTtlMinutes").value(720));
        mvc.perform(as("minister", get("/api/v1/statistics-export-mails/candidates")
                        .param("from", "2026-10-01").param("to", "2026-10-31")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.candidates").isArray())
                .andExpect(jsonPath("$.data.permissions").isArray());

        // 部长可以预览默认模板，但不能预览自定义模板或读取/编辑模板接口
        String defaultPreview = "{\"from\":\"2026-10-01\",\"to\":\"2026-10-31\",\"userIds\":[" + MINISTER_ID + "]}";
        mvc.perform(as("minister", post("/api/v1/statistics-export-mails/preview")
                        .contentType(MediaType.APPLICATION_JSON).content(defaultPreview)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.html").value(containsString("数据统计导出报告")));

        String customPreview = "{\"from\":\"2026-10-01\",\"to\":\"2026-10-31\",\"userIds\":[" + MINISTER_ID + "],"
                + "\"subject\":\"s\",\"html\":\"<p>{{selectedCount}}</p>\"}";
        mvc.perform(as("minister", post("/api/v1/statistics-export-mails/preview")
                        .contentType(MediaType.APPLICATION_JSON).content(customPreview)))
                .andExpect(status().isForbidden());
        mvc.perform(as("minister", get("/api/v1/statistics-export-mails/template")))
                .andExpect(status().isForbidden());

        // 管理员可以预览自定义模板和读取模板配置
        mvc.perform(as("admin", post("/api/v1/statistics-export-mails/preview")
                        .contentType(MediaType.APPLICATION_JSON).content(customPreview)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.html").value(containsString("<p>1</p>")));
        mvc.perform(as("admin", get("/api/v1/statistics-export-mails/template")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.defaultHtml").value(containsString("{{worklogRankingTable}}")))
                .andExpect(jsonPath("$.data.variables.withoutWorklogSection").exists());
    }

    @Test
    void sendsSignedStorageLinksInEmailThatDownloadExcelDirectly() throws Exception {
        String body = "{\"from\":\"2026-10-01\",\"to\":\"2026-10-31\",\"userIds\":[" + MINISTER_ID + "," + STATS_ONLY_ID + "]}";
        mvc.perform(as("minister", post("/api/v1/statistics-export-mails/send")
                        .contentType(MediaType.APPLICATION_JSON).content(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.recipientEmail").value("m-sem@example.cn"))
                .andExpect(jsonPath("$.data.selectedCount").value(2))
                .andExpect(jsonPath("$.data.downloadTtlMinutes").value(1440));

        ArgumentCaptor<OutgoingMail> captor = ArgumentCaptor.forClass(OutgoingMail.class);
        verify(mailSender).send(captor.capture());
        Matcher matcher = Pattern.compile("https?://[^\\s\"<>]+/api/v1/local-storage/objects/[A-Za-z0-9_-]+")
                .matcher(captor.getValue().plainText());
        assertThat(matcher.find()).isTrue();
        String path = URI.create(matcher.group()).getPath();

        // 邮件里的签名直链（生产启用 CDN 时为 CDN 鉴权链接）无需登录即可下载 Excel
        mvc.perform(get(path))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("spreadsheetml.sheet")))
                .andExpect(header().string("Content-Disposition", containsString("attachment")));
    }

    private MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder builder) {
        return builder.header("Authorization", "Bearer " + token);
    }
}
