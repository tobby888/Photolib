package cn.photolib.worklog;

import cn.photolib.common.api.PageResponse;
import cn.photolib.common.util.LikeFilter;
import cn.photolib.worklog.MyWorklogService.*;
import cn.photolib.worklog.model.WorklogSource;
import cn.photolib.worklog.model.WorklogStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Repository
@RequiredArgsConstructor
class MyWorklogRepository {
    private final JdbcClient jdbc;

    // 这里查申报入口。开放项目即使后来被挂上需求，仍只展示本人交图的选题，不暴露需求和校区。
    private static final String ORIGIN = """
            FROM worklog w
            LEFT JOIN photo_request r ON r.id = w.request_id AND w.open_project_id IS NULL
            LEFT JOIN project p ON p.id = COALESCE(w.open_project_id, r.project_id)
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

    Result list(long userId, boolean inApp, Set<Long> campuses, boolean openProject, Filter filter) {
        Map<String, Object> params = new HashMap<>();
        params.put("userId", userId);
        params.put("inApp", inApp);
        params.put("openProject", openProject);
        // 链接工时的 user_id 是链接创建者，不能据此归为本人申报。校区限制只适用于站内填报；
        // 开放项目与 /open-project-uploads/worklogs 一致，凭本人账号查询，不要求有需求或校区。
        String campus = "";
        if (!campuses.isEmpty()) {
            campus = " AND r.deleted = 0 AND r.campus_id IN (:campuses)";
            params.put("campuses", campuses);
        }
        String scope = """
                WHERE w.deleted = 0 AND w.user_id = :userId AND w.share_link_id IS NULL
                  AND ((:inApp AND w.open_project_id IS NULL%s)
                    OR (:openProject AND w.open_project_id IS NOT NULL))
                """.formatted(campus);
        // 只列出本人有记录的选题，包含已结束和自定义选题，不需要浏览选题库的权限。
        List<Project> projects = jdbc.sql("SELECT DISTINCT p.id, " + TITLE + " AS project_title "
                        + ORIGIN + scope + " ORDER BY project_title, p.id")
                .params(params)
                .query((rs, row) -> new Project(rs.getObject(1, Long.class), rs.getString(2))).list();

        boolean workDate = filter.dateField() == DateField.WORK_DATE;
        String date = workDate ? "w.work_date" : "s.created_at";
        String where = scope + conditions(filter, date, params);
        // 没有按申报时间筛选时，状态汇总不需要查审核流水。
        boolean needsSubmission = !workDate && (filter.from() != null || filter.to() != null);
        List<Total> totals = jdbc.sql("SELECT w.status, COUNT(*), SUM(w.shooting_minutes + w.retouching_minutes) "
                        + ORIGIN + (needsSubmission ? LAST_SUBMISSION : "") + where + " GROUP BY w.status")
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
                        SELECT w.id, w.open_project_id, %s AS project_title, w.custom_project_title,
                               r.title AS request_title, c.name AS campus_name, w.member_name, w.member_student_id,
                               w.work_date, w.shooting_minutes, w.retouching_minutes, w.remark, w.status,
                               s.created_at AS submitted_at, s.backfilled, w.confirmed_at, w.reject_reason
                        """.formatted(TITLE) + ORIGIN + LAST_SUBMISSION + " LEFT JOIN campus c ON c.id = r.campus_id "
                        + where + " ORDER BY " + date + " DESC, w.id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size", pageSize).param("offset", (long) (page - 1) * pageSize)
                .query(MyWorklogRepository::entry).list();
        attachHistory(items);
        return new Result(new PageResponse<>(items, page, pageSize, total, (total + pageSize - 1) / pageSize),
                totals, projects);
    }

    private static String conditions(Filter filter, String date, Map<String, Object> params) {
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
    private void attachHistory(List<Entry> items) {
        if (items.isEmpty()) return;
        Map<Long, List<Event>> history = new HashMap<>();
        items.forEach(item -> history.put(item.id(), item.history()));
        jdbc.sql("""
                SELECT worklog_id, action, created_at, backfilled, reason, shooting_minutes, retouching_minutes
                FROM worklog_review_log WHERE worklog_id IN (:ids)
                ORDER BY worklog_id, created_at, id
                """).param("ids", history.keySet()).query(rs -> {
                    history.get(rs.getLong(1)).add(new Event(WorklogStatus.valueOf(rs.getString(2)),
                            rs.getObject(3, LocalDateTime.class), rs.getBoolean(4), rs.getString(5),
                            rs.getObject(6, Integer.class), rs.getObject(7, Integer.class)));
                });
    }

    private static Entry entry(ResultSet rs, int row) throws SQLException {
        WorklogStatus status = WorklogStatus.valueOf(rs.getString("status"));
        boolean reviewed = status == WorklogStatus.CONFIRMED || status == WorklogStatus.REJECTED;
        return new Entry(rs.getLong("id"),
                rs.getObject("open_project_id") == null ? WorklogSource.IN_APP : WorklogSource.OPEN_PROJECT,
                rs.getString("project_title"), rs.getString("custom_project_title") != null,
                rs.getString("request_title"), rs.getString("campus_name"),
                rs.getString("member_name"), rs.getString("member_student_id"), rs.getObject("work_date", LocalDate.class),
                rs.getInt("shooting_minutes"), rs.getInt("retouching_minutes"), rs.getString("remark"), status,
                rs.getObject("submitted_at", LocalDateTime.class), rs.getBoolean("backfilled"),
                reviewed ? rs.getObject("confirmed_at", LocalDateTime.class) : null,
                status == WorklogStatus.REJECTED ? rs.getString("reject_reason") : null, new ArrayList<>());
    }
}
