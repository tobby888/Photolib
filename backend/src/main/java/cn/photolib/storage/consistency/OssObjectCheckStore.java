package cn.photolib.storage.consistency;

import cn.photolib.common.api.PageResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * OSS 核对结果的持久缓存（{@code oss_object_check}）。
 *
 * <p>一条记录说的是「某张图片的某个 object_key 在 {@code checked_at} 时查出了什么」。它有两个时间界：</p>
 * <ul>
 *   <li><b>复查间隔</b>（冷却期）之内：结果直接当结论用，不再发 HEAD——这是省钱的地方；</li>
 *   <li><b>保留时长</b>之外：记录过期，要删掉。定时清理 {@link #evictExpired()} 批量删，读到单条过期记录时
 *       也顺手删（{@link #fresh}），核对时覆盖写入同样会把过期的旧值换掉。</li>
 * </ul>
 * 两个界都按<b>当前</b>设置现算，不把过期时间写进行里：管理员改短保留时长，旧记录立即按新值过期。
 *
 * <p>时间一律取注入的 {@link Clock}（Asia/Shanghai），不用数据库的 {@code CURRENT_TIMESTAMP}：
 * 写入和比较同源，测试也能把时钟往前拨来验证冷却与过期。</p>
 */
@Component
public class OssObjectCheckStore {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_ERROR_LENGTH = 500;
    private static final String CANDIDATES = "p.deleted=0 AND p.status IN ('AVAILABLE', 'ARCHIVED')";

    private final JdbcClient jdbc;
    private final OssConsistencySettingsService settings;
    private final Clock clock;

    @Autowired
    public OssObjectCheckStore(JdbcClient jdbc, OssConsistencySettingsService settings) {
        this(jdbc, settings, Clock.system(ZONE));
    }

    /** 测试用：可以拨动的时钟。 */
    public OssObjectCheckStore(JdbcClient jdbc, OssConsistencySettingsService settings, Clock clock) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.clock = clock;
    }

    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    public OssConsistencySettingsService.Settings settings() {
        return settings.current();
    }

    /** 不论新旧，原样读出一条记录。 */
    public Optional<CheckRecord> find(long photoId) {
        return jdbc.sql("""
                        SELECT photo_id, object_key, check_result, object_size, error_message, checked_at
                        FROM oss_object_check WHERE photo_id=:photoId
                        """)
                .param("photoId", photoId)
                .query((rs, rowNum) -> new CheckRecord(
                        rs.getLong("photo_id"),
                        rs.getString("object_key"),
                        OssCheckResult.valueOf(rs.getString("check_result")),
                        rs.getObject("object_size", Long.class),
                        rs.getString("error_message"),
                        rs.getObject("checked_at", LocalDateTime.class)))
                .optional();
    }

    /**
     * 冷却期内、针对同一个 object_key 的可用结论；没有就返回空，调用方该去 HEAD 了。
     * 读到已经过了保留时长的记录会顺手删掉（惰性清理）。
     */
    public Optional<CheckRecord> fresh(long photoId, String objectKey) {
        Optional<CheckRecord> found = find(photoId);
        if (found.isEmpty()) return Optional.empty();
        CheckRecord record = found.get();
        OssConsistencySettingsService.Settings current = settings();
        LocalDateTime now = now();
        if (isExpired(record.checkedAt(), current, now)) {
            jdbc.sql("DELETE FROM oss_object_check WHERE photo_id=:photoId AND checked_at=:checkedAt")
                    .param("photoId", photoId)
                    .param("checkedAt", record.checkedAt())
                    .update();
            return Optional.empty();
        }
        return isCacheHit(record.objectKey(), record.result(), record.checkedAt(), objectKey, current, now)
                ? Optional.of(record) : Optional.empty();
    }

    /**
     * 冷却期内确认「存在」的 photoId → object_key。启动清理一次取全，按图逐个比对 key，
     * 省掉成千上万次单条查询。
     */
    public Map<Long, String> freshlyPresent() {
        OssConsistencySettingsService.Settings current = settings();
        LocalDateTime cutoff = now().minus(current.recheckInterval());
        Map<Long, String> present = new HashMap<>();
        jdbc.sql("""
                        SELECT photo_id, object_key FROM oss_object_check
                        WHERE check_result='EXISTS' AND checked_at > :cutoff
                        """)
                .param("cutoff", cutoff)
                .query((rs, rowNum) -> Map.entry(rs.getLong("photo_id"), rs.getString("object_key")))
                .list()
                .forEach(entry -> present.put(entry.getKey(), entry.getValue()));
        return present;
    }

    /** 写入（或覆盖）一张图片的核对结果，时间取当前时钟。 */
    public void record(long photoId, String objectKey, OssCheckResult result, Long objectSize, String error) {
        LocalDateTime checkedAt = now();
        String message = error == null ? null
                : error.length() > MAX_ERROR_LENGTH ? error.substring(0, MAX_ERROR_LENGTH) : error;
        String key = objectKey == null ? "" : objectKey;
        if (update(photoId, key, result, objectSize, message, checkedAt) > 0) return;
        try {
            jdbc.sql("""
                            INSERT INTO oss_object_check
                                (photo_id, object_key, check_result, object_size, error_message, checked_at)
                            VALUES (:photoId, :objectKey, :result, :size, :error, :checkedAt)
                            """)
                    .param("photoId", photoId)
                    .param("objectKey", key)
                    .param("result", result.name())
                    .param("size", objectSize, java.sql.Types.BIGINT)
                    .param("error", message, java.sql.Types.VARCHAR)
                    .param("checkedAt", checkedAt)
                    .update();
        } catch (DuplicateKeyException raced) {
            // 并发写入同一张图（手动核对与启动清理撞在一起）：后写的覆盖即可。
            update(photoId, key, result, objectSize, message, checkedAt);
        }
    }

    private int update(long photoId, String objectKey, OssCheckResult result, Long objectSize, String error,
                       LocalDateTime checkedAt) {
        return jdbc.sql("""
                        UPDATE oss_object_check
                        SET object_key=:objectKey, check_result=:result, object_size=:size,
                            error_message=:error, checked_at=:checkedAt
                        WHERE photo_id=:photoId
                        """)
                .param("photoId", photoId)
                .param("objectKey", objectKey)
                .param("result", result.name())
                .param("size", objectSize, java.sql.Types.BIGINT)
                .param("error", error, java.sql.Types.VARCHAR)
                .param("checkedAt", checkedAt)
                .update();
    }

    /** 删除超过保留时长的记录，返回删了几条。走 {@code idx_oss_object_check_checked_at}。 */
    public int evictExpired() {
        LocalDateTime cutoff = now().minus(settings().cacheTtl());
        return jdbc.sql("DELETE FROM oss_object_check WHERE checked_at <= :cutoff")
                .param("cutoff", cutoff)
                .update();
    }

    /** 当前图库（全量核对会查的那些照片）的核对概况。 */
    public Counts counts() {
        OssConsistencySettingsService.Settings current = settings();
        LocalDateTime now = now();
        return jdbc.sql("""
                        SELECT COUNT(*) AS total_count,
                               COALESCE(SUM(CASE WHEN c.check_result='EXISTS' THEN 1 ELSE 0 END), 0) AS exists_count,
                               COALESCE(SUM(CASE WHEN c.check_result='MISSING' THEN 1 ELSE 0 END), 0) AS missing_count,
                               COALESCE(SUM(CASE WHEN c.check_result='ERROR' THEN 1 ELSE 0 END), 0) AS error_count,
                               COALESCE(SUM(CASE WHEN c.photo_id IS NULL THEN 1 ELSE 0 END), 0) AS unchecked_count,
                               COALESCE(SUM(CASE WHEN c.photo_id IS NOT NULL
                                                  AND (c.check_result='ERROR' OR c.checked_at <= :recheckCutoff)
                                                 THEN 1 ELSE 0 END), 0) AS due_count,
                               MAX(c.checked_at) AS last_checked_at
                        FROM photo p
                        LEFT JOIN oss_object_check c
                               ON c.photo_id=p.id AND c.object_key=p.object_key AND c.checked_at > :expiryCutoff
                        WHERE """ + " " + CANDIDATES)
                .param("recheckCutoff", now.minus(current.recheckInterval()))
                .param("expiryCutoff", now.minus(current.cacheTtl()))
                .query((rs, rowNum) -> new Counts(
                        rs.getLong("total_count"),
                        rs.getLong("exists_count"),
                        rs.getLong("missing_count"),
                        rs.getLong("error_count"),
                        rs.getLong("unchecked_count"),
                        rs.getLong("due_count"),
                        rs.getObject("last_checked_at", LocalDateTime.class)))
                .single();
    }

    /**
     * 按结论分页列出仍有效的核对记录。只列 object_key 与照片当前一致、照片仍在图库里的那些：
     * 照片删了或重新处理过，旧结论就没有意义了。
     */
    public PageResponse<RecordView> page(RecordFilter filter, int page, int pageSize) {
        OssConsistencySettingsService.Settings current = settings();
        LocalDateTime now = now();
        String where = """
                FROM oss_object_check c
                JOIN photo p ON p.id=c.photo_id AND p.object_key=c.object_key
                WHERE c.checked_at > :expiryCutoff AND """ + " " + CANDIDATES + filter.condition();
        long total = jdbc.sql("SELECT COUNT(*) " + where)
                .param("expiryCutoff", now.minus(current.cacheTtl()))
                .query(Long.class).single();
        List<RecordView> items = jdbc.sql("""
                        SELECT p.id, p.title, p.photographer_name, p.status, c.object_key, c.check_result,
                               c.object_size, c.error_message, c.checked_at
                        """ + where + " ORDER BY c.checked_at DESC, p.id DESC LIMIT :limit OFFSET :offset")
                .param("expiryCutoff", now.minus(current.cacheTtl()))
                .param("limit", pageSize)
                .param("offset", (long) (page - 1) * pageSize)
                .query((rs, rowNum) -> {
                    LocalDateTime checkedAt = rs.getObject("checked_at", LocalDateTime.class);
                    OssCheckResult result = OssCheckResult.valueOf(rs.getString("check_result"));
                    return new RecordView(
                            rs.getLong("id"),
                            rs.getString("title"),
                            rs.getString("photographer_name"),
                            rs.getString("status"),
                            rs.getString("object_key"),
                            result,
                            rs.getObject("object_size", Long.class),
                            rs.getString("error_message"),
                            checkedAt,
                            result.cacheable() ? checkedAt.plus(current.recheckInterval()) : checkedAt,
                            checkedAt.plus(current.cacheTtl()));
                })
                .list();
        long totalPages = total == 0 ? 0 : (total + pageSize - 1) / pageSize;
        return new PageResponse<>(items, page, pageSize, total, totalPages);
    }

    static boolean isExpired(LocalDateTime checkedAt, OssConsistencySettingsService.Settings settings,
                             LocalDateTime now) {
        return !checkedAt.isAfter(now.minus(settings.cacheTtl()));
    }

    /**
     * 能不能拿缓存当结论：同一个 object_key、结论确定（不是 ERROR）、还在冷却期内。
     * 冷却期不长于保留时长（设置里校验过），所以冷却期内的记录一定没过期。
     */
    static boolean isCacheHit(String cachedKey, OssCheckResult cachedResult, LocalDateTime checkedAt,
                              String objectKey, OssConsistencySettingsService.Settings settings,
                              LocalDateTime now) {
        if (cachedKey == null || cachedResult == null || checkedAt == null) return false;
        if (!cachedKey.equals(objectKey == null ? "" : objectKey)) return false;
        if (!cachedResult.cacheable()) return false;
        return checkedAt.isAfter(now.minus(settings.recheckInterval()));
    }

    public enum RecordFilter {
        /** 缺失与 HEAD 失败：管理员要处理的那些。 */
        PROBLEM(" AND c.check_result IN ('MISSING', 'ERROR')"),
        MISSING(" AND c.check_result='MISSING'"),
        ERROR(" AND c.check_result='ERROR'"),
        EXISTS(" AND c.check_result='EXISTS'"),
        ALL("");

        private final String condition;

        RecordFilter(String condition) {
            this.condition = condition;
        }

        String condition() {
            return condition;
        }
    }

    public record CheckRecord(long photoId, String objectKey, OssCheckResult result, Long objectSize,
                              String errorMessage, LocalDateTime checkedAt) {
    }

    /**
     * {@code dueForRecheck}：已有记录、但已过冷却期（或上次 HEAD 失败）的张数；
     * 再加上 {@code unchecked}，就是下一次增量核对大约要发的 HEAD 数。
     */
    public record Counts(long total, long exists, long missing, long error, long unchecked, long dueForRecheck,
                         LocalDateTime lastCheckedAt) {
    }

    public record RecordView(long photoId, String title, String photographerName, String photoStatus,
                             String objectKey, OssCheckResult result, Long objectSize, String errorMessage,
                             LocalDateTime checkedAt, LocalDateTime recheckAfter, LocalDateTime expiresAt) {
    }
}
