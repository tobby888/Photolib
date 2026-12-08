package cn.photolib.statistics.exportmail;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.mail.MailDeliveryException;
import cn.photolib.mail.MailSender;
import cn.photolib.mail.OutgoingMail;
import cn.photolib.permission.DataScope;
import cn.photolib.permission.PermissionCode;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.CandidatePayload;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Report;
import cn.photolib.statistics.exportmail.StatisticsExportMailService.DownloadFile;
import cn.photolib.statistics.exportmail.StatisticsExportMailService.RecordView;
import cn.photolib.statistics.exportmail.StatisticsExportWorkbook.FileKind;
import cn.photolib.user.model.UserRole;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@Transactional
class StatisticsExportMailServiceTests {
    private static final long OPERATOR_ID = 9_921L;
    private static final long OTHER_MINISTER_ID = 9_922L;
    private static final long USER_ALICE = 9_923L;
    private static final long USER_BOB = 9_924L;
    private static final long USER_CAROL = 9_925L;
    private static final long USER_DAVE = 9_926L;
    private static final long NO_EMAIL_OPERATOR = 9_927L;
    private static final long CAMPUS_ID = 9_931L;
    private static final long PROJECT_ENDED = 9_941L;
    private static final long PROJECT_ACTIVE = 9_942L;
    private static final long REQUEST_ENDED = 9_951L;

    @Autowired private StatisticsExportMailService service;
    @Autowired private StatisticsExportMailDataService dataService;
    @Autowired private StatisticsExportMailTemplateService templateService;
    @Autowired private StatisticsExportMailSettingService settingService;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private MailSender mailSender;

    private AuthenticatedUser operator;
    private AuthenticatedUser otherMinister;
    private AuthenticatedUser admin;

    @BeforeEach
    void setUp() {
        reset(mailSender);
        when(mailSender.configured()).thenReturn(true);
        when(mailSender.fromAddress()).thenReturn("noreply@photolib.test");

        Long ministerGroupId = jdbc.sql("SELECT id FROM permission_group WHERE code='MINISTER'").query(Long.class).single();
        Long managerGroupId = jdbc.sql("SELECT id FROM permission_group WHERE code='CAMPUS_MANAGER'").query(Long.class).single();
        Long adminGroupId = jdbc.sql("SELECT id FROM permission_group WHERE code='ADMIN'").query(Long.class).single();

        jdbc.sql("INSERT INTO campus(id, code, name, enabled) VALUES (:id, 'EXP-CAMPUS', '统计导出测试校区', TRUE)")
                .param("id", CAMPUS_ID).update();

        jdbc.sql("""
                INSERT INTO app_user(id, username, password_hash, display_name, role, permission_group_id, campus_id,
                    enabled, must_change_password, email)
                VALUES (:op, 'exp-op', 'h', '导出操作部长', 'MINISTER', :mg, NULL, TRUE, FALSE, 'operator@example.cn'),
                       (:om, 'exp-other', 'h', '另一位部长', 'MINISTER', :mg, NULL, TRUE, FALSE, 'other@example.cn'),
                       (:a, 'exp-alice', 'h', '张一', 'MINISTER', :mg, :c, TRUE, FALSE, 'alice@example.cn'),
                       (:b, 'exp-bob', 'h', '李二', 'CAMPUS_MANAGER', :cg, :c, TRUE, FALSE, 'bob@example.cn'),
                       (:c1, 'exp-carol', 'h', '王三', 'CAMPUS_MANAGER', :cg, :c, TRUE, FALSE, NULL),
                       (:d, 'exp-dave', 'h', '赵四', 'CAMPUS_MANAGER', :cg, :c, TRUE, FALSE, NULL),
                       (:ne, 'exp-noemail', 'h', '无邮箱操作人', 'ADMIN', :ag, NULL, TRUE, FALSE, NULL)
                """)
                .param("op", OPERATOR_ID).param("om", OTHER_MINISTER_ID)
                .param("a", USER_ALICE).param("b", USER_BOB).param("c1", USER_CAROL).param("d", USER_DAVE)
                .param("ne", NO_EMAIL_OPERATOR)
                .param("mg", ministerGroupId).param("cg", managerGroupId).param("ag", adminGroupId)
                .param("c", CAMPUS_ID).update();

        jdbc.sql("""
                INSERT INTO project(id, title, status, created_by, completed_at, deleted)
                VALUES (:ended, '秋季校运会', 'COMPLETED', :op, :completedAt, FALSE),
                       (:active, '进行中选题', 'ACTIVE', :op, NULL, FALSE)
                """)
                .param("ended", PROJECT_ENDED).param("active", PROJECT_ACTIVE)
                .param("op", OPERATOR_ID).param("completedAt", LocalDateTime.of(2026, 10, 15, 18, 0)).update();

        jdbc.sql("""
                INSERT INTO photo_request(id, project_id, campus_id, title, deadline, status, created_by, deleted)
                VALUES (:req, :ended, :campus, '田径场拍摄', :deadline, 'CONFIRMED', :op, FALSE)
                """)
                .param("req", REQUEST_ENDED).param("ended", PROJECT_ENDED)
                .param("campus", CAMPUS_ID).param("deadline", LocalDateTime.of(2026, 10, 20, 18, 0))
                .param("op", OPERATOR_ID).update();

        // 张一：已确认工时 180 分钟（3 小时），被引 1 张
        jdbc.sql("""
                INSERT INTO worklog(request_id, user_id, member_name, member_student_id, work_date,
                    shooting_minutes, retouching_minutes, status, deleted)
                VALUES (:req, :u, '张一', '20260001', '2026-10-10', 120, 60, 'CONFIRMED', FALSE)
                """).param("req", REQUEST_ENDED).param("u", USER_ALICE).update();

        // 李二：已确认工时 90 分钟（1.5 小时），被引 2 张
        jdbc.sql("""
                INSERT INTO worklog(request_id, user_id, member_name, member_student_id, work_date,
                    shooting_minutes, retouching_minutes, status, deleted)
                VALUES (:req, :u, '李二', '20260002', '2026-10-11', 60, 30, 'CONFIRMED', FALSE)
                """).param("req", REQUEST_ENDED).param("u", USER_BOB).update();

        // 王三：仅有待审核工时 60 分钟 + 被引 1 张（有记录，但无已确认工时）
        jdbc.sql("""
                INSERT INTO worklog(request_id, user_id, member_name, member_student_id, work_date,
                    shooting_minutes, retouching_minutes, status, deleted)
                VALUES (:req, :u, '王三', '20260003', '2026-10-12', 60, 0, 'SUBMITTED', FALSE)
                """).param("req", REQUEST_ENDED).param("u", USER_CAROL).update();

        // 照片与被引记录（张一 1 张、李二 2 张、王三 1 张）
        insertPhotoAndAdoption(9_961L, "张一", "20260001");
        insertPhotoAndAdoption(9_962L, "李二", "20260002");
        insertPhotoAndAdoption(9_963L, "李二", "20260002");
        insertPhotoAndAdoption(9_964L, "王三", "20260003");
        // 赵四：没有任何记录

        operator = new AuthenticatedUser(OPERATOR_ID, "exp-op", "导出操作部长", UserRole.MINISTER, null, false,
                ministerGroupId, "MINISTER", "部长", DataScope.GLOBAL,
                Set.of(PermissionCode.STATISTICS_DOWNLOAD, PermissionCode.STATISTICS_EXPORT_MAIL_SEND), Set.of());
        otherMinister = new AuthenticatedUser(OTHER_MINISTER_ID, "exp-other", "另一位部长", UserRole.MINISTER, null, false,
                ministerGroupId, "MINISTER", "部长", DataScope.GLOBAL,
                Set.of(PermissionCode.STATISTICS_DOWNLOAD, PermissionCode.STATISTICS_EXPORT_MAIL_SEND), Set.of());
        admin = new AuthenticatedUser(OPERATOR_ID, "exp-op", "导出操作部长", UserRole.ADMIN, null, false);
    }

    private void insertPhotoAndAdoption(long photoId, String name, String studentId) {
        jdbc.sql("""
                INSERT INTO photo(id, project_id, request_id, campus_id, uploaded_by, title, photographer_name,
                    photographer_student_id, taken_at, stored_file_name, object_key, content_type,
                    size, sha256, status, deleted)
                VALUES (:id, :proj, :req, :campus, :op, '测试图片', :name, :sid, :takenAt, 'p.jpg', :key, 'image/jpeg',
                    1024, :sha, 'AVAILABLE', FALSE)
                """).param("id", photoId).param("proj", PROJECT_ENDED).param("req", REQUEST_ENDED)
                .param("campus", CAMPUS_ID).param("op", OPERATOR_ID).param("name", name).param("sid", studentId)
                .param("takenAt", LocalDateTime.of(2026, 10, 14, 9, 0))
                .param("key", "photos/test-" + photoId + ".jpg")
                .param("sha", String.format("%064x", photoId)).update();
        jdbc.sql("""
                INSERT INTO adoption(project_id, photo_id, photographer_name, photographer_student_id, adopted_by,
                    adopted_at, deleted)
                VALUES (:proj, :photo, :name, :sid, :op, :at, FALSE)
                """).param("proj", PROJECT_ENDED).param("photo", photoId).param("name", name)
                .param("sid", studentId).param("op", OPERATOR_ID)
                .param("at", LocalDateTime.of(2026, 10, 14, 10, 0)).update();
    }

    @Test
    void buildsRankingsListsAndExcelWorkbooksAccurately() throws Exception {
        LocalDate from = LocalDate.of(2026, 10, 1);
        LocalDate to = LocalDate.of(2026, 10, 31);

        CandidatePayload payload = service.candidates(from, to, operator);
        assertThat(payload.permissions()).extracting(StatisticsExportMailDataService.PermissionOption::code)
                .contains("STATISTICS_EXPORT_MAIL_SEND", "PHOTO_UPLOAD");
        assertThat(payload.candidates()).filteredOn(c -> c.userId() == USER_ALICE).singleElement()
                .satisfies(alice -> {
                    assertThat(alice.groupName()).isNotBlank();
                    assertThat(alice.permissions()).contains("STATISTICS_EXPORT_MAIL_SEND");
                    assertThat(alice.confirmedMinutes()).isEqualTo(180);
                    assertThat(alice.adoptedPhotos()).isEqualTo(1);
                });

        Report report = dataService.buildReport(from, to, List.of(USER_ALICE, USER_BOB, USER_CAROL, USER_DAVE));
        assertThat(report.summary().selectedCount()).isEqualTo(4);
        assertThat(report.worklogRanking()).extracting(r -> r.member().displayName())
                .containsExactly("张一", "李二");
        assertThat(report.adoptionRanking()).extracting(r -> r.member().displayName())
                .containsExactly("李二", "张一", "王三");
        assertThat(report.adoptionRanking()).extracting(StatisticsExportMailDataService.RankedMember::rank)
                .containsExactly(1, 2, 2);
        assertThat(report.withRecords()).extracting(StatisticsExportMailDataService.Candidate::displayName)
                .containsExactlyInAnyOrder("张一", "李二", "王三");
        assertThat(report.withoutRecords()).extracting(StatisticsExportMailDataService.Candidate::displayName)
                .containsExactly("赵四");
        assertThat(report.withoutWorklog()).extracting(StatisticsExportMailDataService.Candidate::displayName)
                .containsExactly("王三", "赵四");

        byte[] allBytes = StatisticsExportWorkbook.build(FileKind.ALL, report, "导出操作部长", LocalDateTime.now());
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(allBytes))) {
            assertThat(wb.getNumberOfSheets()).isEqualTo(6);
            assertThat(wb.getSheetAt(0).getSheetName()).isEqualTo("统计概览");
            assertThat(wb.getSheetAt(1).getSheetName()).isEqualTo("工时排名");
            assertThat(wb.getSheetAt(2).getSheetName()).isEqualTo("被引用排名");
            assertThat(wb.getSheetAt(3).getSheetName()).isEqualTo("有记录名单");
            assertThat(wb.getSheetAt(4).getSheetName()).isEqualTo("无记录名单");
            assertThat(wb.getSheetAt(5).getSheetName()).isEqualTo("无工时名单");
            // 工时排名第一名：张一 3.00 小时
            assertThat(wb.getSheetAt(1).getRow(1).getCell(1).getStringCellValue()).isEqualTo("张一");
            assertThat(wb.getSheetAt(1).getRow(1).getCell(7).getNumericCellValue()).isEqualTo(3.0);
            // 被引用排名第一名：李二 2 张
            assertThat(wb.getSheetAt(2).getRow(1).getCell(1).getStringCellValue()).isEqualTo("李二");
            assertThat(wb.getSheetAt(2).getRow(1).getCell(5).getNumericCellValue()).isEqualTo(2.0);
            // 无工时名单第一行：王三（含待审核与被引说明）
            assertThat(wb.getSheetAt(5).getRow(1).getCell(0).getStringCellValue()).isEqualTo("王三");
            assertThat(wb.getSheetAt(5).getRow(1).getCell(5).getStringCellValue()).contains("待审核工时 1 条");
        }
    }

    @Test
    void sendsEmailToOperatorOwnAddressWithConfigurableExpiringDownloadLinks() throws Exception {
        LocalDate from = LocalDate.of(2026, 10, 1);
        LocalDate to = LocalDate.of(2026, 10, 31);

        // 管理员将 Excel 下载链接有效期调整为 6 小时（360 分钟）
        var updatedSetting = settingService.update(360, admin);
        assertThat(updatedSetting.downloadTtlMinutes()).isEqualTo(360);
        assertThat(service.status(operator).downloadTtlMinutes()).isEqualTo(360);

        RecordView record = service.send(from, to, List.of(USER_ALICE, USER_BOB, USER_CAROL, USER_DAVE), operator);
        assertThat(record.status()).isEqualTo("SENT");
        assertThat(record.recipientEmail()).isEqualTo("operator@example.cn");
        assertThat(record.selectedCount()).isEqualTo(4);
        assertThat(record.withRecordsCount()).isEqualTo(3);
        assertThat(record.withoutRecordsCount()).isEqualTo(1);
        assertThat(record.withoutWorklogCount()).isEqualTo(2);
        assertThat(record.downloadTtlMinutes()).isEqualTo(360);
        assertThat(record.downloadExpiresAt()).isAfter(LocalDateTime.now().plusHours(5));
        assertThat(record.downloadExpiresAt()).isBefore(LocalDateTime.now().plusHours(7));

        ArgumentCaptor<OutgoingMail> captor = ArgumentCaptor.forClass(OutgoingMail.class);
        verify(mailSender).send(captor.capture());
        OutgoingMail mail = captor.getValue();
        assertThat(mail.to()).isEqualTo("operator@example.cn");
        assertThat(mail.subject()).contains("2026-10-01").contains("2026-10-31");
        assertThat(mail.html()).contains("张一", "李二", "王三", "赵四", "下载完整 Excel", "6 小时", "cid:brand-logo");
        assertThat(mail.plainText()).contains("有效期 6 小时").contains("/api/v1/local-storage/objects/");
        assertThat(mail.inlineImages()).isNotEmpty();

        // 本人与管理员可从记录下载全部 6 份表格，其他人无权下载
        for (FileKind kind : FileKind.values()) {
            try (var file = closeable(service.openDownloadByRecord(record.id(), kind.key(), operator));
                 XSSFWorkbook wb = new XSSFWorkbook(file.file().stream())) {
                assertThat(file.fileName()).endsWith(".xlsx");
                assertThat(file.size()).isGreaterThan(0);
                assertThat(wb.getNumberOfSheets()).isGreaterThanOrEqualTo(1);
            }
        }
        assertThatThrownBy(() -> service.openDownloadByRecord(record.id(), "all", otherMinister))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.FORBIDDEN);

        // 超出范围的有效期配置被拒绝
        assertThatThrownBy(() -> settingService.update(2, admin))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.VALIDATION_ERROR);
        assertThatThrownBy(() -> settingService.update(50_000, admin))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.VALIDATION_ERROR);
    }

    @Test
    void enforcesPreconditionsAndCustomTemplateOverrides() {
        LocalDate from = LocalDate.of(2026, 10, 1);
        LocalDate to = LocalDate.of(2026, 10, 31);

        // 校区范围账号不可使用
        AuthenticatedUser campusScoped = new AuthenticatedUser(USER_BOB, "exp-bob", "李二",
                UserRole.CAMPUS_MANAGER, CAMPUS_ID, false, 3L, "CAMPUS_MANAGER", "校区负责人",
                DataScope.CAMPUS, Set.of(PermissionCode.STATISTICS_EXPORT_MAIL_SEND), Set.of(CAMPUS_ID));
        assertThatThrownBy(() -> service.candidates(from, to, campusScoped))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.FORBIDDEN);

        // 操作人没填邮箱时拒绝发送
        AuthenticatedUser noEmailUser = new AuthenticatedUser(NO_EMAIL_OPERATOR, "exp-noemail", "无邮箱操作人",
                UserRole.ADMIN, null, false);
        assertThatThrownBy(() -> service.send(from, to, List.of(USER_ALICE), noEmailUser))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("没有填写邮箱");

        // 管理员自定义模板后生效，且可恢复默认
        var saved = templateService.save("自定义统计标题：{{selectedCount}}人",
                "<tr><td>自定义正文：{{withRecordsCount}}有记录 / {{withoutWorklogCount}}无工时</td></tr>", 0, admin);
        assertThat(saved.template().customized()).isTrue();
        var preview = service.preview(from, to, List.of(USER_ALICE, USER_DAVE), null, null, operator);
        assertThat(preview.subject()).isEqualTo("自定义统计标题：2人");
        assertThat(preview.html()).contains("自定义正文：1有记录 / 1无工时");
        var restored = templateService.reset();
        assertThat(restored.template().customized()).isFalse();

        // SMTP 投递失败时写入 FAILED 记录并抛出可读错误
        doThrow(new MailDeliveryException("SMTP 550 拒收")).when(mailSender).send(any());
        assertThatThrownBy(() -> service.send(from, to, List.of(USER_ALICE), operator))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("SMTP 550 拒收");
        assertThat(service.records(10, operator)).first()
                .satisfies(r -> {
                    assertThat(r.status()).isEqualTo("FAILED");
                    assertThat(r.errorMessage()).contains("SMTP 550 拒收");
                });
    }

    private static AutoCloseableDownload closeable(DownloadFile file) {
        return new AutoCloseableDownload(file);
    }

    private record AutoCloseableDownload(DownloadFile file) implements AutoCloseable {
        String fileName() { return file.fileName(); }
        long size() { return file.size(); }
        @Override public void close() throws Exception { file.stream().close(); }
    }
}
