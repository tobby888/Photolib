package cn.photolib.adoption;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.photo.PublicPhoto;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.project.ProjectService;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.permission.PermissionCode;
import cn.photolib.statistics.StatisticsCache;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AdoptionService {
    private final AdoptionMapper mapper;
    private final PhotoMapper photoMapper;
    private final ProjectService projectService;
    private final JdbcClient jdbc;
    private StatisticsCache statisticsCache;

    @Autowired(required = false)
    void setStatisticsCache(StatisticsCache statisticsCache) {
        this.statisticsCache = statisticsCache;
    }

    @Transactional
    public List<AdoptionEntity> adopt(Long projectId, List<Long> photoIds, String remark,
                                     AuthenticatedUser user) {
        if (!user.hasPermission(PermissionCode.PROJECT_ADOPT)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权标记图片被引");
        }
        projectService.getVisible(projectId, user);
        return record(projectId, photoIds, remark, user.id(), user);
    }

    /**
     * 以某个成员的名义写入被引标记，但不校验该成员的权限和可见范围。
     *
     * <p>唯一的调用方是分享链接的匿名访客（{@code share} 包）：他没有账号，被引记在
     * 发放链接的那位成员名下，而"能不能标"由链接上的开关决定，调用方已经判过。
     * 走的是与站内标记**同一段实现、同一张 adoption 表**——项目的被引因此天然只有
     * 一份，绝不要为分享链接另写一份判定或另存一份快照。</p>
     */
    @Transactional
    public List<AdoptionEntity> adoptOnBehalf(Long projectId, List<Long> photoIds, String remark,
                                              Long actorId) {
        return record(projectId, photoIds, remark, actorId, null);
    }

    /**
     * @param scopedUser 需要按校区范围收窄时传入操作人，匿名分享访客传 {@code null}
     */
    private List<AdoptionEntity> record(Long projectId, List<Long> photoIds, String remark,
                                        Long actorId, AuthenticatedUser scopedUser) {
        if (photoIds == null || photoIds.isEmpty() || photoIds.size() > 200) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择 1 至 200 张图片");
        }
        if (projectService.get(projectId).getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "仅进行中项目可采用图片");
        }
        LocalDateTime now = LocalDateTime.now();
        List<Long> distinctIds = photoIds.stream().distinct().toList();
        List<PhotoEntity> found = photoMapper.selectByIds(distinctIds);
        java.util.Map<Long, PhotoEntity> photoById = new java.util.HashMap<>(found.size());
        for (PhotoEntity photo : found) {
            photoById.put(photo.getId(), photo);
        }
        java.util.Set<Long> inAlbumIds = new java.util.HashSet<>(jdbc.sql("""
                        SELECT photo_id FROM photo_project
                        WHERE project_id = :projectId AND photo_id IN (:photoIds)
                        """)
                .param("projectId", projectId)
                .param("photoIds", distinctIds)
                .query(Long.class).list());
        java.util.Map<Long, Boolean> existingDeletedByPhoto = new java.util.HashMap<>();
        jdbc.sql("SELECT photo_id, deleted FROM adoption WHERE project_id = :p AND photo_id IN (:ids)")
                .param("p", projectId)
                .param("ids", distinctIds)
                .query((rs, n) -> {
                    existingDeletedByPhoto.put(rs.getLong(1), rs.getBoolean(2));
                    return null;
                }).list();

        for (Long photoId : distinctIds) {
            PhotoEntity photo = photoById.get(photoId);
            if (photo == null || photo.getStatus() != PhotoStatus.AVAILABLE) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "存在不可采用的图片");
            }
            // 公共照片不计被引：不写被引记录，成员核算、被引排行、清算单、工资计算就都不会出现它。
            // 站内标记和分享链接访客标记都走这里，判定只有这一处。
            if (PublicPhoto.isPublic(photo)) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                        "公共照片不计入被引记录，不能标记被引");
            }
            if (scopedUser != null && scopedUser.isCampusScoped()
                    && !photo.getUploadedBy().equals(scopedUser.id())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权使用不可见的图库图片");
            }
            if (!inAlbumIds.contains(photoId)) {
                throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "图片尚未加入项目相册");
            }
            Boolean existingDeleted = existingDeletedByPhoto.get(photoId);
            if (existingDeleted != null) {
                if (!existingDeleted) throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "图片已被该项目采用");
                jdbc.sql("""
                        UPDATE adoption SET deleted=0, photographer_student_id=:sid,
                        photographer_name=:name, remark=:remark, adopted_by=:user, adopted_at=:at
                        WHERE project_id=:project AND photo_id=:photo
                        """).param("sid", photo.getPhotographerStudentId())
                        .param("name", photo.getPhotographerName()).param("remark", remark)
                        .param("user", actorId).param("at", now).param("project", projectId)
                        .param("photo", photoId).update();
            } else {
                AdoptionEntity adoption = new AdoptionEntity();
                adoption.setProjectId(projectId);
                adoption.setPhotoId(photoId);
                adoption.setPhotographerStudentId(photo.getPhotographerStudentId());
                adoption.setPhotographerName(photo.getPhotographerName());
                adoption.setRemark(remark);
                adoption.setAdoptedBy(actorId);
                adoption.setAdoptedAt(now);
                adoption.setDeleted(false);
                adoption.setCreatedAt(now);
                mapper.insert(adoption);
            }
        }
        if (statisticsCache != null) statisticsCache.invalidateAll();
        return mapper.selectList(Wrappers.<AdoptionEntity>lambdaQuery()
                .eq(AdoptionEntity::getProjectId, projectId)
                .in(AdoptionEntity::getPhotoId, photoIds));
    }

    public PageResponse<AdoptionEntity> list(Long projectId, int page, int pageSize, String studentId) {
        Page<AdoptionEntity> result = mapper.selectPage(Page.of(page, pageSize),
                Wrappers.<AdoptionEntity>lambdaQuery()
                        .eq(AdoptionEntity::getProjectId, projectId)
                        .eq(studentId != null, AdoptionEntity::getPhotographerStudentId, studentId)
                        .orderByDesc(AdoptionEntity::getAdoptedAt));
        return PageResponse.from(result);
    }

    public PageResponse<AdoptionEntity> list(Long projectId, int page, int pageSize, String studentId,
                                              AuthenticatedUser user) {
        projectService.getVisible(projectId, user);
        // getVisible 只校验"能看到这个选题"（参与过其中任一需求即可），并不限制选题内
        // 其他校区的采用记录。校区范围账号必须再按图片校区收窄，否则会读到越权数据。
        Page<AdoptionEntity> result = mapper.selectPage(Page.of(page, pageSize),
                Wrappers.<AdoptionEntity>lambdaQuery()
                        .eq(AdoptionEntity::getProjectId, projectId)
                        .eq(studentId != null, AdoptionEntity::getPhotographerStudentId, studentId)
                        .inSql(user.isCampusScoped(), AdoptionEntity::getPhotoId,
                                "SELECT id FROM photo WHERE deleted=0 AND campus_id IN ("
                                        + campusIdList(user) + ")")
                        .orderByDesc(AdoptionEntity::getAdoptedAt));
        return PageResponse.from(result);
    }

    @Transactional
    public void cancel(Long projectId, Long adoptionId) {
        if (projectService.get(projectId).getStatus() == ProjectStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "已完成项目不能取消采用");
        }
        AdoptionEntity adoption = mapper.selectById(adoptionId);
        if (adoption == null || !adoption.getProjectId().equals(projectId)) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "采用记录不存在");
        }
        mapper.deleteById(adoptionId);
        if (statisticsCache != null) statisticsCache.invalidateAll();
    }

    @Transactional
    public void cancel(Long projectId, Long adoptionId, AuthenticatedUser user) {
        projectService.getVisible(projectId, user);
        if (user.isCampusScoped()) {
            // 与 list 同理：选题可见不等于该采用记录所属图片在授权范围内。
            AdoptionEntity adoption = mapper.selectById(adoptionId);
            if (adoption == null || !adoption.getProjectId().equals(projectId)) {
                throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "采用记录不存在");
            }
            PhotoEntity photo = photoMapper.selectById(adoption.getPhotoId());
            if (photo == null || !user.canAccessCampus(photo.getCampusId())
                    || !photo.getUploadedBy().equals(user.id())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权取消该图片的被引标记");
            }
        }
        cancel(projectId, adoptionId);
    }

    private String campusIdList(AuthenticatedUser user) {
        return user.scopedCampusIds().stream().sorted()
                .map(String::valueOf).collect(Collectors.joining(","));
    }

    /**
     * 本选题里被引图片的作者名单（按被引张数从多到少）。
     *
     * <p>选题完成后要给被引用了图片的人署名、发工时，而这件事此前只能靠一张张翻
     * 相册卡片或走 {@code /statistics/adoptions/ranking}——后者要 {@code STATISTICS_DOWNLOAD}，
     * 部长和选题负责人常常没有。这条接口的凭据与读采用记录（{@link #list}）完全一致：
     * 选题可见 + 校区范围收窄。</p>
     *
     * <p><b>作者取图片上现在的拍摄者，不取 {@code adoption} 行里的快照。</b>
     * {@code PhotoService.update} 允许在采用之后改拍摄者（例如一开始填错了人），
     * 快照不会跟着改。署名要的是「这张图到底是谁拍的」，和选题详情页按拍摄者筛选
     * 同一个口径；用快照会让名单和相册里显示的拍摄者对不上。</p>
     *
     * <p>按 {@code COUNT(DISTINCT a.photo_id)} 计数：同一张图在本选题里只有一条
     * 采用记录，但这里和工时导出（AGENTS.md §2.7）保持同一种写法，以免将来加了
     * 别的 JOIN 之后一图算两张。</p>
     */
    public List<Photographer> photographers(Long projectId, AuthenticatedUser user) {
        projectService.getVisible(projectId, user);
        // 与 list 同理：选题可见不等于选题内其他校区的图片在授权范围内。分享链接传进来的
        // 图片 campus_id 为空，对校区范围账号同样不可见——与 list 的 IN (...) 一致。
        boolean campusScoped = user.isCampusScoped();
        // 校区范围账号还没补授权校区时，空集合不能被当成「全局范围」放行；-1 匹配不到任何校区。
        Set<Long> campusIds = campusScoped && !user.scopedCampusIds().isEmpty()
                ? user.scopedCampusIds() : Set.of(-1L);
        return jdbc.sql("""
                        SELECT p.photographer_student_id, p.photographer_name,
                               COUNT(DISTINCT a.photo_id) adopted_count
                        FROM adoption a JOIN photo p ON p.id = a.photo_id
                        WHERE a.deleted = 0 AND p.deleted = 0 AND a.project_id = :projectId
                          AND (:campusScoped = FALSE OR p.campus_id IN (:campusIds))
                        GROUP BY p.photographer_student_id, p.photographer_name
                        ORDER BY adopted_count DESC, p.photographer_name, p.photographer_student_id
                        """)
                .param("projectId", projectId)
                .param("campusScoped", campusScoped)
                .param("campusIds", campusIds)
                .query((rs, n) -> new Photographer(rs.getString(1), rs.getString(2), rs.getLong(3)))
                .list();
    }

    public List<Ranking> ranking(LocalDate from, LocalDate to, Long projectId, Long campusId) {
        return ranking(from, to, projectId, campusId, false, Set.of(-1L));
    }

    public List<Ranking> ranking(LocalDate from, LocalDate to, Long projectId, Long campusId,
                                 AuthenticatedUser user) {
        if (user.isCampusScoped() && campusId != null && !user.canAccessCampus(campusId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该校区的统计数据");
        }
        return ranking(from, to, projectId, campusId, user.isCampusScoped(),
                user.isCampusScoped() ? user.scopedCampusIds() : Set.of(-1L));
    }

    private List<Ranking> ranking(LocalDate from, LocalDate to, Long projectId, Long campusId,
                                  boolean campusScoped, Set<Long> campusIds) {
        String sql = """
                SELECT a.photographer_student_id, a.photographer_name, COUNT(*) adopted_count
                FROM adoption a JOIN photo p ON p.id=a.photo_id
                WHERE a.deleted=0
                  AND (:fromDate IS NULL OR a.adopted_at>=:fromDate)
                  AND (:toExclusive IS NULL OR a.adopted_at<:toExclusive)
                  AND (:projectId IS NULL OR a.project_id=:projectId)
                  AND (:campusId IS NULL OR p.campus_id=:campusId)
                  AND (:campusScoped=FALSE OR p.campus_id IN (:campusIds))
                GROUP BY a.photographer_student_id, a.photographer_name
                ORDER BY adopted_count DESC, a.photographer_student_id
                """;
        List<Ranking> rows = jdbc.sql(sql).param("fromDate", from)
                .param("toExclusive", to == null ? null : to.plusDays(1))
                .param("projectId", projectId).param("campusId", campusId)
                .param("campusScoped", campusScoped).param("campusIds", campusIds)
                .query((rs, n) -> new Ranking(0, rs.getString(1), rs.getString(2), rs.getLong(3))).list();
        long previous = -1; int rank = 0;
        for (int i = 0; i < rows.size(); i++) {
            Ranking row = rows.get(i);
            if (row.adoptedCount() != previous) rank = i + 1;
            rows.set(i, new Ranking(rank, row.photographerStudentId(), row.photographerName(), row.adoptedCount()));
            previous = row.adoptedCount();
        }
        return rows;
    }

    public record Ranking(int rank, String photographerStudentId, String photographerName, long adoptedCount) {}

    /**
     * 被引图片的一位作者。
     *
     * @param photographerStudentId 学号；分享链接上传的图片可能没有（访客没有账号）
     * @param adoptedCount          这位作者在本选题里被引的图片张数
     */
    public record Photographer(String photographerStudentId, String photographerName, long adoptedCount) {}
}
