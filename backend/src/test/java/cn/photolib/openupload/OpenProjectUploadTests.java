package cn.photolib.openupload;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.photo.PhotoProcessingService;
import cn.photolib.photo.PublicPhoto;
import cn.photolib.photo.batch.BatchUploadService;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.project.ProjectService;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.user.model.UserRole;
import cn.photolib.worklog.WorklogService;
import cn.photolib.worklog.model.WorklogEntity;
import cn.photolib.worklog.model.WorklogSource;
import cn.photolib.worklog.model.WorklogStatus;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 开放项目上传（{@link OpenProjectUploadService}）。用例围着它的几条不变量转：只能传自己的、只能报自己的；
 * 学号只来自统一认证中心（这里用 mock 代替），没有时先补录；照片同时进相册和总库；标签规则与上传链接一致；
 * 申报工时先得在这个选题交过图。
 */
@SpringBootTest
@Transactional
@RecordApplicationEvents
class OpenProjectUploadTests {
    private static final long MINISTER_ID = 9_701L;
    private static final long MEMBER_ID = 9_702L;
    private static final long OTHER_ID = 9_703L;
    private static final String MEMBER_SUB = "idp-member-9702";
    private static final String OTHER_SUB = "idp-other-9703";
    private static final String MEMBER_STUDENT_ID = "S2023001";

    @Autowired private OpenProjectUploadService service;
    @Autowired private ProjectService projectService;
    @Autowired private WorklogService worklogService;
    @Autowired private BatchUploadService batchService;
    @Autowired private ObjectStorageService storage;
    @Autowired private PhotoMapper photoMapper;
    @Autowired private JdbcClient jdbc;
    @Autowired private ApplicationEvents events;
    @MockitoBean private IdpStudentIdDirectory studentIds;

    private AuthenticatedUser minister;
    private AuthenticatedUser member;
    private AuthenticatedUser other;
    private ProjectEntity project;

    @BeforeEach
    void setUp() {
        insertUser(MINISTER_ID, "open-minister", "开放部长", "MINISTER", null);
        insertUser(MEMBER_ID, "open-member", "李开放", "MINISTER", MEMBER_SUB);
        insertUser(OTHER_ID, "open-other", "王别人", "MINISTER", OTHER_SUB);
        minister = new AuthenticatedUser(MINISTER_ID, "open-minister", "开放部长", UserRole.MINISTER, null, false);
        member = uploader(MEMBER_ID, "open-member", "李开放");
        other = uploader(OTHER_ID, "open-other", "王别人");
        project = projectService.create("开放选题", "大家都能交图", ProjectStatus.ACTIVE, minister);

        when(studentIds.lookup(eq(MEMBER_SUB), anyBoolean()))
                .thenReturn(new IdpStudentIdDirectory.StudentIdRecord(MEMBER_STUDENT_ID));
        when(studentIds.lookup(eq(OTHER_SUB), anyBoolean()))
                .thenReturn(new IdpStudentIdDirectory.StudentIdRecord("S2023999"));
    }

    // ------------------------------------------------------------------ 夹具

    private void insertUser(long id, String username, String displayName, String role, String sub) {
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password,
                     idp_sub)
                VALUES (:id, :username, 'hash', :displayName, :role, null, TRUE, FALSE, :sub)
                """).param("id", id).param("username", username).param("displayName", displayName)
                .param("role", role).param("sub", sub).update();
    }

    /** 只有「开放项目上传」这一个权限的账号：不能看全部选题，也没有站内上传权限。 */
    private static AuthenticatedUser uploader(long id, String username, String displayName) {
        return new AuthenticatedUser(id, username, displayName, UserRole.MINISTER, null, false, 31L,
                "OPEN_UPLOADER", "开放上传", DataScope.GLOBAL, Set.of(PermissionCode.PROJECT_OPEN_UPLOAD), Set.of());
    }

    private static OpenProjectUploadService.TicketCommand file(String sha) {
        return file(sha, false);
    }

    private static OpenProjectUploadService.TicketCommand file(String sha, boolean publicPhoto) {
        return new OpenProjectUploadService.TicketCommand("field.jpg", "image/jpeg", 2_048L, sha.repeat(64),
                LocalDateTime.of(2026, 12, 1, 9, 30), publicPhoto);
    }

    private void putOriginal(Long photoId) {
        String originalKey = jdbc.sql("SELECT original_object_key FROM photo WHERE id=:id")
                .param("id", photoId).query(String.class).single();
        byte[] bytes = "non-empty-original".getBytes(StandardCharsets.UTF_8);
        storage.put(originalKey, new ByteArrayInputStream(bytes), bytes.length, "image/jpeg");
    }

    /** 签票据、PUT、提交：一张交上去的图（PROCESSING）。 */
    private Long handIn(AuthenticatedUser user, String sha, List<String> tags) {
        OpenProjectUploadService.UploadTicket ticket = service.createTicket(user, project.getId(), file(sha));
        putOriginal(ticket.photoId());
        service.complete(user, ticket.photoId(), new OpenProjectUploadService.CompleteCommand("开幕.jpg", null, tags));
        return ticket.photoId();
    }

    /**
     * 假装压缩管线已经处理完。走 Mapper 而不是 JdbcClient：整个用例在一个事务里，MyBatis 的会话缓存
     * 只在经它自己的写操作后失效，直接 UPDATE 之后 selectById 还会拿到缓存里的 PROCESSING。
     */
    private void markAvailable(Long photoId, String tagsJson) {
        photoMapper.update(null, Wrappers.<PhotoEntity>lambdaUpdate()
                .set(PhotoEntity::getStatus, PhotoStatus.AVAILABLE)
                .set(tagsJson != null, PhotoEntity::getTagsJson, tagsJson)
                .eq(PhotoEntity::getId, photoId));
    }

    private static void assertCode(Throwable thrown, ErrorCode code) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getCode()).isEqualTo(code);
    }

    @Test
    void ordinaryWebUploadKeepsItsInteractiveProcessingPath() {
        Long id = handIn(member, "a", List.of());
        var photo = photoMapper.selectById(id);
        assertThat(photo.getSize()).isEqualTo(storage.stat(photo.getOriginalObjectKey()).size());
        assertThat(events.stream(PhotoProcessingService.PhotoProcessRequested.class))
                .containsExactly(new PhotoProcessingService.PhotoProcessRequested(id));
        assertThat(jdbc.sql("SELECT interactive FROM photo_processing_queue WHERE photo_id=:id")
                .param("id", id).query(Integer.class).single()).isOne();
    }

    // ------------------------------------------------------------------ 权限

    @Test
    void everyEntryPointRequiresTheOpenUploadPermission() {
        AuthenticatedUser legacyMinister = minister;
        assertThat(legacyMinister.hasPermission(PermissionCode.PROJECT_OPEN_UPLOAD)).isFalse();

        assertThatThrownBy(() -> service.projects(legacyMinister))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> service.me(legacyMinister))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> service.createTicket(legacyMinister, project.getId(), file("a")))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> service.declareWorklog(legacyMinister, project.getId(),
                new OpenProjectUploadService.WorklogDeclaration(LocalDate.now(), 60, 0, null)))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.FORBIDDEN));
    }

    @Test
    void theMigrationGrantsTheNewPermissionToTheAdminGroupOnly() {
        List<String> groups = jdbc.sql("""
                        SELECT g.code FROM permission_group g
                        JOIN permission_group_permission p ON p.group_id = g.id
                        WHERE p.permission_code = 'PROJECT_OPEN_UPLOAD'
                        """).query(String.class).list();
        assertThat(groups).containsExactly("ADMIN");
        assertThat(PermissionCode.PROJECT_OPEN_UPLOAD.label()).isEqualTo("向开放的项目上传图片和申报工时");
    }

    // ------------------------------------------------------------------ 学号

    @Test
    void theStudentIdComesFromTheIdpAndIsReadFreshWhenThePageOpens() {
        OpenProjectUploadService.Me me = service.me(member);

        assertThat(me.displayName()).isEqualTo("李开放");
        assertThat(me.studentId()).isEqualTo(MEMBER_STUDENT_ID);
        assertThat(me.needsStudentId()).isFalse();
        verify(studentIds).lookup(MEMBER_SUB, true);
    }

    @Test
    void withoutAStudentIdTheMemberMustFillOneInBeforeUploading() {
        when(studentIds.lookup(eq(MEMBER_SUB), anyBoolean()))
                .thenReturn(new IdpStudentIdDirectory.StudentIdRecord(null));

        assertThat(service.me(member).needsStudentId()).isTrue();
        assertThatThrownBy(() -> service.createTicket(member, project.getId(), file("b")))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_STATE_CONFLICT))
                .hasMessageContaining("请先填写学号");
        assertThatThrownBy(() -> service.declareWorklog(member, project.getId(),
                new OpenProjectUploadService.WorklogDeclaration(LocalDate.now(), 60, 0, null)))
                .hasMessageContaining("请先填写学号");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo WHERE uploaded_by=:id").param("id", MEMBER_ID)
                .query(Long.class).single()).isZero();
    }

    @Test
    void aManuallyEnteredStudentIdIsNormalisedAndWrittenBackToTheIdpForThisAccountOnly() {
        when(studentIds.fill(MEMBER_SUB, "S2023002")).thenReturn("S2023002");

        OpenProjectUploadService.Me me = service.fillStudentId(member, " ｓ2023 002 ");

        assertThat(me.studentId()).isEqualTo("S2023002");
        assertThat(me.needsStudentId()).isFalse();
        verify(studentIds).fill(MEMBER_SUB, "S2023002");
        // PhotoLib 自己不存学号：app_user 上没有任何学号列被写。
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
                        WHERE UPPER(TABLE_NAME) = 'APP_USER' AND UPPER(COLUMN_NAME) LIKE '%STUDENT%'
                        """).query(Long.class).single()).isZero();
    }

    @Test
    void anInvalidStudentIdIsRejectedBeforeTheIdpIsAsked() {
        assertThatThrownBy(() -> service.fillStudentId(member, "2023/001"))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.VALIDATION_ERROR));
        verify(studentIds, never()).fill(anyString(), anyString());
    }

    @Test
    void anIdpRefusalIsReportedOnThePageInsteadOfBreakingIt() {
        when(studentIds.lookup(eq(MEMBER_SUB), anyBoolean())).thenThrow(new BusinessException(
                ErrorCode.RESOURCE_STATE_CONFLICT, "统一认证中心没有向 PhotoLib 开放学号"));

        OpenProjectUploadService.Me me = service.me(member);

        assertThat(me.studentId()).isNull();
        assertThat(me.needsStudentId()).isFalse();
        assertThat(me.studentIdProblem()).contains("没有向 PhotoLib 开放学号");
    }

    // ------------------------------------------------------------------ 选题

    @Test
    void activeProjectsIncludingPublicOnlyOnesAreOfferedWithTheirFlag() {
        ProjectEntity draft = projectService.create("草稿选题", null, ProjectStatus.DRAFT, minister);
        ProjectEntity publicOnly = projectService.create("公共照片选题", null, ProjectStatus.ACTIVE, minister);
        jdbc.sql("UPDATE project SET public_photos_only = TRUE WHERE id=:id").param("id", publicOnly.getId()).update();

        List<OpenProjectUploadService.OpenProject> offered = service.projects(member);
        assertThat(offered).extracting(OpenProjectUploadService.OpenProject::id)
                .contains(project.getId(), publicOnly.getId())
                .doesNotContain(draft.getId());
        assertThat(offered.stream().filter(p -> p.id().equals(publicOnly.getId())).findFirst().orElseThrow()
                .publicPhotosOnly()).isTrue();
        assertThat(offered.stream().filter(p -> p.id().equals(project.getId())).findFirst().orElseThrow()
                .publicPhotosOnly()).isFalse();
        assertThat(service.projectTags(member, publicOnly.getId()).publicPhotosOnly()).isTrue();

        assertThatThrownBy(() -> service.createTicket(member, draft.getId(), file("c")))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_STATE_CONFLICT));
        // 仅收公共照片的选题拒绝以本人身份上传，也拒绝报工时；勾选公共照片则放行。
        assertThatThrownBy(() -> service.createTicket(member, publicOnly.getId(), file("c", false)))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.VALIDATION_ERROR))
                .hasMessageContaining("仅接收公共照片");
        assertThatThrownBy(() -> service.declareWorklog(member, publicOnly.getId(),
                new OpenProjectUploadService.WorklogDeclaration(LocalDate.now(), 60, 0, null)))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.VALIDATION_ERROR))
                .hasMessageContaining("仅接收公共照片");

        OpenProjectUploadService.UploadTicket publicTicket = service.createTicket(member, publicOnly.getId(),
                file("c", true));
        putOriginal(publicTicket.photoId());
        service.complete(member, publicTicket.photoId(),
                new OpenProjectUploadService.CompleteCommand("风光.jpg", null, List.of("风景")));
        assertThat(jdbc.sql("SELECT photographer_name, photographer_student_id FROM photo WHERE id=:id")
                .param("id", publicTicket.photoId())
                .query((rs, n) -> List.of(rs.getString(1), rs.getString(2))).single())
                .containsExactly(PublicPhoto.PHOTOGRAPHER_NAME, PublicPhoto.PHOTOGRAPHER_STUDENT_ID);
    }

    @Test
    void aMemberCanUploadPublicPhotosAndRetagThemWithoutUnlockingWorklogs() {
        OpenProjectUploadService.UploadTicket ticket = service.createTicket(member, project.getId(), file("b", true));
        putOriginal(ticket.photoId());
        service.complete(member, ticket.photoId(),
                new OpenProjectUploadService.CompleteCommand("公共素材.jpg", null, List.of("素材")));
        markAvailable(ticket.photoId(), "[\"素材\",\"deprecated\"]");

        // 本人传的公共照片出现在自己的列表里，标明 publicPhoto=true，且本人可以改标签；别人不能碰。
        var page = service.ownPhotos(member, project.getId(), 1, 24);
        assertThat(page.items()).singleElement().satisfies(photo -> {
            assertThat(photo.id()).isEqualTo(ticket.photoId());
            assertThat(photo.publicPhoto()).isTrue();
            assertThat(photo.tags()).containsExactly("素材");
        });
        assertThat(service.ownPhotos(other, project.getId(), 1, 24).items()).isEmpty();

        OpenProjectUploadService.TaggedPhoto retagged = service.updateTags(member, ticket.photoId(), List.of("校园"));
        assertThat(retagged.tags()).containsExactly("校园");
        assertThatThrownBy(() -> service.updateTags(other, ticket.photoId(), List.of("乱改")))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_NOT_FOUND));

        // 公共照片不能解锁本人申报工时，projectTags.hasPersonalPhotos 也保持为 false。
        assertThat(service.projectTags(member, project.getId()).hasPersonalPhotos()).isFalse();
        var declaration = new OpenProjectUploadService.WorklogDeclaration(LocalDate.now(), 60, 0, null);
        assertThatThrownBy(() -> service.declareWorklog(member, project.getId(), declaration))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_STATE_CONFLICT))
                .hasMessageContaining("请先在这个选题上传自己的照片");

        // 再以本人身份传一张后，hasPersonalPhotos 变为 true，工时申报放行。
        handIn(member, "a", List.of());
        assertThat(service.projectTags(member, project.getId()).hasPersonalPhotos()).isTrue();
        assertThat(service.declareWorklog(member, project.getId(), declaration).memberStudentId())
                .isEqualTo(MEMBER_STUDENT_ID);
    }

    @Test
    void duplicateResumeKeepsPublicAndPersonalUploadsSeparate() {
        OpenProjectUploadService.UploadTicket publicFirst = service.createTicket(member, project.getId(),
                file("7", true));
        OpenProjectUploadService.UploadTicket publicRenew = service.createTicket(member, project.getId(),
                file("7", true));
        assertThat(publicRenew.photoId()).isEqualTo(publicFirst.photoId());

        // 同一个文件切换成非公共照片重传不复用公共票据，避免混淆拍摄者。
        assertThatThrownBy(() -> service.createTicket(member, project.getId(), file("7", false)))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.DUPLICATE_RESOURCE));
        // 别人即使也选公共照片也不能接管我未完成的公共照片票据。
        assertThatThrownBy(() -> service.createTicket(other, project.getId(), file("7", true)))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.DUPLICATE_RESOURCE));
    }

    // ------------------------------------------------------------------ 上传

    @Test
    void aPhotoLandsInBothTheProjectAlbumAndTheMainLibraryUnderTheMembersOwnName() {
        Long photoId = handIn(member, "d", List.of("开幕式", "自己造的标签"));

        var row = jdbc.sql("""
                        SELECT project_id, photographer_name, photographer_student_id, uploaded_by, share_link_id,
                               status, tags_json
                        FROM photo WHERE id=:id
                        """).param("id", photoId)
                .query((rs, n) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getObject(5), rs.getString(6), rs.getString(7)}).single();
        // 总库：photo 表里的一行，带上选题；相册：photo_project 里的一行。
        assertThat(row[0]).isEqualTo(project.getId());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE photo_id=:photo AND project_id=:project")
                .param("photo", photoId).param("project", project.getId()).query(Long.class).single())
                .isEqualTo(1);
        // 拍摄者是本人：姓名取账号，学号取认证中心。
        assertThat(row[1]).isEqualTo("李开放");
        assertThat(row[2]).isEqualTo(MEMBER_STUDENT_ID);
        assertThat(row[3]).isEqualTo(MEMBER_ID);
        assertThat(row[4]).isNull();
        assertThat(row[5]).isEqualTo(PhotoStatus.PROCESSING.name());
        // 标签规则与上传链接一致：不限预设，自己造的也收。
        assertThat((String) row[6]).contains("开幕式", "自己造的标签");
    }

    @Test
    void reservedTagsAreRefusedJustLikeOnUploadLinks() {
        OpenProjectUploadService.UploadTicket ticket = service.createTicket(member, project.getId(), file("e"));
        putOriginal(ticket.photoId());

        assertThatThrownBy(() -> service.complete(member, ticket.photoId(),
                new OpenProjectUploadService.CompleteCommand(null, null, List.of("deprecated"))))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.VALIDATION_ERROR))
                .hasMessageContaining("保留标签");
    }

    @Test
    void retaggingIsLimitedToTheMembersOwnFinishedPhotosAndKeepsReservedTags() {
        Long photoId = handIn(member, "f", List.of("开幕式"));
        assertThatThrownBy(() -> service.updateTags(member, photoId, List.of("合影")))
                .hasMessageContaining("还在处理中");

        markAvailable(photoId, "[\"开幕式\",\"deprecated\"]");
        OpenProjectUploadService.TaggedPhoto tagged = service.updateTags(member, photoId, List.of("合影"));

        assertThat(tagged.tags()).containsExactly("合影");
        assertThat(jdbc.sql("SELECT tags_json FROM photo WHERE id=:id").param("id", photoId)
                .query(String.class).single()).contains("deprecated", "合影").doesNotContain("开幕式");
        // 别人不能改，也看不到这张。
        assertThatThrownBy(() -> service.updateTags(other, photoId, List.of("乱改")))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_NOT_FOUND));
        assertThatThrownBy(() -> service.status(other, photoId))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_NOT_FOUND));
    }

    @Test
    void aPhotoTheMemberUploadedForSomeoneElseInAppIsNotTheirsHere() {
        // 站内上传可以从通讯录选拍摄者：上传账号是本人、拍摄者是别人的图，在这里不算「本人的图」。
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by, project_id,
                     taken_at, size, content_type, object_key, stored_file_name, sha256, status)
                VALUES (97001, '替别人传的', '20239999', '赵别人', :uploader, :project, NOW(), 1000, 'image/jpeg',
                        'photos/someone-else.jpg', 'someone-else.jpg', :sha, 'AVAILABLE')
                """).param("uploader", MEMBER_ID).param("project", project.getId())
                .param("sha", "9".repeat(64)).update();

        assertThatThrownBy(() -> service.updateTags(member, 97001L, List.of("合影")))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_NOT_FOUND));
        assertThat(service.ownPhotos(member, project.getId(), 1, 24).items()).isEmpty();
    }

    @Test
    void myPhotosListsOnlyWhatIHandedInToThisProject() {
        Long mine = handIn(member, "1", List.of());
        handIn(other, "2", List.of());
        markAvailable(mine, null);

        var page = service.ownPhotos(member, project.getId(), 1, 24);

        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items()).singleElement().satisfies(photo -> {
            assertThat(photo.id()).isEqualTo(mine);
            assertThat(photo.status()).isEqualTo(PhotoStatus.AVAILABLE);
        });
    }

    @Test
    void reUploadingTheSameFileRenewsOwnPendingTicketButNeverRevealsSomeoneElsesPhoto() {
        OpenProjectUploadService.UploadTicket first = service.createTicket(member, project.getId(), file("3"));
        OpenProjectUploadService.UploadTicket again = service.createTicket(member, project.getId(), file("3"));
        assertThat(again.photoId()).isEqualTo(first.photoId());
        assertThat(again.uploadUrl()).isNotBlank();

        assertThatThrownBy(() -> service.createTicket(other, project.getId(), file("3")))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.DUPLICATE_RESOURCE));
        // 别人也不能替这张提交。
        putOriginal(first.photoId());
        assertThatThrownBy(() -> service.complete(other, first.photoId(),
                new OpenProjectUploadService.CompleteCommand(null, null, List.of())))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_NOT_FOUND));
    }

    // ------------------------------------------------------------------ ZIP 批次的归属

    @Test
    void anOpenProjectZipBatchBelongsToItsCreatorAndCannotBeContinuedFromTheInAppBatchApi() {
        BatchUploadService.BatchTicket ticket = service.createZipTicket(member, project.getId(),
                new OpenProjectUploadService.ZipCommand("活动.zip", 1_024L));

        assertThat(jdbc.sql("SELECT open_project_upload FROM photo_upload_batch WHERE id=:id")
                .param("id", ticket.batchId()).query(Boolean.class).single()).isTrue();
        assertThat(service.batchStatus(member, ticket.batchId()).batchId()).isEqualTo(ticket.batchId());
        assertThatThrownBy(() -> service.batchStatus(other, ticket.batchId()))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.RESOURCE_NOT_FOUND));
        // 站内批量上传那边可以从通讯录任选拍摄者，所以连管理员也不能从那里接手这个批次。
        AuthenticatedUser admin = new AuthenticatedUser(MINISTER_ID, "open-minister", "开放部长",
                UserRole.ADMIN, null, false);
        assertThatThrownBy(() -> batchService.get(ticket.batchId(), admin))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.FORBIDDEN));
    }

    @Test
    void aZipNameThatIsNotAZipIsRejected() {
        assertThatThrownBy(() -> service.createZipTicket(member, project.getId(),
                new OpenProjectUploadService.ZipCommand("活动.rar", 1_024L)))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.UNSUPPORTED_FILE_TYPE));
    }

    // ------------------------------------------------------------------ 工时

    @Test
    void aWorklogNeedsAHandedInPhotoFirstAndIsDeclaredUnderTheMembersOwnName() {
        var declaration = new OpenProjectUploadService.WorklogDeclaration(LocalDate.now(), 90, 30, " 开幕式跟拍 ");
        assertThatThrownBy(() -> service.declareWorklog(member, project.getId(), declaration))
                .hasMessageContaining("请先在这个选题上传自己的照片");

        // 只签了票据、还没交上去的不算。
        service.createTicket(member, project.getId(), file("4"));
        assertThatThrownBy(() -> service.declareWorklog(member, project.getId(), declaration))
                .hasMessageContaining("请先在这个选题上传自己的照片");

        handIn(member, "5", List.of());
        OpenProjectUploadService.OwnWorklog worklog = service.declareWorklog(member, project.getId(), declaration);

        assertThat(worklog.status()).isEqualTo(WorklogStatus.SUBMITTED);
        assertThat(worklog.projectId()).isEqualTo(project.getId());
        assertThat(worklog.projectTitle()).isEqualTo("开放选题");
        assertThat(worklog.memberName()).isEqualTo("李开放");
        assertThat(worklog.memberStudentId()).isEqualTo(MEMBER_STUDENT_ID);
        var row = jdbc.sql("""
                        SELECT user_id, open_project_id, request_id, share_link_id FROM worklog WHERE id=:id
                        """).param("id", worklog.id())
                .query((rs, n) -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getObject(3), rs.getObject(4)})
                .single();
        assertThat(row[0]).isEqualTo(MEMBER_ID);
        assertThat(row[1]).isEqualTo(project.getId());
        assertThat(row[2]).isNull();
        assertThat(row[3]).isNull();

        // 别人在这个选题没交过图，不能借这张报工时。
        assertThatThrownBy(() -> service.declareWorklog(other, project.getId(), declaration))
                .hasMessageContaining("请先在这个选题上传自己的照片");
    }

    @Test
    void declaredWorklogsAreListedForTheDeclarerAndFilterableBySourceOnTheWorklogPage() {
        handIn(member, "6", List.of());
        OpenProjectUploadService.OwnWorklog worklog = service.declareWorklog(member, project.getId(),
                new OpenProjectUploadService.WorklogDeclaration(LocalDate.now(), 60, 0, null));

        assertThat(service.worklogs(member, project.getId())).extracting(OpenProjectUploadService.OwnWorklog::id)
                .containsExactly(worklog.id());
        assertThat(service.worklogs(other, null)).isEmpty();

        AuthenticatedUser admin = new AuthenticatedUser(MINISTER_ID, "open-minister", "开放部长",
                UserRole.ADMIN, null, false);
        List<Long> openProject = worklogIds(admin, WorklogSource.OPEN_PROJECT, null);
        List<Long> inApp = worklogIds(admin, WorklogSource.IN_APP, null);
        List<Long> byProject = worklogIds(admin, null, project.getId());
        assertThat(openProject).contains(worklog.id());
        assertThat(inApp).doesNotContain(worklog.id());
        assertThat(byProject).contains(worklog.id());
        WorklogEntity listed = worklogService.list(1, 100,
                new WorklogService.ListFilter(null, project.getId(), null, null, null, null, null, null, null), admin)
                .items().stream().filter(item -> item.getId().equals(worklog.id())).findFirst().orElseThrow();
        assertThat(listed.getProjectTitle()).isEqualTo("开放选题");
    }

    @Test
    void anOpenProjectWorklogCannotBeResubmittedFromTheInAppWorklogPage() {
        handIn(member, "7", List.of());
        OpenProjectUploadService.OwnWorklog worklog = service.declareWorklog(member, project.getId(),
                new OpenProjectUploadService.WorklogDeclaration(LocalDate.now(), 60, 0, null));
        jdbc.sql("UPDATE worklog SET status='REJECTED' WHERE id=:id").param("id", worklog.id()).update();
        int version = jdbc.sql("SELECT version FROM worklog WHERE id=:id").param("id", worklog.id())
                .query(Integer.class).single();
        AuthenticatedUser filer = new AuthenticatedUser(MEMBER_ID, "open-member", "李开放", UserRole.MINISTER, null,
                false, 31L, "OPEN_UPLOADER", "开放上传", DataScope.GLOBAL,
                Set.of(PermissionCode.PROJECT_OPEN_UPLOAD, PermissionCode.WORKLOG_SUBMIT), Set.of());

        assertThatThrownBy(() -> worklogService.submit(worklog.id(), version, filer))
                .hasMessageContaining("开放项目上传页");
    }

    // ------------------------------------------------------------------ 与结束选题互不相干

    @Test
    void theOpenUploadPermissionAloneCannotEndTheProject() {
        int version = projectService.get(project.getId()).getVersion();

        assertThatThrownBy(() -> projectService.changeStatus(project.getId(), ProjectStatus.COMPLETED, version, member))
                .satisfies(thrown -> assertCode(thrown, ErrorCode.FORBIDDEN));
        assertThat(projectService.get(project.getId()).getStatus()).isEqualTo(ProjectStatus.ACTIVE);
    }

    @Test
    void withBothPermissionsAMemberUploadsDeclaresHoursAndEndsSomeoneElsesProject() {
        AuthenticatedUser both = new AuthenticatedUser(MEMBER_ID, "open-member", "李开放", UserRole.MINISTER, null,
                false, 31L, "OPEN_UPLOADER", "开放上传", DataScope.GLOBAL,
                Set.of(PermissionCode.PROJECT_OPEN_UPLOAD, PermissionCode.PROJECT_VIEW_ALL,
                        PermissionCode.PROJECT_COMPLETE), Set.of());
        assertThat(project.getCreatedBy()).isEqualTo(MINISTER_ID);

        handIn(both, "8", List.of());
        OpenProjectUploadService.OwnWorklog worklog = service.declareWorklog(both, project.getId(),
                new OpenProjectUploadService.WorklogDeclaration(LocalDate.now().minusDays(1), 60, 30, null));
        assertThat(String.valueOf(worklog.status())).isEqualTo("SUBMITTED");

        ProjectEntity ended = projectService.changeStatus(project.getId(), ProjectStatus.COMPLETED,
                projectService.get(project.getId()).getVersion(), both);
        assertThat(ended.getStatus()).isEqualTo(ProjectStatus.COMPLETED);
    }

    private List<Long> worklogIds(AuthenticatedUser principal, WorklogSource source, Long projectId) {
        return worklogService.list(1, 100,
                        new WorklogService.ListFilter(null, projectId, null, null, null, null, null, null, source),
                        principal)
                .items().stream().map(WorklogEntity::getId).toList();
    }
}
