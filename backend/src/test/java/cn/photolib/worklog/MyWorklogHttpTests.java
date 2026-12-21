package cn.photolib.worklog;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.Set;

import static cn.photolib.permission.PermissionCode.*;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@Transactional
class MyWorklogHttpTests {
    @Autowired WebApplicationContext context;
    @Autowired JdbcClient jdbc;
    @MockitoBean AuthService authService;
    @MockitoBean IdpStudentIdDirectory studentIds;
    private MockMvc mvc;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("""
                INSERT INTO app_user(id, username, password_hash, display_name, role, enabled, must_change_password)
                VALUES (87101, 'mine-filer', 'hash', '同名', 'CAMPUS_MANAGER', TRUE, FALSE),
                       (87102, 'mine-other', 'hash', '同名', 'CAMPUS_MANAGER', TRUE, FALSE)
                """).update();
        jdbc.sql("UPDATE app_user SET idp_sub='mine-sub' WHERE id=87101").update();
        when(studentIds.lookupForAccess("mine-sub")).thenReturn(new IdpStudentIdDirectory.StudentIdRecord("2025001"));
        jdbc.sql("INSERT INTO campus(id, code, name) VALUES (87103, 'mine-a', '东区'), (87104, 'mine-b', '西区')").update();
        jdbc.sql("""
                INSERT INTO project(id, title, status, created_by)
                VALUES (87105, '毕业季', 'COMPLETED', 87101), (87106, '摄影_展', 'ACTIVE', 87101),
                       (87107, '其他人的选题', 'ACTIVE', 87102)
                """).update();
        jdbc.sql("""
                INSERT INTO photo_request(id, project_id, title, campus_id, deadline, status, created_by)
                VALUES (87108, 87105, '合照', 87103, '2025-06-30', 'ACCEPTED', 87101),
                       (87109, 87105, '舞台', 87104, '2025-06-30', 'ACCEPTED', 87101)
                """).update();
        jdbc.sql("""
                INSERT INTO project_share_link(id, token, project_id, password_hash, created_by, purpose)
                VALUES (87110, 'mine-guest-upload', 87107, 'hash', 87101, 'UPLOAD')
                """).update();
        jdbc.sql("""
                INSERT INTO worklog(id, user_id, request_id, open_project_id, share_link_id, custom_project_title,
                            member_name, member_student_id, work_date, shooting_minutes, retouching_minutes, status, deleted)
                VALUES (87111,87101,87108,NULL,NULL,NULL,'张三','2025001','2025-06-01',60,15,'CONFIRMED',0),
                       (87112,87102,87109,NULL,NULL,'自定义巡展','李四','2025001','2025-06-02',30,0,'REJECTED',0),
                       (87113,87101,NULL,87106,NULL,NULL,'同名','2025001','2025-06-02',20,30,'SUBMITTED',0),
                       (87114,87101,NULL,NULL,NULL,'独立活动','李四','2025001','2025-06-03',0,15,'DRAFT',0),
                       (87115,87101,NULL,NULL,87110,NULL,'同名','2025003','2025-06-02',90,0,'SUBMITTED',0),
                       (87116,87102,NULL,87107,NULL,NULL,'同名','2025003','2025-06-02',90,0,'SUBMITTED',0),
                       (87117,87101,NULL,87107,NULL,NULL,'同名','2025001','2025-06-02',90,0,'SUBMITTED',1),
                       (87118,87101,87108,NULL,NULL,NULL,'同名','20250010','2025-06-02',80,5,'SUBMITTED',0)
                """).update();
        jdbc.sql("""
                UPDATE worklog SET reject_reason='请核对', confirmed_at='2025-06-06 13:00:00', remark='补拍 50%'
                WHERE id IN (87111,87112)
                """).update();
        jdbc.sql("""
                INSERT INTO worklog_review_log(worklog_id, action, created_at, backfilled, shooting_minutes, reason)
                VALUES (87111,'SUBMITTED','2025-06-03 12:00:00',TRUE,80,NULL),
                       (87111,'REJECTED','2025-06-04 10:00:00',FALSE,NULL,'请核对'),
                       (87111,'SUBMITTED','2025-06-05 23:59:59.999999',FALSE,60,NULL),
                       (87111,'CONFIRMED','2025-06-06 13:00:00',FALSE,NULL,NULL),
                       (87112,'SUBMITTED','2025-06-05 00:00:00',TRUE,30,NULL),
                       (87113,'SUBMITTED','2025-06-06 00:00:00',FALSE,20,NULL)
                """).update();
        login("both", DataScope.GLOBAL, WORKLOG_SUBMIT, PROJECT_OPEN_UPLOAD, WORKLOG_CONFIRM, WORKLOG_EXPORT);
        login("open", DataScope.CAMPUS, PROJECT_OPEN_UPLOAD);
        login("campus", DataScope.CAMPUS, PROJECT_OPEN_UPLOAD, WORKLOG_SUBMIT);
        login("filer", DataScope.GLOBAL, WORKLOG_SUBMIT);
        login("review", DataScope.GLOBAL, WORKLOG_CONFIRM);
        login("campusReview", DataScope.CAMPUS, WORKLOG_CONFIRM);
        login("export", DataScope.GLOBAL, WORKLOG_EXPORT, WORKLOG_SUBMIT_ANY);
        login("member", DataScope.GLOBAL);
        login("pending", DataScope.NONE);
    }

    @Test
    void personalRowsMatchOnlyTheSignedInStudentIdRegardlessOfNameOrFiler() throws Exception {
        mvc.perform(mine("both").param("userId", "87102").param("studentId", "2025003")
                        .param("memberStudentId", "20250010")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.studentId").value("2025001"))
                .andExpect(jsonPath("$.data.records.total").value(4))
                .andExpect(jsonPath("$.data.records.items[*].id").value(containsInAnyOrder(87111, 87112, 87113, 87114)))
                .andExpect(jsonPath("$.data.projects[*].title").value(
                        containsInAnyOrder("毕业季", "摄影_展", "独立活动", "自定义巡展")))
                .andExpect(jsonPath("$.data.records.items[3].submittedAt").doesNotExist());
        mvc.perform(mine("review")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(4));
        mvc.perform(mine("export")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/worklogs/mine")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/worklogs").header("Authorization", "Bearer pending")).andExpect(status().isForbidden());
    }

    @Test
    void aRevokedExternalLinkStillMatchesItsStudentNotItsCreator() throws Exception {
        jdbc.sql("UPDATE project_share_link SET created_by=87102, deleted=1 WHERE id=87110").update();
        jdbc.sql("UPDATE worklog SET user_id=87102, member_student_id='AB-002', request_id=87109 WHERE id=87115").update();
        when(studentIds.lookupForAccess("mine-sub")).thenReturn(new IdpStudentIdDirectory.StudentIdRecord(" ａｂ-００２ "));
        for (String role : new String[]{"open", "campus", "filer", "review", "member", "pending"}) {
            mvc.perform(mine(role).param("projectId", "87107")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.records.total").value(1))
                    .andExpect(jsonPath("$.data.records.items[0].id").value(87115))
                    .andExpect(jsonPath("$.data.records.items[0].source").value("SHARE_LINK"))
                    .andExpect(jsonPath("$.data.records.items[0].requestTitle").doesNotExist())
                    .andExpect(jsonPath("$.data.records.items[0].shareLinkId").doesNotExist())
                    .andExpect(jsonPath("$.data.projects.length()").value(1))
                    .andExpect(jsonPath("$.data.projects[0].title").value("其他人的选题"))
                    .andExpect(jsonPath("$.data.totals[0].minutes").value(90));
        }
    }

    @Test
    void availabilityChecksOnlyTheLoggedInMembersRegistrationEvenWithoutAGroup() throws Exception {
        String path = "/api/v1/worklogs/mine/availability";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        for (String role : new String[]{"member", "pending", "review"}) {
            mvc.perform(get(path).header("Authorization", "Bearer " + role))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(true));
        }
        when(studentIds.lookupForAccess("mine-sub")).thenReturn(new IdpStudentIdDirectory.StudentIdRecord(null));
        mvc.perform(get(path).header("Authorization", "Bearer pending").param("studentId", "2025001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(false));
        mvc.perform(mine("pending")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.studentIdProblem").isNotEmpty())
                .andExpect(jsonPath("$.data.records.total").value(0));
    }

    @Test
    void unavailableOrMissingIdentityNeverFallsBackToTheAccount() throws Exception {
        when(studentIds.lookupForAccess("mine-sub"))
                .thenReturn(new IdpStudentIdDirectory.StudentIdRecord(null))
                .thenThrow(new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "不可用"));
        for (int i = 0; i < 3; i++) {
            if (i == 2) jdbc.sql("UPDATE app_user SET idp_sub=NULL WHERE id=87101").update();
            mvc.perform(mine("both").param("studentId", "2025001")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.studentIdProblem").isNotEmpty())
                    .andExpect(jsonPath("$.data.records.total").value(0))
                    .andExpect(jsonPath("$.data.projects").isEmpty())
                    .andExpect(jsonPath("$.data.totals").isEmpty());
        }
        mvc.perform(mine("review").param("scope", "REVIEWED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.studentIdProblem").isNotEmpty())
                .andExpect(jsonPath("$.data.records.total").value(0));
    }

    @Test
    void reviewScopeRequiresConfirmPermissionAndNeverMatchesAnotherActorOrSubmission() throws Exception {
        for (String role : new String[]{"open", "campus", "filer", "export", "member", "pending"}) {
            mvc.perform(mine(role).param("scope", "REVIEWED")).andExpect(status().isForbidden());
        }
        jdbc.sql("UPDATE worklog_review_log SET actor_id=CASE WHEN action='SUBMITTED' THEN 87101 ELSE 87102 END WHERE worklog_id BETWEEN 87111 AND 87113").update();
        mvc.perform(mine("review").param("scope", "REVIEWED").param("actorId", "87102"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records.total").value(0))
                .andExpect(jsonPath("$.data.projects").isEmpty());
    }

    @Test
    void reviewsUseMyHistoricalActionsEvenAfterSomeoneElseApprovesOrTheWorklogIsResubmitted() throws Exception {
        jdbc.sql("UPDATE worklog_review_log SET actor_id=CASE WHEN action='REJECTED' THEN 87101 ELSE 87102 END WHERE worklog_id=87111").update();
        jdbc.sql("""
                INSERT INTO worklog_review_log(worklog_id, action, actor_id, created_at, reason)
                VALUES (87112,'REJECTED',87101,'2025-06-06 13:00:00','请核对'),
                       (87115,'REJECTED',87101,'2025-06-06 23:59:59.999999','重交'),
                       (87115,'SUBMITTED',87102,'2025-06-07 00:00:00',NULL),
                       (87117,'CONFIRMED',87101,'2025-06-08 12:00:00',NULL)
                """).update();
        mvc.perform(mine("review").param("scope", "REVIEWED").param("reviewAction", "REJECTED")
                        .param("dateField", "REVIEWED_AT").param("from", "2025-06-06").param("to", "2025-06-06")
                        .param("status", "SUBMITTED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(1))
                .andExpect(jsonPath("$.data.records.items[0].id").value(87115))
                .andExpect(jsonPath("$.data.records.items[0].source").value("SHARE_LINK"))
                .andExpect(jsonPath("$.data.totals[*].minutes").value(containsInAnyOrder(30, 90)));
        mvc.perform(mine("review").param("scope", "REVIEWED").param("reviewAction", "CONFIRMED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records.total").value(0));
        mvc.perform(mine("campusReview").param("scope", "REVIEWED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(1))
                .andExpect(jsonPath("$.data.projects[*].title").value(containsInAnyOrder("毕业季")))
                .andExpect(jsonPath("$.data.records.items[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.records.items[0].history[1].reviewedByMe").value(true))
                .andExpect(jsonPath("$.data.records.items[0].history[3].reviewedByMe").value(false))
                .andExpect(jsonPath("$.data.records.items[0].history[3].actorId").doesNotExist());
    }

    @Test
    void reviewedRowsCountOnceButEitherActionAndItsOwnTimeCanFindThem() throws Exception {
        jdbc.sql("UPDATE worklog_review_log SET actor_id=87101 WHERE worklog_id=87111").update();
        for (String action : new String[]{"", "CONFIRMED", "REJECTED"}) {
            mvc.perform(mine("both").param("scope", "REVIEWED").param("reviewAction", action))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.records.total").value(1))
                    .andExpect(jsonPath("$.data.totals[0].minutes").value(75))
                    .andExpect(jsonPath("$.data.records.items[0].history[0].reviewedByMe").value(false))
                    .andExpect(jsonPath("$.data.records.items[0].history[1].reviewedByMe").value(true))
                    .andExpect(jsonPath("$.data.records.items[0].history[3].reviewedByMe").value(true));
        }
        mvc.perform(mine("review").param("scope", "REVIEWED").param("to", "2025-06-04"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records.total").value(1));
        mvc.perform(mine("review").param("scope", "REVIEWED").param("to", "2025-06-04")
                        .param("reviewAction", "CONFIRMED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records.total").value(0));
        mvc.perform(mine("filer").param("projectId", "87105")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.items[0].history[1].reviewedByMe").value(false));
    }

    @Test
    void attachingARequestToAnOpenSubmissionNeverRevealsTheRequestToAnOpenOnlyAccount() throws Exception {
        jdbc.sql("UPDATE worklog SET request_id=87109 WHERE id=87113").update();
        mvc.perform(mine("open")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.items[0].projectTitle").value("摄影_展"))
                .andExpect(jsonPath("$.data.records.items[0].requestTitle").doesNotExist())
                .andExpect(jsonPath("$.data.records.items[0].campusName").doesNotExist());
        mvc.perform(mine("open").param("projectId", "87106").param("keyword", "舞台")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(0));
        mvc.perform(mine("filer").param("projectId", "87106")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(1))
                .andExpect(jsonPath("$.data.records.items[0].source").value("OPEN_PROJECT"));
    }

    @Test
    void latestSubmissionDeterminesTimeRangeAndOrderAndDoesNotDoubleCountResubmissions() throws Exception {
        mvc.perform(mine("both").param("from", "2025-06-05").param("to", "2025-06-05")
                        .param("pageSize", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(2))
                .andExpect(jsonPath("$.data.records.totalPages").value(2))
                .andExpect(jsonPath("$.data.records.items[0].id").value(87111))
                .andExpect(jsonPath("$.data.records.items[0].submittedAt").value("2025-06-05T23:59:59.999999"))
                .andExpect(jsonPath("$.data.records.items[0].backfilled").value(false))
                .andExpect(jsonPath("$.data.records.items[0].rejectReason").doesNotExist())
                .andExpect(jsonPath("$.data.records.items[0].history.length()").value(4))
                .andExpect(jsonPath("$.data.records.items[0].history[0].shootingMinutes").value(80))
                .andExpect(jsonPath("$.data.records.items[0].history[1].reason").value("请核对"))
                .andExpect(jsonPath("$.data.records.items[0].history[2].shootingMinutes").value(60))
                .andExpect(jsonPath("$.data.records.items[0].history[3].action").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.totals[*].minutes").value(containsInAnyOrder(75, 30)));
        mvc.perform(mine("both").param("to", "2025-06-05").param("pageSize", "1").param("page", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.items[0].backfilled").value(true))
                .andExpect(jsonPath("$.data.records.items[0].rejectReason").value("请核对"));
        mvc.perform(mine("both").param("to", "2025-06-04")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(0));
    }

    @Test
    void searchProjectStatusAndWorkDateCombineAcrossTheWholeResult() throws Exception {
        mvc.perform(mine("both").param("dateField", "WORK_DATE").param("from", "2025-06-02")
                        .param("to", "2025-06-02").param("status", "REJECTED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records.total").value(1))
                .andExpect(jsonPath("$.data.records.items[0].projectTitle").value("自定义巡展"))
                .andExpect(jsonPath("$.data.totals[*].minutes").value(containsInAnyOrder(30, 50)));
        mvc.perform(mine("both").param("projectId", "87105")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(1))
                .andExpect(jsonPath("$.data.records.items[0].requestTitle").value("合照"));
        mvc.perform(mine("both").param("customProjectTitle", "自定义巡展").param("keyword", " 李四 "))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records.items[0].id").value(87112));
        for (String keyword : new String[]{"毕业", "合照", "张三", "独立", "_"}) {
            mvc.perform(mine("both").param("keyword", keyword)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.records.total").value(1));
        }
        mvc.perform(mine("both").param("keyword", "%")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(2));
        mvc.perform(mine("both").param("keyword", "2025001")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.total").value(4));
        mvc.perform(mine("both").param("from", "2025-07-01").param("to", "2025-06-30"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void tiedSubmissionsUseTheLatestEventAndPaginateByWorklogId() throws Exception {
        jdbc.sql("""
                INSERT INTO worklog_review_log(worklog_id, action, created_at, backfilled)
                VALUES (87112,'SUBMITTED','2025-06-06 00:00:00',TRUE),
                       (87112,'SUBMITTED','2025-06-06 00:00:00',FALSE)
                """).update();
        mvc.perform(mine("both").param("pageSize", "1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.items[0].id").value(87113));
        mvc.perform(mine("both").param("pageSize", "1").param("page", "2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.items[0].id").value(87112))
                .andExpect(jsonPath("$.data.records.items[0].backfilled").value(false));
    }

    @Test
    void invalidFiltersAreClientErrors() throws Exception {
        mvc.perform(mine("both").param("page", "0")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("pageSize", "101")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("keyword", "字".repeat(101))).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("status", "invalid")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("dateField", "invalid")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("from", "invalid")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("scope", "FILED")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("reviewAction", "REJECTED")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("dateField", "REVIEWED_AT")).andExpect(status().isBadRequest());
        mvc.perform(mine("both").param("scope", "REVIEWED").param("reviewAction", "SUBMITTED"))
                .andExpect(status().isBadRequest());
    }

    private void login(String token, DataScope scope, PermissionCode... permissions) {
        var user = new AuthenticatedUser(87101L, "mine-filer", "同名", UserRole.CAMPUS_MANAGER, 87103L,
                false, 9L, "MY_TEST", "测试", scope, Set.of(permissions), Set.of(87103L));
        when(authService.authenticate(token)).thenReturn(new AuthService.SessionAuthentication(1L, user));
    }

    private MockHttpServletRequestBuilder mine(String token) {
        return get("/api/v1/worklogs/mine").header("Authorization", "Bearer " + token).with(request -> {
            request.setServletPath(request.getRequestURI());
            return request;
        });
    }
}
