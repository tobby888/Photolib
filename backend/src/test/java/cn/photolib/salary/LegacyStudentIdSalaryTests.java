package cn.photolib.salary;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.salary.SalaryCalculationService.Line;
import cn.photolib.storage.consistency.LegacyStudentIdService;
import cn.photolib.user.model.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * 迁移图片的占位学号 {@code legacy-photo-*} 让工资计算把同一个人拆成好几个「成员」；
 * 在「迁移学号修正」里改回真实学号后，被引和上传张数归到本人那一行。
 */
@SpringBootTest
@Transactional
class LegacyStudentIdSalaryTests {
    private static final LocalDate FROM = LocalDate.of(2026, 10, 1);
    private static final LocalDate TO = LocalDate.of(2026, 10, 31);

    @Autowired JdbcClient jdbc;
    @Autowired SalaryCalculationService salaries;
    @Autowired LegacyStudentIdService legacy;

    private long base;
    private long sequence = 100;
    private long ownerId;
    private long campusId;
    private AuthenticatedUser admin;

    @BeforeEach
    void setUp() {
        base = (System.nanoTime() & 0xFFFFFFFFFFL) * 1000;
        campusId = base + 1;
        ownerId = base + 2;
        jdbc.sql("INSERT INTO campus(id, code, name) VALUES (:id, :code, '迁移校区')")
                .param("id", campusId).param("code", "LEGACY-" + base).update();
        jdbc.sql("""
                INSERT INTO app_user(id, username, password_hash, display_name, role, enabled, must_change_password)
                VALUES (:id, :username, 'hash', '迁移管理员', 'ADMIN', TRUE, FALSE)
                """).param("id", ownerId).param("username", "legacy-" + base).update();
        admin = new AuthenticatedUser(ownerId, "legacy-" + base, "迁移管理员", UserRole.ADMIN, null, false);
    }

    @Test
    void fixingTheLegacyStudentIdMergesTheMigratedPhotosIntoTheRealMember() {
        long project = project();
        long request = request(project);
        worklog(request, "甲", "S-JIA", 60);
        List<Long> migrated = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            long photo = photo(project, "甲", null);
            adopt(project, photo, "甲", "legacy-photo-" + photo);
            migrated.add(photo);
        }

        // 修正前：一个人被拆成 4 行（工时一行、每张迁移图片各一行）。
        assertThat(mine(salaries.compute(FROM, TO, SalaryFormula.compile(null))))
                .extracting(Line::studentId)
                .hasSize(4)
                .contains("S-JIA");

        var result = legacy.reassign(new LegacyStudentIdService.ReassignCommand(migrated, null, "S-JIA", null), admin);
        assertThat(result.changedCount()).isEqualTo(3);
        assertThat(result.adoptionsUpdated()).isEqualTo(3);

        // 修正后：一行，被引 3 张、上传 3 张；默认公式 max(1h × 20, 3 × 10) = 30。
        assertThat(mine(salaries.compute(FROM, TO, SalaryFormula.compile(null))))
                .extracting(Line::memberName, Line::studentId, Line::confirmedMinutes, Line::adoptedPhotos,
                        Line::uploadedPhotos, Line::salaryAmount)
                .containsExactly(tuple("甲", "S-JIA", 60, 3, 3, new BigDecimal("30.00")));
    }

    private List<Line> mine(List<Line> lines) {
        return lines.stream().filter(line -> line.projectId() != null && line.projectId() > base && line.projectId() < base + 1000).toList();
    }

    private long project() {
        long id = base + sequence++;
        jdbc.sql("""
                INSERT INTO project(id, title, status, created_by, completed_at)
                VALUES (:id, '迁移选题', 'COMPLETED', :userId, :completedAt)
                """).param("id", id).param("userId", ownerId)
                .param("completedAt", LocalDateTime.of(2026, 10, 10, 18, 0)).update();
        return id;
    }

    private long request(long project) {
        long id = base + sequence++;
        jdbc.sql("""
                INSERT INTO photo_request(id, project_id, title, campus_id, deadline, status, created_by)
                VALUES (:id, :projectId, '迁移需求', :campusId, :deadline, 'ACCEPTED', :userId)
                """).param("id", id).param("projectId", project).param("campusId", campusId)
                .param("deadline", LocalDateTime.now().plusDays(3)).param("userId", ownerId).update();
        return id;
    }

    private void worklog(long request, String name, String studentId, int minutes) {
        jdbc.sql("""
                INSERT INTO worklog(id, request_id, user_id, work_date, shooting_minutes, retouching_minutes,
                                    member_name, member_student_id, status)
                VALUES (:id, :requestId, :userId, :workDate, :minutes, 0, :name, :studentId, 'CONFIRMED')
                """).param("id", base + sequence++).param("requestId", request).param("userId", ownerId)
                .param("workDate", LocalDate.of(2026, 10, 5)).param("minutes", minutes)
                .param("name", name).param("studentId", studentId).update();
    }

    /** 迁移脚本找不到上传人时写入的占位学号是 {@code legacy-photo-<旧 id>}；这里用新 id 代替。 */
    private long photo(long project, String name, String studentId) {
        long id = base + sequence++;
        jdbc.sql("""
                INSERT INTO photo(id, project_id, title, photographer_student_id, photographer_name, uploaded_by,
                                  campus_id, taken_at, size, content_type, object_key, stored_file_name, sha256,
                                  status)
                VALUES (:id, :projectId, '迁移图片', :studentId, :name, :userId, :campusId, :takenAt, 100,
                        'image/jpeg', :objectKey, 'legacy.jpg', :sha256, 'AVAILABLE')
                """).param("id", id).param("projectId", project)
                .param("studentId", studentId == null ? "legacy-photo-" + id : studentId)
                .param("name", name).param("userId", ownerId).param("campusId", campusId)
                .param("takenAt", LocalDateTime.of(2026, 10, 1, 9, 0))
                .param("objectKey", "legacy-" + id + ".jpg").param("sha256", String.format("%064x", id))
                .update();
        return id;
    }

    private void adopt(long project, long photo, String name, String studentId) {
        jdbc.sql("""
                INSERT INTO adoption(id, project_id, photo_id, photographer_student_id, photographer_name,
                                     adopted_by, adopted_at)
                VALUES (:id, :projectId, :photoId, :studentId, :name, :userId, :adoptedAt)
                """).param("id", base + sequence++).param("projectId", project).param("photoId", photo)
                .param("studentId", studentId).param("name", name).param("userId", ownerId)
                .param("adoptedAt", LocalDateTime.of(2026, 10, 6, 10, 0)).update();
    }
}
