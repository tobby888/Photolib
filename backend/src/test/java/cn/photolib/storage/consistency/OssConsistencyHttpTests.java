package cn.photolib.storage.consistency;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * OSS 文件核对的接口走完整过滤器链：只有系统管理员能用；手动发起时「增量 / 强制」被原样交给服务；
 * 设置修改持久化并进审计；核对记录按结论分页。
 *
 * <p>核对服务在这里是 mock：真实服务在后台线程上跑，看不到测试事务里的数据。核对本身的行为
 * （缓存命中、冷却、过期、重启）由 {@link OssConsistencyCheckServiceTests} 直接验证。</p>
 */
@SpringBootTest
@Transactional
class OssConsistencyHttpTests {
    private static final long ADMIN_ID = 93_301L;
    private static final long MINISTER_ID = 93_302L;

    private MockMvc mvc;

    @Autowired private WebApplicationContext context;
    @Autowired private JdbcClient jdbc;
    @Autowired private OssObjectCheckStore store;
    @MockitoBean private AuthService authService;
    @MockitoBean private OssConsistencyCheckService checks;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password)
                VALUES (:adminId, 'oss-http-admin', 'hash', '核对管理员', 'ADMIN', NULL, TRUE, FALSE),
                       (:ministerId, 'oss-http-minister', 'hash', '部长', 'MINISTER', NULL, TRUE, FALSE)
                """).param("adminId", ADMIN_ID).param("ministerId", MINISTER_ID).update();
        when(authService.authenticate("admin")).thenReturn(new AuthService.SessionAuthentication(1L,
                new AuthenticatedUser(ADMIN_ID, "oss-http-admin", "核对管理员", UserRole.ADMIN, null, false)));
        when(authService.authenticate("minister")).thenReturn(new AuthService.SessionAuthentication(2L,
                new AuthenticatedUser(MINISTER_ID, "oss-http-minister", "部长", UserRole.MINISTER, null, false)));
        when(checks.start(any(), anyLong())).thenAnswer(invocation -> runView(invocation.getArgument(0)));
    }

    @Test
    void onlyAdministratorsCanUseTheConsistencyCheck() throws Exception {
        mvc.perform(anonymous(get("/api/v1/oss-consistency"))).andExpect(status().isUnauthorized());
        mvc.perform(as("minister", get("/api/v1/oss-consistency"))).andExpect(status().isForbidden());
        mvc.perform(as("minister", get("/api/v1/oss-consistency/records"))).andExpect(status().isForbidden());
        mvc.perform(as("minister", post("/api/v1/oss-consistency/runs")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"force\":true}")))
                .andExpect(status().isForbidden());
        mvc.perform(as("minister", put("/api/v1/oss-consistency/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cacheTtlMinutes\":120,\"recheckIntervalMinutes\":60}")))
                .andExpect(status().isForbidden());
        verify(checks, never()).start(any(), anyLong());
    }

    @Test
    void manualTriggerPassesTheModeAndOperatorAndIsAudited() throws Exception {
        mvc.perform(as("admin", post("/api/v1/oss-consistency/runs")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"force\":true}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("FORCE"))
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
        verify(checks).start(OssConsistencyCheckService.Mode.FORCE, ADMIN_ID);

        // 不带请求体、或 force=false：增量核对。
        mvc.perform(as("admin", post("/api/v1/oss-consistency/runs")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("INCREMENTAL"));
        mvc.perform(as("admin", post("/api/v1/oss-consistency/runs")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"force\":false}")))
                .andExpect(status().isOk());
        verify(checks, org.mockito.Mockito.times(2)).start(OssConsistencyCheckService.Mode.INCREMENTAL, ADMIN_ID);

        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM audit_log
                WHERE resource_type='OSS-CONSISTENCY' AND operator_id=:operator AND action='POST'
                """).param("operator", ADMIN_ID).query(Long.class).single()).isEqualTo(3);
    }

    @Test
    void aSecondTriggerWhileRunningIsAConflict() throws Exception {
        when(checks.start(any(), anyLong())).thenThrow(
                new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已有一次 OSS 核对正在进行，请等它结束"));

        mvc.perform(as("admin", post("/api/v1/oss-consistency/runs")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("已有一次 OSS 核对正在进行，请等它结束"));
    }

    @Test
    void settingsArePersistedValidatedAndAudited() throws Exception {
        mvc.perform(as("admin", put("/api/v1/oss-consistency/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cacheTtlMinutes\":2880,\"recheckIntervalMinutes\":90}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cacheTtlMinutes").value(2880))
                .andExpect(jsonPath("$.data.recheckIntervalMinutes").value(90))
                .andExpect(jsonPath("$.data.updatedBy").value(ADMIN_ID));
        assertThat(jdbc.sql("SELECT cache_ttl_minutes FROM oss_consistency_setting WHERE id=1")
                .query(Integer.class).single()).isEqualTo(2880);

        String[] invalid = {
                "{\"cacheTtlMinutes\":30,\"recheckIntervalMinutes\":0}",
                "{\"cacheTtlMinutes\":120,\"recheckIntervalMinutes\":121}",
                "{\"cacheTtlMinutes\":120}",
                "{\"cacheTtlMinutes\":999999,\"recheckIntervalMinutes\":0}",
        };
        for (String body : invalid) {
            mvc.perform(as("admin", put("/api/v1/oss-consistency/settings")
                            .contentType(MediaType.APPLICATION_JSON).content(body)))
                    .andExpect(status().isBadRequest());
        }
        assertThat(jdbc.sql("SELECT recheck_interval_minutes FROM oss_consistency_setting WHERE id=1")
                .query(Integer.class).single()).isEqualTo(90);

        List<String> details = jdbc.sql("""
                SELECT detail_json FROM audit_log
                WHERE resource_type='OSS-CONSISTENCY' AND operator_id=:operator AND action='PUT'
                ORDER BY id
                """).param("operator", ADMIN_ID).query(String.class).list();
        assertThat(details).hasSize(5);
        assertThat(details.getFirst()).contains("cacheTtlMinutes").contains("2880");
    }

    @Test
    void recordsArePagedByResult() throws Exception {
        jdbc.sql("UPDATE photo SET deleted=1 WHERE deleted=0").update();
        jdbc.sql("DELETE FROM oss_object_check").update();
        insertPhoto(93_311L, "photos/oss-http/a.jpg");
        insertPhoto(93_312L, "photos/oss-http/b.jpg");
        store.record(93_311L, "photos/oss-http/a.jpg", OssCheckResult.MISSING, null, null);
        store.record(93_312L, "photos/oss-http/b.jpg", OssCheckResult.EXISTS, 123L, null);

        mvc.perform(as("admin", get("/api/v1/oss-consistency/records")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].photoId").value(93_311))
                .andExpect(jsonPath("$.data.items[0].result").value("MISSING"))
                .andExpect(jsonPath("$.data.items[0].title").value("核对接口"))
                .andExpect(jsonPath("$.data.items[0].checkedAt").isNotEmpty());
        mvc.perform(as("admin", get("/api/v1/oss-consistency/records").param("result", "all")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2));
        mvc.perform(as("admin", get("/api/v1/oss-consistency/records").param("result", "nope")))
                .andExpect(status().isBadRequest());
        mvc.perform(as("admin", get("/api/v1/oss-consistency/records").param("pageSize", "101")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void unknownRunIsNotFound() throws Exception {
        when(checks.run(404L)).thenReturn(java.util.Optional.empty());
        mvc.perform(as("admin", get("/api/v1/oss-consistency/runs/404"))).andExpect(status().isNotFound());
    }

    private void insertPhoto(long id, String objectKey) {
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     taken_at, size, content_type, object_key, sha256, status, version, deleted)
                VALUES
                    (:id, '核对接口', 'test', '测试拍摄者', :uploaderId, CURRENT_TIMESTAMP,
                     1000, 'image/jpeg', :objectKey, :sha256, 'AVAILABLE', 1, false)
                """)
                .param("id", id)
                .param("uploaderId", ADMIN_ID)
                .param("objectKey", objectKey)
                .param("sha256", "d".repeat(64))
                .update();
    }

    private static OssConsistencyCheckService.RunView runView(OssConsistencyCheckService.Mode mode) {
        LocalDateTime now = LocalDateTime.of(2026, 12, 4, 10, 0);
        return new OssConsistencyCheckService.RunView(1L, mode, OssConsistencyCheckService.Status.RUNNING,
                0, 0, 0, 0, 0, 0, 0, null, ADMIN_ID, "核对管理员", now, now, null);
    }

    private static MockHttpServletRequestBuilder anonymous(MockHttpServletRequestBuilder builder) {
        return builder.with(request -> {
            request.setServletPath(request.getRequestURI());
            return request;
        });
    }

    private static MockHttpServletRequestBuilder as(String token, MockHttpServletRequestBuilder builder) {
        return anonymous(builder.header("Authorization", "Bearer " + token));
    }
}
