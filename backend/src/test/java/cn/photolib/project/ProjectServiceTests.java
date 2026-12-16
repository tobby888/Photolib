package cn.photolib.project;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.error.BusinessException;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

/**
 * 项目服务测试
 * 测试项目创建、状态流转、项目管理等功能
 */
@SpringBootTest
@Transactional
class ProjectServiceTests {
    @Autowired
    private ProjectService projectService;
    @Autowired
    private JdbcClient jdbc;

    private AuthenticatedUser adminUser;
    private AuthenticatedUser ministerUser;
    private AuthenticatedUser managerUser;

    @BeforeEach
    void setUp() {
        // 创建测试用户
        jdbc.sql("INSERT INTO campus (id, code, name, enabled) VALUES (901, 'PROJECT-TEST', '测试校区', true)")
                .update();
        jdbc.sql("""
                INSERT INTO app_user
                    (id, username, password_hash, display_name, role, campus_id, enabled, must_change_password)
                VALUES
                    (100, 'test-admin', 'hash', '测试管理员', 'ADMIN', null, true, false),
                    (101, 'test-minister', 'hash', '测试部长', 'MINISTER', null, true, false),
                    (102, 'test-manager', 'hash', '测试负责人', 'CAMPUS_MANAGER', 901, true, false)
                """).update();

        adminUser = new AuthenticatedUser(
                100L, "test-admin", "测试管理员", UserRole.ADMIN, null, false);
        ministerUser = new AuthenticatedUser(
                101L, "test-minister", "测试部长", UserRole.MINISTER, null, false);
        managerUser = new AuthenticatedUser(
                102L, "test-manager", "测试负责人", UserRole.CAMPUS_MANAGER, 901L, false);
    }

    @Test
    void createProject_shouldReturnProjectWithActiveStatus() {
        // When: 创建新项目
        var project = projectService.create(
                "新项目", "项目描述", ProjectStatus.ACTIVE, adminUser);

        // Then: 项目应该被创建
        assertThat(project.getId()).isNotNull();
        assertThat(project.getTitle()).isEqualTo("新项目");
        assertThat(project.getDescription()).isEqualTo("项目描述");
        assertThat(project.getStatus()).isEqualTo(ProjectStatus.ACTIVE);
        assertThat(project.getCreatedBy()).isEqualTo(adminUser.id());
    }

    @Test
    void updateProject_shouldModifyProjectInfo() {
        // Given: 已存在的项目
        var project = projectService.create(
                "原始标题", "原始描述", ProjectStatus.ACTIVE, adminUser);

        // When: 更新项目
        var updated = projectService.update(
                project.getId(),
                "新标题", "新描述", 1, adminUser);

        // Then: 信息应该被更新
        assertThat(updated.getTitle()).isEqualTo("新标题");
        assertThat(updated.getDescription()).isEqualTo("新描述");
    }

    @Test
    void updateProject_withWrongVersion_shouldThrowException() {
        // Given: 已存在的项目
        var project = projectService.create(
                "测试项目", "描述", ProjectStatus.ACTIVE, adminUser);

        // When & Then: 使用错误的版本号应该失败
        assertThatThrownBy(() -> projectService.update(
                project.getId(),
                "新标题", "新描述", 999, adminUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("已被其他操作修改");
    }

    @Test
    void completeProject_shouldChangeStatusToCompleted() {
        // Given: 进行中的项目
        var project = projectService.create(
                "测试项目", "描述", ProjectStatus.ACTIVE, adminUser);

        // When: 完成项目
        var completed = projectService.changeStatus(
                project.getId(), ProjectStatus.COMPLETED, 1, adminUser);

        // Then: 状态应该变为已完成
        assertThat(completed.getStatus()).isEqualTo(ProjectStatus.COMPLETED);
    }

    @Test
    void completeProject_shouldEndOpenRequests() {
        var project = projectService.create("完成选题", "描述", ProjectStatus.ACTIVE, adminUser);
        insertRequest(9201L, project.getId(), "DRAFT");
        insertRequest(9202L, project.getId(), "PUBLISHED");
        insertRequest(9203L, project.getId(), "ACCEPTED");
        insertRequest(9204L, project.getId(), "SUBMITTED");
        insertRequest(9205L, project.getId(), "COMPLETED");
        insertRequest(9206L, project.getId(), "CANCELLED");
        var other = projectService.create("其他选题", "描述", ProjectStatus.ACTIVE, adminUser);
        insertRequest(9207L, other.getId(), "ACCEPTED");

        projectService.changeStatus(project.getId(), ProjectStatus.COMPLETED, 1, adminUser);

        assertThat(requestStatus(9201L)).isEqualTo("CANCELLED");
        assertThat(requestStatus(9202L)).isEqualTo("CANCELLED");
        assertThat(requestStatus(9203L)).isEqualTo("COMPLETED");
        assertThat(requestStatus(9204L)).isEqualTo("COMPLETED");
        assertThat(requestStatus(9205L)).isEqualTo("COMPLETED");
        assertThat(requestStatus(9206L)).isEqualTo("CANCELLED");
        assertThat(requestStatus(9207L)).isEqualTo("ACCEPTED");
        assertThat(jdbc.sql("SELECT cancel_reason FROM photo_request WHERE id=9202")
                .query(String.class).single()).contains("所属选题已完成");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_request WHERE id IN (9203, 9204) AND completed_at IS NOT NULL")
                .query(Long.class).single()).isEqualTo(2L);
        // 已经结束的需求原样保留，版本号不动
        assertThat(jdbc.sql("SELECT version FROM photo_request WHERE id=9206")
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void cancelProject_shouldCancelAllOpenRequests() {
        var project = projectService.create("取消选题", "描述", ProjectStatus.ACTIVE, adminUser);
        insertRequest(9211L, project.getId(), "PUBLISHED");
        insertRequest(9212L, project.getId(), "ACCEPTED");
        insertRequest(9213L, project.getId(), "SUBMITTED");
        insertRequest(9214L, project.getId(), "COMPLETED");

        projectService.changeStatus(project.getId(), ProjectStatus.CANCELLED, 1, adminUser);

        assertThat(requestStatus(9211L)).isEqualTo("CANCELLED");
        assertThat(requestStatus(9212L)).isEqualTo("CANCELLED");
        assertThat(requestStatus(9213L)).isEqualTo("CANCELLED");
        assertThat(requestStatus(9214L)).isEqualTo("COMPLETED");
        assertThat(jdbc.sql("SELECT cancel_reason FROM photo_request WHERE id=9213")
                .query(String.class).single()).contains("所属选题已取消");
    }

    @Test
    void completeProject_twice_shouldThrowException() {
        // Given: 已完成的项目
        var project = projectService.create(
                "测试项目", "描述", ProjectStatus.ACTIVE, adminUser);
        projectService.changeStatus(project.getId(), ProjectStatus.COMPLETED, 1, adminUser);

        // When & Then: 重复完成应该失败
        assertThatThrownBy(() -> projectService.changeStatus(
                project.getId(), ProjectStatus.COMPLETED, 1, adminUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不允许的项目状态流转");
    }

    @Test
    void reopenProject_shouldChangeStatusBackToActive() {
        // Given: 已完成的项目
        var project = projectService.create(
                "测试项目", "描述", ProjectStatus.ACTIVE, adminUser);
        projectService.changeStatus(project.getId(), ProjectStatus.COMPLETED, 1, adminUser);

        // When: 重新开放项目
        var reopened = projectService.reopen(project.getId(), 2);

        // Then: 状态应该变回进行中
        assertThat(reopened.getStatus()).isEqualTo(ProjectStatus.ACTIVE);
    }

    @Test
    void deleteProject_shouldMarkAsDeleted() {
        // Given: 已存在的项目
        var project = projectService.create(
                "测试项目", "描述", ProjectStatus.ACTIVE, adminUser);

        // When: 删除项目
        projectService.delete(project.getId(), adminUser);

        // Then: 项目应该无法查询到（逻辑删除）
        assertThatThrownBy(() -> projectService.get(project.getId()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("项目不存在");
    }

    @Test
    void listProjects_shouldReturnFilteredResults() {
        // Given: 创建多个项目
        projectService.create("项目A", "描述A", ProjectStatus.ACTIVE, adminUser);
        projectService.create("项目B", "描述B", ProjectStatus.ACTIVE, adminUser);
        var completedProject = projectService.create(
                "项目C", "描述C", ProjectStatus.ACTIVE, adminUser);
        projectService.changeStatus(completedProject.getId(), ProjectStatus.COMPLETED, 1, adminUser);

        // When: 查询进行中的项目
        var activeProjects = projectService.list(1, 20, null, ProjectStatus.ACTIVE, adminUser);

        // Then: 应该只返回进行中的项目
        assertThat(activeProjects.items())
                .allMatch(p -> p.getStatus() == ProjectStatus.ACTIVE);
        assertThat(activeProjects.items().size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void getProjectDetail_shouldIncludeRequestCount() {
        // Given: 创建项目
        var project = projectService.create(
                "测试项目", "描述", ProjectStatus.ACTIVE, adminUser);

        // When: 获取项目详情
        var detail = projectService.getDetail(project.getId(), adminUser);

        // Then: 应该包含请求统计信息
        assertThat(detail.id()).isEqualTo(project.getId());
        assertThat(detail.title()).isEqualTo("测试项目");
        assertThat(detail.requestCount()).isZero(); // 新项目没有需求
    }

    @Test
    void getProjectDetail_photoCount_shouldCountViaMembershipTable() {
        var project = projectService.create("统计项目", "描述", ProjectStatus.ACTIVE, adminUser);
        // 两张照片：一张管理员上传、一张校区负责人上传，都归属该项目
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2001, :pid, '照片1', '20230001', '张三', 100, null,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/c1.jpg', :s1, 'AVAILABLE'),
                    (2002, :pid, '照片2', '20230002', '李四', 102, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/c2.jpg', :s2, 'AVAILABLE')
                """)
                .param("pid", project.getId())
                .param("s1", "a".repeat(64))
                .param("s2", "b".repeat(64))
                .update();
        jdbc.sql("INSERT INTO photo_project (photo_id, project_id) VALUES (2001, :pid), (2002, :pid)")
                .param("pid", project.getId()).update();

        // 让校区负责人对该项目可见：一条其参与的需求
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES (2100, :pid, '需求', 901, 1,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', 100)
                """).param("pid", project.getId()).update();
        jdbc.sql("""
                INSERT INTO request_participant (request_id, user_id, accepted_at)
                VALUES (2100, 102, NOW())
                """).update();

        // admin 看到全项目 2 张
        assertThat(projectService.getDetail(project.getId(), adminUser).photoCount()).isEqualTo(2L);
        // 校区负责人 scopedSummary 只数自己上传的 1 张
        assertThat(projectService.getDetail(project.getId(), managerUser).photoCount()).isEqualTo(1L);
    }

    @Test
    void list_shouldFillCardCountsMatchingDetail() {
        var project = projectService.create("卡片统计项目", "描述", ProjectStatus.ACTIVE, adminUser);
        var empty = projectService.create("空项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name,
                     uploaded_by, campus_id, taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2011, :pid, '照片1', '20230001', '张三', 100, null,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/l1.jpg', :s1, 'AVAILABLE'),
                    (2012, :pid, '照片2', '20230002', '李四', 102, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/l2.jpg', :s2, 'AVAILABLE')
                """)
                .param("pid", project.getId())
                .param("s1", "d".repeat(64))
                .param("s2", "e".repeat(64))
                .update();
        jdbc.sql("INSERT INTO photo_project (photo_id, project_id) VALUES (2011, :pid), (2012, :pid)")
                .param("pid", project.getId()).update();
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES (2110, :pid, '需求1', 901, 1, DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', 100),
                       (2111, :pid, '需求2', 901, 1, DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'PUBLISHED', 100)
                """).param("pid", project.getId()).update();
        jdbc.sql("""
                INSERT INTO request_participant (request_id, user_id, accepted_at)
                VALUES (2110, 102, NOW())
                """).update();

        var adminCards = projectService.list(1, 50, null, null, adminUser).items();
        var adminCard = adminCards.stream().filter(p -> p.getId().equals(project.getId())).findFirst().orElseThrow();
        var adminDetail = projectService.getDetail(project.getId(), adminUser);
        assertThat(adminCard.getPhotoCount()).isEqualTo(2L).isEqualTo(adminDetail.photoCount());
        assertThat(adminCard.getRequestCount()).isEqualTo(2L).isEqualTo(adminDetail.requestCount());
        var emptyCard = adminCards.stream().filter(p -> p.getId().equals(empty.getId())).findFirst().orElseThrow();
        assertThat(emptyCard.getPhotoCount()).isZero();
        assertThat(emptyCard.getRequestCount()).isZero();

        // 校区负责人只数自己参与的需求和自己上传的图片，和详情口径一致
        var managerCard = projectService.list(1, 50, null, null, managerUser).items().stream()
                .filter(p -> p.getId().equals(project.getId())).findFirst().orElseThrow();
        var managerDetail = projectService.getDetail(project.getId(), managerUser);
        assertThat(managerCard.getPhotoCount()).isEqualTo(1L).isEqualTo(managerDetail.photoCount());
        assertThat(managerCard.getRequestCount()).isEqualTo(1L).isEqualTo(managerDetail.requestCount());
    }

    @Test
    void addPhotos_shouldAddToAlbumWithoutCreatingAdoption() {
        var project = projectService.create("图库项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by, campus_id,
                     taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2201, '图库照片', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/gallery.jpg', :sha256, 'AVAILABLE')
                """)
                .param("sha256", "c".repeat(64))
                .update();

        projectService.addPhotos(project.getId(), List.of(2201L), adminUser);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE photo_id=2201 AND project_id=:projectId")
                .param("projectId", project.getId()).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM adoption WHERE photo_id=2201 AND project_id=:projectId AND deleted=0")
                .param("projectId", project.getId()).query(Integer.class).single()).isZero();
        assertThat(projectService.getDetail(project.getId(), adminUser).photoCount()).isEqualTo(1L);
        assertThat(projectService.getDetail(project.getId(), adminUser).adoptionCount()).isZero();
    }

    @Test
    void minister_shouldAddAvailablePhotoToProjectAlbum() {
        var project = projectService.create("部长选题项目", "描述", ProjectStatus.ACTIVE, ministerUser);
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by, campus_id,
                     taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2202, '部长添加的图库照片', '20230002', '李四', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/minister-gallery.jpg', :sha256, 'AVAILABLE')
                """)
                .param("sha256", "f".repeat(64))
                .update();

        projectService.addPhotos(project.getId(), List.of(2202L), ministerUser);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE photo_id=2202 AND project_id=:projectId")
                .param("projectId", project.getId()).query(Integer.class).single()).isEqualTo(1);
        assertThat(projectService.getDetail(project.getId(), ministerUser).photoCount()).isEqualTo(1L);
    }

    @Test
    void addPhotos_shouldIgnoreExistingMembershipAndStillAddNewPhotos() {
        var project = projectService.create("幂等相册项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by, campus_id,
                     taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2211, '已在相册', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/existing.jpg', :firstSha, 'AVAILABLE'),
                    (2212, '新图片', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/new.jpg', :secondSha, 'AVAILABLE')
                """)
                .param("firstSha", "d".repeat(64))
                .param("secondSha", "e".repeat(64))
                .update();
        jdbc.sql("INSERT INTO photo_project (photo_id, project_id) VALUES (2211, :projectId)")
                .param("projectId", project.getId())
                .update();

        projectService.addPhotos(project.getId(), List.of(2211L, 2212L), adminUser);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE project_id=:projectId")
                .param("projectId", project.getId())
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(projectService.getDetail(project.getId(), adminUser).photoCount()).isEqualTo(2L);
        assertThat(projectService.getDetail(project.getId(), adminUser).adoptionCount()).isZero();
    }

    @Test
    void removePhotos_shouldOnlyUnlinkLibraryPhotosAndSkipAdoptedOrUploadedHere() {
        var project = projectService.create("移除图片项目", "描述", ProjectStatus.ACTIVE, adminUser);
        var other = projectService.create("另一个项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name, uploaded_by, campus_id,
                     taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2221, NULL, '图库添加的', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/r1.jpg', :sha1, 'AVAILABLE'),
                    (2222, NULL, '已采纳的', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/r2.jpg', :sha2, 'AVAILABLE'),
                    (2223, :projectId, '本选题上传的', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/r3.jpg', :sha3, 'AVAILABLE')
                """)
                .param("projectId", project.getId())
                .param("sha1", "1".repeat(64))
                .param("sha2", "2".repeat(64))
                .param("sha3", "3".repeat(64))
                .update();
        jdbc.sql("""
                INSERT INTO photo_project (photo_id, project_id) VALUES
                    (2221, :projectId), (2222, :projectId), (2223, :projectId), (2221, :otherId)
                """)
                .param("projectId", project.getId())
                .param("otherId", other.getId())
                .update();
        jdbc.sql("""
                INSERT INTO adoption
                    (project_id, photo_id, photographer_student_id, photographer_name, adopted_by, adopted_at)
                VALUES (:projectId, 2222, '20230001', '张三', 100, NOW())
                """)
                .param("projectId", project.getId())
                .update();

        // 2299 不存在、2221 重复：都不应报错。
        var result = projectService.removePhotos(project.getId(), List.of(2221L, 2222L, 2223L, 2221L, 2299L),
                adminUser);

        assertThat(result.removed()).isEqualTo(1);
        assertThat(result.skippedAdopted()).isEqualTo(1);
        assertThat(result.skippedUploadedHere()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT photo_id FROM photo_project WHERE project_id=:projectId ORDER BY photo_id")
                .param("projectId", project.getId()).query(Long.class).list()).containsExactly(2222L, 2223L);
        // 别的选题里的归属、图片本身都不受影响。
        assertThat(jdbc.sql("SELECT COUNT(*) FROM photo_project WHERE photo_id=2221 AND project_id=:otherId")
                .param("otherId", other.getId()).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT deleted FROM photo WHERE id=2221").query(Boolean.class).single()).isFalse();
        assertThat(projectService.getDetail(project.getId(), adminUser).photoCount()).isEqualTo(2L);

        // 再移一次是幂等的。
        assertThat(projectService.removePhotos(project.getId(), List.of(2221L), adminUser).removed()).isZero();
    }

    /** 2251 图库加进来的、2252 已在目标里、2253 在本选题被采用、2254 在本选题上传、2255 还在处理、2256 不在本相册。 */
    private void insertTransferFixture(Long sourceId, Long targetId) {
        jdbc.sql("""
                INSERT INTO photo
                    (id, project_id, title, photographer_student_id, photographer_name, uploaded_by, campus_id,
                     taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2251, NULL, '图库加进来的', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/t1.jpg', :sha1, 'AVAILABLE'),
                    (2252, NULL, '目标里已有', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/t2.jpg', :sha2, 'AVAILABLE'),
                    (2253, NULL, '本选题已采用', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/t3.jpg', :sha3, 'AVAILABLE'),
                    (2254, :sourceId, '本选题上传的', '20230001', '张三', 102, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/t4.jpg', :sha4, 'AVAILABLE'),
                    (2255, NULL, '还在处理', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/t5.jpg', :sha5, 'PROCESSING'),
                    (2256, NULL, '不在本相册', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/t6.jpg', :sha6, 'AVAILABLE')
                """)
                .param("sourceId", sourceId)
                .param("sha1", "a1".repeat(32)).param("sha2", "a2".repeat(32)).param("sha3", "a3".repeat(32))
                .param("sha4", "a4".repeat(32)).param("sha5", "a5".repeat(32)).param("sha6", "a6".repeat(32))
                .update();
        jdbc.sql("""
                INSERT INTO photo_project (photo_id, project_id) VALUES
                    (2251, :sourceId), (2252, :sourceId), (2253, :sourceId), (2254, :sourceId), (2255, :sourceId),
                    (2252, :targetId)
                """)
                .param("sourceId", sourceId).param("targetId", targetId)
                .update();
        jdbc.sql("""
                INSERT INTO adoption
                    (project_id, photo_id, photographer_student_id, photographer_name, adopted_by, adopted_at)
                VALUES (:sourceId, 2253, '20230001', '张三', 100, NOW())
                """)
                .param("sourceId", sourceId)
                .update();
    }

    private List<Long> album(Long projectId) {
        return jdbc.sql("SELECT photo_id FROM photo_project WHERE project_id=:projectId ORDER BY photo_id")
                .param("projectId", projectId).query(Long.class).list();
    }

    private static final List<Long> TRANSFER_IDS = List.of(2251L, 2252L, 2253L, 2254L, 2255L, 2256L, 2251L, 2299L);

    @Test
    void copyPhotos_shouldAddToTargetAndLeaveSourceUntouched() {
        var source = projectService.create("来源选题", "描述", ProjectStatus.ACTIVE, adminUser);
        var target = projectService.create("目标选题", "描述", ProjectStatus.ACTIVE, adminUser);
        insertTransferFixture(source.getId(), target.getId());

        var result = projectService.transferPhotos(source.getId(), target.getId(), TRANSFER_IDS,
                ProjectService.TransferMode.COPY, adminUser);

        assertThat(result.copied()).isEqualTo(3);
        assertThat(result.alreadyInTarget()).isEqualTo(1);
        // 处理中、不在本相册、不存在的三张都跳过，不让整批失败。
        assertThat(result.skipped()).isEqualTo(3);
        assertThat(result.removed()).isZero();
        assertThat(album(target.getId())).containsExactly(2251L, 2252L, 2253L, 2254L);
        assertThat(album(source.getId())).containsExactly(2251L, 2252L, 2253L, 2254L, 2255L);
        // 只复制归属，不带走采用记录，也不改图片的来源选题。
        assertThat(jdbc.sql("SELECT COUNT(*) FROM adoption WHERE project_id=:targetId")
                .param("targetId", target.getId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT project_id FROM photo WHERE id=2254").query(Long.class).single())
                .isEqualTo(source.getId());
    }

    @Test
    void movePhotos_shouldRemoveFromSourceExceptAdoptedOrUploadedHere() {
        var source = projectService.create("来源选题", "描述", ProjectStatus.ACTIVE, adminUser);
        var target = projectService.create("目标选题", "描述", ProjectStatus.ACTIVE, adminUser);
        insertTransferFixture(source.getId(), target.getId());

        var result = projectService.transferPhotos(source.getId(), target.getId(), TRANSFER_IDS,
                ProjectService.TransferMode.MOVE, adminUser);

        assertThat(result.copied()).isEqualTo(3);
        assertThat(result.alreadyInTarget()).isEqualTo(1);
        assertThat(result.removed()).isEqualTo(2);
        assertThat(result.keptAdopted()).isEqualTo(1);
        assertThat(result.keptUploadedHere()).isEqualTo(1);
        assertThat(album(target.getId())).containsExactly(2251L, 2252L, 2253L, 2254L);
        assertThat(album(source.getId())).containsExactly(2253L, 2254L, 2255L);
        assertThat(projectService.getDetail(target.getId(), adminUser).photoCount()).isEqualTo(4L);
    }

    @Test
    void transferPhotos_shouldRejectInvalidTargetsAndClosedProjects() {
        var source = projectService.create("来源选题", "描述", ProjectStatus.ACTIVE, adminUser);
        var draft = projectService.create("草稿选题", "描述", ProjectStatus.DRAFT, adminUser);
        insertTransferFixture(source.getId(), draft.getId());

        assertThatThrownBy(() -> projectService.transferPhotos(source.getId(), source.getId(), List.of(2251L),
                ProjectService.TransferMode.COPY, adminUser))
                .isInstanceOf(BusinessException.class).hasMessageContaining("另一个选题");
        assertThatThrownBy(() -> projectService.transferPhotos(source.getId(), draft.getId(), List.of(2251L),
                ProjectService.TransferMode.COPY, adminUser))
                .isInstanceOf(BusinessException.class).hasMessageContaining("进行中的选题");
        // 来源选题结束了还能复制出去，但不能移动。
        var other = projectService.create("另一个进行中", "描述", ProjectStatus.ACTIVE, adminUser);
        var closed = projectService.changeStatus(source.getId(), ProjectStatus.COMPLETED,
                projectService.get(source.getId()).getVersion(), adminUser);
        assertThatThrownBy(() -> projectService.transferPhotos(closed.getId(), other.getId(), List.of(2251L),
                ProjectService.TransferMode.MOVE, adminUser))
                .isInstanceOf(BusinessException.class).hasMessageContaining("仅进行中项目");
        assertThat(projectService.transferPhotos(closed.getId(), other.getId(), List.of(2251L),
                ProjectService.TransferMode.COPY, adminUser).copied()).isEqualTo(1);
    }

    @Test
    void campusManager_shouldOnlyTransferOwnUploadedPhotos() {
        var source = projectService.create("负责人来源", "描述", ProjectStatus.ACTIVE, adminUser);
        var target = projectService.create("负责人目标", "描述", ProjectStatus.ACTIVE, adminUser);
        insertTransferFixture(source.getId(), target.getId());
        // 负责人在两个选题里都接过需求，才看得到它们。
        for (var entry : List.of(List.of(9121L, source.getId()), List.of(9122L, target.getId()))) {
            assignRequest(entry.get(0), entry.get(1), 901L, 102L);
        }

        assertThatThrownBy(() -> projectService.transferPhotos(source.getId(), target.getId(), List.of(2251L),
                ProjectService.TransferMode.COPY, managerUser))
                .isInstanceOf(BusinessException.class).hasMessageContaining("本人上传");
        assertThat(album(target.getId())).containsExactly(2252L);
        assertThat(projectService.transferPhotos(source.getId(), target.getId(), List.of(2254L),
                ProjectService.TransferMode.COPY, managerUser).copied()).isEqualTo(1);
    }

    @Test
    void removePhotos_shouldRejectProjectsThatAreNotActive() {
        var project = projectService.create("草稿项目", "描述", ProjectStatus.DRAFT, adminUser);

        assertThatThrownBy(() -> projectService.removePhotos(project.getId(), List.of(2231L), adminUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅进行中项目");
    }

    @Test
    void campusManager_shouldOnlyRemoveOwnUploadedPhotos() {
        var project = projectService.create("负责人移除项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES
                    (9111, :projectId, '负责人需求', 901, 1, DATEADD('DAY', 1, CURRENT_TIMESTAMP),
                     'ACCEPTED', :adminId)
                """)
                .param("projectId", project.getId())
                .param("adminId", adminUser.id())
                .update();
        jdbc.sql("INSERT INTO request_participant (request_id, user_id, accepted_at) VALUES (9111, 102, CURRENT_TIMESTAMP)")
                .update();
        jdbc.sql("""
                INSERT INTO photo
                    (id, title, photographer_student_id, photographer_name, uploaded_by, campus_id,
                     taken_at, size, content_type, object_key, sha256, status)
                VALUES
                    (2241, '管理员上传的', '20230001', '张三', 100, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/m1.jpg', :sha1, 'AVAILABLE'),
                    (2242, '负责人自己上传的', '20230001', '张三', 102, 901,
                     NOW(), 1000, 'image/jpeg', 'photos/2026/m2.jpg', :sha2, 'AVAILABLE')
                """)
                .param("sha1", "4".repeat(64))
                .param("sha2", "5".repeat(64))
                .update();
        jdbc.sql("INSERT INTO photo_project (photo_id, project_id) VALUES (2241, :projectId), (2242, :projectId)")
                .param("projectId", project.getId())
                .update();

        assertThatThrownBy(() -> projectService.removePhotos(project.getId(), List.of(2241L), managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("本人上传");
        assertThat(projectService.removePhotos(project.getId(), List.of(2242L), managerUser).removed()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT photo_id FROM photo_project WHERE project_id=:projectId")
                .param("projectId", project.getId()).query(Long.class).list()).containsExactly(2241L);
    }

    @Test
    void campusManager_shouldOnlySeeProjectsWithAssignedRequests() {
        var assigned = projectService.create("已指派项目", "描述", ProjectStatus.ACTIVE, adminUser);
        var hidden = projectService.create("未指派项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES
                    (9101, :projectId, '已指派需求', 901, 1, DATEADD('DAY', 1, CURRENT_TIMESTAMP),
                     'ACCEPTED', :adminId)
                """)
                .param("projectId", assigned.getId())
                .param("adminId", adminUser.id())
                .update();
        jdbc.sql("""
                INSERT INTO request_participant (request_id, user_id, accepted_at)
                VALUES (9101, :userId, CURRENT_TIMESTAMP)
                """)
                .param("userId", managerUser.id())
                .update();

        var visible = projectService.list(1, 20, null, null, managerUser);

        assertThat(visible.items()).extracting(project -> project.getId())
                .contains(assigned.getId())
                .doesNotContain(hidden.getId());
        assertThat(projectService.getDetail(assigned.getId(), managerUser).id()).isEqualTo(assigned.getId());
        assertThatThrownBy(() -> projectService.getDetail(hidden.getId(), managerUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权查看");
    }

    /**
     * 「只看接到的选题」现在是 PROJECT_VIEW 自己的语义，不再是校区数据范围的副作用：
     * 全局范围账号只勾 PROJECT_VIEW 时同样被收窄到自己参与过需求的选题，
     * 并且**不叠加校区过滤**（它的 scopedCampusIds() 是空集合，加了就会拼出 IN ()）。
     */
    @Test
    void globalScopeWithoutViewAllOnlySeesProjectsItParticipatesIn() {
        var assigned = projectService.create("参与的选题", "描述", ProjectStatus.ACTIVE, adminUser);
        var hidden = projectService.create("没参与的选题", "描述", ProjectStatus.ACTIVE, adminUser);
        assignRequest(9110L, assigned.getId(), 901L, managerUser.id());
        var restrictedGlobal = new AuthenticatedUser(managerUser.id(), "test-manager", "测试负责人",
                UserRole.MINISTER, null, false, -20L, "ASSIGNED_ONLY", "仅看接到的选题",
                DataScope.GLOBAL, Set.of(PermissionCode.PROJECT_VIEW), Set.of());

        assertThat(projectService.list(1, 20, null, null, restrictedGlobal).items())
                .extracting(project -> project.getId())
                .contains(assigned.getId())
                .doesNotContain(hidden.getId());
        assertThat(projectService.getDetail(assigned.getId(), restrictedGlobal).id()).isEqualTo(assigned.getId());
        assertThatThrownBy(() -> projectService.getDetail(hidden.getId(), restrictedGlobal))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权查看");
    }

    /** PROJECT_VIEW_ALL 是「无条件查看」，校区范围账号拿到它也能看到没接过需求的选题。 */
    @Test
    void viewAllLiftsTheParticipationRestrictionEvenForCampusScopedAccounts() {
        var untouched = projectService.create("谁都没接的选题", "描述", ProjectStatus.ACTIVE, adminUser);
        var campusManagerWithViewAll = new AuthenticatedUser(managerUser.id(), "test-manager", "测试负责人",
                UserRole.CAMPUS_MANAGER, 901L, false, -21L, "CAMPUS_VIEW_ALL", "校区范围但可看全部选题",
                DataScope.CAMPUS, Set.of(PermissionCode.PROJECT_VIEW, PermissionCode.PROJECT_VIEW_ALL),
                Set.of(901L));

        assertThat(projectService.list(1, 20, null, null, campusManagerWithViewAll).items())
                .extracting(project -> project.getId()).contains(untouched.getId());
        assertThat(projectService.getDetail(untouched.getId(), campusManagerWithViewAll).id())
                .isEqualTo(untouched.getId());
    }

    /** 两条查看权限任意一条都能进选题模块；一条都没有则被挡住。 */
    @Test
    void eitherViewPermissionOpensTheModuleAndNeitherClosesIt() {
        var project = projectService.create("权限边界选题", "描述", ProjectStatus.ACTIVE, adminUser);
        var viewAllOnly = new AuthenticatedUser(managerUser.id(), "test-manager", "测试负责人",
                UserRole.MINISTER, null, false, -22L, "VIEW_ALL_ONLY", "只勾无条件查看",
                DataScope.GLOBAL, Set.of(PermissionCode.PROJECT_VIEW_ALL), Set.of());
        var noView = new AuthenticatedUser(managerUser.id(), "test-manager", "测试负责人",
                UserRole.MINISTER, null, false, -23L, "NO_VIEW", "没有任何选题查看权限",
                DataScope.GLOBAL, Set.of(PermissionCode.PROJECT_ADOPT), Set.of());

        assertThat(projectService.list(1, 20, null, null, viewAllOnly).items())
                .extracting(item -> item.getId()).contains(project.getId());
        assertThatThrownBy(() -> projectService.list(1, 20, null, null, noView))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权执行该选题操作");
        assertThatThrownBy(() -> projectService.getDetail(project.getId(), noView))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权执行该选题操作");
    }

    @Test
    void historicalParticipationDoesNotKeepProjectVisibleAfterCampusGrantIsRevoked() {
        var assigned = projectService.create("历史参与项目", "描述", ProjectStatus.ACTIVE, adminUser);
        jdbc.sql("INSERT INTO campus (id, code, name, enabled) VALUES (902, 'PROJECT-OTHER', '其他校区', true)")
                .update();
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES (9102, :projectId, '历史参与需求', 901, 1,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """).param("projectId", assigned.getId()).param("adminId", adminUser.id()).update();
        jdbc.sql("""
                INSERT INTO request_participant (request_id, user_id, accepted_at)
                VALUES (9102, :userId, CURRENT_TIMESTAMP)
                """).param("userId", managerUser.id()).update();
        var movedManager = new AuthenticatedUser(managerUser.id(), "test-manager", "测试负责人",
                UserRole.CAMPUS_MANAGER, 902L, false, -10L, "MOVED_MANAGER", "已迁移负责人",
                DataScope.CAMPUS, Set.of(PermissionCode.PROJECT_VIEW), Set.of(902L));

        assertThat(projectService.list(1, 20, null, null, movedManager).items())
                .extracting(project -> project.getId()).doesNotContain(assigned.getId());
        assertThatThrownBy(() -> projectService.getVisible(assigned.getId(), movedManager))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无权查看");
    }

    private void insertRequest(Long requestId, Long projectId, String status) {
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES (:requestId, :projectId, '测试需求', 901, 1,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), :status, :adminId)
                """).param("requestId", requestId).param("projectId", projectId)
                .param("status", status).param("adminId", adminUser.id()).update();
    }

    private String requestStatus(Long requestId) {
        return jdbc.sql("SELECT status FROM photo_request WHERE id=:id")
                .param("id", requestId).query(String.class).single();
    }

    private void assignRequest(Long requestId, Long projectId, Long campusId, Long userId) {
        jdbc.sql("""
                INSERT INTO photo_request
                    (id, project_id, title, campus_id, required_count, deadline, status, created_by)
                VALUES (:requestId, :projectId, '测试需求', :campusId, 1,
                        DATEADD('DAY', 1, CURRENT_TIMESTAMP), 'ACCEPTED', :adminId)
                """).param("requestId", requestId).param("projectId", projectId)
                .param("campusId", campusId).param("adminId", adminUser.id()).update();
        jdbc.sql("""
                INSERT INTO request_participant (request_id, user_id, accepted_at)
                VALUES (:requestId, :userId, CURRENT_TIMESTAMP)
                """).param("requestId", requestId).param("userId", userId).update();
    }
}
