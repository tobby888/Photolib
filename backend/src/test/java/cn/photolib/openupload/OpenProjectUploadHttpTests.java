package cn.photolib.openupload;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.project.ProjectService;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 开放项目上传走完整过滤器链：接口挂着 {@code PROJECT_OPEN_UPLOAD}，请求体里塞进来的「拍摄者」字段
 * 不起作用——拍摄者永远是登录的本人。
 */
@SpringBootTest
@Transactional
class OpenProjectUploadHttpTests {
    private static final long MEMBER_ID = 9_801L;
    private static final String MEMBER_SUB = "idp-http-9801";

    private MockMvc mvc;

    @Autowired private WebApplicationContext context;
    @Autowired private ProjectService projectService;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private AuthService authService;
    @MockitoBean private IdpStudentIdDirectory studentIds;

    private ProjectEntity project;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, enabled, must_change_password, idp_sub)
                VALUES (:id, 'open-http-member', 'hash', '孙本人', 'MINISTER', TRUE, FALSE, :sub)
                """).param("id", MEMBER_ID).param("sub", MEMBER_SUB).update();
        project = projectService.create("HTTP 开放选题", "说明", ProjectStatus.ACTIVE,
                new AuthenticatedUser(MEMBER_ID, "open-http-member", "孙本人", UserRole.MINISTER, null, false));
        when(studentIds.lookup(eq(MEMBER_SUB), anyBoolean()))
                .thenReturn(new IdpStudentIdDirectory.StudentIdRecord("S2023100"));
    }

    private void signedInWith(Set<PermissionCode> permissions) {
        when(authService.authenticate(anyString())).thenReturn(new AuthService.SessionAuthentication(5_801L,
                new AuthenticatedUser(MEMBER_ID, "open-http-member", "孙本人", UserRole.MINISTER, null, false, 32L,
                        "CUSTOM", "自定义组", DataScope.GLOBAL, permissions, Set.of())));
    }

    private static MockHttpServletRequestBuilder signed(MockHttpServletRequestBuilder builder) {
        return builder.header("Authorization", "Bearer token").with(request -> {
            request.setServletPath(request.getRequestURI());
            return request;
        });
    }

    @Test
    void anAccountWithoutThePermissionIsRefusedByMethodSecurity() throws Exception {
        signedInWith(Set.of(PermissionCode.PROJECT_VIEW, PermissionCode.PHOTO_UPLOAD, PermissionCode.WORKLOG_SUBMIT));

        mvc.perform(signed(get("/api/v1/open-project-uploads/projects"))).andExpect(status().isForbidden());
        mvc.perform(signed(get("/api/v1/open-project-uploads/me"))).andExpect(status().isForbidden());
        mvc.perform(signed(put("/api/v1/open-project-uploads/me/student-id"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"studentId\":\"S1\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(studentIds);
    }

    @Test
    void withThePermissionTheMemberSeesOpenProjectsAndTheirOwnIdentity() throws Exception {
        signedInWith(Set.of(PermissionCode.PROJECT_OPEN_UPLOAD));

        mvc.perform(signed(get("/api/v1/open-project-uploads/me")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.displayName").value("孙本人"))
                .andExpect(jsonPath("$.data.studentId").value("S2023100"))
                .andExpect(jsonPath("$.data.needsStudentId").value(false));
        mvc.perform(signed(get("/api/v1/open-project-uploads/projects")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.title == 'HTTP 开放选题')]").exists());
    }

    @Test
    void aPhotographerSmuggledIntoTheRequestBodyIsIgnored() throws Exception {
        signedInWith(Set.of(PermissionCode.PROJECT_OPEN_UPLOAD));

        String response = mvc.perform(signed(post("/api/v1/open-project-uploads/projects/" + project.getId()
                                + "/upload-tickets"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileName":"a.jpg","contentType":"image/jpeg","size":2048,
                                 "sha256":"%s","photographerName":"冒名","photographerStudentId":"20990001",
                                 "uploadedBy":1}
                                """.formatted("a".repeat(64))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.uploadUrl").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        assertThat(response).doesNotContain("冒名");
        var row = jdbc.sql("""
                        SELECT photographer_name, photographer_student_id, uploaded_by FROM photo
                        WHERE project_id = :project
                        """).param("project", project.getId())
                .query((rs, n) -> new Object[] {rs.getString(1), rs.getString(2), rs.getLong(3)}).single();
        assertThat(row).containsExactly("孙本人", "S2023100", MEMBER_ID);
    }

    @Test
    void publicPhotoFlagIsAcceptedWhileArbitraryPhotographerFieldsStayIgnored() throws Exception {
        signedInWith(Set.of(PermissionCode.PROJECT_OPEN_UPLOAD));

        mvc.perform(signed(post("/api/v1/open-project-uploads/projects/" + project.getId() + "/upload-tickets"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileName":"pub.jpg","contentType":"image/jpeg","size":2048,
                                 "sha256":"%s","publicPhoto":true,"photographerName":"冒名",
                                 "photographerStudentId":"20990001"}
                                """.formatted("b".repeat(64))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.uploadUrl").isNotEmpty());

        var row = jdbc.sql("""
                        SELECT photographer_name, photographer_student_id, uploaded_by FROM photo
                        WHERE project_id = :project AND sha256 = :sha
                        """).param("project", project.getId()).param("sha", "b".repeat(64))
                .query((rs, n) -> new Object[] {rs.getString(1), rs.getString(2), rs.getLong(3)}).single();
        assertThat(row).containsExactly("公共照片", "", MEMBER_ID);

        mvc.perform(signed(get("/api/v1/open-project-uploads/projects/" + project.getId() + "/tags")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publicPhotosOnly").value(false))
                .andExpect(jsonPath("$.data.hasPersonalPhotos").value(false));
    }

    @Test
    void requestValidationMatchesTheUploadLinkEndpoints() throws Exception {
        signedInWith(Set.of(PermissionCode.PROJECT_OPEN_UPLOAD));

        mvc.perform(signed(post("/api/v1/open-project-uploads/projects/" + project.getId() + "/upload-tickets"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"a.jpg\",\"contentType\":\"image/jpeg\",\"size\":1,\"sha256\":\"nothex\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(signed(post("/api/v1/open-project-uploads/projects/" + project.getId() + "/worklogs"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workDate\":\"2999-01-01\",\"shootingMinutes\":60,\"retouchingMinutes\":0}"))
                .andExpect(status().isBadRequest());
        mvc.perform(signed(put("/api/v1/open-project-uploads/me/student-id"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"studentId\":\"\"}"))
                .andExpect(status().isBadRequest());
    }
}
