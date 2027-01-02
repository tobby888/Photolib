package cn.photolib.photo;

import cn.photolib.audit.AuditBodyCachingFilter;
import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.photo.mapper.EciScheduleMapper;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:eci_admin;MODE=MySQL;DATABASE_TO_LOWER=TRUE")
@DirtiesContext
@Transactional
class EciAdminHttpTests {
    private static final String API = "/api/v1/admin/eci";
    private static final String RELEASE = "{\"instanceId\":\"eci-test-123\"}";
    private MockMvc mvc;
    @Autowired WebApplicationContext context;
    @Autowired AuditBodyCachingFilter bodyCaching;
    @Autowired JdbcClient jdbc;
    @Autowired EciScheduleMapper schedule;
    @MockitoBean AuthService auth;
    @MockitoBean EciScaler scaler;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(bodyCaching).apply(springSecurity()).build();
        jdbc.sql("""
                INSERT INTO app_user (id,username,password_hash,display_name,role,enabled,must_change_password)
                VALUES (95351,'eci-admin','unused','管理员','ADMIN',true,false),
                       (95352,'eci-minister','unused','部长','MINISTER',true,false)
                """).update();
        when(auth.authenticate("admin")).thenReturn(new AuthService.SessionAuthentication(1L,
                new AuthenticatedUser(95351L, "eci-admin", "管理员", UserRole.ADMIN, null, false)));
        when(auth.authenticate("minister")).thenReturn(new AuthService.SessionAuthentication(2L,
                new AuthenticatedUser(95352L, "eci-minister", "部长", UserRole.MINISTER, null, false)));
    }

    @Test
    void onlyAdministratorsCanViewOrChangeScheduling() throws Exception {
        mvc.perform(get(API)).andExpect(status().isUnauthorized());
        mvc.perform(get(API).header("Authorization", "Bearer minister")).andExpect(status().isForbidden());
        for (String path : new String[]{"/pause", "/resume", "/release"}) {
            mvc.perform(post(API + path).header("Authorization", "Bearer minister")
                    .contentType(MediaType.APPLICATION_JSON).content(RELEASE)).andExpect(status().isForbidden());
        }
        verify(scaler, never()).status();
        verify(scaler, never()).pause(anyBoolean());
        verify(scaler, never()).forceRelease(anyString());
    }

    @Test
    void adminReadsStatusAndEachWriteIsAuditedWithTheRequestedInstance() throws Exception {
        when(scaler.status()).thenReturn(new EciScaler.Status(true, false, "RUNNING", 12, "eci-test-123",
                1, 0, null, null, java.time.Instant.EPOCH, null, null, 10485760));
        mvc.perform(get(API).header("Authorization", "Bearer admin")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.instanceId").value("eci-test-123"))
                .andExpect(jsonPath("$.data.lastResult").value("1970-01-01T00:00:00Z"));
        mvc.perform(post(API + "/pause").header("Authorization", "Bearer admin")).andExpect(status().isOk());
        mvc.perform(post(API + "/resume").header("Authorization", "Bearer admin")).andExpect(status().isOk());
        mvc.perform(post(API + "/release").header("Authorization", "Bearer admin")
                .contentType(MediaType.APPLICATION_JSON).content(RELEASE)).andExpect(status().isOk());
        verify(scaler).pause(true);
        verify(scaler).pause(false);
        verify(scaler).forceRelease("eci-test-123");
        assertThat(jdbc.sql("""
                SELECT action_name FROM audit_log WHERE operator_id=95351 AND resource_type='ADMIN'
                AND success=true AND request_id IS NOT NULL ORDER BY id
                """).query(String.class).list())
                .containsExactly("暂停 ECI 调度", "恢复 ECI 调度", "暂停调度并强制释放 ECI");
        assertThat(jdbc.sql("SELECT detail_json FROM audit_log WHERE operator_id=95351 ORDER BY id DESC LIMIT 1")
                .query(String.class).single()).contains("body", "instanceId", "eci-test-123");
    }

    @Test
    void missingInstanceIdCannotReleaseAnything() throws Exception {
        mvc.perform(post(API + "/release").header("Authorization", "Bearer admin")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());
        verify(scaler, never()).forceRelease(any());
    }

    @Test
    void pauseAndPendingDeadlinePersistIndependently() {
        assertThat(schedule.paused()).isFalse();
        assertThat(schedule.pendingUntil()).isZero();
        schedule.setPendingUntil(1_800_000_000_000L);
        schedule.setPaused(true);
        assertThat(schedule.pendingUntil()).isEqualTo(1_800_000_000_000L);
        schedule.setPendingUntil(0);
        assertThat(schedule.paused()).isTrue();
        schedule.setPaused(false);
        assertThat(schedule.paused()).isFalse();
        assertThat(schedule.pendingUntil()).isZero();
    }
}
