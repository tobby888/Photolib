package cn.photolib.storage.consistency;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 迁移学号修正走完整过滤器链：只有管理员能用；只列出 {@code legacy-photo} 开头的图片（带缩略图地址）；
 * 手填学号时保留原姓名，从通讯录选人时学号和姓名都换成通讯录里的；被引记录跟着改；写操作进审计。
 */
@SpringBootTest
@Transactional
class LegacyStudentIdHttpTests {
    private static final long ADMIN_ID = 94_401L;
    private static final long MINISTER_ID = 94_402L;
    private static final long PROJECT_ID = 94_410L;
    private static final long CAMPUS_ID = 94_420L;
    private static final long CONTACT_ID = 94_421L;
    private static final long DISABLED_CONTACT_ID = 94_422L;
    private static final long LEGACY_A1 = 94_431L;
    private static final long LEGACY_A2 = 94_432L;
    private static final long LEGACY_B = 94_433L;
    private static final long NORMAL = 94_434L;

    private MockMvc mvc;

    @Autowired private WebApplicationContext context;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private AuthService authService;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        // 共享的测试库里可能有别的用例留下的占位学号图片：先藏起来，计数才准。
        jdbc.sql("UPDATE photo SET deleted=1 WHERE deleted=0 AND photographer_student_id LIKE 'legacy-photo%'").update();
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password)
                VALUES (:adminId, 'legacy-http-admin', 'hash', '学号管理员', 'ADMIN', NULL, TRUE, FALSE),
                       (:ministerId, 'legacy-http-minister', 'hash', '部长', 'MINISTER', NULL, TRUE, FALSE)
                """).param("adminId", ADMIN_ID).param("ministerId", MINISTER_ID).update();
        jdbc.sql("INSERT INTO project(id, title, status, created_by) VALUES (:id, '迁移选题', 'ACTIVE', :u)")
                .param("id", PROJECT_ID).param("u", ADMIN_ID).update();
        jdbc.sql("INSERT INTO campus(id, code, name) VALUES (:id, 'LEGACY-HTTP', '迁移校区')")
                .param("id", CAMPUS_ID).update();
        jdbc.sql("""
                INSERT INTO campus_member (id, campus_id, student_id, name, enabled, version, deleted)
                VALUES (:contact, :campus, '20260001', '张三', true, 1, false),
                       (:disabled, :campus, '20260002', '李四', false, 1, false)
                """).param("contact", CONTACT_ID).param("disabled", DISABLED_CONTACT_ID)
                .param("campus", CAMPUS_ID).update();
        insertPhoto(LEGACY_A1, "旧图一", "legacy-photo-11", "旧作者");
        insertPhoto(LEGACY_A2, "旧图二", "legacy-photo-12", "旧作者");
        insertPhoto(LEGACY_B, "另一张旧图", "legacy-photo-13", "别的作者");
        insertPhoto(NORMAL, "正常图片", "20250001", "旧作者");
        jdbc.sql("""
                INSERT INTO adoption(project_id, photo_id, photographer_student_id, photographer_name,
                                     adopted_by, adopted_at)
                VALUES (:project, :photo, 'legacy-photo-11', '旧作者', :by, CURRENT_TIMESTAMP)
                """).param("project", PROJECT_ID).param("photo", LEGACY_A1).param("by", ADMIN_ID).update();
        when(authService.authenticate("admin")).thenReturn(new AuthService.SessionAuthentication(1L,
                new AuthenticatedUser(ADMIN_ID, "legacy-http-admin", "学号管理员", UserRole.ADMIN, null, false)));
        when(authService.authenticate("minister")).thenReturn(new AuthService.SessionAuthentication(2L,
                new AuthenticatedUser(MINISTER_ID, "legacy-http-minister", "部长", UserRole.MINISTER, null, false)));
    }

    @Test
    void onlyAdministratorsCanUseIt() throws Exception {
        String base = "/api/v1/oss-consistency/legacy-student-ids";
        mvc.perform(anonymous(get(base))).andExpect(status().isUnauthorized());
        mvc.perform(as("minister", get(base))).andExpect(status().isForbidden());
        mvc.perform(as("minister", get(base + "/summary"))).andExpect(status().isForbidden());
        mvc.perform(as("minister", get(base + "/ids"))).andExpect(status().isForbidden());
        mvc.perform(as("minister", post(base + "/reassign").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoIds\":[" + LEGACY_A1 + "],\"studentId\":\"20260009\"}")))
                .andExpect(status().isForbidden());
        assertThat(studentIdOf(LEGACY_A1)).isEqualTo("legacy-photo-11");
    }

    @Test
    void listsOnlyLegacyPhotosWithThumbnailsAndFilters() throws Exception {
        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids/summary")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.photoCount").value(3))
                .andExpect(jsonPath("$.data.photographerCount").value(2))
                .andExpect(jsonPath("$.data.adoptionCount").value(1))
                .andExpect(jsonPath("$.data.photographers[0].name").value("旧作者"))
                .andExpect(jsonPath("$.data.photographers[0].count").value(2));

        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(3))
                // 按姓名再按 id 排：「别的作者」在「旧作者」前面。
                .andExpect(jsonPath("$.data.items[0].id").value(LEGACY_B))
                .andExpect(jsonPath("$.data.items[1].id").value(LEGACY_A1))
                .andExpect(jsonPath("$.data.items[1].photographerStudentId").value("legacy-photo-11"))
                .andExpect(jsonPath("$.data.items[1].thumbnailUrl").isNotEmpty())
                .andExpect(jsonPath("$.data.items[1].projectTitle").value("迁移选题"))
                .andExpect(jsonPath("$.data.items[1].uploaderName").value("学号管理员"))
                .andExpect(jsonPath("$.data.items[1].adoptionCount").value(1));

        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids").param("keyword", "另一张")))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(LEGACY_B));
        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids").param("keyword", "photo-12")))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(LEGACY_A2));
        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids")
                        .param("keyword", String.valueOf(LEGACY_A1))))
                .andExpect(jsonPath("$.data.total").value(1));
        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids")
                        .param("photographerName", "旧作者")))
                .andExpect(jsonPath("$.data.total").value(2));
        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids/ids")
                        .param("photographerName", "旧作者")))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0]").value(LEGACY_A1));
        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids").param("pageSize", "101")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void manualStudentIdKeepsTheNameUpdatesAdoptionsAndIsAudited() throws Exception {
        mvc.perform(as("admin", post("/api/v1/oss-consistency/legacy-student-ids/reassign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoIds\":[" + LEGACY_A1 + "," + LEGACY_B + "],\"studentId\":\" 20260009 \"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.photoCount").value(2))
                .andExpect(jsonPath("$.data.changedCount").value(2))
                .andExpect(jsonPath("$.data.adoptionsUpdated").value(1))
                .andExpect(jsonPath("$.data.studentId").value("20260009"))
                .andExpect(jsonPath("$.data.source").value("MANUAL"))
                .andExpect(jsonPath("$.data.previous").doesNotExist());

        assertThat(photographerOf(LEGACY_A1)).isEqualTo(Map.of("sid", "20260009", "name", "旧作者"));
        assertThat(photographerOf(LEGACY_B)).isEqualTo(Map.of("sid", "20260009", "name", "别的作者"));
        assertThat(studentIdOf(LEGACY_A2)).isEqualTo("legacy-photo-12");
        assertThat(jdbc.sql("SELECT photographer_student_id FROM adoption WHERE photo_id=:id")
                .param("id", LEGACY_A1).query(String.class).single()).isEqualTo("20260009");

        String detail = jdbc.sql("""
                SELECT detail_json FROM audit_log
                WHERE resource_type='OSS-CONSISTENCY' AND operator_id=:operator AND action='POST'
                """).param("operator", ADMIN_ID).query(String.class).single();
        assertThat(detail).contains("legacy-photo-11").contains("legacy-photo-13").contains("MANUAL");

        // 已经改过的图片再提交一次：冲突，不覆盖。
        mvc.perform(as("admin", post("/api/v1/oss-consistency/legacy-student-ids/reassign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoIds\":[" + LEGACY_A1 + "],\"studentId\":\"20269999\"}")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("不是 legacy-photo 占位学号")));
        assertThat(studentIdOf(LEGACY_A1)).isEqualTo("20260009");
    }

    @Test
    void manualNameOverridesTheNameForEveryPhoto() throws Exception {
        mvc.perform(as("admin", post("/api/v1/oss-consistency/legacy-student-ids/reassign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoIds\":[" + LEGACY_A2 + "," + LEGACY_B + "],"
                                + "\"studentId\":\"20260010\",\"photographerName\":\"王五\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changedCount").value(2));
        assertThat(photographerOf(LEGACY_A2)).isEqualTo(Map.of("sid", "20260010", "name", "王五"));
        assertThat(photographerOf(LEGACY_B)).isEqualTo(Map.of("sid", "20260010", "name", "王五"));
    }

    @Test
    void choosingAContactUsesItsStudentIdAndName() throws Exception {
        mvc.perform(as("admin", post("/api/v1/oss-consistency/legacy-student-ids/reassign")
                        .contentType(MediaType.APPLICATION_JSON)
                        // 选了通讯录成员时手填的学号被忽略。
                        .content("{\"photoIds\":[" + LEGACY_A1 + "," + LEGACY_A2 + "],\"contactId\":" + CONTACT_ID
                                + ",\"studentId\":\"ignored\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.studentId").value("20260001"))
                .andExpect(jsonPath("$.data.photographerName").value("张三"))
                .andExpect(jsonPath("$.data.source").value("CONTACT"));
        assertThat(photographerOf(LEGACY_A1)).isEqualTo(Map.of("sid", "20260001", "name", "张三"));
        assertThat(photographerOf(LEGACY_A2)).isEqualTo(Map.of("sid", "20260001", "name", "张三"));
        assertThat(jdbc.sql("SELECT photographer_name FROM adoption WHERE photo_id=:id")
                .param("id", LEGACY_A1).query(String.class).single()).isEqualTo("张三");

        mvc.perform(as("admin", get("/api/v1/oss-consistency/legacy-student-ids/summary")))
                .andExpect(jsonPath("$.data.photoCount").value(1));
    }

    @Test
    void invalidRequestsChangeNothing() throws Exception {
        List<String> badRequests = List.of(
                "{\"photoIds\":[" + LEGACY_A1 + "],\"studentId\":\"   \"}",
                "{\"photoIds\":[" + LEGACY_A1 + "]}",
                "{\"photoIds\":[" + LEGACY_A1 + "],\"studentId\":\"legacy-photo-99\"}",
                "{\"photoIds\":[" + LEGACY_A1 + "],\"studentId\":\"Legacy-Photo-99\"}",
                "{\"photoIds\":[" + LEGACY_A1 + "],\"studentId\":\"" + "9".repeat(65) + "\"}",
                "{\"photoIds\":[],\"studentId\":\"20260009\"}",
                "{\"photoIds\":[" + LEGACY_A1 + "],\"contactId\":" + DISABLED_CONTACT_ID + "}");
        for (String body : badRequests) {
            mvc.perform(as("admin", post("/api/v1/oss-consistency/legacy-student-ids/reassign")
                            .contentType(MediaType.APPLICATION_JSON).content(body)))
                    .andExpect(status().isBadRequest());
        }
        // 混进一张本来就不是占位学号的图片：整批拒绝。
        mvc.perform(as("admin", post("/api/v1/oss-consistency/legacy-student-ids/reassign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoIds\":[" + LEGACY_A1 + "," + NORMAL + "],\"studentId\":\"20260009\"}")))
                .andExpect(status().isConflict());
        mvc.perform(as("admin", post("/api/v1/oss-consistency/legacy-student-ids/reassign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoIds\":[999999999],\"studentId\":\"20260009\"}")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(startsWith("图片不存在")));
        assertThat(studentIdOf(LEGACY_A1)).isEqualTo("legacy-photo-11");
        assertThat(studentIdOf(NORMAL)).isEqualTo("20250001");
    }

    private String studentIdOf(long photoId) {
        return jdbc.sql("SELECT photographer_student_id FROM photo WHERE id=:id")
                .param("id", photoId).query(String.class).single();
    }

    private Map<String, String> photographerOf(long photoId) {
        return jdbc.sql("SELECT photographer_student_id, photographer_name FROM photo WHERE id=:id")
                .param("id", photoId)
                .query((rs, n) -> Map.of("sid", rs.getString(1), "name", rs.getString(2))).single();
    }

    private void insertPhoto(long id, String title, String studentId, String name) {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name, uploaded_by,
                     taken_at, tags_json, size, content_type, object_key, thumbnail_object_key, sha256, status,
                     version, deleted)
                VALUES
                    (:id, :project, :title, :sid, :name, :uploader, :takenAt, '[]', 1000, 'image/jpeg',
                     :objectKey, :thumbKey, :sha256, 'AVAILABLE', 1, false)
                """)
                .param("id", id).param("project", PROJECT_ID).param("title", title).param("sid", studentId)
                .param("name", name).param("uploader", ADMIN_ID)
                .param("takenAt", LocalDateTime.of(2019, 5, 1, 8, 0))
                .param("objectKey", "photos/legacy-http/" + id + ".jpg")
                .param("thumbKey", "thumbnails/legacy-http/" + id + ".jpg")
                .param("sha256", String.format("%064x", id))
                .update();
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
