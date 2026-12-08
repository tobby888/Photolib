package cn.photolib.statistics.exportmail;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.permission.PermissionCode;
import cn.photolib.settlement.SettlementStatementService;
import cn.photolib.worklog.WorklogProjectSql;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.text.Collator;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 统计导出信息邮件的数据口径与汇总：按清算周期（选题结束时间）和所选成员范围计算
 * 工时排名、被引用排名、有记录名单、无记录名单与无工时名单。
 *
 * <p>数据口径与 {@link SettlementStatementService} 保持一致：工时和被引按所属选题的结束时间
 * 落入 {@code [from, to]} 区间（管理员手填的自定义选题按工时工作日期算），并按去掉首尾空白后的
 * 账号姓名匹配记录。</p>
 */
@Service
@RequiredArgsConstructor
public class StatisticsExportMailDataService {
    static final int MAX_RANGE_DAYS = 366 * 3;
    static final int MAX_SELECTED_USERS = 2000;

    private static final String SETTLED_PROJECT = """
            (p.deleted=0 AND p.status='COMPLETED'
             AND p.completed_at >= :fromDate AND p.completed_at < :toExclusive)""";
    private static final String ONGOING_PROJECT = """
            (p.deleted=0 AND (p.status IN ('DRAFT','ACTIVE')
             OR (p.status='COMPLETED' AND p.completed_at >= :toExclusive)))""";
    private static final String PARTICIPATION = "(%s OR (%s AND x.entered_at < :toExclusive))"
            .formatted(SETTLED_PROJECT, ONGOING_PROJECT);

    private final JdbcClient jdbc;

    static void validateRange(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择统计时间范围");
        }
        if (to.isBefore(from)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "结束日期不能早于开始日期");
        }
        if (from.plusDays(MAX_RANGE_DAYS).isBefore(to)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "统计时间范围最长三年");
        }
    }

    /** 全部在用账号及其在清算周期内的汇总指标，附带权限码目录供前端做权限筛选。 */
    public CandidatePayload candidates(LocalDate from, LocalDate to) {
        validateRange(from, to);
        Map<Long, List<String>> groupPermissions = loadGroupPermissions();
        List<Candidate> rows = jdbc.sql("""
                WITH wl AS (
                    SELECT TRIM(w.member_name) AS name, COUNT(*) AS cnt,
                           SUM(CASE WHEN w.status='CONFIRMED' THEN w.shooting_minutes ELSE 0 END) AS confirmed_shooting,
                           SUM(CASE WHEN w.status='CONFIRMED' THEN w.retouching_minutes ELSE 0 END) AS confirmed_retouching,
                           SUM(CASE WHEN w.status='CONFIRMED' THEN w.shooting_minutes + w.retouching_minutes ELSE 0 END) AS confirmed_minutes,
                           SUM(CASE WHEN w.status='SUBMITTED' THEN 1 ELSE 0 END) AS pending_count,
                           SUM(CASE WHEN w.status='SUBMITTED' THEN w.shooting_minutes + w.retouching_minutes ELSE 0 END) AS pending_minutes,
                           SUM(CASE WHEN w.status='REJECTED' THEN 1 ELSE 0 END) AS rejected_count
                    FROM worklog w
                    %4$s
                    WHERE w.deleted=0 AND w.status<>'DRAFT' AND w.member_name IS NOT NULL AND %5$s
                    GROUP BY TRIM(w.member_name)
                ),
                ad AS (
                    SELECT TRIM(a.photographer_name) AS name, COUNT(DISTINCT a.photo_id) AS photos, COUNT(*) AS adoptions
                    FROM adoption a JOIN project p ON p.id=a.project_id
                    WHERE a.deleted=0 AND %1$s
                    GROUP BY TRIM(a.photographer_name)
                ),
                up AS (
                    SELECT y.name,
                           SUM(y.ended) AS photos,
                           COUNT(DISTINCT CASE WHEN y.ended=1 THEN y.project_id END) AS projects,
                           SUM(1 - y.ended) AS ongoing_photos,
                           COUNT(DISTINCT CASE WHEN y.ended=0 THEN y.project_id END) AS ongoing_projects
                    FROM (
                        SELECT TRIM(x.photographer_name) AS name, p.id AS project_id,
                               CASE WHEN %1$s THEN 1 ELSE 0 END AS ended
                        FROM (%3$s) x
                        JOIN project p ON p.id=x.project_id
                        WHERE %2$s
                    ) y
                    GROUP BY y.name
                ),
                names AS (
                    SELECT TRIM(display_name) AS name, COUNT(*) AS cnt
                    FROM app_user WHERE deleted=0 AND enabled=TRUE
                    GROUP BY TRIM(display_name)
                )
                SELECT u.id, u.username, TRIM(u.display_name), u.email, c.name, g.id, g.code, g.name,
                       COALESCE(wl.cnt,0), COALESCE(wl.confirmed_shooting,0), COALESCE(wl.confirmed_retouching,0),
                       COALESCE(wl.confirmed_minutes,0), COALESCE(wl.pending_count,0), COALESCE(wl.pending_minutes,0),
                       COALESCE(wl.rejected_count,0), COALESCE(ad.photos,0), COALESCE(ad.adoptions,0),
                       COALESCE(n.cnt,1) - 1, COALESCE(up.photos,0), COALESCE(up.projects,0),
                       COALESCE(up.ongoing_photos,0), COALESCE(up.ongoing_projects,0)
                FROM app_user u
                LEFT JOIN campus c ON c.id=u.campus_id
                LEFT JOIN permission_group g ON g.id=u.permission_group_id
                LEFT JOIN wl ON wl.name=TRIM(u.display_name)
                LEFT JOIN ad ON ad.name=TRIM(u.display_name)
                LEFT JOIN up ON up.name=TRIM(u.display_name)
                LEFT JOIN names n ON n.name=TRIM(u.display_name)
                WHERE u.deleted=0 AND u.enabled=TRUE
                ORDER BY TRIM(u.display_name), u.id
                """.formatted(SETTLED_PROJECT, PARTICIPATION,
                        SettlementStatementService.projectPhotos(SettlementStatementService.UPLOADED_PHOTO),
                        WorklogProjectSql.joins(), WorklogProjectSql.settled()))
                .param("fromDate", from)
                .param("toExclusive", to.plusDays(1))
                .query((rs, n) -> {
                    Long groupId = rs.getObject(6, Long.class);
                    List<String> perms = groupId == null ? List.of() : groupPermissions.getOrDefault(groupId, List.of());
                    return new Candidate(
                            rs.getLong(1),
                            rs.getString(2),
                            rs.getString(3),
                            blankToNull(rs.getString(4)),
                            blankToNull(rs.getString(5)),
                            groupId,
                            blankToNull(rs.getString(7)),
                            blankToNull(rs.getString(8)),
                            perms,
                            rs.getInt(9),
                            rs.getInt(10),
                            rs.getInt(11),
                            rs.getInt(12),
                            rs.getInt(13),
                            rs.getInt(14),
                            rs.getInt(15),
                            rs.getInt(16),
                            rs.getInt(17),
                            rs.getInt(18),
                            rs.getInt(19),
                            rs.getInt(20),
                            rs.getInt(21),
                            rs.getInt(22));
                })
                .list();
        List<PermissionOption> permissionOptions = java.util.Arrays.stream(PermissionCode.values())
                .map(code -> new PermissionOption(code.name(), code.label(), code.category().label()))
                .toList();
        return new CandidatePayload(sortByPinyin(rows), permissionOptions);
    }

    /** 按所选时间范围和用户范围生成完整统计导出报告。 */
    public Report buildReport(LocalDate from, LocalDate to, List<Long> userIds) {
        validateRange(from, to);
        LinkedHashSet<Long> ids = new LinkedHashSet<>(userIds == null ? List.of() : userIds);
        ids.remove(null);
        if (ids.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请至少选择一名统计成员");
        }
        if (ids.size() > MAX_SELECTED_USERS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "一次最多统计 " + MAX_SELECTED_USERS + " 名成员");
        }
        Map<Long, Candidate> byId = candidates(from, to).candidates().stream()
                .collect(Collectors.toMap(Candidate::userId, Function.identity()));
        List<Candidate> selected = new ArrayList<>(ids.size());
        List<String> missing = new ArrayList<>();
        for (Long id : ids) {
            Candidate candidate = byId.get(id);
            if (candidate == null) missing.add("#" + id);
            else selected.add(candidate);
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "以下账号不存在或已停用："
                    + String.join("、", missing.size() > 10 ? missing.subList(0, 10) : missing)
                    + (missing.size() > 10 ? " 等 " + missing.size() + " 个" : ""));
        }
        return assembleReport(from, to, selected);
    }

    Report assembleReport(LocalDate from, LocalDate to, List<Candidate> selected) {
        Collator chinese = Collator.getInstance(Locale.CHINA);
        Comparator<Candidate> byPinyin = Comparator
                .comparing(Candidate::displayName, Comparator.nullsLast(chinese::compare))
                .thenComparingLong(Candidate::userId);

        List<Candidate> worklogCandidates = selected.stream()
                .filter(c -> c.confirmedMinutes() > 0)
                .sorted(Comparator.comparingInt(Candidate::confirmedMinutes).reversed()
                        .thenComparing(Comparator.comparingInt(Candidate::adoptedPhotos).reversed())
                        .thenComparing(byPinyin))
                .toList();
        List<RankedMember> worklogRanking = assignRanks(worklogCandidates, Candidate::confirmedMinutes);

        List<Candidate> adoptionCandidates = selected.stream()
                .filter(c -> c.adoptedPhotos() > 0)
                .sorted(Comparator.comparingInt(Candidate::adoptedPhotos).reversed()
                        .thenComparing(Comparator.comparingInt(Candidate::adoptionCount).reversed())
                        .thenComparing(Comparator.comparingInt(Candidate::confirmedMinutes).reversed())
                        .thenComparing(byPinyin))
                .toList();
        List<RankedMember> adoptionRanking = assignRanks(adoptionCandidates, Candidate::adoptedPhotos);

        List<Candidate> withRecords = selected.stream()
                .filter(Candidate::hasRecords)
                .sorted(byPinyin)
                .toList();

        List<Candidate> withoutRecords = selected.stream()
                .filter(c -> !c.hasRecords())
                .sorted(byPinyin)
                .toList();

        List<Candidate> withoutWorklog = selected.stream()
                .filter(c -> c.confirmedMinutes() <= 0)
                .sorted(Comparator.comparing((Candidate c) -> !c.hasRecords())
                        .thenComparing(Comparator.comparingInt(Candidate::adoptedPhotos).reversed())
                        .thenComparing(Comparator.comparingInt(Candidate::pendingCount).reversed())
                        .thenComparing(byPinyin))
                .toList();

        int totalShooting = selected.stream().mapToInt(Candidate::confirmedShootingMinutes).sum();
        int totalRetouching = selected.stream().mapToInt(Candidate::confirmedRetouchingMinutes).sum();
        int totalConfirmed = selected.stream().mapToInt(Candidate::confirmedMinutes).sum();
        int totalPending = selected.stream().mapToInt(Candidate::pendingCount).sum();
        int totalRejected = selected.stream().mapToInt(Candidate::rejectedCount).sum();
        int totalAdoptedPhotos = selected.stream().mapToInt(Candidate::adoptedPhotos).sum();
        int totalAdoptionCount = selected.stream().mapToInt(Candidate::adoptionCount).sum();
        int totalUploadedPhotos = selected.stream().mapToInt(Candidate::uploadedPhotos).sum();
        int sameNameMembers = (int) selected.stream().filter(c -> c.sameNameCount() > 0).count();

        Summary summary = new Summary(
                selected.size(),
                worklogRanking.size(),
                adoptionRanking.size(),
                withRecords.size(),
                withoutRecords.size(),
                withoutWorklog.size(),
                totalShooting,
                totalRetouching,
                totalConfirmed,
                totalPending,
                totalRejected,
                totalAdoptedPhotos,
                totalAdoptionCount,
                totalUploadedPhotos,
                sameNameMembers);
        return new Report(from, to, List.copyOf(selected), worklogRanking, adoptionRanking,
                withRecords, withoutRecords, withoutWorklog, summary);
    }

    private static List<RankedMember> assignRanks(List<Candidate> ordered,
                                                  java.util.function.ToIntFunction<Candidate> score) {
        List<RankedMember> result = new ArrayList<>(ordered.size());
        int prevRank = 0;
        int prevScore = Integer.MIN_VALUE;
        for (int i = 0; i < ordered.size(); i++) {
            Candidate candidate = ordered.get(i);
            int current = score.applyAsInt(candidate);
            int rank = (i > 0 && current == prevScore) ? prevRank : (i + 1);
            result.add(new RankedMember(rank, candidate));
            prevRank = rank;
            prevScore = current;
        }
        return List.copyOf(result);
    }

    private List<Candidate> sortByPinyin(List<Candidate> rows) {
        Collator chinese = Collator.getInstance(Locale.CHINA);
        return rows.stream()
                .sorted(Comparator.comparing(Candidate::displayName, Comparator.nullsLast(chinese::compare))
                        .thenComparingLong(Candidate::userId))
                .toList();
    }

    private Map<Long, List<String>> loadGroupPermissions() {
        Map<Long, List<String>> map = new LinkedHashMap<>();
        jdbc.sql("SELECT group_id, permission_code FROM permission_group_permission ORDER BY group_id, permission_code")
                .query((rs, n) -> {
                    map.computeIfAbsent(rs.getLong(1), id -> new ArrayList<>()).add(rs.getString(2));
                    return 0;
                }).list();
        Map<Long, List<String>> immutable = new LinkedHashMap<>();
        map.forEach((id, codes) -> immutable.put(id, List.copyOf(codes)));
        return immutable;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public record PermissionOption(String code, String label, String category) {}

    public record CandidatePayload(List<Candidate> candidates, List<PermissionOption> permissions) {}

    public record Candidate(long userId, String username, String displayName, String email, String campus,
                            Long permissionGroupId, String permissionGroupCode, String groupName,
                            List<String> permissions,
                            int worklogCount, int confirmedShootingMinutes, int confirmedRetouchingMinutes,
                            int confirmedMinutes, int pendingCount, int pendingMinutes, int rejectedCount,
                            int adoptedPhotos, int adoptionCount, int sameNameCount,
                            int uploadedPhotos, int projectCount, int ongoingPhotos, int ongoingProjectCount) {
        public Candidate {
            permissions = permissions == null ? List.of() : List.copyOf(permissions);
        }

        public boolean hasRecords() {
            return worklogCount > 0 || adoptionCount > 0 || uploadedPhotos > 0 || ongoingPhotos > 0;
        }

        /** 用于无工时名单里的状态说明，方便一眼分辨「有被引/待审」与「完全无记录」。 */
        public String withoutWorklogReason() {
            List<String> notes = new ArrayList<>();
            if (pendingCount > 0) notes.add("待审核工时 " + pendingCount + " 条");
            if (rejectedCount > 0) notes.add("已退回工时 " + rejectedCount + " 条");
            if (adoptedPhotos > 0) notes.add("有被引 " + adoptedPhotos + " 张（未报工时）");
            if (uploadedPhotos > 0) notes.add("已结束选题上传 " + uploadedPhotos + " 张");
            if (ongoingPhotos > 0) notes.add("未结束选题上传 " + ongoingPhotos + " 张");
            return notes.isEmpty() ? "期内无任何记录" : String.join("；", notes);
        }

        public String remark() {
            return sameNameCount > 0 ? "存在 " + sameNameCount + " 个同名在用账号（按姓名汇总）" : "";
        }
    }

    public record RankedMember(int rank, Candidate member) {}

    public record Summary(int selectedCount, int worklogRankedCount, int adoptionRankedCount,
                          int withRecordsCount, int withoutRecordsCount, int withoutWorklogCount,
                          int totalConfirmedShootingMinutes, int totalConfirmedRetouchingMinutes,
                          int totalConfirmedMinutes, int totalPendingCount, int totalRejectedCount,
                          int totalAdoptedPhotos, int totalAdoptionCount, int totalUploadedPhotos,
                          int sameNameMembers) {}

    public record Report(LocalDate from, LocalDate to, List<Candidate> selected,
                         List<RankedMember> worklogRanking, List<RankedMember> adoptionRanking,
                         List<Candidate> withRecords, List<Candidate> withoutRecords,
                         List<Candidate> withoutWorklog, Summary summary) {}
}
