package cn.photolib.statistics.exportmail;

import cn.photolib.admin.BrandSnapshotService.BrandSnapshot;
import cn.photolib.mail.MailRendering;
import cn.photolib.mail.OutgoingMail;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Candidate;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.RankedMember;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Report;
import cn.photolib.statistics.exportmail.StatisticsExportMailDataService.Summary;
import cn.photolib.statistics.exportmail.StatisticsExportWorkbook.FileKind;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 将统计导出报告（工时排名、被引用排名、有记录名单、无记录名单、无工时名单与 Excel 下载链接）
 * 渲染成 HTML 与纯文本邮件。
 *
 * <p>全部采用行内样式和 {@code <table>} 布局，适配主流邮件客户端；普通变量自动 HTML 转义，
 * 仅 {@link #HTML_VARIABLES} 中的受控片段原样插入。</p>
 */
public final class StatisticsExportMailRenderer {
    static final int MAX_TABLE_ROWS = 30;
    static final int MAX_NAME_CHIPS = 50;

    static final Set<String> HTML_VARIABLES = Set.of(
            "logo", "summaryCards", "excelLinks",
            "worklogRankingTable", "adoptionRankingTable",
            "withRecordsSection", "withoutRecordsSection", "withoutWorklogSection");

    public static final Map<String, String> VARIABLES = variables();

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private static final String BLUE = "#4682B4";
    private static final String GREEN = "#2f8f5b";
    private static final String AMBER = "#b26a00";
    private static final String SLATE = "#526071";
    private static final String MUTED = "#7a8a9c";

    private StatisticsExportMailRenderer() {
    }

    public enum Target { EMAIL, PREVIEW }

    public record ExcelLinks(String allUrl, String worklogRankingUrl, String adoptionRankingUrl,
                             String withRecordsUrl, String withoutRecordsUrl, String withoutWorklogUrl,
                             LocalDateTime expiresAt, int ttlMinutes) {
        public static ExcelLinks preview(LocalDateTime expiresAt, int ttlMinutes) {
            return new ExcelLinks(null, null, null, null, null, null, expiresAt, ttlMinutes);
        }

        public String urlFor(FileKind kind) {
            return switch (kind) {
                case ALL -> allUrl;
                case WORKLOG_RANKING -> worklogRankingUrl;
                case ADOPTION_RANKING -> adoptionRankingUrl;
                case WITH_RECORDS -> withRecordsUrl;
                case WITHOUT_RECORDS -> withoutRecordsUrl;
                case WITHOUT_WORKLOG -> withoutWorklogUrl;
            };
        }
    }

    public static Rendered render(String subjectTemplate, String htmlTemplate, Report report,
                                  BrandSnapshot brand, String recipientName, String recipientEmail,
                                  String siteUrl, ExcelLinks links, LocalDateTime generatedAt, Target target) {
        Summary summary = report.summary();
        Map<String, String> values = MailRendering.branding(brand, target == Target.PREVIEW);
        values.put("recipientName", nullToEmpty(recipientName));
        values.put("recipientEmail", nullToEmpty(recipientEmail));
        values.put("periodFrom", DATE.format(report.from()));
        values.put("periodTo", DATE.format(report.to()));
        values.put("generatedAt", DATE_TIME.format(generatedAt));
        values.put("downloadExpiresAt", links.expiresAt() == null ? "" : DATE_TIME.format(links.expiresAt()));
        values.put("downloadTtlLabel", StatisticsExportMailSettingService.formatTtlLabel(links.ttlMinutes()));
        values.put("siteUrl", nullToEmpty(siteUrl));

        values.put("selectedCount", String.valueOf(summary.selectedCount()));
        values.put("worklogRankedCount", String.valueOf(summary.worklogRankedCount()));
        values.put("adoptionRankedCount", String.valueOf(summary.adoptionRankedCount()));
        values.put("withRecordsCount", String.valueOf(summary.withRecordsCount()));
        values.put("withoutRecordsCount", String.valueOf(summary.withoutRecordsCount()));
        values.put("withoutWorklogCount", String.valueOf(summary.withoutWorklogCount()));
        values.put("totalConfirmedHours", formatHours(summary.totalConfirmedMinutes()));
        values.put("totalShootingHours", formatHours(summary.totalConfirmedShootingMinutes()));
        values.put("totalRetouchingHours", formatHours(summary.totalConfirmedRetouchingMinutes()));
        values.put("totalPendingCount", String.valueOf(summary.totalPendingCount()));
        values.put("totalRejectedCount", String.valueOf(summary.totalRejectedCount()));
        values.put("totalAdoptedPhotos", String.valueOf(summary.totalAdoptedPhotos()));
        values.put("totalAdoptionCount", String.valueOf(summary.totalAdoptionCount()));
        values.put("totalUploadedPhotos", String.valueOf(summary.totalUploadedPhotos()));

        values.put("excelAllUrl", nullToEmpty(links.allUrl()));
        values.put("worklogRankingExcelUrl", nullToEmpty(links.worklogRankingUrl()));
        values.put("adoptionRankingExcelUrl", nullToEmpty(links.adoptionRankingUrl()));
        values.put("withRecordsExcelUrl", nullToEmpty(links.withRecordsUrl()));
        values.put("withoutRecordsExcelUrl", nullToEmpty(links.withoutRecordsUrl()));
        values.put("withoutWorklogExcelUrl", nullToEmpty(links.withoutWorklogUrl()));

        values.put("summaryCards", summaryCards(summary));
        values.put("excelLinks", excelLinksBlock(report, links, target));
        values.put("worklogRankingTable", worklogRankingTable(report, links, target));
        values.put("adoptionRankingTable", adoptionRankingTable(report, links, target));
        values.put("withRecordsSection", withRecordsSection(report, links, target));
        values.put("withoutRecordsSection", withoutRecordsSection(report, links, target));
        values.put("withoutWorklogSection", withoutWorklogSection(report, links, target));

        String subject = MailRendering.subject(subjectTemplate, values, HTML_VARIABLES);
        String html = MailRendering.fill(htmlTemplate, values, true, HTML_VARIABLES);
        List<OutgoingMail.InlineImage> images = target == Target.EMAIL ? MailRendering.images(brand) : List.of();
        return new Rendered(subject, html, plainText(report, brand, recipientName, links, siteUrl), images);
    }

    // ---- 汇总卡片 ----

    private static String summaryCards(Summary s) {
        StringBuilder html = new StringBuilder();
        html.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>");
        card(html, "统计范围", s.selectedCount() + " 人",
                "有记录 " + s.withRecordsCount() + " · 无记录 " + s.withoutRecordsCount(), BLUE, true);
        card(html, "已确认总工时", formatHours(s.totalConfirmedMinutes()),
                "共 " + s.worklogRankedCount() + " 人有工时", GREEN, true);
        card(html, "被引图片合计", s.totalAdoptedPhotos() + " 张",
                "共 " + s.adoptionRankedCount() + " 人有被引", "#3b6fd8", true);
        card(html, "无工时名单", s.withoutWorklogCount() + " 人",
                s.totalPendingCount() > 0 ? "另有待审工时 " + s.totalPendingCount() + " 条" : "已确认工时为 0", AMBER, false);
        html.append("</tr></table>");
        return html.toString();
    }

    private static void card(StringBuilder html, String label, String value, String note, String color, boolean gap) {
        html.append("<td width=\"25%\" valign=\"top\" style=\"padding:0 ").append(gap ? "8px" : "0").append(" 0 0;\">")
                .append("<div style=\"background:#f6f9fc;border:1px solid #e3e9f0;border-top:3px solid ").append(color)
                .append(";border-radius:10px;padding:12px 12px 10px;\">")
                .append("<div style=\"font-size:12px;color:").append(MUTED).append(";\">").append(escape(label)).append("</div>")
                .append("<div style=\"font-size:18px;font-weight:700;color:").append(color)
                .append(";margin-top:4px;line-height:1.3;\">").append(escape(value)).append("</div>")
                .append("<div style=\"font-size:11px;color:").append(MUTED).append(";margin-top:4px;line-height:1.5;\">")
                .append(escape(note)).append("</div></div></td>");
    }

    // ---- Excel 下载链接区块 ----

    private static String excelLinksBlock(Report report, ExcelLinks links, Target target) {
        Summary s = report.summary();
        StringBuilder html = new StringBuilder();
        html.append("<div style=\"background:#f4f8fc;border:1px solid #d6e4f2;border-radius:10px;padding:16px 18px;\">")
                .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>")
                .append("<td valign=\"middle\">")
                .append("<div style=\"font-size:14px;font-weight:700;color:#1f3b57;\">Excel 统计表格下载</div>")
                .append("<div style=\"font-size:12px;color:#5c6f82;margin-top:4px;line-height:1.6;\">")
                .append("完整工作簿包含统计概览、工时排名、被引用排名、有记录名单、无记录名单与无工时名单 6 个工作表；也可按下方分项单独下载。")
                .append("</div></td>")
                .append("<td align=\"right\" valign=\"middle\" style=\"padding-left:12px;white-space:nowrap;\">")
                .append(primaryButton(links.allUrl(), "下载完整 Excel", target))
                .append("</td></tr></table>")
                .append("<div style=\"margin-top:12px;padding-top:12px;border-top:1px solid #e0eaf4;font-size:12px;line-height:2.1;\">")
                .append(fileChip(links.worklogRankingUrl(), "工时排名（" + s.worklogRankedCount() + " 人）", target))
                .append(fileChip(links.adoptionRankingUrl(), "被引用排名（" + s.adoptionRankedCount() + " 人）", target))
                .append(fileChip(links.withRecordsUrl(), "有记录名单（" + s.withRecordsCount() + " 人）", target))
                .append(fileChip(links.withoutRecordsUrl(), "无记录名单（" + s.withoutRecordsCount() + " 人）", target))
                .append(fileChip(links.withoutWorklogUrl(), "无工时名单（" + s.withoutWorklogCount() + " 人）", target))
                .append("</div>");
        if (links.expiresAt() != null) {
            String ttlText = StatisticsExportMailSettingService.formatTtlLabel(links.ttlMinutes());
            html.append("<div style=\"margin-top:6px;font-size:11px;color:").append(MUTED).append(";\">")
                    .append(target == Target.PREVIEW
                            ? "预览模式下不生成真实文件链接；正式发送后链接有效期 " + escape(ttlText)
                              + "（预计至 " + DATE_TIME.format(links.expiresAt()) + " 自动失效）。"
                            : "下载链接有效期 " + escape(ttlText) + "（至 " + DATE_TIME.format(links.expiresAt())
                              + " 自动失效），过期后可登录系统在「数据统计 → 发送导出信息 → 发送记录」重新下载。")
                    .append("</div>");
        }
        html.append("</div>");
        return html.toString();
    }

    // ---- 工时排名 ----

    private static String worklogRankingTable(Report report, ExcelLinks links, Target target) {
        List<RankedMember> all = report.worklogRanking();
        if (all.isEmpty()) {
            return empty("所选范围内在清算周期内没有已确认工时记录。");
        }
        StringBuilder html = new StringBuilder();
        html.append(sectionToolbar("共 " + all.size() + " 人有已确认工时，按已确认总工时从高到低排名。",
                links.worklogRankingUrl(), "下载工时排名 Excel", target));
        tableHead(html, "名次", "姓名", "权限组 / 校区", "拍摄", "修图", "总工时", "被引");
        int shown = Math.min(all.size(), MAX_TABLE_ROWS);
        for (int i = 0; i < shown; i++) {
            RankedMember entry = all.get(i);
            Candidate c = entry.member();
            html.append("<tr style=\"background:").append(i % 2 == 0 ? "#ffffff" : "#fafcfe").append(";\">")
                    .append(rankCell(entry.rank()))
                    .append(nameCell(c))
                    .append(cell(joinMeta(c.groupName(), c.campus()), false))
                    .append(cell(formatHours(c.confirmedShootingMinutes()), true))
                    .append(cell(formatHours(c.confirmedRetouchingMinutes()), true))
                    .append("<td style=\"padding:8px 10px;border-bottom:1px solid #eef2f6;color:#1f3b57;font-weight:700;white-space:nowrap;\">")
                    .append(escape(formatHours(c.confirmedMinutes()))).append("</td>")
                    .append(cell(c.adoptedPhotos() > 0 ? c.adoptedPhotos() + " 张" : "—", true))
                    .append("</tr>");
        }
        html.append("</table>");
        if (all.size() > shown) {
            html.append(moreNote("仅展示前 " + shown + " 名，其余 " + (all.size() - shown) + " 人请下载工时排名 Excel 查看完整榜单。"));
        }
        return html.toString();
    }

    // ---- 被引用排名 ----

    private static String adoptionRankingTable(Report report, ExcelLinks links, Target target) {
        List<RankedMember> all = report.adoptionRanking();
        if (all.isEmpty()) {
            return empty("所选范围内在清算周期内没有图片被引用记录。");
        }
        StringBuilder html = new StringBuilder();
        html.append(sectionToolbar("共 " + all.size() + " 人有图片被引，按去重后的被引图片张数排名。",
                links.adoptionRankingUrl(), "下载被引用排名 Excel", target));
        tableHead(html, "名次", "姓名", "权限组 / 校区", "被引张数", "被引次数", "已确认工时");
        int shown = Math.min(all.size(), MAX_TABLE_ROWS);
        for (int i = 0; i < shown; i++) {
            RankedMember entry = all.get(i);
            Candidate c = entry.member();
            html.append("<tr style=\"background:").append(i % 2 == 0 ? "#ffffff" : "#fafcfe").append(";\">")
                    .append(rankCell(entry.rank()))
                    .append(nameCell(c))
                    .append(cell(joinMeta(c.groupName(), c.campus()), false))
                    .append("<td style=\"padding:8px 10px;border-bottom:1px solid #eef2f6;color:").append(GREEN)
                    .append(";font-weight:700;white-space:nowrap;\">").append(c.adoptedPhotos()).append(" 张</td>")
                    .append(cell(c.adoptionCount() + " 次", true))
                    .append(cell(c.confirmedMinutes() > 0 ? formatHours(c.confirmedMinutes()) : "0 小时", true))
                    .append("</tr>");
        }
        html.append("</table>");
        if (all.size() > shown) {
            html.append(moreNote("仅展示前 " + shown + " 名，其余 " + (all.size() - shown) + " 人请下载被引用排名 Excel 查看完整榜单。"));
        }
        return html.toString();
    }

    // ---- 有记录名单 ----

    private static String withRecordsSection(Report report, ExcelLinks links, Target target) {
        List<Candidate> all = report.withRecords();
        if (all.isEmpty()) {
            return empty("所选范围内没有成员在清算周期内产生记录。");
        }
        StringBuilder html = new StringBuilder();
        html.append(sectionToolbar("共 " + all.size() + " 人在清算周期内有工时、被引或参与选题上传记录（按姓名拼音排序）。",
                links.withRecordsUrl(), "下载有记录名单 Excel", target));
        tableHead(html, "姓名", "权限组 / 校区", "已确认工时", "工时条数", "被引张数", "参与上传");
        int shown = Math.min(all.size(), MAX_TABLE_ROWS);
        for (int i = 0; i < shown; i++) {
            Candidate c = all.get(i);
            String worklogText = c.worklogCount() == 0 ? "—" : c.worklogCount() + " 条"
                    + (c.pendingCount() > 0 ? "（待审 " + c.pendingCount() + "）" : "")
                    + (c.rejectedCount() > 0 ? "（退回 " + c.rejectedCount() + "）" : "");
            String uploadText = c.uploadedPhotos() > 0
                    ? c.projectCount() + " 选题 · " + c.uploadedPhotos() + " 张"
                    : (c.ongoingPhotos() > 0 ? "进行中 " + c.ongoingPhotos() + " 张" : "—");
            html.append("<tr style=\"background:").append(i % 2 == 0 ? "#ffffff" : "#fafcfe").append(";\">")
                    .append(nameCell(c))
                    .append(cell(joinMeta(c.groupName(), c.campus()), false))
                    .append(cell(c.confirmedMinutes() > 0 ? formatHours(c.confirmedMinutes()) : "—", true))
                    .append(cell(worklogText, false))
                    .append(cell(c.adoptedPhotos() > 0 ? c.adoptedPhotos() + " 张" : "—", true))
                    .append(cell(uploadText, false))
                    .append("</tr>");
        }
        html.append("</table>");
        if (all.size() > shown) {
            html.append(moreNote("仅展示前 " + shown + " 人，其余 " + (all.size() - shown) + " 人请下载有记录名单 Excel 查看全部。"));
        }
        return html.toString();
    }

    // ---- 无记录名单 ----

    private static String withoutRecordsSection(Report report, ExcelLinks links, Target target) {
        List<Candidate> all = report.withoutRecords();
        if (all.isEmpty()) {
            return empty("所选成员在清算周期内全部有记录，无空白记录人员。");
        }
        StringBuilder html = new StringBuilder();
        html.append(sectionToolbar("共 " + all.size() + " 人在清算周期内没有任何工时、被引或上传记录。",
                links.withoutRecordsUrl(), "下载无记录名单 Excel", target));
        int shown = Math.min(all.size(), MAX_NAME_CHIPS);
        html.append("<div style=\"background:#fafcfe;border:1px solid #e3e9f0;border-radius:8px;padding:12px 14px;line-height:2.1;\">");
        for (int i = 0; i < shown; i++) {
            Candidate c = all.get(i);
            String label = c.displayName() + (c.groupName() == null ? "" : "（" + c.groupName() + "）");
            html.append("<span style=\"display:inline-block;background:#ffffff;border:1px solid #dce5ef;border-radius:6px;")
                    .append("padding:2px 9px;margin:0 6px 6px 0;font-size:12px;color:#2c3e50;\">")
                    .append(escape(label)).append("</span>");
        }
        html.append("</div>");
        if (all.size() > shown) {
            html.append(moreNote("仅展示前 " + shown + " 人，其余 " + (all.size() - shown) + " 人请下载无记录名单 Excel 查看全部。"));
        }
        return html.toString();
    }

    // ---- 无工时名单 ----

    private static String withoutWorklogSection(Report report, ExcelLinks links, Target target) {
        List<Candidate> all = report.withoutWorklog();
        if (all.isEmpty()) {
            return empty("所选成员在清算周期内全部有已确认工时。");
        }
        StringBuilder html = new StringBuilder();
        html.append(sectionToolbar("共 " + all.size() + " 人已确认工时为 0（优先列出有被引、上传或待审记录的人员，便于核对）。",
                links.withoutWorklogUrl(), "下载无工时名单 Excel", target));
        tableHead(html, "姓名", "权限组 / 校区", "情况说明", "被引张数");
        int shown = Math.min(all.size(), MAX_TABLE_ROWS);
        for (int i = 0; i < shown; i++) {
            Candidate c = all.get(i);
            boolean highlight = c.hasRecords();
            html.append("<tr style=\"background:").append(i % 2 == 0 ? "#ffffff" : "#fafcfe").append(";\">")
                    .append(nameCell(c))
                    .append(cell(joinMeta(c.groupName(), c.campus()), false))
                    .append("<td style=\"padding:8px 10px;border-bottom:1px solid #eef2f6;color:")
                    .append(highlight ? AMBER : MUTED).append(";\">").append(escape(c.withoutWorklogReason())).append("</td>")
                    .append(cell(c.adoptedPhotos() > 0 ? c.adoptedPhotos() + " 张" : "—", true))
                    .append("</tr>");
        }
        html.append("</table>");
        if (all.size() > shown) {
            html.append(moreNote("仅展示前 " + shown + " 人，其余 " + (all.size() - shown) + " 人请下载无工时名单 Excel 查看全部。"));
        }
        return html.toString();
    }

    // ---- 公共 HTML 片段 ----

    private static String sectionToolbar(String summaryText, String url, String buttonLabel, Target target) {
        StringBuilder html = new StringBuilder();
        html.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin:0 0 8px;\"><tr>")
                .append("<td style=\"font-size:12px;color:#5c6f82;line-height:1.6;\">").append(escape(summaryText)).append("</td>")
                .append("<td align=\"right\" style=\"padding-left:10px;white-space:nowrap;\">")
                .append(inlineExcelLink(url, buttonLabel, target))
                .append("</td></tr></table>");
        return html.toString();
    }

    private static String primaryButton(String url, String label, Target target) {
        if (target == Target.PREVIEW || url == null || url.isBlank()) {
            return "<span style=\"display:inline-block;background:" + BLUE + ";color:#ffffff;font-size:13px;font-weight:600;"
                    + "padding:9px 18px;border-radius:8px;opacity:0.9;\">" + escape(label) + "（发送后生效）</span>";
        }
        return "<a href=\"" + escape(url) + "\" target=\"_blank\" rel=\"noopener noreferrer\" "
                + "style=\"display:inline-block;background:" + BLUE + ";color:#ffffff;text-decoration:none;"
                + "font-size:13px;font-weight:600;padding:9px 18px;border-radius:8px;\">" + escape(label) + "</a>";
    }

    private static String fileChip(String url, String label, Target target) {
        if (target == Target.PREVIEW || url == null || url.isBlank()) {
            return "<span style=\"display:inline-block;background:#ffffff;border:1px solid #c9daec;border-radius:6px;"
                    + "padding:2px 10px;margin:0 8px 6px 0;color:#356b96;font-weight:500;\">" + escape(label) + " .xlsx</span>";
        }
        return "<a href=\"" + escape(url) + "\" target=\"_blank\" rel=\"noopener noreferrer\" "
                + "style=\"display:inline-block;background:#ffffff;border:1px solid #c9daec;border-radius:6px;"
                + "padding:2px 10px;margin:0 8px 6px 0;color:#356b96;text-decoration:none;font-weight:500;\">"
                + escape(label) + " .xlsx</a>";
    }

    private static String inlineExcelLink(String url, String label, Target target) {
        if (target == Target.PREVIEW || url == null || url.isBlank()) {
            return "<span style=\"font-size:12px;color:#356b96;text-decoration:underline;\">" + escape(label) + "</span>";
        }
        return "<a href=\"" + escape(url) + "\" target=\"_blank\" rel=\"noopener noreferrer\" "
                + "style=\"font-size:12px;color:#356b96;text-decoration:underline;font-weight:600;\">" + escape(label) + "</a>";
    }

    private static void tableHead(StringBuilder html, String... heads) {
        html.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" ")
                .append("style=\"border:1px solid #e3e9f0;border-radius:8px;border-collapse:separate;font-size:13px;\">")
                .append("<tr style=\"background:#f2f6fa;\">");
        for (String head : heads) {
            html.append("<th align=\"left\" style=\"padding:8px 10px;font-size:12px;font-weight:600;color:")
                    .append(MUTED).append(";border-bottom:1px solid #e3e9f0;white-space:nowrap;\">").append(head).append("</th>");
        }
        html.append("</tr>");
    }

    private static String rankCell(int rank) {
        String bg = switch (rank) {
            case 1 -> "#fff3d6";
            case 2 -> "#eef3f8";
            case 3 -> "#fbece3";
            default -> "#f6f9fc";
        };
        String color = switch (rank) {
            case 1 -> "#a86700";
            case 2 -> "#4a5a6a";
            case 3 -> "#9c4d24";
            default -> SLATE;
        };
        return "<td style=\"padding:8px 10px;border-bottom:1px solid #eef2f6;white-space:nowrap;\">"
                + "<span style=\"display:inline-block;min-width:24px;text-align:center;font-size:12px;font-weight:700;"
                + "color:" + color + ";background:" + bg + ";border-radius:999px;padding:2px 7px;\">#" + rank + "</span></td>";
    }

    private static String nameCell(Candidate c) {
        String badge = c.sameNameCount() > 0
                ? " <span style=\"font-size:11px;color:" + AMBER + ";\">（同名）</span>" : "";
        return "<td style=\"padding:8px 10px;border-bottom:1px solid #eef2f6;color:#1f2d3d;font-weight:600;white-space:nowrap;\">"
                + escape(c.displayName()) + badge + "</td>";
    }

    private static String cell(String value, boolean nowrap) {
        return "<td style=\"padding:8px 10px;border-bottom:1px solid #eef2f6;color:#1f2d3d;"
                + (nowrap ? "white-space:nowrap;" : "") + "\">" + escape(value) + "</td>";
    }

    private static String empty(String text) {
        return "<div style=\"background:#f6f9fc;border:1px dashed #d5dee8;border-radius:8px;padding:16px;text-align:center;"
                + "font-size:13px;color:" + MUTED + ";\">" + escape(text) + "</div>";
    }

    private static String moreNote(String text) {
        return "<div style=\"font-size:12px;color:" + AMBER + ";margin-top:8px;\">" + escape(text) + "</div>";
    }

    // ---- 纯文本版本 ----

    private static String plainText(Report report, BrandSnapshot brand, String recipientName,
                                    ExcelLinks links, String siteUrl) {
        Summary s = report.summary();
        StringBuilder text = new StringBuilder();
        text.append(brand.title()).append(" · 统计导出报告\n")
                .append("清算周期：").append(DATE.format(report.from())).append(" 至 ").append(DATE.format(report.to())).append("\n")
                .append("收件人：").append(nullToEmpty(recipientName)).append("\n\n")
                .append("统计成员：").append(s.selectedCount()).append(" 人（有记录 ").append(s.withRecordsCount())
                .append(" 人，无记录 ").append(s.withoutRecordsCount()).append(" 人，无工时 ").append(s.withoutWorklogCount()).append(" 人）\n")
                .append("已确认总工时：").append(formatHours(s.totalConfirmedMinutes()))
                .append("；被引图片合计：").append(s.totalAdoptedPhotos()).append(" 张（共 ").append(s.totalAdoptionCount()).append(" 次）\n\n");
        if (links.allUrl() != null && !links.allUrl().isBlank()) {
            text.append("【Excel 下载链接（有效期 ")
                    .append(StatisticsExportMailSettingService.formatTtlLabel(links.ttlMinutes()))
                    .append(links.expiresAt() == null ? "" : "，至 " + DATE_TIME.format(links.expiresAt()))
                    .append("）】\n")
                    .append("- 完整统计报告：").append(links.allUrl()).append("\n")
                    .append("- 工时排名：").append(nullToEmpty(links.worklogRankingUrl())).append("\n")
                    .append("- 被引用排名：").append(nullToEmpty(links.adoptionRankingUrl())).append("\n")
                    .append("- 有记录名单：").append(nullToEmpty(links.withRecordsUrl())).append("\n")
                    .append("- 无记录名单：").append(nullToEmpty(links.withoutRecordsUrl())).append("\n")
                    .append("- 无工时名单：").append(nullToEmpty(links.withoutWorklogUrl())).append("\n\n");
        }
        text.append("【工时排名（前 20）】\n");
        if (report.worklogRanking().isEmpty()) text.append("无\n");
        for (int i = 0; i < Math.min(report.worklogRanking().size(), 20); i++) {
            RankedMember entry = report.worklogRanking().get(i);
            text.append("#").append(entry.rank()).append(" ").append(entry.member().displayName())
                    .append("：").append(formatHours(entry.member().confirmedMinutes())).append("\n");
        }
        text.append("\n【被引用排名（前 20）】\n");
        if (report.adoptionRanking().isEmpty()) text.append("无\n");
        for (int i = 0; i < Math.min(report.adoptionRanking().size(), 20); i++) {
            RankedMember entry = report.adoptionRanking().get(i);
            text.append("#").append(entry.rank()).append(" ").append(entry.member().displayName())
                    .append("：").append(entry.member().adoptedPhotos()).append(" 张（").append(entry.member().adoptionCount()).append(" 次）\n");
        }
        if (siteUrl != null && !siteUrl.isBlank()) {
            text.append("\n登录查看：").append(siteUrl).append("\n");
        }
        return text.toString();
    }

    // ---- 小工具 ----

    static String formatHours(int minutes) {
        if (minutes <= 0) return "0 小时";
        double hours = minutes / 60.0;
        String formatted = String.format(java.util.Locale.ROOT, "%.2f", hours);
        if (formatted.endsWith(".00")) formatted = formatted.substring(0, formatted.length() - 3);
        else if (formatted.endsWith("0")) formatted = formatted.substring(0, formatted.length() - 1);
        return formatted + " 小时";
    }

    private static String joinMeta(String group, String campus) {
        boolean hasGroup = group != null && !group.isBlank();
        boolean hasCampus = campus != null && !campus.isBlank();
        if (hasGroup && hasCampus) return group + " · " + campus;
        if (hasGroup) return group;
        if (hasCampus) return campus;
        return "—";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String escape(String value) {
        return MailRendering.escape(value);
    }

    private static Map<String, String> variables() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("siteName", "面板品牌名称");
        map.put("siteSlogan", "品牌 Slogan");
        map.put("logo", "品牌图标（完整的 <img> 标签，44×44）");
        map.put("logoSrc", "品牌图标地址");
        map.put("recipientName", "触发导出者（收件人）姓名");
        map.put("recipientEmail", "收件人邮箱");
        map.put("periodFrom", "统计开始日期");
        map.put("periodTo", "统计结束日期");
        map.put("summaryCards", "汇总卡片（统计范围人数、已确认总工时、被引图片合计、无工时名单）");
        map.put("excelLinks", "Excel 表格下载区（完整报告 + 5 份分项名单下载链接）");
        map.put("worklogRankingTable", "工时排名表（按已确认总工时降序，含工时排名 Excel 链接）");
        map.put("adoptionRankingTable", "被引用排名表（按被引图片张数降序，含被引用排名 Excel 链接）");
        map.put("withRecordsSection", "有记录的名单（含人数统计、列表预览及 Excel 下载链接）");
        map.put("withoutRecordsSection", "无记录的名单（含人数统计、成员名单及 Excel 下载链接）");
        map.put("withoutWorklogSection", "无工时的名单（含人数统计、情况说明及 Excel 下载链接）");
        map.put("selectedCount", "所选统计成员总人数");
        map.put("worklogRankedCount", "有已确认工时的人数");
        map.put("adoptionRankedCount", "有被引图片的人数");
        map.put("withRecordsCount", "有记录名单人数");
        map.put("withoutRecordsCount", "无记录名单人数");
        map.put("withoutWorklogCount", "无工时名单人数");
        map.put("totalConfirmedHours", "已确认总工时合计");
        map.put("totalShootingHours", "已确认拍摄时长合计");
        map.put("totalRetouchingHours", "已确认修图时长合计");
        map.put("totalPendingCount", "待审核工时总条数");
        map.put("totalRejectedCount", "已退回工时总条数");
        map.put("totalAdoptedPhotos", "被引图片张数合计");
        map.put("totalAdoptionCount", "被引总次数");
        map.put("totalUploadedPhotos", "本期已结束选题上传图片合计");
        map.put("excelAllUrl", "完整统计报告 Excel 下载链接（预览时为空）");
        map.put("worklogRankingExcelUrl", "工时排名 Excel 下载链接");
        map.put("adoptionRankingExcelUrl", "被引用排名 Excel 下载链接");
        map.put("withRecordsExcelUrl", "有记录名单 Excel 下载链接");
        map.put("withoutRecordsExcelUrl", "无记录名单 Excel 下载链接");
        map.put("withoutWorklogExcelUrl", "无工时名单 Excel 下载链接");
        map.put("downloadExpiresAt", "Excel 下载链接有效期截止时间");
        map.put("downloadTtlLabel", "Excel 下载链接有效时长（由管理员配置，如 24 小时、7 天）");
        map.put("generatedAt", "生成时间");
        map.put("siteUrl", "站点地址（未配置时为空；可用 {{#siteUrl}}…{{/siteUrl}} 包住）");
        return Collections.unmodifiableMap(map);
    }

    public record Rendered(String subject, String html, String plainText, List<OutgoingMail.InlineImage> inlineImages) {}
}
