package cn.photolib.storage.consistency;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.util.LikeFilter;
import cn.photolib.directory.CampusMemberEntity;
import cn.photolib.directory.CampusMemberService;
import cn.photolib.photo.PhotoService;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 管理员面板 → OSS 文件核对 → 迁移学号修正。
 *
 * <p>从旧系统（PhotoWarehouse）迁移来的图片，找不到上传人时拍摄者学号被写成
 * {@code legacy-photo-<旧图片 id>}（{@code scripts/migrate_photowarehouse.py}）。工资计算、统计、清算单
 * 都按学号归并成员，于是这些图片每张都成了一个「独立成员」，被引和上传张数算不到本人头上。
 * 这里把它们列出来（带缩略图），让管理员手填学号或从通讯录选人改回来。</p>
 *
 * <p>真正的改动交给 {@link PhotoService#adminBatchUpdate}：同一套乐观锁、状态检查和审计「改之前的值」，
 * 并且总是同步这张图未撤销的被引记录——工资按被引记录上的拍摄者快照算，只改图片不改被引就白改了。
 * 已经算好的工资是快照，不会跟着变，需要重新计算一次。</p>
 */
@Service
@RequiredArgsConstructor
public class LegacyStudentIdService {
    /** 迁移脚本写入的占位学号前缀。 */
    public static final String PREFIX = "legacy-photo";
    static final int MAX_STUDENT_ID_LENGTH = 64;
    static final int MAX_NAME_LENGTH = 100;
    /** 一次最多改多少张；前端「选中全部」超过时分批发。和图库批量编辑同一个上限。 */
    static final int MAX_BATCH = 200;
    /** 「选中全部筛选结果」最多返回多少个 id。 */
    static final int MAX_IDS = 5000;

    private static final String LEGACY = "p.photographer_student_id LIKE '" + PREFIX + "%'";

    private final JdbcClient jdbc;
    private final PhotoMapper photos;
    private final PhotoService photoService;
    private final CampusMemberService members;

    /** 待修正的图片数、涉及几个拍摄者姓名、多少条被引记录，以及按姓名的分布（筛选用）。 */
    public Summary summary() {
        long photoCount = jdbc.sql("SELECT COUNT(*) FROM photo p WHERE p.deleted=0 AND " + LEGACY)
                .query(Long.class).single();
        long adoptionCount = jdbc.sql("""
                SELECT COUNT(*) FROM adoption a JOIN photo p ON p.id=a.photo_id
                WHERE a.deleted=FALSE AND p.deleted=0 AND\s""" + LEGACY)
                .query(Long.class).single();
        List<NameCount> names = jdbc.sql("""
                SELECT COALESCE(p.photographer_name, '') AS name, COUNT(*) AS cnt
                FROM photo p WHERE p.deleted=0 AND\s""" + LEGACY + """
                 GROUP BY COALESCE(p.photographer_name, '')
                 ORDER BY cnt DESC, name
                """)
                .query((rs, n) -> new NameCount(rs.getString("name"), rs.getLong("cnt")))
                .list();
        return new Summary(photoCount, names.size(), adoptionCount, names);
    }

    /**
     * 分页列出待修正的图片。{@code keyword} 模糊匹配标题、拍摄者姓名、占位学号和图片 id；
     * {@code photographerName} 精确匹配姓名（空串表示「没有姓名」的那一组）。按姓名再按 id 排，同一个人的图挨在一起。
     */
    public PageResponse<LegacyPhoto> page(String keyword, String photographerName, int page, int pageSize) {
        Filter filter = Filter.of(keyword, photographerName);
        long total = filter.bind(jdbc.sql("SELECT COUNT(*) FROM photo p WHERE " + filter.where()))
                .query(Long.class).single();
        List<Long> ids = filter.bind(jdbc.sql("SELECT p.id FROM photo p WHERE " + filter.where()
                        + " ORDER BY COALESCE(p.photographer_name, ''), p.id LIMIT :limit OFFSET :offset"))
                .param("limit", pageSize)
                .param("offset", (long) (page - 1) * pageSize)
                .query(Long.class).list();
        long totalPages = total == 0 ? 0 : (total + pageSize - 1) / pageSize;
        return new PageResponse<>(views(ids), page, pageSize, total, totalPages);
    }

    /** 「选中全部筛选结果」：按同样的筛选取 id，最多 {@link #MAX_IDS} 个。 */
    public List<Long> ids(String keyword, String photographerName) {
        Filter filter = Filter.of(keyword, photographerName);
        return filter.bind(jdbc.sql("SELECT p.id FROM photo p WHERE " + filter.where()
                        + " ORDER BY COALESCE(p.photographer_name, ''), p.id LIMIT :limit"))
                .param("limit", MAX_IDS)
                .query(Long.class).list();
    }

    /**
     * 把一批图片的拍摄者学号改掉。二选一：
     * <ul>
     *   <li>{@code contactId}：从通讯录选人，学号和姓名都用通讯录里的；</li>
     *   <li>手填 {@code studentId}：{@code photographerName} 可空，空时每张图保留自己原来的姓名。</li>
     * </ul>
     * 请求里的每一张都必须还是占位学号：别人刚改过的图不会被这次操作覆盖。
     */
    @Transactional
    public Reassignment reassign(ReassignCommand command, AuthenticatedUser user) {
        List<Long> ids = command.photoIds() == null ? List.of()
                : command.photoIds().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty() || ids.size() > MAX_BATCH) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择 1 至 " + MAX_BATCH + " 张图片");
        }
        String studentId;
        String name;
        String source;
        if (command.contactId() != null) {
            CampusMemberEntity member = members.resolvePhotographer(command.contactId(), null);
            studentId = member.getStudentId().strip();
            name = member.getName().strip();
            source = "CONTACT";
        } else {
            studentId = requireStudentId(command.studentId());
            name = StringUtils.hasText(command.photographerName()) ? command.photographerName().strip() : null;
            if (name != null && name.length() > MAX_NAME_LENGTH) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "拍摄者姓名不能超过 " + MAX_NAME_LENGTH + " 个字符");
            }
            source = "MANUAL";
        }
        if (isLegacy(studentId)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "新学号不能再以 " + PREFIX + " 开头");
        }

        Map<Long, PhotoEntity> found = photos.selectBatchIds(ids).stream()
                .filter(photo -> !Boolean.TRUE.equals(photo.getDeleted()))
                .collect(Collectors.toMap(PhotoEntity::getId, Function.identity()));
        List<Long> gone = ids.stream().filter(id -> !found.containsKey(id)).toList();
        if (!gone.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在或已删除：#" + gone.getFirst());
        }
        List<Long> fixed = ids.stream().filter(id -> !isLegacy(found.get(id).getPhotographerStudentId())).toList();
        if (!fixed.isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "图片 #" + fixed.getFirst() + " 的学号不是 " + PREFIX + " 占位学号（可能刚被修改过），请刷新后重试");
        }

        // 不填姓名时按原姓名分组：每组姓名不变、只换学号。
        Map<String, List<Long>> groups = new LinkedHashMap<>();
        for (Long id : ids) {
            String target = name != null ? name : Objects.requireNonNullElse(found.get(id).getPhotographerName(), "");
            groups.computeIfAbsent(target, key -> new ArrayList<>()).add(id);
        }
        int changed = 0;
        int adoptions = 0;
        List<Map<String, Object>> previous = new ArrayList<>();
        for (Map.Entry<String, List<Long>> group : groups.entrySet()) {
            if (!StringUtils.hasText(group.getKey())) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "图片 #" + group.getValue().getFirst() + " 没有拍摄者姓名，请同时填写姓名或从通讯录选择");
            }
            PhotoService.BatchMetadataResult result = photoService.adminBatchUpdate(new PhotoService.BatchMetadata(
                    group.getValue(), null, null, new PhotoService.PhotographerChange(group.getKey(), studentId),
                    null, true), user);
            changed += result.changedCount();
            adoptions += result.adoptionsUpdated();
            previous.addAll(result.previous());
        }
        return new Reassignment(ids.size(), changed, adoptions, studentId, name, source, previous);
    }

    private List<LegacyPhoto> views(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        Map<Long, PhotoEntity> byId = photos.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(PhotoEntity::getId, Function.identity()));
        Map<Long, Extra> extras = new HashMap<>();
        jdbc.sql("""
                        SELECT p.id, u.display_name AS uploader_name, pr.title AS project_title,
                               (SELECT COUNT(*) FROM adoption a WHERE a.photo_id=p.id AND a.deleted=FALSE) AS adoptions
                        FROM photo p
                        LEFT JOIN app_user u ON u.id=p.uploaded_by
                        LEFT JOIN project pr ON pr.id=p.project_id AND pr.deleted=0
                        WHERE p.id IN (:ids)
                        """)
                .param("ids", ids)
                .query((rs, n) -> extras.put(rs.getLong("id"), new Extra(rs.getString("uploader_name"),
                        rs.getString("project_title"), rs.getLong("adoptions"))))
                .list();
        List<LegacyPhoto> views = new ArrayList<>(ids.size());
        for (Long id : ids) {
            PhotoEntity p = byId.get(id);
            if (p == null) continue;
            Extra extra = extras.getOrDefault(id, new Extra(null, null, 0));
            views.add(new LegacyPhoto(p.getId(), p.getTitle(), p.getPhotographerName(), p.getPhotographerStudentId(),
                    p.getTakenAt(), p.getCreatedAt(), p.getWidth(), p.getHeight(), p.getSize(), p.getContentType(),
                    p.getStatus() == null ? null : p.getStatus().name(), photoService.previewUrl(p),
                    p.getProjectId(), extra.projectTitle(), extra.uploaderName(), extra.adoptions()));
        }
        return views;
    }

    static boolean isLegacy(String studentId) {
        return studentId != null && studentId.strip().toLowerCase(Locale.ROOT).startsWith(PREFIX);
    }

    private static String requireStudentId(String value) {
        if (!StringUtils.hasText(value)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请填写学号，或从通讯录选择拍摄者");
        }
        String studentId = value.strip();
        if (studentId.length() > MAX_STUDENT_ID_LENGTH) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "学号不能超过 " + MAX_STUDENT_ID_LENGTH + " 个字符");
        }
        return studentId;
    }

    /** 列表和「选中全部」共用的筛选条件。 */
    private record Filter(String keyword, String rawKeyword, String photographerName) {
        static Filter of(String keyword, String photographerName) {
            String raw = StringUtils.hasText(keyword) ? keyword.strip() : null;
            return new Filter(raw == null ? null : LikeFilter.escape(raw), raw,
                    photographerName == null ? null : photographerName.strip());
        }

        /** 关键字是纯数字时也按图片 id 精确匹配。 */
        Long photoId() {
            if (rawKeyword == null || rawKeyword.length() > 18 || !rawKeyword.chars().allMatch(Character::isDigit)) {
                return null;
            }
            return Long.parseLong(rawKeyword);
        }

        String where() {
            StringBuilder sql = new StringBuilder("p.deleted=0 AND ").append(LEGACY);
            if (keyword != null) {
                sql.append(" AND (p.title LIKE CONCAT('%', :kw, '%') ESCAPE '!'")
                        .append(" OR p.photographer_name LIKE CONCAT('%', :kw, '%') ESCAPE '!'")
                        .append(" OR p.photographer_student_id LIKE CONCAT('%', :kw, '%') ESCAPE '!'");
                if (photoId() != null) sql.append(" OR p.id = :photoId");
                sql.append(')');
            }
            if (photographerName != null) {
                sql.append(" AND COALESCE(p.photographer_name, '') = :name");
            }
            return sql.toString();
        }

        JdbcClient.StatementSpec bind(JdbcClient.StatementSpec spec) {
            if (keyword != null) {
                spec = spec.param("kw", keyword);
                if (photoId() != null) spec = spec.param("photoId", photoId());
            }
            if (photographerName != null) spec = spec.param("name", photographerName);
            return spec;
        }
    }

    private record Extra(String uploaderName, String projectTitle, long adoptions) {
    }

    public record NameCount(String name, long count) {
    }

    public record Summary(long photoCount, long photographerCount, long adoptionCount, List<NameCount> photographers) {
    }

    public record LegacyPhoto(Long id, String title, String photographerName, String photographerStudentId,
                              LocalDateTime takenAt, LocalDateTime createdAt, Integer width, Integer height,
                              Long size, String contentType, String status, String thumbnailUrl,
                              Long projectId, String projectTitle, String uploaderName, long adoptionCount) {
    }

    public record ReassignCommand(List<Long> photoIds, Long contactId, String studentId, String photographerName) {
    }

    /** {@code previous} 只进审计日志。 */
    public record Reassignment(int photoCount, int changedCount, int adoptionsUpdated, String studentId,
                               String photographerName, String source,
                               @com.fasterxml.jackson.annotation.JsonIgnore List<Map<String, Object>> previous) {
    }
}
