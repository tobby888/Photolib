package cn.photolib.worklog;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.util.LikeFilter;
import cn.photolib.permission.PermissionCode;
import cn.photolib.worklog.MyWorklogService.*;
import cn.photolib.worklog.model.WorklogSource;
import cn.photolib.worklog.model.WorklogStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
@RequiredArgsConstructor
class MyWorklogRepository {
    private final JdbcClient jdbc;

    // 展示原申报入口。链接撤销不抹去工时；链接和开放项目事后挂上内部需求也不展示该需求。
    private static final String ORIGIN = """
            FROM worklog w
            LEFT JOIN photo_request r ON r.id = w.request_id AND w.open_project_id IS NULL AND w.share_link_id IS NULL
            LEFT JOIN project_share_link l ON l.id = w.share_link_id
            LEFT JOIN project p ON p.id = COALESCE(w.open_project_id, l.project_id, r.project_id)
                AND w.custom_project_title IS NULL
            """;
    private static final String TITLE = WorklogProjectSql.title("w", "p");
    // 先取最近一次提交，再按时间筛选。不能用草稿创建时间，也不能让重交前的流水重复计入。
    private static final String LAST_SUBMISSION = """
            LEFT JOIN worklog_review_log s ON s.id = (
                SELECT h.id FROM worklog_review_log h
                WHERE h.worklog_id = w.id AND h.action = 'SUBMITTED'
                ORDER BY h.created_at DESC, h.id DESC LIMIT 1)
            """;

    @Transactional(readOnly = true)
    public Result list(AuthenticatedUser user, String studentId, Filter filter) {
        Map<String, Object> params = new HashMap<>();
        boolean reviews = filter.scope() == Scope.REVIEWED;
        String scope = " WHERE w.deleted = 0";
        if (reviews) {
            params.put("userId", user.id());
            // 审核记录仍遵守当前校区授权，与工时审核页一致。
            if (user.isCampusScoped()) {
                scope += " AND w.request_id IN (SELECT id FROM photo_request WHERE deleted=0 AND campus_id IN (:campuses))";
                params.put("campuses", user.scopedCampusIds());
            }
        } else {
            // user_id 可能是代填人或开链接的人。个人工时只认学号，站内、开放项目、外链同一口径。
            scope += " AND w.member_student_id = :studentId";
            params.put("studentId", studentId);
        }
        // 选题候选只跟随当前视图，不受日期、状态、审核动作等筛选影响。
        List<Project> projects = jdbc.sql("SELECT DISTINCT p.id, " + TITLE + " AS project_title "
                        + ORIGIN + (reviews ? reviewJoin("") : "") + scope + " ORDER BY project_title, p.id")
                .params(params)
                .query((rs, row) -> new Project(rs.getObject(1, Long.class), rs.getString(2))).list();

        String date = switch (filter.dateField()) {
            case WORK_DATE -> "w.work_date";
            case SUBMITTED_AT -> "s.created_at";
            case REVIEWED_AT -> "mine.reviewed_at";
        };
        String reviewFilter = "";
        if (filter.reviewAction() != null) {
            reviewFilter = " AND action = :reviewAction";
            params.put("reviewAction", filter.reviewAction().name());
        }
        String where = scope + conditions(filter, params);
        if (filter.dateField() == DateField.REVIEWED_AT) {
            reviewFilter += dateRange(filter, "created_at", params);
        } else {
            where += dateRange(filter, date, params);
        }
        String origin = ORIGIN + (reviews ? reviewJoin(reviewFilter) : "");
        // 没有按申报时间筛选时，状态汇总不需要查审核流水。
        boolean needsSubmission = filter.dateField() == DateField.SUBMITTED_AT && (filter.from() != null || filter.to() != null);
        List<Total> totals = jdbc.sql("SELECT w.status, COUNT(*), SUM(w.shooting_minutes + w.retouching_minutes) "
                        + origin + (needsSubmission ? LAST_SUBMISSION : "") + where + " GROUP BY w.status")
                .params(params)
                .query((rs, row) -> new Total(WorklogStatus.valueOf(rs.getString(1)), rs.getLong(2), rs.getLong(3)))
                .list();
        if (filter.status() != null) {
            where += " AND w.status = :status";
            params.put("status", filter.status().name());
        }
        long total = totals.stream().filter(t -> filter.status() == null || t.status() == filter.status())
                .mapToLong(Total::count).sum();
        int page = filter.page();
        int pageSize = filter.pageSize();
        List<Entry> items = jdbc.sql("""
                        SELECT w.id, w.open_project_id, w.share_link_id, %s AS project_title, w.custom_project_title,
                               r.title AS request_title, c.name AS campus_name, w.member_name, w.member_student_id,
                               w.work_date, w.shooting_minutes, w.retouching_minutes, w.remark, w.status,
                               s.created_at AS submitted_at, s.backfilled, w.confirmed_at, w.reject_reason
                        """.formatted(TITLE) + origin + LAST_SUBMISSION + " LEFT JOIN campus c ON c.id = r.campus_id "
                        + where + " ORDER BY " + date + " DESC, w.id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size", pageSize).param("offset", (long) (page - 1) * pageSize)
                .query(MyWorklogRepository::entry).list();
        attachHistory(items, user);
        return new Result(studentId, null, new PageResponse<>(items, page, pageSize, total, (total + pageSize - 1) / pageSize),
                totals, projects);
    }

    // 先按本人、动作和审核时间筛选，再按工时归并。先退回再批准的工时两种筛选都能找到，
    // 在全部结果中只计一次。不能只查 worklog.confirmed_by，重交或再次审核会覆盖它。
    private static String reviewJoin(String conditions) {
        return """
                JOIN (SELECT worklog_id, MAX(created_at) AS reviewed_at
                      FROM worklog_review_log
                      WHERE actor_id = :userId AND action IN ('CONFIRMED','REJECTED')%s
                      GROUP BY worklog_id) mine ON mine.worklog_id = w.id
                """.formatted(conditions);
    }

    private static String dateRange(Filter filter, String date, Map<String, Object> params) {
        boolean workDate = filter.dateField() == DateField.WORK_DATE;
        String where = "";
        if (filter.from() != null) {
            where += " AND " + date + " >= :fromDate";
            params.put("fromDate", workDate ? filter.from() : filter.from().atStartOfDay());
        }
        if (filter.to() != null) {
            where += " AND " + date + " < :until";
            LocalDate until = filter.to().plusDays(1);
            params.put("until", workDate ? until : until.atStartOfDay());
        }
        return where;
    }

    private static String conditions(Filter filter, Map<String, Object> params) {
        String where = "";
        if (filter.projectId() != null) {
            where += " AND p.id = :projectId";
            params.put("projectId", filter.projectId());
        }
        if (StringUtils.hasText(filter.customProjectTitle())) {
            where += " AND w.custom_project_title = :customTitle";
            params.put("customTitle", filter.customProjectTitle().strip());
        }
        if (StringUtils.hasText(filter.keyword())) {
            where += """
                     AND (w.member_name LIKE :keyword ESCAPE '!' OR w.member_student_id LIKE :keyword ESCAPE '!'
                       OR w.remark LIKE :keyword ESCAPE '!' OR r.title LIKE :keyword ESCAPE '!'
                       OR %s LIKE :keyword ESCAPE '!')
                    """.formatted(TITLE);
            params.put("keyword", "%" + LikeFilter.escape(filter.keyword().strip()) + "%");
        }
        return where;
    }

    /** 仅批量读取本页已鉴权的记录，不接受客户端传来的工时 ID。 */
    private void attachHistory(List<Entry> items, AuthenticatedUser user) {
        if (items.isEmpty()) return;
        boolean canReview = user.hasSystemAccess() && user.hasPermission(PermissionCode.WORKLOG_CONFIRM);
        Map<Long, List<Event>> history = new HashMap<>();
        items.forEach(item -> history.put(item.id(), item.history()));
        jdbc.sql("""
                SELECT worklog_id, action, created_at, backfilled, reason, shooting_minutes, retouching_minutes, actor_id
                FROM worklog_review_log WHERE worklog_id IN (:ids)
                ORDER BY worklog_id, created_at, id
                """).param("ids", history.keySet()).query(rs -> {
                    WorklogStatus action = WorklogStatus.valueOf(rs.getString("action"));
                    boolean reviewedByMe = canReview && (action == WorklogStatus.CONFIRMED || action == WorklogStatus.REJECTED)
                            && user.id().equals(rs.getObject("actor_id", Long.class));
                    history.get(rs.getLong(1)).add(new Event(action,
                            rs.getObject(3, LocalDateTime.class), rs.getBoolean(4), reviewedByMe, rs.getString(5),
                            rs.getObject(6, Integer.class), rs.getObject(7, Integer.class)));
                });
    }

    private static Entry entry(ResultSet rs, int row) throws SQLException {
        WorklogStatus status = WorklogStatus.valueOf(rs.getString("status"));
        boolean reviewed = status == WorklogStatus.CONFIRMED || status == WorklogStatus.REJECTED;
        WorklogSource source = rs.getObject("share_link_id") != null ? WorklogSource.SHARE_LINK
                : rs.getObject("open_project_id") != null ? WorklogSource.OPEN_PROJECT : WorklogSource.IN_APP;
        return new Entry(rs.getLong("id"), source,
                rs.getString("project_title"), rs.getString("custom_project_title") != null,
                rs.getString("request_title"), rs.getString("campus_name"),
                rs.getString("member_name"), rs.getString("member_student_id"), rs.getObject("work_date", LocalDate.class),
                rs.getInt("shooting_minutes"), rs.getInt("retouching_minutes"), rs.getString("remark"), status,
                rs.getObject("submitted_at", LocalDateTime.class), rs.getBoolean("backfilled"),
                reviewed ? rs.getObject("confirmed_at", LocalDateTime.class) : null,
                status == WorklogStatus.REJECTED ? rs.getString("reject_reason") : null, new ArrayList<>());
    }
}
