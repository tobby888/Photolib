package cn.photolib.doc.file;

import cn.photolib.auth.AuthService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.TokenSupport;
import cn.photolib.doc.model.DocVisibility;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.storage.consistency.MutableClock;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;

import static cn.photolib.permission.PermissionCode.FILE_MANAGE;
import static cn.photolib.permission.PermissionCode.FILE_UPLOAD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@Transactional
class DocFileShareHttpTests {
    private static final String API = "/api/v1/";
    private static final String PUBLIC = API + "public/doc-file-shares/";
    private static final String PREVIEWS = API + "public/doc-files/previews/";
    private static final String SESSION = "X-File-Session";
    private static final String PASSWORD = "{\"password\":\"not-public\"}";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired private WebApplicationContext context;
    @Autowired private DocFileService files;
    @Autowired private DocFileMapper mapper;
    @Autowired private JdbcClient jdbc;
    @Autowired private MutableClock clock;
    @MockitoBean private AuthService auth;
    private MockMvc mvc;
    private AuthenticatedUser owner;
    private DocFileService.FileView file;
    private String shares;

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean @Primary
        MutableClock fileShareClock() {
            return new MutableClock(LocalDateTime.of(2026, 12, 20, 20, 0));
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        for (long id : List.of(9981L, 9982L, 9983L, 9984L)) insertAccount(id);
        owner = account("owner", 9981L, 2L, FILE_UPLOAD);
        account("other", 9982L, 2L, FILE_UPLOAD);
        account("manager", 9982L, 2L, FILE_MANAGE);
        account("both", 9982L, 2L, FILE_MANAGE, FILE_UPLOAD);
        account("named", 9983L, null);
        account("group", 9984L, 3L);
        file = upload("课件.PDF");
        shares = API + "doc-files/" + file.id() + "/shares";
    }

    @Test
    void creationRequiresUploadAndControlOfThisFileAndAtLeastOneValidGate() throws Exception {
        String body = "{\"memberVisibility\":\"MEMBERS\"}";
        mvc.perform(json(shares, body)).andExpect(status().isUnauthorized());
        for (String user : List.of("other", "manager", "named")) {
            mvc.perform(json(shares, body).header("Authorization", "Bearer " + user)).andExpect(status().isForbidden());
        }
        mvc.perform(json(shares, body).header("Authorization", "Bearer both")).andExpect(status().isOk());
        for (String invalid : List.of("{}", "{\"memberVisibility\":\"PUBLIC\"}", "{\"password\":\"   \"}",
                "{\"memberVisibility\":\"RESTRICTED\"}", "{\"memberVisibility\":\"RESTRICTED\",\"userIds\":[99]}")) {
            mvc.perform(json(shares, invalid).header("Authorization", "Bearer owner")).andExpect(status().isBadRequest());
        }
        mvc.perform(get(shares).header("Authorization", "Bearer other")).andExpect(status().isForbidden());
        mvc.perform(get(shares).header("Authorization", "Bearer owner")).andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void membersOrPasswordGrantAccessIndependentlyAndDoNotOpenLibraryDownloads() throws Exception {
        JsonNode share = create("""
                {"memberVisibility":"RESTRICTED","groupIds":[3],"userIds":[9983],
                 "password":"not-public","allowDownload":false}
                """);
        String path = PUBLIC + share.path("token").asString();
        mvc.perform(get(shares).header("Authorization", "Bearer owner"))
                .andExpect(jsonPath("$.data[0].readerGroupIds[0]").value(3))
                .andExpect(jsonPath("$.data[0].readerUserIds[0]").value(9983))
                .andExpect(jsonPath("$.data[0].passwordHash").doesNotExist());
        mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.data.file").doesNotExist())
                .andExpect(jsonPath("$.data.readerUserIds").doesNotExist())
                .andExpect(jsonPath("$.data.hasPassword").value(true));
        for (String user : List.of("owner", "other", "manager")) {
            mvc.perform(get(path).header("Authorization", "Bearer " + user))
                    .andExpect(jsonPath("$.data.file").doesNotExist());
            mvc.perform(post(path + "/preview").header("Authorization", "Bearer " + user))
                    .andExpect(status().isForbidden());
        }
        for (String user : List.of("group", "named")) {
            mvc.perform(get(path).header("Authorization", "Bearer " + user))
                    .andExpect(jsonPath("$.data.byMember").value(true))
                    .andExpect(jsonPath("$.data.file.fileName").value("课件.PDF"))
                    .andExpect(jsonPath("$.data.file.publicId").doesNotExist());
            mvc.perform(post(path + "/preview").header("Authorization", "Bearer " + user)).andExpect(status().isOk());
            mvc.perform(post(path + "/download").header("Authorization", "Bearer " + user)).andExpect(status().isForbidden());
            mvc.perform(post(API + "public/doc-files/" + file.publicId() + "/download")
                    .header("Authorization", "Bearer " + user)).andExpect(status().isForbidden());
        }
        mvc.perform(json(path + "/session", "{\"password\":\"wrong-password\"}")).andExpect(status().isForbidden());
        String session = ok(json(path + "/session", PASSWORD)).path("token").asString();
        mvc.perform(get(path).header(SESSION, session).header("Authorization", "Bearer other"))
                .andExpect(jsonPath("$.data.file.allowDownload").value(false));
        mvc.perform(post(path + "/download").header(SESSION, session)).andExpect(status().isForbidden());
        String ticket = ok(post(path + "/preview").header(SESSION, session)).path("token").asString();
        mvc.perform(get(PREVIEWS + ticket)).andExpect(status().isOk()).andExpect(content().contentType("application/pdf"));
        mvc.perform(get(PREVIEWS + session)).andExpect(status().isNotFound());
        mvc.perform(post(path + "/preview").header(SESSION, ticket)).andExpect(status().isForbidden());
        String revoke = shares + "/" + share.path("id").asLong();
        mvc.perform(delete(revoke).header("Authorization", "Bearer other")).andExpect(status().isForbidden());
        mvc.perform(delete(revoke).header("Authorization", "Bearer owner")).andExpect(status().isOk());
        mvc.perform(get(PREVIEWS + ticket)).andExpect(status().isNotFound());
        mvc.perform(get(path).header(SESSION, session)).andExpect(status().isNotFound());
        assertThat(mapper.selectById(file.id()).getDownloadCount()).isZero();
    }

    @Test
    void selectingAllCurrentAccountsCanExceedTheManualPickerLimitWithoutOpeningAccessToOthers() throws Exception {
        List<Long> ids = LongStream.range(10000, 10501).boxed().toList();
        ids.forEach(this::insertAccount);
        account("last", ids.getLast(), null);
        JsonNode share = create(JSON.writeValueAsString(Map.of("memberVisibility", "RESTRICTED", "userIds", ids)));
        assertThat(share.path("readerUserIds").size()).isEqualTo(ids.size());
        String path = PUBLIC + share.path("token").asString();
        mvc.perform(get(path).header("Authorization", "Bearer last")).andExpect(jsonPath("$.data.byMember").value(true));
        mvc.perform(get(path).header("Authorization", "Bearer other")).andExpect(jsonPath("$.data.file").doesNotExist());
        String edit = shares + "/" + share.path("id").asLong();
        jdbc.sql("UPDATE app_user SET enabled=FALSE WHERE id=:id").param("id", ids.getFirst()).update();
        String stale = JSON.writeValueAsString(Map.of("version", 1, "memberVisibility", "RESTRICTED", "userIds", ids));
        mvc.perform(putShare(edit, stale, "owner")).andExpect(status().isBadRequest());
        List<Long> active = new ArrayList<>(ids.subList(1, ids.size()));
        active.add(9982L);
        JsonNode updated = ok(putShare(edit, JSON.writeValueAsString(Map.of(
                "version", 1, "memberVisibility", "RESTRICTED", "userIds", active)), "owner"));
        assertThat(updated.path("readerUserIds").size()).isEqualTo(active.size());
        mvc.perform(get(path).header("Authorization", "Bearer other")).andExpect(jsonPath("$.data.byMember").value(true));
    }

    @Test
    void anExcludedAccountCannotUseItsGroupButCanStillEnterThePassword() throws Exception {
        String body = """
                {"memberVisibility":"RESTRICTED","groupIds":[2],"userIds":[9983],
                 "excludedUserIds":[9982],"password":"not-public","allowDownload":true}
                """;
        JsonNode share = create(body);
        String path = PUBLIC + share.path("token").asString();
        mvc.perform(get(shares).header("Authorization", "Bearer owner"))
                .andExpect(jsonPath("$.data[0].excludedUserIds[0]").value(9982));
        for (String user : List.of("owner", "named")) {
            mvc.perform(get(path).header("Authorization", "Bearer " + user))
                    .andExpect(jsonPath("$.data.byMember").value(true))
                    .andExpect(jsonPath("$.data.excludedUserIds").doesNotExist());
        }
        mvc.perform(get(path).header("Authorization", "Bearer other"))
                .andExpect(jsonPath("$.data.file").doesNotExist());
        for (String action : List.of("/preview", "/download")) {
            mvc.perform(post(path + action).header("Authorization", "Bearer other")).andExpect(status().isForbidden());
        }
        String session = ok(json(path + "/session", PASSWORD)).path("token").asString();
        mvc.perform(post(path + "/preview").header("Authorization", "Bearer other").header(SESSION, session))
                .andExpect(status().isOk());
        mvc.perform(delete(shares + "/" + share.path("id").asLong()).header("Authorization", "Bearer owner"))
                .andExpect(status().isOk());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM resource_access_grant WHERE resource_type='FILE_SHARE' AND resource_id=:id")
                .param("id", share.path("id").asLong()).query(Long.class).single()).isZero();
        for (String invalid : List.of(body.replace("9982", "9983"), body.replace("9982", "999999"),
                body.replace("RESTRICTED", "MEMBERS"))) {
            mvc.perform(json(shares, invalid).header("Authorization", "Bearer owner")).andExpect(status().isBadRequest());
        }
    }

    @Test
    void passwordProofIsHashedBoundToOneLinkAndExpiresInTwoHours() throws Exception {
        String path = PUBLIC + create(PASSWORD).path("token").asString();
        String other = PUBLIC + create(PASSWORD).path("token").asString();
        mvc.perform(post(path + "/preview").header("Authorization", "Bearer owner")).andExpect(status().isForbidden());
        long before = clock.millis();
        JsonNode session = ok(json(path + "/session", PASSWORD));
        long ttl = Duration.ofHours(2).toMillis();
        assertThat(session.path("expiresAtMs").asLong()).isBetween(before + ttl, clock.millis() + ttl);
        String token = session.path("token").asString();
        assertThat(jdbc.sql("SELECT token_hash FROM doc_file_ticket WHERE file_id=:file")
                .param("file", file.id()).query(String.class).single()).isEqualTo(TokenSupport.hash(token));
        assertThat(jdbc.sql("SELECT password_hash FROM doc_file_share WHERE file_id=:file")
                .param("file", file.id()).query(String.class).list()).doesNotContain("not-public");
        mvc.perform(post(other + "/preview").header(SESSION, token)).andExpect(status().isForbidden());
        mvc.perform(post(path + "/preview").header(SESSION, token)).andExpect(status().isOk());
        jdbc.sql("UPDATE doc_file_ticket SET expires_at_ms=:now WHERE file_id=:file")
                .param("now", clock.millis()).param("file", file.id()).update();
        mvc.perform(post(path + "/preview").header(SESSION, token)).andExpect(status().isForbidden());
        mvc.perform(get(path).header(SESSION, token)).andExpect(jsonPath("$.data.file").doesNotExist());
    }

    @Test
    void expiryClosesBothAccessPathsAndPreviouslyIssuedStreamsAtTheExactDeadline() throws Exception {
        LocalDateTime end = clock.localNow().plusSeconds(45);
        long deadline = clock.millis() + 45_000;
        JsonNode share = create("""
                {"memberVisibility":"MEMBERS","password":"not-public","allowDownload":true,"expiresAt":"%s"}
                """.formatted(end));
        String path = PUBLIC + share.path("token").asString();
        assertThat(share.path("expired").asBoolean()).isFalse();
        assertThat(share.path("expiresAt").asString()).isEqualTo(end.toString());
        JsonNode proof = ok(json(path + "/session", PASSWORD));
        assertThat(proof.path("expiresAtMs").asLong()).isEqualTo(deadline);
        String session = proof.path("token").asString();
        JsonNode preview = ok(post(path + "/preview").header("Authorization", "Bearer named"));
        assertThat(preview.path("expiresAtMs").asLong()).isEqualTo(deadline);
        String stream = PREVIEWS + preview.path("token").asString();
        String download = ok(post(path + "/download").header(SESSION, session)).path("downloadUrl").asString();
        clock.advance(Duration.ofMillis(44_999));
        mvc.perform(get(stream)).andExpect(status().isOk());
        mvc.perform(get(download)).andExpect(status().isOk());
        clock.advance(Duration.ofMillis(1));
        mvc.perform(get(path).header(SESSION, session)).andExpect(status().isNotFound());
        mvc.perform(json(path + "/session", PASSWORD)).andExpect(status().isNotFound());
        for (String action : List.of("/preview", "/download")) {
            mvc.perform(post(path + action).header(SESSION, session)).andExpect(status().isNotFound());
            mvc.perform(post(path + action).header("Authorization", "Bearer named")).andExpect(status().isNotFound());
        }
        for (String url : List.of(stream, download)) {
            mvc.perform(get(url).header("Range", "bytes=2-5")).andExpect(status().isNotFound());
            mvc.perform(head(url)).andExpect(status().isNotFound());
        }
        mvc.perform(get(shares).header("Authorization", "Bearer owner"))
                .andExpect(jsonPath("$.data[0].expired").value(true));
        JsonNode reopened = ok(putShare(shares + "/" + share.path("id").asLong(),
                "{\"version\":1,\"memberVisibility\":\"MEMBERS\",\"expiresAt\":null}", "owner"));
        assertThat(reopened.path("token")).isEqualTo(share.path("token"));
        assertThat(reopened.path("expiresAt").isNull()).isTrue();
        mvc.perform(post(path + "/preview").header("Authorization", "Bearer named")).andExpect(status().isOk());
        mvc.perform(get(stream)).andExpect(status().isNotFound());
    }

    @Test
    void customExpiryCanShortenAndRenewAnExistingPermanentLinkWithoutRevivingOldProofs() throws Exception {
        JsonNode share = create(PASSWORD);
        String edit = shares + "/" + share.path("id").asLong();
        String path = PUBLIC + share.path("token").asString();
        String session = ok(json(path + "/session", PASSWORD)).path("token").asString();
        for (LocalDateTime invalid : List.of(clock.localNow().minusDays(1), clock.localNow())) {
            String body = "{\"password\":\"not-public\",\"expiresAt\":\"" + invalid + "\",\"version\":1}";
            mvc.perform(json(shares, body).header("Authorization", "Bearer owner")).andExpect(status().isBadRequest());
            mvc.perform(putShare(edit, body, "owner")).andExpect(status().isBadRequest());
        }
        JsonNode changed = ok(putShare(edit, "{\"version\":1,\"expiresAt\":\"" + clock.localNow().plusMinutes(1) + "\"}", "owner"));
        assertThat(changed.path("token")).isEqualTo(share.path("token"));
        JsonNode ticket = ok(post(path + "/preview").header(SESSION, session));
        assertThat(ticket.path("expiresAtMs").asLong()).isEqualTo(clock.millis() + 60_000);
        clock.advance(Duration.ofMinutes(1));
        mvc.perform(get(path).header(SESSION, session)).andExpect(status().isNotFound());
        JsonNode renewed = ok(putShare(edit, "{\"version\":2,\"expiresAt\":\"" + clock.localNow().plusDays(1) + "\"}", "owner"));
        assertThat(renewed.path("token")).isEqualTo(share.path("token"));
        mvc.perform(post(path + "/preview").header(SESSION, session)).andExpect(status().isForbidden());
        assertThat(ok(json(path + "/session", PASSWORD)).path("expiresAtMs").asLong())
                .isEqualTo(clock.millis() + Duration.ofHours(2).toMillis());
    }

    @Test
    void editKeepsTheUrlAndReplacesGrantsAndOutstandingFileTicketsForOnlyThisLink() throws Exception {
        JsonNode share = create("""
                {"memberVisibility":"MEMBERS","allowDownload":true,"password":"not-public"}
                """);
        String edit = shares + "/" + share.path("id").asLong();
        String path = PUBLIC + share.path("token").asString();
        String other = PUBLIC + create("{\"memberVisibility\":\"MEMBERS\"}").path("token").asString();
        String otherTicket = ok(post(other + "/preview").header("Authorization", "Bearer group")).path("token").asString();
        String session = ok(json(path + "/session", PASSWORD)).path("token").asString();
        String ticket = ok(post(path + "/preview").header("Authorization", "Bearer group")).path("token").asString();
        String download = ok(post(path + "/download").header(SESSION, session)).path("downloadUrl").asString();
        mvc.perform(get(download).header("Range", "bytes=1-3")).andExpect(status().isPartialContent())
                .andExpect(content().contentType("application/octet-stream"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment;")))
                .andExpect(content().string("123"));
        mvc.perform(get(PREVIEWS + download.substring(download.lastIndexOf('/') + 1))).andExpect(status().isNotFound());
        String body = """
                {"version":1,"memberVisibility":"RESTRICTED","userIds":[9983],"groupIds":[2],
                 "excludedUserIds":[9982],"allowDownload":false}
                """;
        JsonNode updated = ok(putShare(edit, body, "owner"));
        assertThat(updated.path("token")).isEqualTo(share.path("token"));
        assertThat(updated.path("createdAt")).isEqualTo(share.path("createdAt"));
        assertThat(updated.path("version").asInt()).isEqualTo(2);
        assertThat(updated.path("hasPassword").asBoolean()).isTrue();
        mvc.perform(get(PREVIEWS + ticket)).andExpect(status().isNotFound());
        mvc.perform(get(download)).andExpect(status().isNotFound());
        mvc.perform(get(PREVIEWS + otherTicket)).andExpect(status().isOk());
        for (String removed : List.of("group", "other")) {
            mvc.perform(post(path + "/preview").header("Authorization", "Bearer " + removed)).andExpect(status().isForbidden());
        }
        for (String allowed : List.of("owner", "named")) {
            mvc.perform(post(path + "/preview").header("Authorization", "Bearer " + allowed)).andExpect(status().isOk());
            mvc.perform(post(path + "/download").header("Authorization", "Bearer " + allowed)).andExpect(status().isForbidden());
        }
        mvc.perform(post(path + "/preview").header(SESSION, session)).andExpect(status().isOk());
        mvc.perform(post(path + "/download").header(SESSION, session)).andExpect(status().isForbidden());
        mvc.perform(putShare(edit, body, "owner")).andExpect(status().isConflict());
        mvc.perform(get(shares).header("Authorization", "Bearer owner"))
                .andExpect(jsonPath("$.data[1].excludedUserIds[0]").value(9982))
                .andExpect(jsonPath("$.data[1].version").value(2));
    }

    @Test
    void changingAndRemovingPasswordsInvalidatesProofsAndCannotRemoveTheLastGate() throws Exception {
        JsonNode share = create(PASSWORD);
        String edit = shares + "/" + share.path("id").asLong();
        String path = PUBLIC + share.path("token").asString();
        String old = ok(json(path + "/session", PASSWORD)).path("token").asString();
        for (String invalid : List.of("{\"version\":1,\"removePassword\":true}",
                "{\"version\":1,\"password\":\"new-secret\",\"removePassword\":true}",
                "{\"version\":1,\"password\":\"bad\"}", "{\"version\":1,\"memberVisibility\":\"PUBLIC\"}",
                "{\"version\":1,\"memberVisibility\":\"RESTRICTED\"}", "{\"memberVisibility\":\"MEMBERS\"}")) {
            mvc.perform(putShare(edit, invalid, "owner")).andExpect(status().isBadRequest());
        }
        mvc.perform(post(path + "/preview").header(SESSION, old)).andExpect(status().isOk());
        String change = "{\"version\":1,\"password\":\"replacement\",\"allowDownload\":true}";
        mvc.perform(putShare(edit, change, "both")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.data.password").doesNotExist());
        mvc.perform(json(path + "/session", PASSWORD)).andExpect(status().isForbidden());
        mvc.perform(post(path + "/preview").header(SESSION, old)).andExpect(status().isForbidden());
        String session = ok(json(path + "/session", "{\"password\":\"replacement\"}")).path("token").asString();
        String download = ok(post(path + "/download").header(SESSION, session)).path("downloadUrl").asString();
        mvc.perform(get(download)).andExpect(status().isOk()).andExpect(content().string("0123456789"));
        ok(putShare(edit, "{\"version\":2,\"memberVisibility\":\"MEMBERS\",\"removePassword\":true}", "owner"));
        mvc.perform(get(download)).andExpect(status().isNotFound());
        mvc.perform(get(path).header(SESSION, session)).andExpect(jsonPath("$.data.file").doesNotExist())
                .andExpect(jsonPath("$.data.hasPassword").value(false));
        mvc.perform(post(path + "/preview").header("Authorization", "Bearer group")).andExpect(status().isOk());
        ok(putShare(edit, "{\"version\":3,\"password\":\"new-password\"}", "owner"));
        mvc.perform(post(path + "/preview").header(SESSION, session)).andExpect(status().isForbidden());
        mvc.perform(post(path + "/preview").header("Authorization", "Bearer group")).andExpect(status().isForbidden());
        mvc.perform(json(path + "/session", "{\"password\":\"new-password\"}")).andExpect(status().isOk());
    }

    @Test
    void editingRequiresUploadAndManagementOfTheMatchingFile() throws Exception {
        String id = "/" + create(PASSWORD).path("id").asLong();
        String body = "{\"version\":1,\"memberVisibility\":\"MEMBERS\"}";
        for (String user : List.of("manager", "other", "group")) {
            mvc.perform(putShare(shares + id, body, user)).andExpect(status().isForbidden());
        }
        String wrongFile = API + "doc-files/" + upload("another.pdf").id() + "/shares";
        mvc.perform(putShare(wrongFile + id, body, "owner")).andExpect(status().isNotFound());
        mvc.perform(delete(shares + id).header("Authorization", "Bearer owner")).andExpect(status().isOk());
        mvc.perform(putShare(shares + id, body, "owner")).andExpect(status().isNotFound());
    }

    @Test
    void unpreviewableFilesAlwaysAllowDownloadButOnlyAfterAuthorization() throws Exception {
        file = upload("说明.html");
        shares = API + "doc-files/" + file.id() + "/shares";
        JsonNode share = create("{\"password\":\"not-public\",\"allowDownload\":false}");
        assertThat(share.path("allowDownload").asBoolean()).isTrue();
        mvc.perform(putShare(shares + "/" + share.path("id").asLong(), "{\"version\":1,\"allowDownload\":false}", "owner"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.allowDownload").value(true));
        String path = PUBLIC + share.path("token").asString();
        mvc.perform(post(path + "/download")).andExpect(status().isForbidden());
        String session = ok(json(path + "/session", PASSWORD)).path("token").asString();
        mvc.perform(post(path + "/preview").header(SESSION, session)).andExpect(status().isUnsupportedMediaType());
        mvc.perform(post(path + "/download").header(SESSION, session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.downloadUrl").isNotEmpty());
        assertThat(mapper.selectById(file.id()).getDownloadCount()).isEqualTo(1);
        files.delete(file.id(), file.version(), owner);
        mvc.perform(post(path + "/download").header(SESSION, session)).andExpect(status().isNotFound());
        mvc.perform(json(path + "/session", PASSWORD)).andExpect(status().isNotFound());
    }

    @Test
    void allMembersCanReadButAnonymousCannotAndDeletedFilesStopStreaming() throws Exception {
        String path = PUBLIC + create("{\"memberVisibility\":\"MEMBERS\",\"allowDownload\":true}").path("token").asString();
        mvc.perform(post(path + "/preview")).andExpect(status().isForbidden());
        mvc.perform(post(path + "/download").header("Authorization", "Bearer named")).andExpect(status().isOk());
        String ticket = ok(post(path + "/preview").header("Authorization", "Bearer named")).path("token").asString();
        files.delete(file.id(), file.version(), owner);
        mvc.perform(get(PREVIEWS + ticket)).andExpect(status().isNotFound());
    }

    @Test
    void libraryPreviewUsesOriginalAudienceAndFixedMimeTypesAndSupportsSeeking() throws Exception {
        for (var media : Map.of("视频.Mp4", "video/mp4", "音频.mp3", "audio/mpeg", "资料.pdf", "application/pdf").entrySet()) {
            var uploaded = upload(media.getKey());
            String preview = API + "public/doc-files/" + uploaded.publicId() + "/preview";
            mvc.perform(post(preview)).andExpect(status().isForbidden());
            String ticket = ok(post(preview).header("Authorization", "Bearer owner")).path("token").asString();
            String stream = PREVIEWS + ticket;
            mvc.perform(head(stream)).andExpect(status().isOk()).andExpect(header().longValue("Content-Length", 10));
            mvc.perform(get(stream)).andExpect(status().isOk()).andExpect(content().contentType(media.getValue()))
                    .andExpect(header().string("Content-Disposition", "inline"))
                    .andExpect(header().string("X-Frame-Options",
                            media.getValue().equals("application/pdf") ? "SAMEORIGIN" : "DENY"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(content().string("0123456789"));
            mvc.perform(get(stream).header("Range", "bytes=2-5")).andExpect(status().isPartialContent())
                    .andExpect(header().string("Content-Range", "bytes 2-5/10")).andExpect(content().string("2345"));
            mvc.perform(get(stream).header("Range", "bytes=-3")).andExpect(status().isPartialContent())
                    .andExpect(content().string("789"));
            mvc.perform(get(stream).header("Range", "bytes=10-")).andExpect(status().isRequestedRangeNotSatisfiable())
                    .andExpect(header().string("Content-Range", "bytes */10"));
            assertThat(mapper.selectById(uploaded.id()).getDownloadCount()).isZero();
        }
    }

    private void insertAccount(long id) {
        jdbc.sql("""
                INSERT INTO app_user(id, username, password_hash, display_name, role, enabled, must_change_password)
                VALUES (:id, :name, 'hash', :name, 'MINISTER', TRUE, FALSE)
                """).param("id", id).param("name", "share-" + id).update();
    }

    private AuthenticatedUser account(String token, long id, Long group, PermissionCode... permissions) {
        var user = new AuthenticatedUser(id, token, token, UserRole.MINISTER, null, false, group, token, token,
                group == null ? DataScope.NONE : DataScope.GLOBAL, Set.of(permissions), Set.of());
        when(auth.authenticate(token)).thenReturn(new AuthService.SessionAuthentication(id, user));
        return user;
    }

    private DocFileService.FileView upload(String name) throws Exception {
        return files.upload(new MockMultipartFile("file", name, "text/html", "0123456789".getBytes()),
                null, null, DocVisibility.RESTRICTED, Set.of(), Set.of(owner.id()), owner);
    }

    private JsonNode create(String body) throws Exception {
        return ok(json(shares, body).header("Authorization", "Bearer owner"));
    }

    private MockHttpServletRequestBuilder json(String path, String body) {
        return post(path).contentType("application/json").content(body);
    }

    private MockHttpServletRequestBuilder putShare(String path, String body, String user) {
        return put(path).contentType("application/json").content(body).header("Authorization", "Bearer " + user);
    }

    private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
        byte[] result = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return JSON.readTree(result).path("data");
    }
}
