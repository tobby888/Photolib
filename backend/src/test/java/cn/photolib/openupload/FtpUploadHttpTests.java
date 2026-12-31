package cn.photolib.openupload;

import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.photo.PhotoProcessingService;
import cn.photolib.storage.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "photolib.ftp.token=" + FtpUploadHttpTests.TOKEN)
@Transactional
@RecordApplicationEvents
class FtpUploadHttpTests {
    static final String TOKEN = "test-only-ftp-credential-123456789";
    private static final String API = "/api/v1/ftp";
    @Autowired WebApplicationContext context;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectStorageService storage;
    @Autowired ApplicationEvents events;
    @MockitoBean IdpStudentIdDirectory studentIds;
    MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.sql("INSERT INTO permission_group(id,code,name,data_scope) VALUES (91151,'CAMERA','相机组','GLOBAL')").update();
        jdbc.sql("INSERT INTO permission_group_permission(group_id,permission_code) VALUES (91151,'PROJECT_OPEN_UPLOAD')").update();
        jdbc.sql("""
                INSERT INTO app_user(id,username,password_hash,display_name,role,permission_group_id,enabled,must_change_password,idp_sub)
                VALUES (91151,'ftp-user','unused','摄影师','MINISTER',91151,true,false,'401'),
                       (91152,'ftp-other','unused','其他人','MINISTER',91151,true,false,'402'),
                       (91153,'ftp-disabled','unused','已禁用','MINISTER',91151,false,false,'403'),
                       (91154,'ftp-unprivileged','unused','无权限','MINISTER',null,true,false,'404')
                """).update();
        jdbc.sql("""
                INSERT INTO project(id,title,status,created_by,public_photos_only)
                VALUES (91151,'在拍','ACTIVE',91151,false),(91152,'已结束','COMPLETED',91151,false),
                       (91153,'公共','ACTIVE',91151,true)
                """).update();
        when(studentIds.lookup("401", false)).thenReturn(new IdpStudentIdDirectory.StudentIdRecord("S2023301"));
    }

    private MockHttpServletRequestBuilder signed(MockHttpServletRequestBuilder request, String sub) {
        return request.header("X-PhotoLib-Subject", sub).header("X-PhotoLib-FTP-Token", TOKEN);
    }

    private MockHttpServletRequestBuilder ticket(long project, String filename) {
        return signed(post(API + "/projects/" + project + "/tickets"), "401")
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"fileName":"%s","size":20,"sha256":"%s","publicPhoto":true,"uploadedBy":91152}
                    """.formatted(filename, "a".repeat(64)));
    }

    @Test
    void requiresBothServiceAndEnabledMemberAndKeepsOtherRoutesOutOfScope() throws Exception {
        String projects = API + "/projects";
        mvc.perform(get(projects).header("X-PhotoLib-Subject", "401")).andExpect(status().isUnauthorized());
        mvc.perform(get(projects).header("X-PhotoLib-FTP-Token", "wrong")).andExpect(status().isUnauthorized());
        mvc.perform(signed(get("/api/v1/photos"), "401")).andExpect(status().isUnauthorized());
        for (String subject : new String[]{"ftp-user", "403", "404"}) {
            mvc.perform(signed(get(projects), subject)).andExpect(status().isForbidden());
        }
        mvc.perform(signed(get(projects), "401")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.title == '在拍')]").exists())
                .andExpect(jsonPath("$.data[?(@.title == '已结束')]").isEmpty());
        mvc.perform(ticket(91152, "a.jpg")).andExpect(status().isConflict());
        mvc.perform(ticket(91151, "a.txt")).andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void resumesOnlyOwnTicketAndRechecksProjectOnCompletion() throws Exception {
        mvc.perform(ticket(91151, "DSC001.NEF")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contentType").value(ImageUploadPolicy.RAW))
                .andExpect(jsonPath("$.data.status").value("UPLOADING"));
        long id = jdbc.sql("SELECT id FROM photo WHERE project_id=91151 AND uploaded_by=91151 AND photographer_student_id='S2023301'")
                .query(Long.class).single();
        mvc.perform(ticket(91151, "DSC001.NEF")).andExpect(jsonPath("$.data.photoId").value(id));
        String source = jdbc.sql("SELECT original_object_key FROM photo WHERE id=:id AND object_key LIKE '%.jpg'")
                .param("id", id).query(String.class).single();
        assertThat(source).startsWith("temporary/photos/ftp/").endsWith(".raw");
        String photo = API + "/photos/" + id;
        mvc.perform(signed(get(photo), "402")).andExpect(status().isNotFound());
        jdbc.sql("UPDATE project SET status='COMPLETED' WHERE id=91151").update();
        mvc.perform(signed(post(photo + "/complete"), "401")).andExpect(status().isConflict());
        assertThat(queued(id)).isZero();
        jdbc.sql("UPDATE project SET status='ACTIVE' WHERE id=91151").update();
        storage.put(source, new ByteArrayInputStream(new byte[20]), 20, ImageUploadPolicy.RAW);
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                mvc.perform(signed(post(photo + "/complete"), "401")).andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.id").value(id)).andExpect(jsonPath("$.data.status").value("PROCESSING"));
                assertThat(queued(id)).isOne();
            }
            // 原回包丢失后，重试也可能到达已经领取、尚未处理完成的窗口。
            jdbc.sql("DELETE FROM photo_processing_queue WHERE photo_id=:id").param("id", id).update();
            mvc.perform(signed(post(photo + "/complete"), "401")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("PROCESSING"));
            assertThat(queued(id)).isZero();
            assertThat(events.stream(PhotoProcessingService.PhotoProcessRequested.class))
                    .containsExactly(new PhotoProcessingService.PhotoProcessRequested(id, cn.photolib.photo.ProcessingPriority.BATCH));
            mvc.perform(signed(get(photo), "401")).andExpect(jsonPath("$.data.status").value("PROCESSING"));
            assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_log WHERE resource_type='FTP' AND operator_id=91151")
                    .query(Long.class).single()).isGreaterThan(0L);
        } finally {
            storage.delete(source);
        }
    }

    private int queued(long photoId) {
        return jdbc.sql("SELECT COUNT(*) FROM photo_processing_queue WHERE photo_id=:id")
                .param("id", photoId).query(Integer.class).single();
    }

    @Test
    void publicOnlyProjectUsesPublicPhotographer() throws Exception {
        mvc.perform(ticket(91153, "image.jpg")).andExpect(status().isOk());
        assertThat(jdbc.sql("SELECT photographer_name FROM photo WHERE project_id=91153")
                .query(String.class).single()).isEqualTo(cn.photolib.photo.PublicPhoto.PHOTOGRAPHER_NAME);
    }
}
