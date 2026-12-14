package cn.photolib.statistics;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.worklog.WorklogProjectSql;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.text.Collator;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class StatisticsService {
    private final JdbcClient jdbc;
    private StatisticsCache cache;

    @Autowired(required = false)
    void setCache(StatisticsCache cache) {
        this.cache = cache;
    }

    public List<MemberStatistics> members(LocalDate from, LocalDate to, Long projectId,
                                          Long campusId, Long userId) {
        return members(from, to, projectId, campusId, userId, Set.of());
    }

    public List<MemberStatistics> members(LocalDate from, LocalDate to, Long projectId,
                                          Long campusId, Long userId, AuthenticatedUser principal) {
        if (principal.isCampusScoped() && campusId != null && !principal.canAccessCampus(campusId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该校区的统计数据");
        }
        return members(from, to, projectId, campusId, userId, principal.scopedCampusIds());
    }

    /**
     * 成员维度只按**学号**归并：同一个人在几个校区的通讯录里各有一行，姓名快照由各校区
     * 分别录入，多打一个空格就会让同一个学号裂成两行工时。校区列因此聚合出全部校区名，
     * 而不是取其中一个——取一个会让跨校区的人看起来只在一个校区干过活。
     *
     * <p>工时有两种来源（Flyway V63）：站内填报的挂在需求下，通过上传链接申报的挂在链接下、
     * 没有需求。所属选题因此是 {@code COALESCE(需求的选题, 链接的选题)}，两种在这里按同一个
     * 学号归并成一行。链接申报的工时没有校区：按校区筛选或校区范围账号查看时它们不出现
     * （{@code r.campus_id} 为 NULL，两个校区条件都不成立），与这类工时在审核面板里对校区
     * 范围账号不可见是同一条边界。本方法下面三处查询都是这个写法，要改一起改。</p>
     *
     * <p>有被引、却没有任何已确认工时的摄影师也各占一行（工时为 0、{@code userId} 为空），
     * 与工时导出的 {@code export_people} 同一个口径：统计面板按被引张数筛选时，"图被用了却没报工时"
     * 的人正是最需要看见的。按填报账号（{@code userId}）筛时这类行没有账号可比，不出现。</p>
     */
    public List<MemberStatistics> members(LocalDate from, LocalDate to, Long projectId,
                                          Long campusId, Long userId, Set<Long> allowedCampusIds) {
        Set<Long> scopedIds = normalizedCampusIds(allowedCampusIds);
        boolean campusScoped = allowedCampusIds != null && !allowedCampusIds.isEmpty();
        if (cache != null) {
            return cache.get(new MembersKey(from, to, projectId, campusId, userId, campusScoped, Set.copyOf(scopedIds)),
                    () -> queryMembers(from, to, projectId, campusId, userId, campusScoped, scopedIds));
        }
        return queryMembers(from, to, projectId, campusId, userId, campusScoped, scopedIds);
    }

    private List<MemberStatistics> queryMembers(LocalDate from, LocalDate to, Long projectId,
                                                Long campusId, Long userId, boolean campusScoped,
                                                Set<Long> scopedIds) {
        return jdbc.sql("""
                WITH eligible_projects AS (
                    SELECT id
                    FROM project
                    WHERE deleted=0 AND status='COMPLETED'
                      AND completed_at >= :fromDate AND completed_at < :toExclusive
                      AND (:projectId=0 OR id=:projectId)
                ),
                adoption_totals AS (
                    SELECT a.photographer_student_id,
                           MIN(a.photographer_name) AS photographer_name,
                           GROUP_CONCAT(DISTINCT c.name ORDER BY c.name SEPARATOR '、') AS campus,
                           COUNT(DISTINCT a.photo_id) AS adopted_count
                    FROM adoption a
                    JOIN photo p ON p.id=a.photo_id
                    JOIN eligible_projects ep ON ep.id=a.project_id
                    LEFT JOIN campus c ON c.id=p.campus_id
                    WHERE a.deleted=0
                      AND (:campusId=0 OR p.campus_id=:campusId)
                      AND (:campusScoped=FALSE OR p.campus_id IN (:campusIds))
                    GROUP BY a.photographer_student_id
                ),
                worklog_totals AS (
                    SELECT MIN(w.user_id) AS user_id, w.member_student_id,
                           MIN(w.member_name) AS member_name,
                           GROUP_CONCAT(DISTINCT c.name ORDER BY c.name SEPARATOR '、') AS campus,
                           COALESCE(SUM(w.shooting_minutes),0) AS shooting_minutes,
                           COALESCE(SUM(w.retouching_minutes),0) AS retouching_minutes
                    FROM worklog w
                    %1$s
                    LEFT JOIN campus c ON c.id=r.campus_id
                    WHERE w.deleted=0 AND w.status='CONFIRMED' AND %2$s
                      AND (:projectId=0 OR p.id=:projectId)
                      AND (:campusId=0 OR r.campus_id=:campusId)
                      AND (:campusScoped=FALSE OR r.campus_id IN (:campusIds))
                      AND (:userId=0 OR w.user_id=:userId)
                    GROUP BY w.member_student_id
                )
                SELECT wt.user_id, wt.member_student_id, wt.member_name, wt.campus,
                       wt.shooting_minutes, wt.retouching_minutes, COALESCE(a.adopted_count,0)
                FROM worklog_totals wt
                LEFT JOIN adoption_totals a ON a.photographer_student_id=wt.member_student_id
                UNION ALL
                SELECT NULL, a.photographer_student_id, a.photographer_name, a.campus,
                       0, 0, a.adopted_count
                FROM adoption_totals a
                WHERE :userId=0
                  AND NOT EXISTS (SELECT 1 FROM worklog_totals wt
                                  WHERE wt.member_student_id=a.photographer_student_id)
                ORDER BY 3, 2
                """.formatted(WorklogProjectSql.joins(), WorklogProjectSql.settled()))
                .param("fromDate", from == null ? LocalDate.of(1900,1,1) : from)
                .param("toExclusive", to == null ? LocalDate.of(3000,1,1) : to.plusDays(1))
                .param("projectId", projectId == null ? 0L : projectId)
                .param("campusId", campusId == null ? 0L : campusId)
                .param("campusScoped", campusScoped)
                .param("campusIds", scopedIds)
                .param("userId", userId == null ? 0L : userId)
                .query((rs, n) -> {
                    int shooting = rs.getInt(5);
                    int retouching = rs.getInt(6);
                    // 只有被引、没有工时的那几行没有填报账号：getLong 会把 NULL 读成 0。
                    return new MemberStatistics(rs.getObject(1, Long.class), rs.getString(2), rs.getString(3),
                            rs.getString(4), shooting, retouching, shooting + retouching, rs.getLong(7));
                }).list();
    }

    public List<MemberWorklogDetail> memberWorklogs(String studentId, LocalDate from, LocalDate to,
                                                   Long projectId, Long campusId,
                                                   AuthenticatedUser principal) {
        if (principal.isCampusScoped() && campusId != null && !principal.canAccessCampus(campusId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该校区的统计数据");
        }
        return memberWorklogs(studentId, from, to, projectId, campusId, principal.scopedCampusIds());
    }

    /**
     * 某位成员在统计口径内的逐条已确认工时，用于统计面板的工时明细。
     *
     * <p>筛选条件必须和 {@link #members} 完全一致（同样按项目 `completed_at` 落区间的已完成
     * 项目取，同样不看 `photo_request.deleted`），否则明细各行加起来对不上表里那一行的合计。</p>
     *
     * <p>通过上传链接申报的工时没有需求：{@code requestId}/{@code requestTitle} 为 {@code null}，
     * {@code viaShareLink} 为 {@code true}，校区为空。</p>
     */
    public List<MemberWorklogDetail> memberWorklogs(String studentId, LocalDate from, LocalDate to,
                                                    Long projectId, Long campusId,
                                                    Set<Long> allowedCampusIds) {
        Set<Long> scopedIds = normalizedCampusIds(allowedCampusIds);
        boolean campusScoped = allowedCampusIds != null && !allowedCampusIds.isEmpty();
        return jdbc.sql("""
                SELECT w.id, w.work_date, r.id, r.title, p.id, %3$s, c.name,
                       w.shooting_minutes, w.retouching_minutes, w.share_link_id, w.custom_project_title
                FROM worklog w
                %1$s
                LEFT JOIN campus c ON c.id=r.campus_id
                WHERE w.deleted=0 AND w.status='CONFIRMED'
                  AND w.member_student_id=:studentId
                  AND %2$s
                  AND (:projectId=0 OR p.id=:projectId)
                  AND (:campusId=0 OR r.campus_id=:campusId)
                  AND (:campusScoped=FALSE OR r.campus_id IN (:campusIds))
                ORDER BY w.work_date DESC, w.id DESC
                """.formatted(WorklogProjectSql.joins(), WorklogProjectSql.settled(),
                        WorklogProjectSql.title("w", "p")))
                .param("studentId", studentId)
                .param("fromDate", from == null ? LocalDate.of(1900,1,1) : from)
                .param("toExclusive", to == null ? LocalDate.of(3000,1,1) : to.plusDays(1))
                .param("projectId", projectId == null ? 0L : projectId)
                .param("campusId", campusId == null ? 0L : campusId)
                .param("campusScoped", campusScoped)
                .param("campusIds", scopedIds)
                .query((rs, n) -> {
                    int shooting = rs.getInt(8);
                    int retouching = rs.getInt(9);
                    // getLong 会把 NULL 读成 0：链接申报的工时没有需求，要如实回 null。
                    Long requestId = rs.getObject(3, Long.class);
                    // 自定义选题没有选题 id，同样回 null。
                    return new MemberWorklogDetail(rs.getLong(1), rs.getObject(2, LocalDate.class),
                            requestId, rs.getString(4), rs.getObject(5, Long.class), rs.getString(6),
                            rs.getString(7), shooting, retouching, shooting + retouching,
                            rs.getObject(10, Long.class) != null, rs.getString(11) != null);
                }).list();
    }

    public List<AdoptionStatistics> adoptions(LocalDate from, LocalDate to, Long projectId, Long campusId) {
        if (cache != null) {
            return cache.get(new AdoptionsKey(from, to, projectId, campusId),
                    () -> queryAdoptions(from, to, projectId, campusId));
        }
        return queryAdoptions(from, to, projectId, campusId);
    }

    private List<AdoptionStatistics> queryAdoptions(LocalDate from, LocalDate to, Long projectId, Long campusId) {
        return jdbc.sql("""
                SELECT a.photographer_student_id,a.photographer_name,COUNT(*)
                FROM adoption a JOIN photo p ON p.id=a.photo_id
                WHERE a.deleted=0 AND a.adopted_at >= :fromDate AND a.adopted_at < :toExclusive
                  AND (:projectId=0 OR a.project_id=:projectId)
                  AND (:campusId=0 OR p.campus_id=:campusId)
                GROUP BY a.photographer_student_id,a.photographer_name
                ORDER BY COUNT(*) DESC
                """).param("fromDate", from == null ? LocalDate.of(1900,1,1) : from)
                .param("toExclusive", to == null ? LocalDate.of(3000,1,1) : to.plusDays(1))
                .param("projectId", projectId == null ? 0L : projectId)
                .param("campusId", campusId == null ? 0L : campusId)
                .query((rs, n) -> new AdoptionStatistics(rs.getString(1), rs.getString(2), rs.getLong(3)))
                .list();
    }

    public List<WorklogExportRow> worklogs(LocalDate from, LocalDate to) {
        return worklogs(from, to, Set.of());
    }

    /**
     * 工时导出。**工时和被引都按所属选题的结束时间取**：只算已完成、且 {@code completed_at} 落在
     * {@code from}～{@code to}（两端日期都含）的选题，选题没结束的工时不进表，与成员核算
     * （{@link #members}）和清算单同一口径。所属选题是 {@code COALESCE(需求的选题, 链接的选题)}：
     * 通过上传链接申报的工时没有需求（Flyway V63），只关联需求会把它们整条丢掉。
     * 这类工时没有校区，校区范围的导出里不出现。
     */
    public List<WorklogExportRow> worklogs(LocalDate from, LocalDate to,
                                           Set<Long> allowedCampusIds) {
        Set<Long> scopedIds = normalizedCampusIds(allowedCampusIds);
        boolean campusScoped = allowedCampusIds != null && !allowedCampusIds.isEmpty();
        return jdbc.sql("""
                WITH confirmed_worklogs AS (
                    SELECT w.member_student_id, MIN(w.member_name) AS member_name, MIN(c.name) AS campus,
                           SUM(w.shooting_minutes) AS shooting_minutes,
                           SUM(w.retouching_minutes) AS retouching_minutes
                    FROM worklog w
                    %1$s
                    LEFT JOIN campus c ON c.id=r.campus_id
                    WHERE w.deleted=0
                      AND w.status='CONFIRMED'
                      AND %2$s
                      AND (:campusScoped=FALSE OR r.campus_id IN (:campusIds))
                    GROUP BY w.member_student_id
                ),
                worklog_statuses AS (
                    SELECT w.member_student_id,
                           MAX(CASE WHEN w.status='CONFIRMED' THEN 1 ELSE 0 END) AS has_confirmed,
                           MAX(CASE WHEN w.status='SUBMITTED' THEN 1 ELSE 0 END) AS has_submitted,
                           MAX(CASE WHEN w.status='REJECTED' THEN 1 ELSE 0 END) AS has_rejected,
                           MAX(CASE WHEN w.status='DRAFT' THEN 1 ELSE 0 END) AS has_draft
                    FROM worklog w
                    %3$s
                    WHERE w.deleted=0
                      AND %4$s
                      AND (:campusScoped=FALSE OR status_r.campus_id IN (:campusIds))
                    GROUP BY w.member_student_id
                ),
                adoption_totals AS (
                    SELECT a.photographer_student_id,
                           MIN(a.photographer_name) AS photographer_name,
                           MIN(c.name) AS campus,
                           COUNT(DISTINCT a.photo_id) AS adopted_count
                    FROM adoption a
                    JOIN project p ON p.id=a.project_id
                    JOIN photo ph ON ph.id=a.photo_id
                    LEFT JOIN campus c ON c.id=ph.campus_id
                    WHERE a.deleted=0
                      AND p.deleted=0
                      AND p.status='COMPLETED'
                      AND p.completed_at >= :fromDate AND p.completed_at < :toExclusive
                      AND (:campusScoped=FALSE OR ph.campus_id IN (:campusIds))
                    GROUP BY a.photographer_student_id
                ),
                export_people AS (
                    SELECT member_student_id AS student_id FROM confirmed_worklogs
                    UNION
                    SELECT photographer_student_id AS student_id FROM adoption_totals
                )
                SELECT COALESCE(mw.member_name, a.photographer_name), people.student_id,
                       COALESCE(mw.campus, a.campus),
                       COALESCE(mw.shooting_minutes, 0), COALESCE(mw.retouching_minutes, 0),
                       COALESCE(a.adopted_count, 0),
                       CASE
                           WHEN statuses.has_confirmed=1 THEN '已确认'
                           WHEN statuses.has_submitted=1 THEN '待确认'
                           WHEN statuses.has_rejected=1 THEN '已退回'
                           WHEN statuses.has_draft=1 THEN '草稿'
                           ELSE '未申报'
                       END
                FROM export_people people
                LEFT JOIN confirmed_worklogs mw
                  ON mw.member_student_id=people.student_id
                LEFT JOIN adoption_totals a
                  ON a.photographer_student_id=people.student_id
                LEFT JOIN worklog_statuses statuses
                  ON statuses.member_student_id=people.student_id
                ORDER BY COALESCE(mw.member_name, a.photographer_name), people.student_id
                """.formatted(WorklogProjectSql.joins(), WorklogProjectSql.settled(),
                        WorklogProjectSql.joins("w", "status_r", "status_l", "status_p"),
                        WorklogProjectSql.settled("w", "status_p")))
                .param("fromDate", from)
                .param("toExclusive", to.plusDays(1))
                .param("campusScoped", campusScoped)
                .param("campusIds", scopedIds)
                .query((rs, n) -> {
                    int shooting = rs.getInt(4);
                    int retouching = rs.getInt(5);
                    return new WorklogExportRow(rs.getString(1), rs.getString(2), rs.getString(3),
                            shooting, retouching, shooting + retouching, rs.getLong(6), rs.getString(7));
                }).list();
    }

    public Map<String, Long> overview(LocalDate from, LocalDate to, Long projectId) {
        return overview(from, to, projectId, Set.of());
    }

    public Map<String, Long> overview(LocalDate from, LocalDate to, Long projectId,
                                      AuthenticatedUser principal) {
        return overview(from, to, projectId, principal.scopedCampusIds());
    }

    private Map<String, Long> overview(LocalDate from, LocalDate to, Long projectId,
                                       Set<Long> allowedCampusIds) {
        Set<Long> scopedIds = normalizedCampusIds(allowedCampusIds);
        boolean campusScoped = allowedCampusIds != null && !allowedCampusIds.isEmpty();
        if (cache != null) {
            return cache.get(new OverviewKey(from, to, projectId, campusScoped, Set.copyOf(scopedIds)),
                    () -> queryOverview(from, to, projectId, campusScoped, scopedIds));
        }
        return queryOverview(from, to, projectId, campusScoped, scopedIds);
    }

    private Map<String, Long> queryOverview(LocalDate from, LocalDate to, Long projectId,
                                            boolean campusScoped, Set<Long> scopedIds) {
        long projects = jdbc.sql("""
                SELECT COUNT(*) FROM project p WHERE p.deleted=0 AND (:p=0 OR p.id=:p)
                  AND (:campusScoped=FALSE OR EXISTS (
                      SELECT 1 FROM photo_request r WHERE r.project_id=p.id AND r.deleted=FALSE
                        AND r.campus_id IN (:campusIds)))
                """).param("p", projectId == null ? 0L : projectId)
                .param("campusScoped", campusScoped).param("campusIds", scopedIds)
                .query(Long.class).single();
        long requests = jdbc.sql("""
                SELECT COUNT(*) FROM photo_request
                WHERE deleted=0 AND (:p=0 OR project_id=:p)
                  AND (:campusScoped=FALSE OR campus_id IN (:campusIds))
                """).param("p", projectId == null ? 0L : projectId)
                .param("campusScoped", campusScoped).param("campusIds", scopedIds)
                .query(Long.class).single();
        long photos = jdbc.sql("""
                SELECT COUNT(*) FROM photo p WHERE p.deleted=0 AND p.status='AVAILABLE'
                  AND (:p=0 OR EXISTS (SELECT 1 FROM photo_project pp
                                        WHERE pp.photo_id=p.id AND pp.project_id=:p))
                  AND (:campusScoped=FALSE OR p.campus_id IN (:campusIds))
                """)
                .param("p", projectId == null ? 0L : projectId)
                .param("campusScoped", campusScoped).param("campusIds", scopedIds)
                .query(Long.class).single();
        long adoptions = jdbc.sql("""
                SELECT COUNT(*) FROM adoption a JOIN photo ph ON ph.id=a.photo_id
                WHERE a.deleted=0 AND (:p=0 OR a.project_id=:p)
                  AND (:campusScoped=FALSE OR ph.campus_id IN (:campusIds))
                """).param("p", projectId == null ? 0L : projectId)
                .param("campusScoped", campusScoped).param("campusIds", scopedIds)
                .query(Long.class).single();
        record WorklogMinutes(long shooting, long retouching) {
        }
        WorklogMinutes minutes = jdbc.sql("""
                        SELECT COALESCE(SUM(w.shooting_minutes), 0),
                               COALESCE(SUM(w.retouching_minutes), 0)
                        FROM worklog w
                        %1$s
                        WHERE w.deleted=0 AND w.status='CONFIRMED' AND %2$s
                          AND (:projectId=0 OR p.id=:projectId)
                          AND (:campusScoped=FALSE OR r.campus_id IN (:campusIds))
                        """.formatted(WorklogProjectSql.joins(), WorklogProjectSql.settled()))
                .param("fromDate", from == null ? LocalDate.of(1900, 1, 1) : from)
                .param("toExclusive", to == null ? LocalDate.of(3000, 1, 1) : to.plusDays(1))
                .param("projectId", projectId == null ? 0L : projectId)
                .param("campusScoped", campusScoped)
                .param("campusIds", scopedIds)
                .query((rs, n) -> new WorklogMinutes(rs.getLong(1), rs.getLong(2)))
                .single();
        return Map.of("projects", projects, "requests", requests, "photos", photos,
                "adoptions", adoptions, "shootingMinutes", minutes.shooting(),
                "retouchingMinutes", minutes.retouching());
    }

    /**
     * 找出该期已完成项目中有被引（采用）记录、但其学号无法匹配到任何该期已确认工时成员的摄影师。
     * 口径与 {@link #worklogs} 一致：被引和工时都按所属选题 COMPLETED 且 completed_at 落在区间取。
     * 这类摄影师会进入工时导出并显示实际被引数，同时标注其申报/审核状态，仍需人工核对。
     */
    public List<UnmatchedAdoption> unmatchedAdoptions(LocalDate from, LocalDate to) {
        return unmatchedAdoptions(from, to, Set.of());
    }

    public List<UnmatchedAdoption> unmatchedAdoptions(LocalDate from, LocalDate to,
                                                       Set<Long> allowedCampusIds) {
        Set<Long> scopedIds = normalizedCampusIds(allowedCampusIds);
        boolean campusScoped = allowedCampusIds != null && !allowedCampusIds.isEmpty();
        return jdbc.sql("""
                SELECT a.photographer_student_id,
                       MIN(a.photographer_name) AS photographer_name,
                       COUNT(DISTINCT a.photo_id) AS adopted_count
                FROM adoption a
                JOIN project p ON p.id=a.project_id
                JOIN photo ph ON ph.id=a.photo_id
                WHERE a.deleted=0
                  AND p.deleted=0
                  AND p.status='COMPLETED'
                  AND p.completed_at >= :fromDate AND p.completed_at < :toExclusive
                  AND (:campusScoped=FALSE OR ph.campus_id IN (:campusIds))
                  AND NOT EXISTS (
                      SELECT 1 FROM worklog w
                      %1$s
                      WHERE w.deleted=0
                        AND w.status='CONFIRMED'
                        AND %2$s
                        AND w.member_student_id=a.photographer_student_id
                  )
                GROUP BY a.photographer_student_id
                ORDER BY adopted_count DESC, a.photographer_student_id
                """.formatted(WorklogProjectSql.joins("w", "wr", "wl", "wp"), WorklogProjectSql.settled("w", "wp")))
                .param("fromDate", from)
                .param("toExclusive", to.plusDays(1))
                .param("campusScoped", campusScoped)
                .param("campusIds", scopedIds)
                .query((rs, n) -> new UnmatchedAdoption(rs.getString(1), rs.getString(2), rs.getLong(3)))
                .list();
    }

    /**
     * 统计页搜索提示用的全量成员配对：列出当前账号可见、所有存在非草稿工时记录的（学号，姓名）配对，
     * 不按当前所选日期范围或选题完成状态截断，方便用户在筛选框里输入姓名即可看到配对学号并快速选中。
     */
    public List<WorklogMemberPair> worklogMembers(AuthenticatedUser principal) {
        return worklogMembers(principal.isCampusScoped(), principal.scopedCampusIds());
    }

    public List<WorklogMemberPair> worklogMembers(boolean campusScoped, Set<Long> allowedCampusIds) {
        Set<Long> scopedIds = normalizedCampusIds(allowedCampusIds);
        if (cache != null) {
            return cache.get(new WorklogMembersKey(campusScoped, Set.copyOf(scopedIds)),
                    () -> queryWorklogMembers(campusScoped, scopedIds));
        }
        return queryWorklogMembers(campusScoped, scopedIds);
    }

    private List<WorklogMemberPair> queryWorklogMembers(boolean campusScoped, Set<Long> scopedIds) {
        Collator collator = Collator.getInstance(Locale.CHINA);
        return jdbc.sql("""
                SELECT DISTINCT TRIM(w.member_student_id) AS student_id,
                       TRIM(w.member_name) AS display_name
                FROM worklog w
                LEFT JOIN photo_request r ON r.id = w.request_id
                LEFT JOIN project_share_link l ON l.id = w.share_link_id
                LEFT JOIN project p ON p.id = COALESCE(r.project_id, l.project_id, w.open_project_id)
                    AND w.custom_project_title IS NULL
                WHERE w.deleted = 0
                  AND w.status <> 'DRAFT'
                  AND (w.custom_project_title IS NOT NULL OR p.deleted = 0)
                  AND (:campusScoped = FALSE OR r.campus_id IN (:campusIds))
                  AND TRIM(COALESCE(w.member_student_id, '')) <> ''
                  AND TRIM(COALESCE(w.member_name, '')) <> ''
                """)
                .param("campusScoped", campusScoped)
                .param("campusIds", scopedIds)
                .query((rs, n) -> new WorklogMemberPair(rs.getString(1), rs.getString(2)))
                .list().stream()
                .sorted(Comparator.comparing(WorklogMemberPair::displayName, collator)
                        .thenComparing(WorklogMemberPair::studentId))
                .toList();
    }

    private Set<Long> normalizedCampusIds(Set<Long> allowedCampusIds) {
        return allowedCampusIds == null || allowedCampusIds.isEmpty() ? Set.of(-1L) : allowedCampusIds;
    }

    private record MembersKey(LocalDate from, LocalDate to, Long projectId, Long campusId, Long userId,
                              boolean campusScoped, Set<Long> scopedIds) {}
    private record AdoptionsKey(LocalDate from, LocalDate to, Long projectId, Long campusId) {}
    private record OverviewKey(LocalDate from, LocalDate to, Long projectId,
                               boolean campusScoped, Set<Long> scopedIds) {}
    private record WorklogMembersKey(boolean campusScoped, Set<Long> scopedIds) {}

    /** 搜索提示用的工时成员配对（学号 + 姓名）。 */
    public record WorklogMemberPair(String studentId, String displayName) {}

    /** {@code campus} 是该成员本期有工时的**全部**校区，跨校区时形如「甲校区、乙校区」。 */
    public record MemberStatistics(Long userId, String studentId, String displayName, String campus,
                                   int shootingMinutes, int retouchingMinutes, int totalMinutes,
                                   long adoptedCount) {}
    /**
     * {@code viaShareLink}：这条工时是通过上传链接申报的。{@code customProject}：所属选题是管理员手写的
     * 自定义选题（{@code projectId} 为空、{@code projectTitle} 是那个名字）。
     */
    public record MemberWorklogDetail(Long worklogId, LocalDate workDate, Long requestId,
                                      String requestTitle, Long projectId, String projectTitle,
                                      String campus, int shootingMinutes, int retouchingMinutes,
                                      int totalMinutes, boolean viaShareLink, boolean customProject) {}
    public record AdoptionStatistics(String photographerStudentId, String photographerName,
                                     long adoptedCount) {}
    public record WorklogExportRow(String memberName, String studentId, String campus,
                                   int shootingMinutes, int retouchingMinutes, int totalMinutes,
                                   long adoptedCount, String worklogStatus) {}
    public record UnmatchedAdoption(String photographerStudentId, String photographerName,
                                    long adoptedCount) {}
}
