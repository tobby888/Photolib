package cn.photolib.statistics.exportmail;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.util.SpreadsheetColumns;
import cn.photolib.common.util.SpreadsheetText;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Candidate;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.RankedMember;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Report;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Summary;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * 生成统计导出信息邮件附带的 Excel（.xlsx）工作簿：既有一份含全部 6 个工作表的完整汇总文件，
 * 也支持单独导出工时排名、被引用排名、有记录名单、无记录名单与无工时名单。
 *
 * <p>工时列统一按小时写入（{@code 0.00} 数值格式），列宽用 {@link SpreadsheetColumns#fitToContent}
 * 估算而不依赖 AWT 字体，确保无头服务器与 GraalVM Native Image 下稳定运行。</p>
 */
public final class StatisticsExportWorkbook {
    public static final String CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final double MINUTES_PER_HOUR = 60.0;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private StatisticsExportWorkbook() {
    }

    public enum FileKind {
        ALL("all", "统计导出报告"),
        WORKLOG_RANKING("worklog-ranking", "工时排名"),
        ADOPTION_RANKING("adoption-ranking", "被引用排名"),
        WITH_RECORDS("with-records", "有记录名单"),
        WITHOUT_RECORDS("without-records", "无记录名单"),
        WITHOUT_WORKLOG("without-worklog", "无工时名单");

        private final String key;
        private final String label;

        FileKind(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public String key() {
            return key;
        }

        public String label() {
            return label;
        }

        public String objectFileName() {
            return key + ".xlsx";
        }

        public String downloadFileName(LocalDate from, LocalDate to) {
            return label + "-" + DATE.format(from) + "至" + DATE.format(to) + ".xlsx";
        }

        public static FileKind fromKey(String key) {
            if (key != null) {
                String normalized = key.trim().toLowerCase(Locale.ROOT);
                for (FileKind kind : values()) {
                    if (kind.key.equals(normalized)) return kind;
                }
            }
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "导出文件类型不存在");
        }
    }

    public static byte[] build(FileKind kind, Report report, String operatorName, LocalDateTime generatedAt) {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Styles styles = new Styles(workbook);
            switch (kind) {
                case ALL -> {
                    writeOverview(workbook, styles, report, operatorName, generatedAt);
                    writeWorklogRanking(workbook, styles, report);
                    writeAdoptionRanking(workbook, styles, report);
                    writeWithRecords(workbook, styles, report);
                    writeWithoutRecords(workbook, styles, report);
                    writeWithoutWorklog(workbook, styles, report);
                }
                case WORKLOG_RANKING -> writeWorklogRanking(workbook, styles, report);
                case ADOPTION_RANKING -> writeAdoptionRanking(workbook, styles, report);
                case WITH_RECORDS -> writeWithRecords(workbook, styles, report);
                case WITHOUT_RECORDS -> writeWithoutRecords(workbook, styles, report);
                case WITHOUT_WORKLOG -> writeWithoutWorklog(workbook, styles, report);
            }
            workbook.write(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException("生成统计导出 Excel 失败", ex);
        }
    }

    private static void writeOverview(XSSFWorkbook workbook, Styles styles, Report report,
                                      String operatorName, LocalDateTime generatedAt) {
        Sheet sheet = workbook.createSheet("统计概览");
        Summary s = report.summary();
        headerRow(sheet, styles, "统计项目", "数值 / 说明");
        int row = 1;
        dataRow(sheet, row++, "清算周期（按选题结束时间）", DATE.format(report.from()) + " 至 " + DATE.format(report.to()));
        dataRow(sheet, row++, "导出发起人", operatorName == null ? "" : operatorName);
        dataRow(sheet, row++, "生成时间", DATE_TIME.format(generatedAt));
        dataRow(sheet, row++, "所选统计成员数", s.selectedCount());
        dataRow(sheet, row++, "工时排名人数（有已确认工时）", s.worklogRankedCount());
        dataRow(sheet, row++, "被引用排名人数（有被引图片）", s.adoptionRankedCount());
        dataRow(sheet, row++, "有记录名单人数", s.withRecordsCount());
        dataRow(sheet, row++, "无记录名单人数", s.withoutRecordsCount());
        dataRow(sheet, row++, "无工时名单人数（已确认工时为 0）", s.withoutWorklogCount());
        Row totalHours = dataRow(sheet, row++, "已确认总工时（小时）", hours(s.totalConfirmedMinutes()));
        totalHours.getCell(1).setCellStyle(styles.hours);
        Row shootingHours = dataRow(sheet, row++, "已确认拍摄时长（小时）", hours(s.totalConfirmedShootingMinutes()));
        shootingHours.getCell(1).setCellStyle(styles.hours);
        Row retouchingHours = dataRow(sheet, row++, "已确认修图时长（小时）", hours(s.totalConfirmedRetouchingMinutes()));
        retouchingHours.getCell(1).setCellStyle(styles.hours);
        dataRow(sheet, row++, "待审核工时条数", s.totalPendingCount());
        dataRow(sheet, row++, "已退回工时条数", s.totalRejectedCount());
        dataRow(sheet, row++, "被引图片合计（按成员去重求和）", s.totalAdoptedPhotos());
        dataRow(sheet, row++, "被引总次数", s.totalAdoptionCount());
        dataRow(sheet, row++, "本期已结束选题上传图片合计", s.totalUploadedPhotos());
        if (s.sameNameMembers() > 0) {
            dataRow(sheet, row++, "同名账号提示", "所选成员中有 " + s.sameNameMembers() + " 人存在同名在用账号，记录按姓名汇总，请注意核对");
        }
        SpreadsheetColumns.fitToContent(sheet, 2);
    }

    private static void writeWorklogRanking(XSSFWorkbook workbook, Styles styles, Report report) {
        Sheet sheet = workbook.createSheet("工时排名");
        headerRow(sheet, styles, "排名", "姓名", "账号", "权限组", "校区",
                "拍摄时长（小时）", "修图时长（小时）", "已确认总工时（小时）",
                "待审核条数", "被引张数", "备注");
        int row = 1;
        for (RankedMember entry : report.worklogRanking()) {
            Candidate c = entry.member();
            Row r = dataRow(sheet, row++, entry.rank(), c.displayName(), c.username(),
                    orEmpty(c.groupName()), orEmpty(c.campus()),
                    hours(c.confirmedShootingMinutes()), hours(c.confirmedRetouchingMinutes()),
                    hours(c.confirmedMinutes()), c.pendingCount(), c.adoptedPhotos(), c.remark());
            styleRange(r, styles.hours, 5, 7);
        }
        SpreadsheetColumns.fitToContent(sheet, 11);
    }

    private static void writeAdoptionRanking(XSSFWorkbook workbook, Styles styles, Report report) {
        Sheet sheet = workbook.createSheet("被引用排名");
        headerRow(sheet, styles, "排名", "姓名", "账号", "权限组", "校区",
                "被引图片张数", "被引次数", "已确认总工时（小时）", "本期上传张数", "备注");
        int row = 1;
        for (RankedMember entry : report.adoptionRanking()) {
            Candidate c = entry.member();
            Row r = dataRow(sheet, row++, entry.rank(), c.displayName(), c.username(),
                    orEmpty(c.groupName()), orEmpty(c.campus()),
                    c.adoptedPhotos(), c.adoptionCount(), hours(c.confirmedMinutes()),
                    c.uploadedPhotos(), c.remark());
            r.getCell(7).setCellStyle(styles.hours);
        }
        SpreadsheetColumns.fitToContent(sheet, 10);
    }

    private static void writeWithRecords(XSSFWorkbook workbook, Styles styles, Report report) {
        Sheet sheet = workbook.createSheet("有记录名单");
        headerRow(sheet, styles, "姓名", "账号", "权限组", "校区", "邮箱",
                "拍摄时长（小时）", "修图时长（小时）", "已确认总工时（小时）",
                "工时条数", "待审核条数", "已退回条数", "被引张数", "被引次数",
                "已结束参与选题", "本期上传张数", "未结束选题上传张数", "备注");
        int row = 1;
        for (Candidate c : report.withRecords()) {
            Row r = dataRow(sheet, row++, c.displayName(), c.username(),
                    orEmpty(c.groupName()), orEmpty(c.campus()), orEmpty(c.email()),
                    hours(c.confirmedShootingMinutes()), hours(c.confirmedRetouchingMinutes()),
                    hours(c.confirmedMinutes()), c.worklogCount(), c.pendingCount(), c.rejectedCount(),
                    c.adoptedPhotos(), c.adoptionCount(), c.projectCount(), c.uploadedPhotos(),
                    c.ongoingPhotos(), c.remark());
            styleRange(r, styles.hours, 5, 7);
        }
        SpreadsheetColumns.fitToContent(sheet, 17);
    }

    private static void writeWithoutRecords(XSSFWorkbook workbook, Styles styles, Report report) {
        Sheet sheet = workbook.createSheet("无记录名单");
        headerRow(sheet, styles, "姓名", "账号", "权限组", "校区", "邮箱", "备注");
        int row = 1;
        for (Candidate c : report.withoutRecords()) {
            dataRow(sheet, row++, c.displayName(), c.username(),
                    orEmpty(c.groupName()), orEmpty(c.campus()), orEmpty(c.email()), c.remark());
        }
        SpreadsheetColumns.fitToContent(sheet, 6);
    }

    private static void writeWithoutWorklog(XSSFWorkbook workbook, Styles styles, Report report) {
        Sheet sheet = workbook.createSheet("无工时名单");
        headerRow(sheet, styles, "姓名", "账号", "权限组", "校区", "邮箱",
                "情况说明", "待审核工时条数", "已退回工时条数", "被引张数", "本期上传张数", "备注");
        int row = 1;
        for (Candidate c : report.withoutWorklog()) {
            dataRow(sheet, row++, c.displayName(), c.username(),
                    orEmpty(c.groupName()), orEmpty(c.campus()), orEmpty(c.email()),
                    c.withoutWorklogReason(), c.pendingCount(), c.rejectedCount(),
                    c.adoptedPhotos(), c.uploadedPhotos(), c.remark());
        }
        SpreadsheetColumns.fitToContent(sheet, 11);
    }

    private static void headerRow(Sheet sheet, Styles styles, String... titles) {
        Row row = sheet.createRow(0);
        for (int i = 0; i < titles.length; i++) {
            Cell cell = row.createCell(i);
            cell.setCellValue(titles[i]);
            cell.setCellStyle(styles.header);
        }
    }

    private static Row dataRow(Sheet sheet, int rowIndex, Object... values) {
        Row row = sheet.createRow(rowIndex);
        for (int i = 0; i < values.length; i++) {
            Cell cell = row.createCell(i);
            if (values[i] instanceof Number n) cell.setCellValue(n.doubleValue());
            else cell.setCellValue(SpreadsheetText.safe(values[i]));
        }
        return row;
    }

    private static void styleRange(Row row, CellStyle style, int fromColumn, int toColumn) {
        for (int col = fromColumn; col <= toColumn; col++) {
            row.getCell(col).setCellStyle(style);
        }
    }

    private static double hours(int minutes) {
        return minutes / MINUTES_PER_HOUR;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static final class Styles {
        final CellStyle header;
        final CellStyle hours;

        Styles(XSSFWorkbook workbook) {
            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            this.header = workbook.createCellStyle();
            this.header.setFont(headerFont);
            this.header.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
            this.header.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            this.hours = workbook.createCellStyle();
            this.hours.setDataFormat(workbook.createDataFormat().getFormat("0.00"));
        }
    }
}
