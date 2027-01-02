package cn.photolib.photo;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.campus.CampusService;
import cn.photolib.campus.model.CampusEntity;
import cn.photolib.common.error.BusinessException;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.permission.PhotoVisibility;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.project.ProjectService;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

/**
 * 照片服务测试
 * 测试照片上传、查询、下载等核心功能
 */
@SpringBootTest
@Transactional
class PhotoServiceTests {
    @Autowired
    private PhotoService photoService;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private CampusService campusService;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ObjectStorageService storage;

    private AuthenticatedUser adminUser;
    private AuthenticatedUser ministerUser;
    private AuthenticatedUser managerUser;
    private ProjectEntity testProject;
    private CampusEntity testCampus;
    private Long photographerContactId;

    @BeforeEach
    void setUp() {
        // 创建测试用户
        testCampus = campusService.create("TEST", "测试校区");

        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password)
                VALUES
                    (200, 'test-admin', 'hash', '测试管理员', 'ADMIN', null, true, false),
                    (201, 'test-manager', 'hash', '测试负责人', 'CAMPUS_MANAGER', :campusId, true, false),
                    (202, 'test-minister', 'hash', '测试部长', 'MINISTER', null, true, false)
                """).param("campusId", testCampus.getId()).update();

        // 通讯录成员：上传拍摄者必须来自通讯录（快照姓名/学号写入照片）。
        jdbc.sql("""
                INSERT INTO campus_member (id, campus_id, student_id, name, enabled, version, deleted)
                VALUES
                    (300, :campusId, '20230001', '张三', true, 1, false),
                    (301, :campusId, '20230002', '李四', true, 1, false)
                """).param("campusId", testCampus.getId()).update();
        photographerContactId = 300L;

        adminUser = new AuthenticatedUser(
                200L, "test-admin", "测试管理员", UserRole.ADMIN, null, false);
        ministerUser = new AuthenticatedUser(
                202L, "test-minister", "测试部长", UserRole.MINISTER, null, false);
        managerUser = new AuthenticatedUser(
                201L, "test-manager", "测试负责人", UserRole.CAMPUS_MANAGER, testCampus.getId(), false);

        testProject = projectService.create(
                "测试项目", "项目描述", ProjectStatus.ACTIVE, adminUser);
    }

    /**
     * 把每张照片按其 project_id 链接进 photo_project（幂等）。项目相册/计数现以该多对多表为准，
     * 用裸 SQL 直插照片的测试需要补这一步（等价于 V12 迁移的回填）。
     */
    private void linkPhotosToProjects() {
        jdbc.sql("""
                INSERT INTO photo_project (photo_id, project_id)
                SELECT p.id, p.project_id FROM photo p
                WHERE p.project_id IS NOT NULL AND p.deleted = 0
                  AND NOT EXISTS (SELECT 1 FROM photo_project pp
                                  WHERE pp.photo_id = p.id AND pp.project_id = p.project_id)
                """).update();
    }

    @Test
    void createTicket_shouldGenerateUploadUrl() {
        // When: 创建上传票据
        PhotoService.CreateTicket command = new PhotoService.CreateTicket(
                null, testProject.getId(),
                "test.jpg", "image/jpeg", 1024000L,
                "a".repeat(64), // SHA256
                photographerContactId,
                LocalDateTime.now());

        PhotoService.UploadTicket ticket = photoService.createTicket(command, adminUser);

        // Then: 应该返回预签名上传 URL
        assertThat(ticket.photoId()).isNotNull();
        assertThat(ticket.uploadUrl()).isNotEmpty();
        assertThat(ticket.method()).isEqualTo("PUT");
        assertThat(ticket.contentType()).isEqualTo("image/jpeg");
    }

    @Test
    void createTicket_forRequest_shouldAutomaticallyUseRequestsProject() {
        ProjectEntity untrustedProject = projectService.create(
                "客户端伪造项目", "不应被采用", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES
                    (2901, :projectId, '上传需求', :campusId, 1,
                     DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """)
                .param("projectId", testProject.getId())
                .param("campusId", testCampus.getId())
                .param("adminId", adminUser.id())
                .update();

        var ticket = photoService.createTicket(new PhotoService.CreateTicket(
                2901L, untrustedProject.getId(), "request-photo.jpg", "image/jpeg", 1024L,
                "d".repeat(64), photographerContactId, LocalDateTime.now()), adminUser);

        var stored = jdbc.sql("SELECT request_id, project_id FROM photo WHERE id=:id")
                .param("id", ticket.photoId())
                .query((rs, rowNum) -> new long[]{rs.getLong("request_id"), rs.getLong("project_id")})
                .single();
        assertThat(stored).containsExactly(2901L, testProject.getId());
    }

    @Test
    void galleryUploadCannotInjectProjectMembershipWithPhotoUploadPermissionAlone() {
        var uploadOnly = new AuthenticatedUser(ministerUser.id(), "upload-only", "仅图库上传",
                UserRole.CAMPUS_MANAGER, null, false, -20L, "UPLOAD_ONLY", "仅图库上传",
                DataScope.GLOBAL, Set.of(PermissionCode.PHOTO_UPLOAD), Set.of());

        assertThatThrownBy(() -> photoService.createTicket(new PhotoService.CreateTicket(
                null, testProject.getId(), "injected.jpg", "image/jpeg", 1024L,
                "2".repeat(64), photographerContactId, LocalDateTime.now()), uploadOnly))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权将上传图片加入项目相册");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo WHERE sha256=:sha")
                .param("sha", "2".repeat(64)).query(Long.class).single()).isZero();
    }

    @Test
    void galleryUploadCannotTargetACompletedProject() {
        ProjectEntity completed = projectService.create(
                "已完成上传目标", "描述", ProjectStatus.ACTIVE, adminUser);
        projectService.changeStatus(completed.getId(), ProjectStatus.COMPLETED,
                projectService.get(completed.getId()).getVersion(), adminUser);

        assertThatThrownBy(() -> photoService.createTicket(new PhotoService.CreateTicket(
                null, completed.getId(), "completed.jpg", "image/jpeg", 1024L,
                "3".repeat(64), photographerContactId, LocalDateTime.now()), adminUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅进行中项目");
    }

    @Test
    void requestUploadIsRejectedAfterParticipantLosesTheRequestsCampus() {
        CampusEntity otherCampus = campusService.create("MOVED-UPLOAD", "迁移后校区");
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, deadline, status, created_by)
                VALUES (2903, :projectId, '撤销校区上传需求', :campusId,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """).param("projectId", testProject.getId()).param("campusId", testCampus.getId())
                .param("adminId", adminUser.id()).update();
        jdbc.sql("""
                INSERT INTO request_participant(request_id, user_id, accepted_at)
                VALUES (2903, :userId, CURRENT_TIMESTAMP)
                """).param("userId", managerUser.id()).update();
        var movedManager = new AuthenticatedUser(managerUser.id(), "test-manager", "测试负责人",
                UserRole.CAMPUS_MANAGER, otherCampus.getId(), false, -21L,
                "MOVED_UPLOAD", "已迁移负责人", DataScope.CAMPUS,
                Set.of(PermissionCode.REQUEST_PHOTO_MANAGE), Set.of(otherCampus.getId()));

        assertThatThrownBy(() -> photoService.createTicket(new PhotoService.CreateTicket(
                2903L, testProject.getId(), "revoked.jpg", "image/jpeg", 1024L,
                "4".repeat(64), photographerContactId, LocalDateTime.now()), movedManager))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权操作该校区");
    }

    @Test
    void campusScopedGalleryUploadRequiresAnAssignedCampus() {
        var emptyCampus = new AuthenticatedUser(managerUser.id(), "empty-campus", "未分配校区",
                UserRole.CAMPUS_MANAGER, null, false, -22L, "EMPTY_CAMPUS", "未分配校区",
                DataScope.CAMPUS, Set.of(PermissionCode.PHOTO_UPLOAD), Set.of());

        assertThatThrownBy(() -> photoService.createTicket(new PhotoService.CreateTicket(
                null, null, "no-campus.jpg", "image/jpeg", 1024L,
                "5".repeat(64), photographerContactId, LocalDateTime.now()), emptyCampus))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("尚未分配可用校区");
    }

    @Test
    void complete_shouldTransitionToProcessing() {
        // Regression for H-3 optimistic-lock double-application: complete-upload was
        // 409-ing on every call because manual version handling conflicted with the
        // @Version OptimisticLockerInnerInterceptor, so processing never started and
        // OSS kept only the original. This exercises the real interceptor via H2.
        var ticket = photoService.createTicket(new PhotoService.CreateTicket(
                null, testProject.getId(), "done.jpg", "image/jpeg", 1024L,
                "e".repeat(64), photographerContactId, LocalDateTime.now()), adminUser);

        // Simulate the browser having PUT the original object to storage.
        String originalKey = jdbc.sql("SELECT original_object_key FROM photo WHERE id=:id")
                .param("id", ticket.photoId())
                .query(String.class).single();
        byte[] bytes = "non-empty-original".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        storage.put(originalKey, new java.io.ByteArrayInputStream(bytes), bytes.length, "image/jpeg");

        var view = photoService.complete(ticket.photoId(),
                new PhotoService.CompleteUpload("标题", "描述", java.util.List.of("tag")), adminUser);

        assertThat(view.status()).isEqualTo(PhotoStatus.PROCESSING);
        assertThat(jdbc.sql("SELECT size FROM photo WHERE id=:id")
                .param("id", ticket.photoId()).query(Long.class).single()).isEqualTo(bytes.length);
        String status = jdbc.sql("SELECT status FROM photo WHERE id=:id")
                .param("id", ticket.photoId()).query(String.class).single();
        assertThat(status).isEqualTo("PROCESSING");
    }

    @Test
    void galleryTicketCannotBeCompletedWithRequestUploadPermissionAfterPermissionChanges() {
        var galleryUploader = new AuthenticatedUser(ministerUser.id(), "gallery-uploader", "图库上传者",
                UserRole.CAMPUS_MANAGER, null, false, -23L, "GALLERY_UPLOADER", "图库上传者",
                // 往没接过需求的选题里传图需要「无条件查看全部选题」：拆分后选题可见性只看权限码，
                // 而 Flyway V42 正是把它补给了所有持有选题权限的全局范围权限组。
                DataScope.GLOBAL, Set.of(PermissionCode.PHOTO_UPLOAD, PermissionCode.PROJECT_ADOPT,
                        PermissionCode.PROJECT_VIEW_ALL), Set.of());
        var ticket = photoService.createTicket(new PhotoService.CreateTicket(
                null, testProject.getId(), "permission-changed.jpg", "image/jpeg", 1024L,
                "6".repeat(64), photographerContactId, LocalDateTime.now()), galleryUploader);
        String originalKey = jdbc.sql("SELECT original_object_key FROM photo WHERE id=:id")
                .param("id", ticket.photoId()).query(String.class).single();
        byte[] bytes = "uploaded".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        storage.put(originalKey, new java.io.ByteArrayInputStream(bytes), bytes.length, "image/jpeg");
        var wrongPermission = new AuthenticatedUser(galleryUploader.id(), galleryUploader.username(),
                galleryUploader.displayName(), UserRole.CAMPUS_MANAGER, null, false, -23L,
                "GALLERY_UPLOADER", "图库上传者", DataScope.GLOBAL,
                Set.of(PermissionCode.REQUEST_PHOTO_MANAGE), Set.of());

        assertThatThrownBy(() -> photoService.complete(ticket.photoId(),
                new PhotoService.CompleteUpload("标题", "描述", List.of()), wrongPermission))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权上传图片");
        assertThat(jdbc.sql("SELECT status FROM photo WHERE id=:id")
                .param("id", ticket.photoId()).query(String.class).single()).isEqualTo("UPLOADING");
    }

    @Test
    void createTicket_withInvalidFileType_shouldThrowException() {
        // When & Then: 不支持的文件类型应该失败
        PhotoService.CreateTicket command = new PhotoService.CreateTicket(
                null, testProject.getId(),
                "test.pdf", "application/pdf", 1024000L,
                "a".repeat(64),
                photographerContactId,
                LocalDateTime.now());

        assertThatThrownBy(() -> photoService.createTicket(command, adminUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅支持");
    }

    @Test
    void createTicket_withOversizedFile_shouldThrowException() {
        // When & Then: 超大文件应该失败（>100MB）
        PhotoService.CreateTicket command = new PhotoService.CreateTicket(
                null, testProject.getId(),
                "test.jpg", "image/jpeg", 150_000_000L, // 150MB
                "a".repeat(64),
                photographerContactId,
                LocalDateTime.now());

        assertThatThrownBy(() -> photoService.createTicket(command, adminUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("超过");
    }

    @Test
    void listPhotos_asCampusManager_shouldOnlyShowOwnPhotos() {
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, deadline, status, created_by)
                VALUES (2899, :projectId, '项目可见性需求', :campusId,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """).param("projectId", testProject.getId()).param("campusId", testCampus.getId())
                .param("adminId", adminUser.id()).update();
        jdbc.sql("""
                INSERT INTO request_participant(request_id, user_id, accepted_at)
                VALUES (2899, :userId, CURRENT_TIMESTAMP)
                """).param("userId", managerUser.id()).update();
        // Given: 其他用户上传的照片
        jdbc.sql("""
                INSERT INTO photo
                    (request_id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (null, :projectId, '其他人的照片', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/other.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("campusId", testCampus.getId())
                .param("sha256", "b".repeat(64))
                .update();

        // 当前用户上传的照片
        jdbc.sql("""
                INSERT INTO photo
                    (request_id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (null, :projectId, '我的照片', '20230002', '李四', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/mine.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", managerUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "c".repeat(64))
                .update();

        // When: 校区负责人查询照片
        linkPhotosToProjects();
        var result = photoService.list(
                1, 20, null, testProject.getId(), null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), managerUser);

        // Then: 应该只看到自己上传的照片
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).title()).isEqualTo("我的照片");
    }

    @Test
    void listPhotos_asAdmin_shouldShowAllPhotos() {
        // Given: 多个用户上传的照片
        jdbc.sql("""
                INSERT INTO photo
                    (request_id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (null, :projectId, '照片1', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/photo1.jpg', :sha256_1, 'AVAILABLE'),
                    (null, :projectId, '照片2', '20230002', '李四', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/photo2.jpg', :sha256_2, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256_1", "d".repeat(64))
                .param("sha256_2", "e".repeat(64))
                .update();

        // When: 管理员查询照片
        linkPhotosToProjects();
        var result = photoService.list(
                1, 20, null, testProject.getId(), null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), adminUser);

        // Then: 应该看到所有照片
        assertThat(result.items()).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void keywordMatchesFileAndPhotographerSnapshotWithinTheFilteredLibrary() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, stored_file_name, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, tags_json, size, content_type, object_key, sha256, status)
                VALUES
                    (1791, '湖上晨雾', 'DSC_8091.jpg', '20260981', '顾渔舟',
                     :adminId, :campusId, NOW(), '["湖岸"]', 1000, 'image/jpeg', 'photos/1791.jpg', :sha1, 'AVAILABLE'),
                    (1792, '夜景', 'DSCX8091.jpg', '20260981', '顾渔舟',
                     :adminId, :campusId, NOW(), '["星空"]', 1000, 'image/jpeg', 'photos/1792.jpg', :sha2, 'AVAILABLE')
                """)
                .param("adminId", adminUser.id()).param("campusId", testCampus.getId())
                .param("sha1", "a".repeat(64)).param("sha2", "b".repeat(64)).update();
        for (String word : List.of("晨雾", "DSC_8091", "湖岸", "顾渔", "20260981")) {
            var result = photoService.list(1, 1, word, null, null, null, null,
                    null, null, null, false, false, false, List.of(), adminUser);
            assertThat(result.total()).as(word).isEqualTo(word.equals("顾渔") || word.equals("20260981") ? 2 : 1);
            var filtered = photoService.list(1, 1, word, null, null, null, null,
                    null, null, null, false, false, false, List.of("湖岸"), adminUser);
            assertThat(filtered.items()).extracting(PhotoService.PhotoView::id).containsExactly(1791L);
        }
    }

    @Test
    void listPhotos_byTags_shouldRequireAllTagsExactly() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     campus_id, taken_at, tags_json, size, content_type, object_key, sha256, status)
                VALUES
                    (1701, '合影开幕', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["合影","开幕式"]', 1000, 'image/jpeg', 'photos/2026/tag-a.jpg', :sha1, 'AVAILABLE'),
                    (1702, '只有合影', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["合影"]', 1000, 'image/jpeg', 'photos/2026/tag-b.jpg', :sha2, 'AVAILABLE'),
                    (1703, '无关图片', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["颁奖"]', 1000, 'image/jpeg', 'photos/2026/tag-c.jpg', :sha3, 'AVAILABLE')
                """)
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha1", "a".repeat(64))
                .param("sha2", "b".repeat(64))
                .param("sha3", "c".repeat(64))
                .update();

        var allTags = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("合影", "开幕式"), adminUser);
        assertThat(allTags.items()).extracting(PhotoService.PhotoView::id).containsExactly(1701L);

        var singleTag = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("合影"), adminUser);
        assertThat(singleTag.items()).extracting(PhotoService.PhotoView::id)
                .containsExactlyInAnyOrder(1701L, 1702L);

        var none = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("不存在的标签"), adminUser);
        assertThat(none.items()).isEmpty();
    }

    @Test
    void listPhotos_byTags_shouldPaginateOverExactMatchesOnly() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     campus_id, taken_at, tags_json, size, content_type, object_key, sha256, status)
                VALUES
                    (1711, '合影一', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["合影","开幕式"]', 1000, 'image/jpeg', 'photos/2026/tag-page-a.jpg', :sha1, 'AVAILABLE'),
                    (1712, '合影二', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["开幕式","合影"]', 1000, 'image/jpeg', 'photos/2026/tag-page-b.jpg', :sha2, 'AVAILABLE'),
                    (1713, '只是文本里包含', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["合影留念","开幕式"]', 1000, 'image/jpeg', 'photos/2026/tag-page-c.jpg', :sha3, 'AVAILABLE')
                """)
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha1", "1".repeat(64))
                .param("sha2", "2".repeat(64))
                .param("sha3", "3".repeat(64))
                .update();

        // LIKE 粗筛会带上 1713（文本里有"合影"），精确比对必须把它剔掉，total / pages 按精确结果算。
        var first = photoService.list(1, 1, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("合影", "开幕式"), adminUser);
        var second = photoService.list(2, 1, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("合影", "开幕式"), adminUser);

        assertThat(first.total()).isEqualTo(2);
        assertThat(first.totalPages()).isEqualTo(2);
        assertThat(first.items()).hasSize(1);
        assertThat(second.items()).hasSize(1);
        assertThat(java.util.stream.Stream.concat(first.items().stream(), second.items().stream())
                .map(PhotoService.PhotoView::id))
                .containsExactlyInAnyOrder(1711L, 1712L);
    }

    @Test
    void listPhotos_byTags_shouldStayWithinTheCampusScope() {
        CampusEntity otherCampus = campusService.create("TAG-OTHER", "标签外校区");
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     campus_id, taken_at, tags_json, size, content_type, object_key, sha256, status)
                VALUES
                    (1721, '本校区合影', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["合影"]', 1000, 'image/jpeg', 'photos/2026/tag-scope-a.jpg', :sha1, 'AVAILABLE'),
                    (1722, '外校区合影', '20230001', '张三', :adminId, :otherCampusId, NOW(),
                     '["合影"]', 1000, 'image/jpeg', 'photos/2026/tag-scope-b.jpg', :sha2, 'AVAILABLE')
                """)
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("otherCampusId", otherCampus.getId())
                .param("sha1", "4".repeat(64))
                .param("sha2", "5".repeat(64))
                .update();

        var result = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("合影"), campusReader(PhotoVisibility.CAMPUS, testCampus));

        assertThat(result.items()).extracting(PhotoService.PhotoView::id).containsExactly(1721L);
        assertThat(result.total()).isEqualTo(1);
    }

    @Test
    void listPhotos_byTags_shouldMatchTagsWithLikeWildcardsAndJsonEscapes() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     campus_id, taken_at, tags_json, size, content_type, object_key, sha256, status)
                VALUES
                    (1731, '下划线', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["A_1"]', 1000, 'image/jpeg', 'photos/2026/tag-esc-a.jpg', :sha1, 'AVAILABLE'),
                    (1732, '通配符误伤', '20230001', '张三', :adminId, :campusId, NOW(),
                     '["AB1"]', 1000, 'image/jpeg', 'photos/2026/tag-esc-b.jpg', :sha2, 'AVAILABLE'),
                    (1733, '引号', '20230001', '张三', :adminId, :campusId, NOW(),
                     :quoted, 1000, 'image/jpeg', 'photos/2026/tag-esc-c.jpg', :sha3, 'AVAILABLE')
                """)
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("quoted", PhotoTags.toJson(List.of("说\"好\"的")))
                .param("sha1", "6".repeat(64))
                .param("sha2", "7".repeat(64))
                .param("sha3", "8".repeat(64))
                .update();

        assertThat(photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("A_1"), adminUser).items())
                .extracting(PhotoService.PhotoView::id).containsExactly(1731L);
        assertThat(photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false,
                List.of("说\"好\"的"), adminUser).items())
                .extracting(PhotoService.PhotoView::id).containsExactly(1733L);
    }

    @Test
    void favorites_shouldBeIdempotentUserIsolatedAndReflectedInViews() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1600, '收藏测试图片', '20230001', '张三', :userId,
                     :campusId, NOW(), 1000, 'image/jpeg', 'photos/2026/favorite.jpg',
                     :sha256, 'AVAILABLE')
                """)
                .param("userId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "6".repeat(64))
                .update();

        photoService.favorite(1600L, adminUser);
        photoService.favorite(1600L, adminUser);

        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM photo_favorite
                WHERE user_id=:userId AND photo_id=1600
                """).param("userId", adminUser.id()).query(Long.class).single()).isEqualTo(1L);
        assertThat(photoService.get(1600L, adminUser).favorited()).isTrue();
        assertThat(photoService.get(1600L, ministerUser).favorited()).isFalse();

        var adminList = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), adminUser);
        assertThat(adminList.items()).filteredOn(photo -> photo.id().equals(1600L))
                .singleElement().extracting(PhotoService.PhotoView::favorited).isEqualTo(true);

        var adminFavorites = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, true, false, List.of(), adminUser);
        assertThat(adminFavorites.items()).extracting(PhotoService.PhotoView::id)
                .containsExactly(1600L);
        var ministerFavorites = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, true, false, List.of(), ministerUser);
        assertThat(ministerFavorites.items()).isEmpty();

        photoService.favorite(1600L, ministerUser);
        photoService.unfavorite(1600L, adminUser);
        photoService.unfavorite(1600L, adminUser);

        assertThat(photoService.get(1600L, adminUser).favorited()).isFalse();
        assertThat(photoService.get(1600L, ministerUser).favorited()).isTrue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_favorite WHERE photo_id=1600")
                .query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void favorite_shouldRejectPhotosOutsideTheUsersCurrentGalleryVisibility() {
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, deadline, status, created_by)
                VALUES
                    (2960, :projectId, '收藏权限需求', :campusId,
                     DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """)
                .param("projectId", testProject.getId())
                .param("campusId", testCampus.getId())
                .param("adminId", adminUser.id())
                .update();
        jdbc.sql("""
                INSERT INTO request_participant(request_id, user_id, accepted_at)
                VALUES (2960, :userId, CURRENT_TIMESTAMP)
                """).param("userId", managerUser.id()).update();
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by,
                     campus_id, taken_at, size, content_type, object_key, sha256, status,
                     request_id, project_id)
                VALUES
                    (1601, '本人图片', '20230001', '张三', :managerId,
                     :campusId, NOW(), 1000, 'image/jpeg', 'photos/2026/favorite-mine.jpg',
                     :mineSha, 'AVAILABLE', NULL, NULL),
                    (1602, '同校区他人图片', '20230002', '李四', :adminId,
                     :campusId, NOW(), 1000, 'image/jpeg', 'photos/2026/favorite-other.jpg',
                     :otherSha, 'AVAILABLE', NULL, NULL),
                    (1603, '已参与需求中的他人图片', '20230002', '李四', :adminId,
                     :campusId, NOW(), 1000, 'image/jpeg', 'photos/2026/favorite-request-other.jpg',
                     :requestSha, 'AVAILABLE', 2960, :projectId)
                """)
                .param("managerId", managerUser.id())
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("projectId", testProject.getId())
                .param("mineSha", "7".repeat(64))
                .param("otherSha", "8".repeat(64))
                .param("requestSha", "9".repeat(64))
                .update();

        photoService.favorite(1601L, managerUser);
        assertThatThrownBy(() -> photoService.favorite(1602L, managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权收藏其他成员");
        assertThatThrownBy(() -> photoService.favorite(1603L, managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权收藏其他成员");

        var favorites = photoService.list(1, 20, null, null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, true, false, List.of(), managerUser);
        assertThat(favorites.items()).extracting(PhotoService.PhotoView::id)
                .containsExactly(1601L);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_favorite WHERE user_id=:userId")
                .param("userId", managerUser.id()).query(Long.class).single()).isEqualTo(1L);

        // Simulate a favorite retained from before the account was narrowed to
        // campus scope. A request filter must not make another uploader's stale
        // favorite reappear in the personal favorites feed.
        jdbc.sql("INSERT INTO photo_favorite(user_id, photo_id) VALUES (:userId, 1603)")
                .param("userId", managerUser.id()).update();
        var requestFavorites = photoService.list(1, 20, null, null, 2960L, null, null,
                null, null, PhotoStatus.AVAILABLE, false, true, false, List.of(), managerUser);
        assertThat(requestFavorites.items()).isEmpty();

        // A favorite relationship may outlive the photo's logical visibility.
        // The join must never resurrect a deleted photo or the stale favorite
        // from another uploader into the top-level favorites page.
        jdbc.sql("UPDATE photo SET deleted=TRUE WHERE id=1601").update();
        // Use a keyword to force a fresh MyBatis query after the out-of-band JDBC
        // update instead of reusing the transaction-local first-level cache.
        var favoritesAfterDelete = photoService.list(1, 20, "本人图片", null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, true, false, List.of(), managerUser);
        assertThat(favoritesAfterDelete.items()).isEmpty();
        assertThat(favoritesAfterDelete.total()).isZero();
    }

    @Test
    void favoritesOnly_shouldRequireGalleryViewEvenWithAProjectFilter() {
        var projectOnly = new AuthenticatedUser(
                ministerUser.id(), "project-only", "仅项目查看", UserRole.MINISTER, null, false,
                -30L, "PROJECT_ONLY", "仅项目查看", DataScope.GLOBAL,
                Set.of(PermissionCode.PROJECT_VIEW), Set.of());

        assertThatThrownBy(() -> photoService.list(
                1, 20, null, testProject.getId(), null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, true, false, List.of(), projectOnly))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权访问收藏图片列表");
    }

    @Test
    void getPhoto_asCampusManager_ofOthersPhoto_shouldThrowException() {
        // Given: 其他用户上传的照片
        jdbc.sql("""
                INSERT INTO photo
                    (id, request_id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1000, null, :projectId, '其他人的照片', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/other.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("campusId", testCampus.getId())
                .param("sha256", "f".repeat(64))
                .update();

        // When & Then: 校区负责人查看他人照片应该失败
        assertThatThrownBy(() -> photoService.get(1000L, managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权查看");
        assertThatThrownBy(() -> photoService.technicalInfo(1000L, managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权查看");
    }

    @Test
    void updatePhoto_shouldModifyMetadata() {
        // Given: 已存在的照片
        jdbc.sql("""
                INSERT INTO photo
                    (id, request_id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status, version)
                VALUES
                    (1001, null, :projectId, '原始标题', '20230001', '张三', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/test.jpg', :sha256, 'AVAILABLE', 1)
                """)
                .param("projectId", testProject.getId())
                .param("userId", managerUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "g".repeat(64))
                .update();

        // When: 更新照片元数据（拍摄者改选通讯录中的另一位成员 301=李四/20230002）
        PhotoService.Metadata metadata = new PhotoService.Metadata(
                "新标题", "新描述", 301L,
                LocalDateTime.now(), null, 1);
        var updated = photoService.update(1001L, metadata, managerUser);

        // Then: 元数据应该被更新
        assertThat(updated.title()).isEqualTo("新标题");
        assertThat(updated.description()).isEqualTo("新描述");
        assertThat(updated.photographerStudentId()).isEqualTo("20230002");
        assertThat(updated.photographerName()).isEqualTo("李四");
    }

    @Test
    void updateCampus_shouldOnlyAllowAdminAndSupportClearing() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status, version)
                VALUES
                    (1010, :projectId, 'legacy photo', 'legacy-1010', 'legacy user',
                     :userId, null, NOW(), 1000, 'image/jpeg', 'photos/legacy.jpg', :sha256, 'AVAILABLE', 1)
                """)
                .param("projectId", testProject.getId())
                .param("userId", managerUser.id())
                .param("sha256", "j".repeat(64))
                .update();

        assertThatThrownBy(() -> photoService.updateCampus(
                1010L, testCampus.getId(), 1, managerUser))
                .isInstanceOf(BusinessException.class);

        var assigned = photoService.updateCampus(1010L, testCampus.getId(), 1, adminUser);
        assertThat(assigned.campusId()).isEqualTo(testCampus.getId());

        var cleared = photoService.updateCampus(1010L, null, assigned.version(), adminUser);
        assertThat(cleared.campusId()).isNull();
    }

    @Test
    void deleteAdoptedPhoto_shouldAllowAdmin() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1011, :projectId, 'adopted photo', '20230001', 'photographer',
                     :userId, NOW(), 1000, 'image/jpeg', 'photos/adopted.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", managerUser.id())
                .param("sha256", "k".repeat(64))
                .update();
        jdbc.sql("""
                INSERT INTO adoption
                    (project_id, photo_id, photographer_student_id, photographer_name,
                     adopted_by, adopted_at, deleted)
                VALUES (:projectId, 1011, '20230001', 'photographer', :adminId, NOW(), false)
                """)
                .param("projectId", testProject.getId())
                .param("adminId", adminUser.id())
                .update();

        assertThatCode(() -> photoService.delete(1011L, adminUser)).doesNotThrowAnyException();
        assertThatThrownBy(() -> photoService.get(1011L, adminUser))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void listAndGet_shouldReturnActiveAdoptionCount() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1012, :projectId, 'adoption count photo', '20230001', 'photographer',
                     :userId, :campusId, NOW(), 1000, 'image/jpeg', 'photos/adoption-count.jpg',
                     :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "l".repeat(64))
                .update();
        jdbc.sql("""
                INSERT INTO adoption
                    (project_id, photo_id, photographer_student_id, photographer_name,
                     adopted_by, adopted_at, deleted)
                VALUES
                    (:projectId, 1012, '20230001', 'photographer', :adminId, NOW(), false)
                """)
                .param("projectId", testProject.getId())
                .param("adminId", adminUser.id())
                .update();

        linkPhotosToProjects();
        var listed = photoService.list(
                1, 20, null, testProject.getId(), null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), adminUser);

        assertThat(listed.items()).filteredOn(photo -> photo.id().equals(1012L))
                .singleElement()
                .extracting(PhotoService.PhotoView::adoptionCount)
                .isEqualTo(1L);
        assertThat(photoService.get(1012L, adminUser).adoptionCount()).isEqualTo(1L);
    }

    /**
     * 列表把归属项目与被引数整页批量查询后按图片分发，必须与逐张查（详情）的结果一致：
     * 一图多项目按项目 id 升序、软删除的项目不算、取消的采用不算、没有归属/采用的图片为空/0。
     */
    @Test
    void listBatchesRelatedProjectsAndAdoptionCountsPerPhotoOnOnePage() {
        ProjectEntity projectB = projectService.create("批量视图项目B", "描述", ProjectStatus.ACTIVE, adminUser);
        ProjectEntity removed = projectService.create("批量视图已删项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("UPDATE project SET deleted=TRUE WHERE id=:id").param("id", removed.getId()).update();
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2100, :projectA, '批量视图-两个项目', '20230001', '张三', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/batch-two.jpg', :sha1, 'AVAILABLE'),
                    (2101, :projectA, '批量视图-含已删项目', '20230001', '张三', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/batch-removed.jpg', :sha2, 'AVAILABLE'),
                    (2102, null, '批量视图-无归属', '20230001', '张三', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/batch-none.jpg', :sha3, 'AVAILABLE')
                """)
                .param("projectA", testProject.getId())
                .param("userId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha1", "r".repeat(64))
                .param("sha2", "s".repeat(64))
                .param("sha3", "t".repeat(64))
                .update();
        // 故意先插项目 B 再插主项目，确认返回顺序来自 ORDER BY 项目 id 而不是插入顺序。
        jdbc.sql("""
                INSERT INTO photo_project (photo_id, project_id)
                VALUES (2100, :projectB), (2100, :projectA), (2101, :removed), (2101, :projectA)
                """)
                .param("projectA", testProject.getId())
                .param("projectB", projectB.getId())
                .param("removed", removed.getId())
                .update();
        jdbc.sql("""
                INSERT INTO adoption
                    (project_id, photo_id, photographer_student_id, photographer_name,
                     adopted_by, adopted_at, deleted)
                VALUES
                    (:projectA, 2100, '20230001', '张三', :adminId, NOW(), false),
                    (:projectB, 2100, '20230001', '张三', :adminId, NOW(), false),
                    (:projectA, 2101, '20230001', '张三', :adminId, NOW(), true)
                """)
                .param("projectA", testProject.getId())
                .param("projectB", projectB.getId())
                .param("adminId", adminUser.id())
                .update();

        var page = photoService.list(1, 20, "批量视图", null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), adminUser);
        assertThat(page.items()).extracting(PhotoService.PhotoView::id)
                .containsExactlyInAnyOrder(2100L, 2101L, 2102L);
        var byId = page.items().stream().collect(java.util.stream.Collectors.toMap(
                PhotoService.PhotoView::id, java.util.function.Function.identity()));

        var twoProjects = byId.get(2100L);
        assertThat(twoProjects.relatedProjectIds()).containsExactly(testProject.getId(), projectB.getId());
        assertThat(twoProjects.relatedProjects()).containsExactly(
                new PhotoService.ProjectLink(testProject.getId(), "测试项目"),
                new PhotoService.ProjectLink(projectB.getId(), "批量视图项目B"));
        assertThat(twoProjects.adoptionCount()).isEqualTo(2L);

        var withRemovedProject = byId.get(2101L);
        assertThat(withRemovedProject.relatedProjectIds()).containsExactly(testProject.getId());
        assertThat(withRemovedProject.relatedProjects()).containsExactly(
                new PhotoService.ProjectLink(testProject.getId(), "测试项目"));
        assertThat(withRemovedProject.adoptionCount()).isZero();

        var unlinked = byId.get(2102L);
        assertThat(unlinked.relatedProjectIds()).isEmpty();
        assertThat(unlinked.relatedProjects()).isEmpty();
        assertThat(unlinked.adoptionCount()).isZero();

        // 详情仍按单张查询，结果必须与列表一致。
        for (var listed : page.items()) {
            var detail = photoService.get(listed.id(), adminUser);
            assertThat(detail.relatedProjectIds()).isEqualTo(listed.relatedProjectIds());
            assertThat(detail.relatedProjects()).isEqualTo(listed.relatedProjects());
            assertThat(detail.adoptionCount()).isEqualTo(listed.adoptionCount());
        }
    }

    @Test
    void listWithNoMatchingPhotosSkipsTheBatchLookups() {
        var empty = photoService.list(1, 20, "不存在的关键词-batch", null, null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), adminUser);
        assertThat(empty.items()).isEmpty();
        assertThat(empty.total()).isZero();
    }

    @Test
    void thumbnailUrl_shouldFallBackToTheFinishedObjectWhenNoPreviewExists() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key,
                     thumbnail_object_key, thumbnail_size, sha256, status)
                VALUES
                    (1013, :projectId, 'no preview', '20230001', 'photographer',
                     :userId, :campusId, NOW(), 1000, 'image/jpeg', 'photos/no-preview.jpg',
                     NULL, NULL, :sha256, 'AVAILABLE'),
                    (1014, :projectId, 'with preview', '20230001', 'photographer',
                     :userId, :campusId, NOW(), 1000, 'image/jpeg', 'photos/with-preview.jpg',
                     'thumbnails/generations/uploads/1014.jpg', 200, :otherSha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "m".repeat(64))
                .param("otherSha256", "n".repeat(64))
                .update();

        // A missing preview must not leave the gallery with a blank tile.
        assertThat(signedObjectKey(photoService.get(1013L, adminUser).thumbnailUrl()))
                .isEqualTo("photos/no-preview.jpg");
        assertThat(signedObjectKey(photoService.get(1014L, adminUser).thumbnailUrl()))
                .isEqualTo("thumbnails/generations/uploads/1014.jpg");
    }

    /** Reads the object key back out of a local-profile signed URL token. */
    private String signedObjectKey(String signedUrl) {
        assertThat(signedUrl).isNotNull();
        String token = signedUrl.substring(signedUrl.lastIndexOf('/') + 1);
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token),
                java.nio.charset.StandardCharsets.UTF_8);
        return payload.split("\n")[2];
    }

    @Test
    void archivePhoto_asMinister_shouldChangeStatus() {
        // Given: 可用的照片
        jdbc.sql("""
                INSERT INTO photo
                    (id, request_id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1002, null, :projectId, '测试照片', '20230001', '张三', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/test.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "h".repeat(64))
                .update();

        // When: 归档照片
        var archived = photoService.changeArchive(1002L, true, adminUser);

        // Then: 状态应该变为已归档
        assertThat(archived.status()).isEqualTo(PhotoStatus.ARCHIVED);
    }

    @Test
    void deletePhoto_asMinister_shouldMarkAsDeleted() {
        // Given: 已存在的照片
        jdbc.sql("""
                INSERT INTO photo
                    (id, request_id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1003, null, :projectId, '测试照片', '20230001', '张三', :userId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/test.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", managerUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "i".repeat(64))
                .update();

        // When: 删除照片
        photoService.delete(1003L, ministerUser);

        // Then: 照片应该被逻辑删除
        assertThatThrownBy(() -> photoService.get(1003L, managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("图片不存在");
    }


    /**
     * 图库可见范围（权限组的 photo_visibility）的三档行为。校区范围账号的历史行为是
     * "只看自己上传的"，现在由权限组决定；放宽可见范围不得连带放开写操作。
     */
    private AuthenticatedUser campusReader(PhotoVisibility visibility, CampusEntity... campuses) {
        Set<Long> campusIds = java.util.Arrays.stream(campuses)
                .map(CampusEntity::getId).collect(java.util.stream.Collectors.toSet());
        return new AuthenticatedUser(managerUser.id(), "test-manager", "测试负责人",
                UserRole.CAMPUS_MANAGER, testCampus.getId(), false, 77L, "CAMPUS_READER",
                "校区图库组", DataScope.CAMPUS, visibility,
                Set.of(PermissionCode.PHOTO_VIEW, PermissionCode.PHOTO_DOWNLOAD,
                        PermissionCode.PHOTO_DELETE, PermissionCode.PHOTO_UPLOAD),
                campusIds, null);
    }

    /** 本校区两张（本人 1801 / 同事 1802）+ 外校区一张（1803）。 */
    private CampusEntity seedVisibilityFixture() {
        CampusEntity otherCampus = campusService.create("VIS-OTHER", "可见范围外校区");
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1801, null, '本人图片', '20230001', '张三', :managerId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/vis-mine.jpg', :mine, 'AVAILABLE'),
                    (1802, null, '同校区同事图片', '20230001', '张三', :adminId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/vis-peer.jpg', :peer, 'AVAILABLE'),
                    (1803, null, '外校区图片', '20230001', '张三', :adminId, :otherCampusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/vis-other.jpg', :other, 'AVAILABLE')
                """)
                .param("managerId", managerUser.id())
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("otherCampusId", otherCampus.getId())
                .param("mine", "d".repeat(64))
                .param("peer", "e".repeat(64))
                .param("other", "f".repeat(64))
                .update();
        return otherCampus;
    }

    private List<Long> galleryIds(AuthenticatedUser user, boolean selectableOnly) {
        return photoService.list(1, 50, null, null, null, null, null, null, null,
                        PhotoStatus.AVAILABLE, false, false, selectableOnly, List.of(), user)
                .items().stream().map(PhotoService.PhotoView::id).toList();
    }

    @Test
    void galleryVisibilityFollowsThePermissionGroupSettingInsteadOfAlwaysBeingSelfOnly() {
        CampusEntity otherCampus = seedVisibilityFixture();

        assertThat(galleryIds(campusReader(PhotoVisibility.SELF, testCampus), false))
                .containsExactly(1801L);
        assertThat(galleryIds(campusReader(PhotoVisibility.CAMPUS, testCampus), false))
                .containsExactlyInAnyOrder(1801L, 1802L);
        assertThat(galleryIds(campusReader(PhotoVisibility.GLOBAL, testCampus), false))
                .containsExactlyInAnyOrder(1801L, 1802L, 1803L);

        // 授权了两个校区的账号，CAMPUS 档就能看到两个校区的全部图片。
        assertThat(galleryIds(campusReader(PhotoVisibility.CAMPUS, testCampus, otherCampus), false))
                .containsExactlyInAnyOrder(1801L, 1802L, 1803L);
    }

    @Test
    void wideningGalleryVisibilityAlsoOpensDetailAndDownloadButNeverWriteOperations() {
        seedVisibilityFixture();
        var selfOnly = campusReader(PhotoVisibility.SELF, testCampus);
        var campusWide = campusReader(PhotoVisibility.CAMPUS, testCampus);

        assertThatThrownBy(() -> photoService.get(1802L, selfOnly))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权查看其他成员");
        assertThatThrownBy(() -> photoService.download(1802L, selfOnly))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权下载");

        assertThat(photoService.get(1802L, campusWide).id()).isEqualTo(1802L);
        assertThat(photoService.download(1802L, campusWide).downloadUrl()).isNotEmpty();

        // 只放开"看"和"下载"：同事的图片仍然不能改、不能归档、不能删。
        assertThatThrownBy(() -> photoService.update(1802L, new PhotoService.Metadata(
                "改标题", null, photographerContactId, LocalDateTime.now(), List.of(), 1), campusWide))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权编辑");
        assertThatThrownBy(() -> photoService.changeArchive(1802L, true, campusWide))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权归档");
        assertThatThrownBy(() -> photoService.delete(1802L, campusWide))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权删除");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo WHERE id=1802 AND deleted=FALSE")
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void featuredSelectionListStaysInsideAuthorizedCampusesEvenWhenTheGalleryShowsEverything() {
        seedVisibilityFixture();
        var globalReader = campusReader(PhotoVisibility.GLOBAL, testCampus);

        // 图库看得到外校区的图片，选图弹窗却不该列出它——列出来点下去必然 403。
        assertThat(galleryIds(globalReader, true)).containsExactlyInAnyOrder(1801L, 1802L);
        assertThat(photoService.requireGallerySelectable(1802L, globalReader).getId()).isEqualTo(1802L);
        assertThatThrownBy(() -> photoService.requireGallerySelectable(1803L, globalReader))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权选用其他校区");

        // 反过来，可见范围收到"仅本人"也不该缩小选图范围：同校区同事的图片仍可选。
        var selfOnly = campusReader(PhotoVisibility.SELF, testCampus);
        assertThat(galleryIds(selfOnly, true)).containsExactlyInAnyOrder(1801L, 1802L);
        assertThat(photoService.requireGallerySelectable(1802L, selfOnly).getId()).isEqualTo(1802L);
    }

    /**
     * 在 {@link #seedVisibilityFixture} 之上补两张：同事替「李四」传的 1804（本校区）、
     * 外校区同事替「王五」传的 1805。上传账号还是那两个人，拍摄者却不是他们。
     */
    private void seedOtherPhotographers(CampusEntity otherCampus) {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1804, null, '同事替李四传的', '20230002', '李四', :adminId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/vis-lisi.jpg', :lisi, 'AVAILABLE'),
                    (1805, null, '外校区王五拍的', '20230003', '王五', :adminId, :otherCampusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/vis-wangwu.jpg', :wangwu, 'AVAILABLE')
                """)
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("otherCampusId", otherCampus.getId())
                .param("lisi", "g".repeat(64))
                .param("wangwu", "h".repeat(64))
                .update();
    }

    private List<Long> idsByPhotographer(AuthenticatedUser user, PhotoStatus status, String... photographers) {
        return photoService.list(1, 50, null, null, null, null, null, null, null,
                        status, false, false, false, List.of(), List.of(photographers), user)
                .items().stream().map(PhotoService.PhotoView::id).toList();
    }

    /**
     * 「按拍摄者筛选」认的是图片上的拍摄者，不是上传账号：同一个人传的图片可以是不同的人拍的，
     * 同一个人拍的图片也可以是不同的人传的。
     */
    @Test
    void photographerFilterMatchesThePhotographerOnThePhotoNotTheUploadingAccount() {
        seedOtherPhotographers(seedVisibilityFixture());
        var campusWide = campusReader(PhotoVisibility.CAMPUS, testCampus);

        // 张三的两张是两个账号传的，都要出来；同事账号替李四传的那张不算张三的。
        assertThat(idsByPhotographer(campusWide, PhotoStatus.AVAILABLE, "张三"))
                .containsExactlyInAnyOrder(1801L, 1802L);
        assertThat(idsByPhotographer(campusWide, PhotoStatus.AVAILABLE, "李四")).containsExactly(1804L);
        // 多选是「任意其一」。
        assertThat(idsByPhotographer(campusWide, PhotoStatus.AVAILABLE, "张三", "李四"))
                .containsExactlyInAnyOrder(1801L, 1802L, 1804L);
        // 精确匹配：「张」不是任何人的名字。
        assertThat(idsByPhotographer(campusWide, PhotoStatus.AVAILABLE, "张")).isEmpty();
        // 不筛就是全部。
        assertThat(idsByPhotographer(campusWide, PhotoStatus.AVAILABLE))
                .containsExactlyInAnyOrder(1801L, 1802L, 1804L);
    }

    /**
     * 「按拍摄者筛选」的候选必须与列表共用一套可见范围：下拉框里绝不能出现选了以后必然是
     * 空列表的人，也不能借着下拉框泄露本账号看不到的图片上的拍摄者。
     */
    @Test
    void photographerFilterOptionsFollowTheSameVisibilityRulesAsTheGallery() {
        seedOtherPhotographers(seedVisibilityFixture());

        // 只看本人上传：自己只传过张三的图，同事替李四传的不该从这里漏出去。
        assertThat(photoService.photographers(false, campusReader(PhotoVisibility.SELF, testCampus)))
                .containsExactly("张三");
        // 授权校区内：多出同事传的李四，外校区的王五仍然看不到。
        assertThat(photoService.photographers(false, campusReader(PhotoVisibility.CAMPUS, testCampus)))
                .containsExactlyInAnyOrder("张三", "李四");
        // 全站可见：外校区的王五这时才出现。
        assertThat(photoService.photographers(false, campusReader(PhotoVisibility.GLOBAL, testCampus)))
                .containsExactlyInAnyOrder("张三", "李四", "王五");

        // 候选和实际筛选结果必须对得上：看不到的人选了也是空的。
        assertThat(idsByPhotographer(campusReader(PhotoVisibility.CAMPUS, testCampus), PhotoStatus.AVAILABLE, "王五"))
                .isEmpty();
    }

    /** 候选不跟随状态筛选：归档的图片得还能按拍摄者找回来。 */
    @Test
    void photographerFilterOptionsCoverEveryStatus() {
        seedVisibilityFixture();
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1806, null, '归档图片', '20230004', '已毕业的同学', :adminId, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/vis-archived.jpg', :sha256, 'ARCHIVED')
                """)
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "i".repeat(64))
                .update();

        var campusWide = campusReader(PhotoVisibility.CAMPUS, testCampus);
        // 1806 是 ARCHIVED，默认的 AVAILABLE 视图里看不到它——但下拉框里得留着它的拍摄者，
        // 否则「切到已归档再按人筛」这条路走不通。
        assertThat(photoService.photographers(false, campusWide)).contains("已毕业的同学");
        assertThat(idsByPhotographer(campusWide, PhotoStatus.AVAILABLE, "已毕业的同学")).isEmpty();
        assertThat(idsByPhotographer(campusWide, PhotoStatus.ARCHIVED, "已毕业的同学")).containsExactly(1806L);
    }

    @Test
    void selectableOnlyListingStillRequiresGalleryAccess() {
        seedVisibilityFixture();
        var noGallery = new AuthenticatedUser(managerUser.id(), "no-gallery", "无图库权限账号",
                UserRole.CAMPUS_MANAGER, testCampus.getId(), false, 78L, "NO_GALLERY",
                "无图库组", DataScope.CAMPUS, PhotoVisibility.GLOBAL,
                Set.of(PermissionCode.PROJECT_VIEW), Set.of(testCampus.getId()), null);

        assertThatThrownBy(() -> galleryIds(noGallery, true))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权访问图库图片");
    }


    /** 需求 2955 的图片 1804，`accepted` 决定当前负责人是否已接单。 */
    private void seedRequestPhoto(boolean accepted) {
        jdbc.sql("""
                INSERT INTO photo_request(id, project_id, title, campus_id, deadline, status, created_by)
                VALUES (2955, :projectId, '别人接的需求', :campusId,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """).param("projectId", testProject.getId()).param("campusId", testCampus.getId())
                .param("adminId", adminUser.id()).update();
        jdbc.sql("""
                INSERT INTO photo
                    (id, request_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES (1804, 2955, '别人接的需求图', '20230001', '张三', :adminId, :campusId,
                        NOW(), 1000, 'image/jpeg', 'photos/2026/vis-req.jpg', :sha256, 'AVAILABLE')
                """).param("adminId", adminUser.id()).param("campusId", testCampus.getId())
                .param("sha256", "g".repeat(64)).update();
        if (accepted) {
            jdbc.sql("""
                    INSERT INTO request_participant(request_id, user_id, accepted_at)
                    VALUES (2955, :userId, CURRENT_TIMESTAMP)
                    """).param("userId", managerUser.id()).update();
        }
    }

    /**
     * 需求图片只对该需求的参与人可见，这条规则不随图库可见范围放宽。以前"只看本人上传"
     * 顺带满足了它（往需求里传图本来就得先接单），现在必须在列表里显式过滤——列表和详情
     * 必须一致，否则列表会摆出点进去必然 403 的图片。
     *
     * <p>接单后的正向用例拆成了单独一个测试：同一个事务里 MyBatis 的一级缓存会把第一次
     * 列表查询的结果缓存住，而参与人是用裸 SQL 插的（不经过 MyBatis，不会刷新缓存），
     * 在同一个测试里"先查再插再查"只会读回缓存，测不出真实行为。</p>
     */
    @Test
    void wideGalleryVisibilityStillHidesRequestPhotosOfRequestsTheAccountNeverAccepted() {
        seedVisibilityFixture();
        seedRequestPhoto(false);
        var campusWide = campusReader(PhotoVisibility.CAMPUS, testCampus);

        assertThat(galleryIds(campusWide, false)).doesNotContain(1804L).contains(1801L, 1802L);
        assertThatThrownBy(() -> photoService.get(1804L, campusWide))
                .isInstanceOf(BusinessException.class).hasMessageContaining("仅已接受需求的参与人");
        assertThatThrownBy(() -> photoService.favorite(1804L, campusWide))
                .isInstanceOf(BusinessException.class).hasMessageContaining("仅已接受需求的参与人");
    }

    @Test
    void acceptedRequestPhotosStayVisibleToCampusScopedParticipants() {
        seedVisibilityFixture();
        seedRequestPhoto(true);
        var campusWide = campusReader(PhotoVisibility.CAMPUS, testCampus);

        assertThat(galleryIds(campusWide, false)).contains(1801L, 1802L, 1804L);
        assertThat(photoService.get(1804L, campusWide).id()).isEqualTo(1804L);
    }

    @Test
    void deletePhoto_asCampusManager_shouldBeForbidden() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1004, :projectId, 'manager photo', '20230001', 'photographer',
                     :userId, :campusId, NOW(), 1000, 'image/jpeg', 'photos/manager.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("userId", managerUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "m".repeat(64))
                .update();

        assertThatThrownBy(() -> photoService.delete(1004L, managerUser))
                .isInstanceOf(BusinessException.class);
        assertThat(photoService.get(1004L, managerUser).id()).isEqualTo(1004L);
    }

    @Test
    void campusScopedCustomPermissionsCannotBypassGalleryOwnershipOrProjectParticipation() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1005, :projectId, 'other member photo', '20230001', 'photographer',
                     :adminId, :campusId, NOW(), 1000, 'image/jpeg', 'photos/other-member.jpg',
                     :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("adminId", adminUser.id())
                .param("campusId", testCampus.getId())
                .param("sha256", "o".repeat(64))
                .update();
        jdbc.sql("INSERT INTO photo_project(photo_id, project_id) VALUES (1005, :projectId)")
                .param("projectId", testProject.getId()).update();
        var custom = new AuthenticatedUser(managerUser.id(), "custom", "自定义校区账号",
                UserRole.CAMPUS_MANAGER, testCampus.getId(), false, 99L, "CUSTOM_SCOPED",
                "自定义校区组", DataScope.CAMPUS,
                Set.of(PermissionCode.PHOTO_DELETE, PermissionCode.PROJECT_DOWNLOAD),
                Set.of(testCampus.getId()));

        assertThatThrownBy(() -> photoService.delete(1005L, custom))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权删除");
        assertThatThrownBy(() -> photoService.download(1005L, custom))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权下载");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo WHERE id=1005 AND deleted=FALSE")
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void requestParticipantCanBatchDeleteMultipleRequestPhotosAtomically() {
        jdbc.sql("""
                INSERT INTO photo_request(id, project_id, title, campus_id, deadline, status, created_by)
                VALUES (2902, :projectId, '批量图片需求', :campusId,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """).param("projectId", testProject.getId()).param("campusId", testCampus.getId())
                .param("adminId", adminUser.id()).update();
        jdbc.sql("""
                INSERT INTO request_participant(request_id, user_id, accepted_at)
                VALUES (2902, :userId, CURRENT_TIMESTAMP)
                """).param("userId", managerUser.id()).update();
        jdbc.sql("""
                INSERT INTO photo(id, request_id, project_id, title, photographer_student_id,
                                  photographer_name, uploaded_by, campus_id, taken_at, size,
                                  content_type, object_key, sha256, status)
                VALUES
                    (1006, 2902, :projectId, '需求图一', '20230001', '张三', :adminId,
                     :campusId, NOW(), 100, 'image/jpeg', 'photos/request-one.jpg', :sha1, 'AVAILABLE'),
                    (1007, 2902, :projectId, '需求图二', '20230002', '李四', :userId,
                     :campusId, NOW(), 100, 'image/jpeg', 'photos/request-two.jpg', :sha2, 'AVAILABLE')
                """).param("projectId", testProject.getId()).param("adminId", adminUser.id())
                .param("userId", managerUser.id()).param("campusId", testCampus.getId())
                .param("sha1", "p".repeat(64)).param("sha2", "q".repeat(64)).update();

        photoService.batchDelete(List.of(1006L, 1007L), managerUser);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo WHERE id IN (1006,1007) AND deleted=FALSE")
                .query(Long.class).single()).isZero();
    }

    @Test
    void listPhotos_shouldUseMembershipTable_soOnePhotoAppearsInMultipleProjects() {
        // Given: 第二个项目 B，和一张“主项目=testProject”的照片
        ProjectEntity projectB = projectService.create(
                "项目B", "另一个项目", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (1500, :projectId, '多归属照片', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/multi.jpg', :sha256, 'AVAILABLE')
                """)
                .param("projectId", testProject.getId())
                .param("campusId", testCampus.getId())
                .param("sha256", "n".repeat(64))
                .update();
        // 该照片同时归属 testProject 与 项目B（一图多项目）
        jdbc.sql("INSERT INTO photo_project (photo_id, project_id) VALUES (1500, :a), (1500, :b)")
                .param("a", testProject.getId()).param("b", projectB.getId())
                .update();

        // When & Then: 两个项目的相册都能查到这张照片
        var inA = photoService.list(1, 20, null, testProject.getId(), null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), adminUser);
        var inB = photoService.list(1, 20, null, projectB.getId(), null, null, null,
                null, null, PhotoStatus.AVAILABLE, false, false, false, List.of(), adminUser);
        assertThat(inA.items()).extracting(PhotoService.PhotoView::id).contains(1500L);
        assertThat(inB.items()).extracting(PhotoService.PhotoView::id).contains(1500L);
    }

    @Test
    void createTicket_shouldCreateMembershipLink() {
        var ticket = photoService.createTicket(new PhotoService.CreateTicket(
                null, testProject.getId(), "linked.jpg", "image/jpeg", 1024L,
                "o".repeat(64), photographerContactId, LocalDateTime.now()), adminUser);

        Long links = jdbc.sql(
                "SELECT COUNT(*) FROM photo_project WHERE photo_id=:pid AND project_id=:prj")
                .param("pid", ticket.photoId())
                .param("prj", testProject.getId())
                .query(Long.class).single();
        assertThat(links).isEqualTo(1L);
    }

    @Test
    void createTicket_withPhotographerFromAnotherCampus_shouldThrow() {
        // 另一个校区及其通讯录成员
        CampusEntity otherCampus = campusService.create("OTHER", "其他校区");
        jdbc.sql("""
                INSERT INTO campus_member (id, campus_id, student_id, name, enabled, version, deleted)
                VALUES (400, :campusId, '99990001', '王五', true, 1, false)
                """).param("campusId", otherCampus.getId()).update();

        // 校区负责人图库上传的校区为其本校区，选用其他校区的拍摄者应被拒绝
        PhotoService.CreateTicket command = new PhotoService.CreateTicket(
                null, null, "cross.jpg", "image/jpeg", 1024L,
                "1".repeat(64), 400L, LocalDateTime.now());

        assertThatThrownBy(() -> photoService.createTicket(command, managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("校区通讯录");
    }

    @Test
    void listAndProjectPhotoCountHideFailedProcessingPhotos() {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key,
                     sha256, status, failure_reason)
                VALUES
                    (1901, :projectId, '正常可用图', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/ok.jpg', :shaOk, 'AVAILABLE', NULL),
                    (1902, :projectId, '处理中图', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/proc.jpg', :shaProc, 'PROCESSING', NULL),
                    (1903, :projectId, '正在上传图', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/up.jpg', :shaUp, 'UPLOADING', NULL),
                    (1904, :projectId, '处理失败图', '20230001', '张三', 200, :campusId,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/fail.jpg', :shaFail, 'UPLOADING',
                     '这张图片是分辨率很高的渐进式 JPEG，超出了服务器的解码内存上限。')
                """)
                .param("projectId", testProject.getId())
                .param("campusId", testCampus.getId())
                .param("shaOk", "a".repeat(63) + "1")
                .param("shaProc", "a".repeat(63) + "2")
                .param("shaUp", "a".repeat(63) + "3")
                .param("shaFail", "a".repeat(63) + "4")
                .update();
        linkPhotosToProjects();

        // includeAllStatuses=true（项目相册 / 需求列表）与 status=UPLOADING 均不返回处理失败的图片。
        var allInProject = photoService.list(1, 20, null, testProject.getId(), null, null, null,
                null, null, null, true, false, false, List.of(), adminUser);
        assertThat(allInProject.items()).extracting(PhotoService.PhotoView::id)
                .containsExactlyInAnyOrder(1901L, 1902L, 1903L);

        var uploadingOnly = photoService.list(1, 20, null, testProject.getId(), null, null, null,
                null, null, PhotoStatus.UPLOADING, false, false, false, List.of(), adminUser);
        assertThat(uploadingOnly.items()).extracting(PhotoService.PhotoView::id)
                .containsExactly(1903L);

        // 项目详情的 photoCount 与相册列表一致，不把处理失败的图片算进去。
        var detail = projectService.getDetail(testProject.getId(), adminUser);
        assertThat(detail.photoCount()).isEqualTo(3L);
    }
}
