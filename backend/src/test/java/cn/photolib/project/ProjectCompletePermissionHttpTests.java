package cn.photolib.project;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 结束选题只看 {@code PROJECT_COMPLETE}，与「向开放的项目上传图片和申报工时」（{@code PROJECT_OPEN_UPLOAD}）互不相干，
 * 也不要求是创建人（线上部长结束别人建的选题一直 403「无权修改该项目」）。走完整过滤器链，
 * 方法级授权和服务层判定一起覆盖。顺带覆盖选题详情、需求详情里的创建人资料。
 */
@SpringBootTest
@Transactional
class ProjectCompletePermissionHttpTests {
    private static final long CREATOR_ID = 9_901L;
    private static final long ACTOR_ID = 9_902L;
    private static final String ACTOR_SUB = "idp-complete-9902";

    private MockMvc mvc;
    @Autowired private WebApplicationContext context;
    @Autowired private ProjectService projectService;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private AuthService authService;
    @MockitoBean private IdpStudentIdDirectory studentIds;

    /** 别人（CREATOR_ID，旧部长角色）建的、进行中的选题。 */
    private ProjectEntity othersProject;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("INSERT INTO campus (id, code, name, enabled) VALUES (9901, 'COMPLETE-NORTH', '北校区测试', TRUE)")
                .update();
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, enabled, must_change_password, phone, email)
                VALUES (:id, 'complete-creator', 'hash', '周创建', 'MINISTER', TRUE, FALSE,
                        '13800009901', 'creator@example.test')
                """).param("id", CREATOR_ID).update();
        jdbc.sql("INSERT INTO user_campus_permission(user_id, campus_id) VALUES (:id, 9901)")
                .param("id", CREATOR_ID).update();
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, enabled, must_change_password, idp_sub)
                VALUES (:id, 'complete-actor', 'hash', '吴操作', 'MINISTER', TRUE, FALSE, :sub)
                """).param("id", ACTOR_ID).param("sub", ACTOR_SUB).update();
        othersProject = projectService.create("别人建的选题", "说明", ProjectStatus.ACTIVE,
                new AuthenticatedUser(CREATOR_ID, "complete-creator", "周创建", UserRole.MINISTER, null, false));
        when(studentIds.lookup(eq(ACTOR_SUB), anyBoolean()))
                .thenReturn(new IdpStudentIdDirectory.StudentIdRecord("S2023901"));
    }

    // ------------------------------------------------------------------ 夹具

    private void signedInWith(PermissionCode... permissions) {
        Set<PermissionCode> granted = permissions.length == 0
                ? EnumSet.noneOf(PermissionCode.class) : EnumSet.of(permissions[0], permissions);
        when(authService.authenticate(anyString())).thenReturn(new AuthService.SessionAuthentication(5_901L,
                new AuthenticatedUser(ACTOR_ID, "complete-actor", "吴操作", UserRole.MINISTER, null, false, 33L,
                        "CUSTOM", "自定义组", DataScope.GLOBAL, granted, Set.of())));
    }

    private static MockHttpServletRequestBuilder signed(MockHttpServletRequestBuilder builder) {
        return builder.header("Authorization", "Bearer token").with(request -> {
            request.setServletPath(request.getRequestURI());
            return request;
        });
    }

    private ResultActions changeStatus(ProjectEntity project, ProjectStatus target) throws Exception {
        int version = projectService.get(project.getId()).getVersion();
        return mvc.perform(signed(post("/api/v1/projects/" + project.getId() + "/status"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"" + target + "\",\"version\":" + version + "}"));
    }

    private ProjectStatus statusOf(ProjectEntity project) {
        return projectService.get(project.getId()).getStatus();
    }

    private ResultActions openUploadTicket(ProjectEntity project) throws Exception {
        return mvc.perform(signed(post("/api/v1/open-project-uploads/projects/" + project.getId() + "/upload-tickets"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"fileName\":\"a.jpg\",\"contentType\":\"image/jpeg\",\"size\":2048,\"sha256\":\"%s\"}"
                        .formatted("c".repeat(64))));
    }

    // ------------------------------------------------------------------ 三种权限组合

    @Test
    void onlyTheOpenUploadPermissionCannotEndAProject() throws Exception {
        signedInWith(PermissionCode.PROJECT_VIEW_ALL, PermissionCode.PROJECT_OPEN_UPLOAD);

        openUploadTicket(othersProject).andExpect(status().isOk());
        changeStatus(othersProject, ProjectStatus.COMPLETED).andExpect(status().isForbidden());

        assertThat(statusOf(othersProject)).isEqualTo(ProjectStatus.ACTIVE);
    }

    @Test
    void onlyTheCompletePermissionEndsSomeoneElsesProject() throws Exception {
        signedInWith(PermissionCode.PROJECT_VIEW_ALL, PermissionCode.PROJECT_COMPLETE);

        changeStatus(othersProject, ProjectStatus.COMPLETED)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"));

        assertThat(statusOf(othersProject)).isEqualTo(ProjectStatus.COMPLETED);
        // 没有开放项目上传权限，上传页的接口照旧 403。
        openUploadTicket(othersProject).andExpect(status().isForbidden());
    }

    @Test
    void bothPermissionsUploadAndEndTheProject() throws Exception {
        signedInWith(PermissionCode.PROJECT_VIEW_ALL, PermissionCode.PROJECT_COMPLETE,
                PermissionCode.PROJECT_OPEN_UPLOAD);

        openUploadTicket(othersProject).andExpect(status().isOk());
        changeStatus(othersProject, ProjectStatus.COMPLETED).andExpect(status().isOk());

        assertThat(statusOf(othersProject)).isEqualTo(ProjectStatus.COMPLETED);
    }

    @Test
    void theCreatorStillEndsTheirOwnProjectWithTheCompletePermission() throws Exception {
        ProjectEntity own = projectService.create("自己建的选题", "说明", ProjectStatus.ACTIVE,
                new AuthenticatedUser(ACTOR_ID, "complete-actor", "吴操作", UserRole.MINISTER, null, false));
        signedInWith(PermissionCode.PROJECT_VIEW, PermissionCode.PROJECT_COMPLETE, PermissionCode.PROJECT_OPEN_UPLOAD);

        changeStatus(own, ProjectStatus.COMPLETED).andExpect(status().isOk());
    }

    // ------------------------------------------------------------------ 边界照旧

    @Test
    void endingStillRespectsProjectVisibility() throws Exception {
        // 只看接到的选题（没有 PROJECT_VIEW_ALL），又没参与过这个选题的需求。
        signedInWith(PermissionCode.PROJECT_VIEW, PermissionCode.PROJECT_COMPLETE);

        changeStatus(othersProject, ProjectStatus.COMPLETED).andExpect(status().isForbidden());
        assertThat(statusOf(othersProject)).isEqualTo(ProjectStatus.ACTIVE);
    }

    @Test
    void cancellingSomeoneElsesProjectStillNeedsTheCreatorOrAnAdmin() throws Exception {
        signedInWith(PermissionCode.PROJECT_VIEW_ALL, PermissionCode.PROJECT_CREATE, PermissionCode.PROJECT_COMPLETE);

        changeStatus(othersProject, ProjectStatus.CANCELLED)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权修改该项目"));
        assertThat(statusOf(othersProject)).isEqualTo(ProjectStatus.ACTIVE);
    }

    // ------------------------------------------------------------------ 创建人资料

    @Test
    void theProjectDetailShowsTheCreatorsFullProfileToEveryViewer() throws Exception {
        signedInWith(PermissionCode.PROJECT_VIEW_ALL);
        String groupName = jdbc.sql("SELECT name FROM permission_group WHERE code='MINISTER'")
                .query(String.class).single();

        mvc.perform(signed(get("/api/v1/projects/" + othersProject.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.createdBy").value(String.valueOf(CREATOR_ID)))
                .andExpect(jsonPath("$.data.creator.displayName").value("周创建"))
                .andExpect(jsonPath("$.data.creator.username").value("complete-creator"))
                .andExpect(jsonPath("$.data.creator.permissionGroupName").value(groupName))
                .andExpect(jsonPath("$.data.creator.campusNames[0]").value("北校区测试"))
                .andExpect(jsonPath("$.data.creator.deleted").value(false))
                // 没有任何通讯录权限也能看到联系方式。
                .andExpect(jsonPath("$.data.creator.phone").value("13800009901"))
                .andExpect(jsonPath("$.data.creator.email").value("creator@example.test"));
    }

    @Test
    void theRequestDetailShowsItsOwnCreator() throws Exception {
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES (9901, :projectId, '创建人测试需求', 9901, 1, DATEADD('DAY', 1, CURRENT_TIMESTAMP),
                        'PUBLISHED', :creator)
                """).param("projectId", othersProject.getId()).param("creator", CREATOR_ID).update();
        signedInWith(PermissionCode.REQUEST_VIEW, PermissionCode.PROJECT_VIEW_ALL);

        mvc.perform(signed(get("/api/v1/requests/9901")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.creator.id").value(String.valueOf(CREATOR_ID)))
                .andExpect(jsonPath("$.data.creator.displayName").value("周创建"))
                .andExpect(jsonPath("$.data.creator.phone").value("13800009901"))
                .andExpect(jsonPath("$.data.creator.email").value("creator@example.test"));
    }

    @Test
    void aDeletedCreatorIsReportedAsDeleted() throws Exception {
        jdbc.sql("UPDATE app_user SET deleted=TRUE WHERE id=:id").param("id", CREATOR_ID).update();
        signedInWith(PermissionCode.PROJECT_VIEW_ALL);

        mvc.perform(signed(get("/api/v1/projects/" + othersProject.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.creator.deleted").value(true))
                .andExpect(jsonPath("$.data.creator.displayName").doesNotExist());
    }
}
