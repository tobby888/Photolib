package cn.photolib.share;

import cn.photolib.adoption.AdoptionEntity;
import cn.photolib.adoption.AdoptionMapper;
import cn.photolib.adoption.AdoptionService;
import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.util.LikeFilter;
import cn.photolib.common.util.PublicId;
import cn.photolib.permission.PermissionCode;
import cn.photolib.performance.SnapshotRecorder;
import cn.photolib.photo.PhotoService;
import cn.photolib.photo.PhotoTags;
import cn.photolib.photo.PublicPhoto;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.photo.model.PhotoEntity;
import cn.photolib.photo.model.PhotoStatus;
import cn.photolib.project.ProjectService;
import cn.photolib.project.model.ProjectEntity;
import cn.photolib.project.model.ProjectStatus;
import cn.photolib.recruitment.RecruitmentStudentId;
import cn.photolib.share.mapper.ProjectShareLinkMapper;
import cn.photolib.share.mapper.ProjectShareSessionMapper;
import cn.photolib.statistics.ExportJobEntity;
import cn.photolib.statistics.ExportService;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.storage.StorageProperties;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.text.Collator;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 选题项目的对外分享链接。
 *
 * <p>三条不变量，改这个类之前先读一遍：</p>
 * <ol>
 *   <li><b>图片和被引都不复制。</b> 访客看到的图片是 {@code photo_project} 现查的，
 *       被引状态是 {@code adoption} 现查的，写入走 {@link AdoptionService#adoptOnBehalf}
 *       和 {@link AdoptionService#cancel}。所以同一个项目的多条链接彼此同步，也和
 *       站内看到的完全一致——这正是需求里"必须每个分享链接同步"的实现方式。</li>
 *   <li><b>会话不缓存权限。</b> 每次请求都按 {@code link_id} 重新读链接行，再判下载/
 *       被引开关、是否被撤销、是否过期。因此改权限和删链接立即生效，不必等会话过期。</li>
 *   <li><b>校区范围账号不能建链接。</b> 一条链接把整个项目相册（含其他校区的图片）
 *       交给站外的人，这超出了校区负责人自己能看到的范围。</li>
 *   <li><b>看和传是两种链接，能力互斥。</b> {@link ShareLinkPurpose} 建立后不可改：
 *       浏览链接拿不到上传票据，上传链接拿不到相册、下载地址和被引接口
 *       （{@link #requireBrowseLink} / {@link #requireUploadLink}）。上传那一半在
 *       {@link ProjectShareUploadService}，口令、会话、有效期和撤销语义则完全共用这里的。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class ProjectShareService {
    /** 会话时长。访客多半是一次坐下来挑一批图，太短会让人反复输密码。 */
    static final Duration SESSION_TTL = Duration.ofHours(6);
    static final int MIN_PASSWORD_LENGTH = 6;
    static final int MAX_PASSWORD_LENGTH = 64;
    static final int MAX_LINKS_PER_PROJECT = 20;
    /** 一条链接最多限定多少张。相册勾选一次最多 200 张，这里留出余量给以后的入口。 */
    static final int MAX_SELECTED_PHOTOS = 1000;
    static final int MAX_UPLOADER_NAME_LENGTH = 50;
    private static final int GENERATED_PASSWORD_LENGTH = 10;
    /** 去掉了 I/L/O/U 的 Crockford 字母表，念给人听、抄在纸上都不会认错。 */
    private static final char[] PASSWORD_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final ProjectShareLinkMapper mapper;
    private final ProjectShareSessionMapper sessionMapper;
    private final ProjectService projectService;
    private final PhotoService photoService;
    private final PhotoMapper photoMapper;
    private final AdoptionService adoptionService;
    private final AdoptionMapper adoptionMapper;
    private final ExportService exportService;
    private final ObjectStorageService storage;
    private final StorageProperties storageProperties;
    private final PasswordEncoder passwordEncoder;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final SnapshotRecorder recorder;

    // ---------------------------------------------------------------- 管理端

    @Transactional
    public CreatedShareLink create(Long projectId, CreateCommand command, AuthenticatedUser user) {
        ProjectEntity project = requireManageable(projectId, user);
        ShareLinkPurpose purpose = command.purpose() == null ? ShareLinkPurpose.BROWSE : command.purpose();
        if (purpose == ShareLinkPurpose.UPLOAD) requireUploadableProject(project);
        long existing = mapper.selectCount(Wrappers.<ProjectShareLinkEntity>lambdaQuery()
                .eq(ProjectShareLinkEntity::getProjectId, project.getId()));
        if (existing >= MAX_LINKS_PER_PROJECT) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "一个项目最多同时保留 " + MAX_LINKS_PER_PROJECT + " 条分享链接，请先删除不再使用的链接");
        }
        String password = StringUtils.hasText(command.password())
                ? validatedPassword(command.password()) : generatePassword();
        LocalDateTime expiresAt = validatedExpiry(command.expiresAt());
        List<Long> selectedPhotoIds = validatedSelection(project.getId(), purpose, command.photoIds());

        ProjectShareLinkEntity link = new ProjectShareLinkEntity();
        link.setToken(PublicId.next());
        link.setProjectId(project.getId());
        link.setName(StringUtils.hasText(command.name()) ? command.name().trim() : null);
        link.setPasswordHash(passwordEncoder.encode(password));
        link.setPurpose(purpose);
        // 上传链接不给浏览能力，两个开关一律落成 false：请求里带了什么不作数，
        // 否则「开一条只上传的链接」会因为前端漏传一个字段而变成开放整个相册。
        link.setAllowDownload(purpose == ShareLinkPurpose.BROWSE && command.allowDownload());
        link.setAllowAdoption(purpose == ShareLinkPurpose.BROWSE && command.allowAdoption());
        link.setSelectedPhotosOnly(!selectedPhotoIds.isEmpty());
        link.setExpiresAt(expiresAt);
        link.setViewCount(0L);
        link.setUploadCount(0L);
        link.setCreatedBy(user.id());
        mapper.insert(link);
        insertShareLinkPhotos(link.getId(), selectedPhotoIds);
        // 明文只在这里回一次，数据库里只有哈希。要"再看一眼密码"只能重置。
        return new CreatedShareLink(view(mapper.selectById(link.getId())), password);
    }

    public List<ShareLinkView> list(Long projectId, AuthenticatedUser user) {
        requireManageable(projectId, user);
        return mapper.selectList(Wrappers.<ProjectShareLinkEntity>lambdaQuery()
                        .eq(ProjectShareLinkEntity::getProjectId, projectId)
                        .orderByDesc(ProjectShareLinkEntity::getCreatedAt))
                .stream().map(this::view).toList();
    }

    @Transactional
    public ShareLinkView update(Long projectId, Long linkId, UpdateCommand command, AuthenticatedUser user) {
        requireManageable(projectId, user);
        ProjectShareLinkEntity link = requireLink(projectId, linkId);
        boolean browse = purposeOf(link) == ShareLinkPurpose.BROWSE;
        link.setName(StringUtils.hasText(command.name()) ? command.name().trim() : null);
        // 用途建立后不可改（上传链接改成浏览链接等于把相册交给了一批只被授权上传的人），
        // 所以这里只改备注和有效期，两个浏览开关对上传链接一律按 false 写回。
        link.setAllowDownload(browse && command.allowDownload());
        link.setAllowAdoption(browse && command.allowAdoption());
        link.setExpiresAt(validatedExpiry(command.expiresAt()));
        link.setVersion(command.version());
        if (mapper.updateById(link) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "分享链接已被其他操作修改");
        }
        return view(mapper.selectById(linkId));
    }

    /**
     * 重置密码。旧密码换掉的同时**作废所有已发出的会话**：改密码的动机通常是
     * "这条链接传到了不该传的地方"，只换密码而让已经进来的人继续待着等于没改。
     */
    @Transactional
    public ResetPassword resetPassword(Long projectId, Long linkId, String requested,
                                        AuthenticatedUser user) {
        requireManageable(projectId, user);
        ProjectShareLinkEntity link = requireLink(projectId, linkId);
        String password = StringUtils.hasText(requested) ? validatedPassword(requested) : generatePassword();
        link.setPasswordHash(passwordEncoder.encode(password));
        if (mapper.updateById(link) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "分享链接已被其他操作修改");
        }
        sessionMapper.delete(Wrappers.<ProjectShareSessionEntity>lambdaQuery()
                .eq(ProjectShareSessionEntity::getLinkId, linkId));
        return new ResetPassword(view(mapper.selectById(linkId)), password);
    }

    @Transactional
    public void delete(Long projectId, Long linkId, AuthenticatedUser user) {
        requireManageable(projectId, user);
        ProjectShareLinkEntity link = requireLink(projectId, linkId);
        // 与签发会话、重置密码统一锁顺序。先软删链接，再清除会话，防止清理后又插入新会话。
        mapper.deleteById(link.getId());
        sessionMapper.delete(Wrappers.<ProjectShareSessionEntity>lambdaQuery()
                .eq(ProjectShareSessionEntity::getLinkId, link.getId()));
    }

    private ProjectEntity requireManageable(Long projectId, AuthenticatedUser user) {
        if (!user.hasPermission(PermissionCode.PROJECT_SHARE)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权管理选题的分享链接");
        }
        if (user.isCampusScoped()) {
            // 分享链接会把整个项目相册（含其他校区的图片）交给站外的人，
            // 这超出了校区范围账号自己能看到的范围，不能由它发放。
            throw new BusinessException(ErrorCode.FORBIDDEN, "校区范围账号不能创建对外分享链接");
        }
        return projectService.getVisible(projectId, user);
    }

    private ProjectShareLinkEntity requireLink(Long projectId, Long linkId) {
        ProjectShareLinkEntity link = linkId == null ? null : mapper.selectById(linkId);
        if (link == null || !link.getProjectId().equals(projectId)) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "分享链接不存在");
        }
        return link;
    }

    /**
     * 「只开放指定图片」的范围。空表示整个相册。
     *
     * <p>只有浏览链接能限定范围：上传链接本来就看不到相册，带着图片 id 来多半是前端把
     * 相册里的勾选误带了进来，静默忽略会让人以为限定生效了。每张都必须此刻就在这个选题的
     * 相册里——范围是相册的子集，拿它把相册外的图片塞给访客是这条入口绝不能有的用法。</p>
     */
    private List<Long> validatedSelection(Long projectId, ShareLinkPurpose purpose, List<Long> photoIds) {
        if (photoIds == null || photoIds.isEmpty()) return List.of();
        if (purpose != ShareLinkPurpose.BROWSE) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "上传链接看不到相册，不能限定可查看的图片");
        }
        List<Long> distinct = photoIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (distinct.isEmpty() || distinct.size() > MAX_SELECTED_PHOTOS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "指定图片需在 1 至 " + MAX_SELECTED_PHOTOS + " 张之间");
        }
        long inAlbum = jdbc.sql("""
                        SELECT COUNT(*) FROM photo_project pp JOIN photo p ON p.id = pp.photo_id
                        WHERE pp.project_id = :projectId AND p.deleted = 0 AND pp.photo_id IN (:photoIds)
                        """)
                .param("projectId", projectId).param("photoIds", distinct)
                .query(Long.class).single();
        if (inAlbum != distinct.size()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "所选图片有的已不在这个选题的相册里，请刷新后重新选择");
        }
        return distinct;
    }

    /** 限定了范围的链接返回自己的 id（用来和 {@code project_share_link_photo} 取交集），否则 null。 */
    private static Long scopeOf(ProjectShareLinkEntity link) {
        return Boolean.TRUE.equals(link.getSelectedPhotosOnly()) ? link.getId() : null;
    }

    // ---------------------------------------------------------------- 访客端

    /**
     * 密码页只需要知道"这条链接还能用"，刻意不返回项目标题等任何项目信息。
     *
     * <p>用途是例外：它决定了这个 token 该由哪一页来接（相册还是上传台），
     * 而它本身不透露项目的任何内容。</p>
     */
    public LinkGreeting greet(String token) {
        ProjectShareLinkEntity link = requireUsable(token);
        ShareLinkPurpose purpose = purposeOf(link);
        // 「仅接收公共照片」同样只决定密码页长什么样（不用报姓名学号），不透露选题内容。
        boolean publicOnly = purpose == ShareLinkPurpose.UPLOAD
                && projectService.acceptsOnlyPublicPhotos(link.getProjectId());
        return new LinkGreeting(true, purpose, publicOnly);
    }

    public GuestSession openSession(String token, String password, GuestIdentity identity) {
        // BCrypt 期间不占用连接。只把已验证的链接和身份带进签发事务。
        ProjectShareLinkEntity verified = requireUsable(token);
        if (!StringUtils.hasText(password) || !recorder.measure(SnapshotRecorder.Stage.SHARE_PASSWORD,
                () -> passwordEncoder.matches(password, verified.getPasswordHash()))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "分享密码不正确");
        }
        return transactions.execute(status -> issueSession(verified, identity));
    }

    private GuestSession issueSession(ProjectShareLinkEntity verified, GuestIdentity identity) {
        // 验密期间可能改了口令、撤销了链接或调整了权限。锁定当前行直至会话落库，
        // 保证随后发生的密码重置一定能删掉本次签发的会话。
        ProjectShareLinkEntity link = requireUsable(verified.getToken(), true);
        if (!verified.getId().equals(link.getId()) || !verified.getPasswordHash().equals(link.getPasswordHash())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "分享密码不正确");
        }
        // 上传链接的身份在进门时一次性确定，这次会话上传的每一张都用同一份快照。
        GuestIdentity uploader = purposeOf(link) == ShareLinkPurpose.UPLOAD
                ? validatedIdentity(identity, link) : null;
        String sessionToken = newSessionToken();
        LocalDateTime now = LocalDateTime.now(clock);
        ProjectShareSessionEntity session = new ProjectShareSessionEntity();
        session.setId(PublicId.next());
        session.setLinkId(link.getId());
        session.setTokenHash(hash(sessionToken));
        session.setExpiresAt(now.plus(SESSION_TTL));
        session.setCreatedAt(now);
        if (uploader != null) {
            session.setUploaderName(uploader.name());
            session.setUploaderStudentId(uploader.studentId());
        }
        sessionMapper.insert(session);

        jdbc.sql("""
                UPDATE project_share_link SET view_count = view_count + 1, last_viewed_at = :now
                WHERE id = :id
                """).param("now", now).param("id", link.getId()).update();
        // 带上刚建的会话：上传链接要把自报的身份回显出来，否则进门后头一屏是空的。
        return new GuestSession(sessionToken, session.getExpiresAt(),
                access(new GuestContext(link, session)));
    }

    /**
     * 解析访客会话，返回**当前这一刻**的链接行。
     *
     * <p>每次请求都重读，是为了让"改权限/删链接"立刻生效，见类注释第 2 条。</p>
     */
    public ProjectShareLinkEntity resolveGuest(String token, String sessionToken) {
        return resolveGuestContext(token, sessionToken).link();
    }

    /** 同 {@link #resolveGuest}，另外带上会话行——上传要用它上面的身份快照。 */
    public GuestContext resolveGuestContext(String token, String sessionToken) {
        ProjectShareLinkEntity link = requireUsable(token);
        if (!StringUtils.hasText(sessionToken)) {
            throw sessionExpired();
        }
        ProjectShareSessionEntity session = sessionMapper.selectOne(
                Wrappers.<ProjectShareSessionEntity>lambdaQuery()
                        .eq(ProjectShareSessionEntity::getLinkId, link.getId())
                        .eq(ProjectShareSessionEntity::getTokenHash, hash(sessionToken))
                        .last("LIMIT 1"));
        if (session == null || !session.getExpiresAt().isAfter(LocalDateTime.now(clock))) {
            throw sessionExpired();
        }
        return new GuestContext(link, session);
    }

    public GuestAccess access(ProjectShareLinkEntity link) {
        return access(new GuestContext(link, null));
    }

    public GuestAccess access(GuestContext context) {
        ProjectShareLinkEntity link = context.link();
        ProjectEntity project = projectService.get(link.getProjectId());
        ShareLinkPurpose purpose = purposeOf(link);
        boolean upload = purpose == ShareLinkPurpose.UPLOAD;
        // 项目行已包含预设标签，回显和过滤候选共用这一份，避免重复查询。
        List<String> presets = upload ? project.getTags() : List.of();
        ProjectShareSessionEntity session = context.session();
        boolean publicUploader = session != null && PublicPhoto.isPublic(session.getUploaderName());
        // 上传链接的访客看不到相册，所以这里连项目状态之外的东西都不需要多给。
        // 姓名学号只是把他自己填的那份回显出来，好让他确认没填错人、切换拍摄者时看得清当前是谁；
        // 预设标签是他给自己的图片打标签时唯一能选的那几个（AGENTS §2.21.3）。
        return new GuestAccess(project.getTitle(), project.getStatus(), link.getName(), purpose,
                Boolean.TRUE.equals(link.getAllowDownload()),
                Boolean.TRUE.equals(link.getAllowAdoption()),
                upload && canAcceptUploads(project),
                // 选了公共照片就不能申报工时：公共照片不属于任何人，工时也就没有主人。
                upload && canAcceptWorklogs(project) && !publicUploader,
                session == null ? null : session.getUploaderName(),
                session == null ? null : session.getUploaderStudentId(),
                presets,
                upload ? existingTags(project.getId(), presets) : List.of(),
                link.getExpiresAt(),
                publicUploader,
                upload && Boolean.TRUE.equals(project.getPublicPhotosOnly()));
    }

    /**
     * 切换这场会话的拍摄者。
     *
     * <p>一个人拿着上传链接替两个人交图时，进门只能报一个身份，另一个人的图就会挂错拍摄者，
     * 而统计和工时都按学号归并。这里把会话上的身份快照整份换掉：之后签出的票据、导入的
     * 压缩包、申报的工时都用新身份；已经签出的票据不受影响——拍摄者在签票据那一刻就写进了
     * 照片行。仍然是会话级的一份快照而不是逐次请求带身份，理由见
     * {@link ProjectShareUploadService} 第 2 条不变量。</p>
     *
     * <p>不再要密码：会话本身就证明了这个人过了这条链接的密码，换的只是「替谁传」。
     * 校验与进门时自报身份是同一份（{@link #validatedIdentity}）。</p>
     */
    @Transactional
    public GuestAccess switchUploader(GuestContext context, GuestIdentity identity) {
        requireUploadLink(context.link());
        GuestIdentity uploader = validatedIdentity(identity, context.link());
        ProjectShareSessionEntity session = context.session();
        int updated = jdbc.sql("""
                        UPDATE project_share_session
                        SET uploader_name = :name, uploader_student_id = :studentId
                        WHERE id = :id AND link_id = :linkId
                        """)
                .param("name", uploader.name()).param("studentId", uploader.studentId())
                .param("id", session.getId()).param("linkId", context.link().getId())
                .update();
        if (updated != 1) {
            throw sessionExpired();
        }
        session.setUploaderName(uploader.name());
        session.setUploaderStudentId(uploader.studentId());
        return access(context);
    }

    /**
     * 访客能看到的图片：项目相册里状态为 AVAILABLE 的那些。
     *
     * <p>刻意不带上 {@code photographerStudentId}、上传者和校区——学号是个人信息，
     * 站外的人没有理由拿到。</p>
     */
    public PageResponse<SharePhotoView> photos(ProjectShareLinkEntity link, int page, int pageSize,
                                               PhotoFilter requested) {
        // 筛选条件与选题详情页那一排一致（src/photoTags.ts 的 filterPhotos）：标签同时包含、
        // 拍摄者任意其一、拍摄日期两端都含整天、被引按本项目的 adoption 现查。站内是一次取回
        // 全部图片在前端筛，访客通道是分页取的，所以放到服务端做。null 表示不筛选。
        requireBrowseLink(link);
        PhotoFilter filter = requested == null ? PhotoFilter.NONE : requested;
        Long projectId = link.getProjectId();
        String keyword = filter.keyword();
        String likeKeyword = LikeFilter.escape(keyword);
        List<String> tags = PhotoTags.normalize(filter.tags());
        List<String> photographers = filter.photographers() == null ? List.of()
                : filter.photographers().stream().filter(StringUtils::hasText).distinct().toList();
        LocalDate takenFrom = filter.takenFrom();
        LocalDate takenTo = filter.takenTo();
        // 标签存成 JSON 数组（有的驱动还会再包成 JSON 字符串），用 LIKE 拼不出"恰好是这个标签"，
        // 所以和站内一样按 PhotoTags.parse 的结果比，先算出命中的 id。
        Long scope = scopeOf(link);
        Set<Long> tagMatches = tags.isEmpty() ? null : photoIdsWithAllTags(projectId, scope, tags);
        if (tagMatches != null && tagMatches.isEmpty()) {
            return new PageResponse<>(List.of(), page, pageSize, 0, 0);
        }
        String adoptedIds = "SELECT photo_id FROM adoption WHERE deleted = 0 AND project_id = " + projectId;
        Page<PhotoEntity> result = photoMapper.selectPage(Page.of(page, pageSize),
                Wrappers.<PhotoEntity>lambdaQuery()
                        .inSql(PhotoEntity::getId,
                                "SELECT photo_id FROM photo_project WHERE project_id = " + projectId)
                        // 限定了范围的链接：相册与指定图片取交集，见 V70。
                        .inSql(scope != null, PhotoEntity::getId,
                                "SELECT photo_id FROM project_share_link_photo WHERE link_id = " + scope)
                        .eq(PhotoEntity::getStatus, PhotoStatus.AVAILABLE)
                        .and(StringUtils.hasText(keyword), q -> q
                                .apply(LikeFilter.contains("title"), likeKeyword)
                                .or().apply(LikeFilter.contains("description"), likeKeyword)
                                .or().apply(LikeFilter.contains("tags_json"), likeKeyword))
                        .in(tagMatches != null, PhotoEntity::getId, tagMatches)
                        .in(!photographers.isEmpty(), PhotoEntity::getPhotographerName, photographers)
                        .ge(takenFrom != null, PhotoEntity::getTakenAt,
                                takenFrom == null ? null : takenFrom.atStartOfDay())
                        .lt(takenTo != null, PhotoEntity::getTakenAt,
                                takenTo == null ? null : takenTo.plusDays(1).atStartOfDay())
                        .inSql(filter.adoption() == AdoptionFilter.ADOPTED, PhotoEntity::getId, adoptedIds)
                        .notInSql(filter.adoption() == AdoptionFilter.NOT_ADOPTED, PhotoEntity::getId, adoptedIds)
                        .orderByDesc(PhotoEntity::getCreatedAt));
        Set<Long> adopted = adoptedPhotoIds(link.getProjectId(),
                result.getRecords().stream().map(PhotoEntity::getId).toList());
        // 原图（选图台的「大图」）只签给开了下载的链接：能看到原图就能另存原图，
        // 对只许浏览的链接等于绕过了下载开关。签名只是一次 HMAC，跟着列表一起签，
        // 理由同站内选片页（ProjectSelectionService#toSelectionPhoto）。
        boolean withImage = Boolean.TRUE.equals(link.getAllowDownload());
        return new PageResponse<>(result.getRecords().stream()
                .map(photo -> new SharePhotoView(photo.getId(), photo.getTitle(), photo.getDescription(),
                        photo.getPhotographerName(), photo.getTakenAt(), photo.getWidth(), photo.getHeight(),
                        photo.getSize(), photo.getStoredFileName(), photoService.previewUrl(photo, withImage),
                        withImage && StringUtils.hasText(photo.getObjectKey())
                                ? photoService.fullImageUrl(photo).downloadUrl() : null,
                        adopted.contains(photo.getId()), PhotoTags.parse(photo.getTagsJson())))
                .toList(),
                result.getCurrent(), result.getSize(), result.getTotal(), result.getPages());
    }

    /**
     * 访客页筛选下拉的候选，取自这条链接看得到的图片（项目相册里 AVAILABLE 的那些），
     * 排序与站内 {@code collectTagOptions} / {@code collectPhotographers} 一致：
     * 预设标签按定义顺序在前，其余按出现次数、再按中文排序；拍摄者按中文排序。
     */
    public FilterOptions filterOptions(ProjectShareLinkEntity link) {
        requireBrowseLink(link);
        Collator chinese = Collator.getInstance(Locale.CHINA);
        Map<String, Integer> tagCounts = new HashMap<>();
        Set<String> photographers = new HashSet<>();
        Long scope = scopeOf(link);
        for (SharedPhotoFacets facets : sharedPhotoFacets(link.getProjectId(), scope)) {
            for (String tag : facets.tags()) tagCounts.merge(tag, 1, Integer::sum);
            if (StringUtils.hasText(facets.photographerName())) photographers.add(facets.photographerName());
        }
        // 限定范围的链接只给范围里真正用到的标签：把预设整排摆出来，等于告诉访客
        // 这个选题还有哪些类别的图没给他看。
        List<String> presets = scope == null ? projectService.presetTags(link.getProjectId())
                : projectService.presetTags(link.getProjectId()).stream().filter(tagCounts::containsKey).toList();
        List<String> tags = new ArrayList<>(presets);
        tagCounts.entrySet().stream()
                .filter(entry -> !presets.contains(entry.getKey()))
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry::getKey, chinese))
                .forEach(entry -> tags.add(entry.getKey()));
        return new FilterOptions(List.copyOf(tags),
                photographers.stream().sorted(chinese).toList());
    }

    /**
     * 上传页给上传者的「相册里已有的标签」候选：只有标签名，按出现次数、再按中文排序，
     * 不含预设（预设单独给）和保留标签。上传者本来就能自己造标签，看到名字不多给任何权限。
     */
    public List<String> existingTags(Long projectId) {
        return existingTags(projectId, projectService.presetTags(projectId));
    }

    private List<String> existingTags(Long projectId, List<String> presets) {
        Collator chinese = Collator.getInstance(Locale.CHINA);
        Map<String, Integer> counts = new HashMap<>();
        for (SharedPhotoFacets facets : sharedPhotoFacets(projectId, null)) {
            for (String tag : facets.tags()) counts.merge(tag, 1, Integer::sum);
        }
        return counts.entrySet().stream()
                .filter(entry -> !presets.contains(entry.getKey()) && !PhotoTags.isReserved(entry.getKey()))
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry::getKey, chinese))
                .map(Map.Entry::getKey).toList();
    }

    private Set<Long> photoIdsWithAllTags(Long projectId, Long scope, List<String> tags) {
        return sharedPhotoFacets(projectId, scope).stream()
                .filter(facets -> facets.tags().containsAll(tags))
                .map(SharedPhotoFacets::id)
                .collect(Collectors.toSet());
    }

    /** @param scope 限定范围的链接 id（{@link #scopeOf}）；null 表示整个相册。 */
    private List<SharedPhotoFacets> sharedPhotoFacets(Long projectId, Long scope) {
        return jdbc.sql("""
                        SELECT p.id, p.tags_json, p.photographer_name
                        FROM photo p JOIN photo_project pp ON pp.photo_id = p.id
                        WHERE pp.project_id = :projectId AND p.deleted = 0 AND p.status = 'AVAILABLE'
                        """ + (scope == null ? "" : """
                          AND p.id IN (SELECT photo_id FROM project_share_link_photo WHERE link_id = :scope)
                        """))
                .param("projectId", projectId)
                .params(scope == null ? Map.of() : Map.of("scope", scope))
                .query((rs, row) -> new SharedPhotoFacets(rs.getLong("id"),
                        PhotoTags.parse(rs.getString("tags_json")), rs.getString("photographer_name")))
                .list();
    }

    private record SharedPhotoFacets(Long id, List<String> tags, String photographerName) {}

    public PhotoService.DownloadUrl download(ProjectShareLinkEntity link, Long photoId) {
        requireDownloadAllowed(link);
        PhotoEntity photo = requireSharedPhoto(link, photoId);
        ObjectStorageService.SignedUrl signed = storage.presignGet(
                photo.getObjectKey(), photo.getStoredFileName(), storageProperties.downloadUrlTtl());
        return new PhotoService.DownloadUrl(signed.url().toString(), signed.expiresAt(),
                photo.getStoredFileName());
    }

    @Transactional
    public ExportJobEntity batchDownload(ProjectShareLinkEntity link, List<Long> photoIds) {
        requireDownloadAllowed(link);
        if (photoIds == null || photoIds.isEmpty() || photoIds.size() > 200) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "批量下载需选择 1 至 200 张图片");
        }
        List<Long> distinct = photoIds.stream().distinct().toList();
        // 批量确认全部照片仍在这条链接的可见集合里（1 次 photo + 1 次 photo_project + 可选 1 次范围表），
        // 避免最多 200 张图触发 600 次串行 SELECT，同时严守可见范围。
        requireAllSharedPhotos(link, distinct);
        return exportService.createShareZip(distinct, link.getCreatedBy(), link.getId());
    }

    private void insertShareLinkPhotos(Long linkId, List<Long> photoIds) {
        if (photoIds == null || photoIds.isEmpty()) return;
        int chunkSize = 200;
        for (int start = 0; start < photoIds.size(); start += chunkSize) {
            List<Long> chunk = photoIds.subList(start, Math.min(photoIds.size(), start + chunkSize));
            StringBuilder sql = new StringBuilder("INSERT INTO project_share_link_photo (link_id, photo_id) VALUES ");
            for (int i = 0; i < chunk.size(); i++) {
                if (i > 0) sql.append(", ");
                sql.append("(:linkId, :p").append(i).append(')');
            }
            var spec = jdbc.sql(sql.toString()).param("linkId", linkId);
            for (int i = 0; i < chunk.size(); i++) {
                spec = spec.param("p" + i, chunk.get(i));
            }
            spec.update();
        }
    }

    private void requireAllSharedPhotos(ProjectShareLinkEntity link, List<Long> distinctIds) {
        List<PhotoEntity> found = photoMapper.selectByIds(distinctIds);
        if (found.size() != distinctIds.size()
                || found.stream().anyMatch(photo -> photo.getStatus() != PhotoStatus.AVAILABLE)) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在或已不可用");
        }
        long inAlbumCount = jdbc.sql("""
                        SELECT COUNT(*) FROM photo_project
                        WHERE project_id = :projectId AND photo_id IN (:photoIds)
                        """)
                .param("projectId", link.getProjectId())
                .param("photoIds", distinctIds)
                .query(Long.class).single();
        if (inAlbumCount != distinctIds.size()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不属于这条分享链接的项目");
        }
        Long scope = scopeOf(link);
        if (scope != null) {
            long scopedCount = jdbc.sql("""
                            SELECT COUNT(*) FROM project_share_link_photo
                            WHERE link_id = :linkId AND photo_id IN (:photoIds)
                            """)
                    .param("linkId", scope)
                    .param("photoIds", distinctIds)
                    .query(Long.class).single();
            if (scopedCount != distinctIds.size()) {
                throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不属于这条分享链接的项目");
            }
        }
    }

    public ExportService.JobView batchDownloadStatus(ProjectShareLinkEntity link, String jobId) {
        requireDownloadAllowed(link);
        return exportService.viewForShare(jobId, link.getId());
    }

    @Transactional
    public SharePhotoAdoption adopt(ProjectShareLinkEntity link, Long photoId) {
        requireAdoptionAllowed(link);
        PhotoEntity photo = requireSharedPhoto(link, photoId);
        adoptionService.adoptOnBehalf(link.getProjectId(), List.of(photo.getId()),
                shareRemark(link), link.getCreatedBy());
        return new SharePhotoAdoption(photo.getId(), true);
    }

    @Transactional
    public SharePhotoAdoption cancelAdoption(ProjectShareLinkEntity link, Long photoId) {
        requireAdoptionAllowed(link);
        PhotoEntity photo = requireSharedPhoto(link, photoId);
        AdoptionEntity adoption = adoptionMapper.selectOne(Wrappers.<AdoptionEntity>lambdaQuery()
                .eq(AdoptionEntity::getProjectId, link.getProjectId())
                .eq(AdoptionEntity::getPhotoId, photo.getId())
                .last("LIMIT 1"));
        if (adoption == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "这张图片还没有被标记被引");
        }
        adoptionService.cancel(link.getProjectId(), adoption.getId());
        return new SharePhotoAdoption(photo.getId(), false);
    }

    private String shareRemark(ProjectShareLinkEntity link) {
        // 记进 adoption.remark，让站内看到这条被引是谁通过哪条链接标的。
        return StringUtils.hasText(link.getName())
                ? "分享链接「" + link.getName() + "」标记" : "分享链接标记";
    }

    private void requireDownloadAllowed(ProjectShareLinkEntity link) {
        requireBrowseLink(link);
        if (!Boolean.TRUE.equals(link.getAllowDownload())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "这条分享链接没有开放下载");
        }
    }

    private void requireAdoptionAllowed(ProjectShareLinkEntity link) {
        requireBrowseLink(link);
        if (!Boolean.TRUE.equals(link.getAllowAdoption())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "这条分享链接没有开放标记被引");
        }
    }

    /** 图片必须仍在这条链接所属项目的相册里且可用，否则一律当成不存在。 */
    private PhotoEntity requireSharedPhoto(ProjectShareLinkEntity link, Long photoId) {
        PhotoEntity photo = photoId == null ? null : photoMapper.selectById(photoId);
        if (photo == null || photo.getStatus() != PhotoStatus.AVAILABLE) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不存在或已不可用");
        }
        long membership = jdbc.sql(
                        "SELECT COUNT(*) FROM photo_project WHERE photo_id=:photoId AND project_id=:projectId")
                .param("photoId", photo.getId()).param("projectId", link.getProjectId())
                .query(Long.class).single();
        if (membership == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不属于这条分享链接的项目");
        }
        // 下载、打包和标记被引都经过这里，限定范围在这一处收口就覆盖了全部写路径。
        Long scope = scopeOf(link);
        if (scope != null && jdbc.sql(
                        "SELECT COUNT(*) FROM project_share_link_photo WHERE link_id=:linkId AND photo_id=:photoId")
                .param("linkId", scope).param("photoId", photo.getId())
                .query(Long.class).single() == 0) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "图片不属于这条分享链接的项目");
        }
        return photo;
    }

    private Set<Long> adoptedPhotoIds(Long projectId, List<Long> photoIds) {
        if (photoIds.isEmpty()) return Set.of();
        return Set.copyOf(adoptionMapper.selectList(Wrappers.<AdoptionEntity>lambdaQuery()
                        .eq(AdoptionEntity::getProjectId, projectId)
                        .in(AdoptionEntity::getPhotoId, photoIds))
                .stream().map(AdoptionEntity::getPhotoId).toList());
    }

    /**
     * 已撤销、已过期和不存在的链接一律回 404：站外的人不该从错误码里读出
     * "这个 token 曾经存在过"。
     */
    private ProjectShareLinkEntity requireUsable(String token) {
        return requireUsable(token, false);
    }

    private ProjectShareLinkEntity requireUsable(String token, boolean forUpdate) {
        ProjectShareLinkEntity link = StringUtils.hasText(token)
                ? mapper.selectOne(Wrappers.<ProjectShareLinkEntity>lambdaQuery()
                        .eq(ProjectShareLinkEntity::getToken, token).last(forUpdate ? "FOR UPDATE" : "LIMIT 1"))
                : null;
        if (link == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "分享链接不存在或已被撤销");
        }
        if (link.getExpiresAt() != null && !link.getExpiresAt().isAfter(LocalDateTime.now(clock))) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "分享链接不存在或已被撤销");
        }
        return link;
    }

    /**
     * 会话失效用 403 而不是语义更贴切的 401，与文档中心同一个理由：401 会撞上
     * 前端 {@code api.ts} 的令牌刷新拦截器，给匿名访客白白发一次注定失败的
     * {@code /auth/refresh}，还会广播一次"会话过期"。
     */
    private BusinessException sessionExpired() {
        return new BusinessException(ErrorCode.FORBIDDEN, "分享访问已过期，请重新输入密码");
    }

    /** 存量行（V48 之前建的链接）没有 {@code purpose}，一律按浏览链接看待。 */
    ShareLinkPurpose purposeOf(ProjectShareLinkEntity link) {
        return link.getPurpose() == null ? ShareLinkPurpose.BROWSE : link.getPurpose();
    }

    /**
     * 浏览侧的每个入口都要过这一关。上传链接换来的会话拿不到相册、下载地址和被引接口——
     * 光靠"两个开关是 false"挡不住 {@link #photos}，那条路上根本没有开关可判。
     */
    private void requireBrowseLink(ProjectShareLinkEntity link) {
        if (purposeOf(link) != ShareLinkPurpose.BROWSE) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "这是一条上传链接，不能用来浏览项目相册");
        }
    }

    ProjectShareLinkEntity requireUploadLink(ProjectShareLinkEntity link) {
        if (purposeOf(link) != ShareLinkPurpose.UPLOAD) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "这条分享链接没有开放上传");
        }
        return link;
    }

    /**
     * 能发上传链接的项目：进行中的选题，创作选题和活动选题都可以。
     *
     * <p>最初只对活动选题开放，理由是创作选题的图片要挂在具体需求下、要有接单人和校区，
     * 站外的人给不出来。但站内本来就有一条不挂需求的路——持有 {@code PROJECT_ADOPT} 的人
     * 直接把图片传进选题相册（{@code PhotoService.requireProjectUploadAccess}），两类选题
     * 都能用。上传链接走的正是这条路：图片只进 {@code photo_project}，不挂需求、校区留空，
     * 不替任何人接单，也不碰需求的状态。所以它对创作选题同样说得通，区别只在后续——
     * 活动选题由选片人逐张打标签（§2.23），创作选题由选题负责人在相册里处理。</p>
     *
     * <p>限进行中与站内那条路同一条规则：选题结束后不再收图。</p>
     */
    private void requireUploadableProject(ProjectEntity project) {
        if (project.getStatus() != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "只有进行中的选题可以生成上传链接");
        }
    }

    /** 选题还收不收图。链接本身没过期不代表选题还开着，所以每次上传都要现判。 */
    boolean canAcceptUploads(ProjectEntity project) {
        return project.getStatus() == ProjectStatus.ACTIVE;
    }

    /**
     * 选题还收不收通过链接申报的工时。
     *
     * <p>与站内填报同一条线（{@code WorklogService.requireProjectOpen}）：选题完成或取消之后
     * 不再计发工时。这里只是把它提前告诉访客页，真正的判定仍在申报那一刻由工时服务做。</p>
     */
    boolean canAcceptWorklogs(ProjectEntity project) {
        return project.getStatus() != ProjectStatus.COMPLETED
                && project.getStatus() != ProjectStatus.CANCELLED;
    }

    /**
     * 上传者自报的姓名和学号。
     *
     * <p>学号复用招募那边的规范化规则（{@link RecruitmentStudentId}）而不是另写一套：
     * 两处面对的是同一件事——站外的人手敲的学号，可能带全角数字、空格和大小写差异。
     * 姓名只做长度和空白校验，中文姓名没有可靠的形状可判。</p>
     */
    private GuestIdentity validatedIdentity(GuestIdentity identity, ProjectShareLinkEntity link) {
        // 公共照片：选题仅收公共照片时不论填了什么都是它；访客自己勾选时也一样。
        // 姓名学号都不要——它不属于任何人，后面也不能申报工时。
        if ((identity != null && Boolean.TRUE.equals(identity.publicPhoto()))
                || projectService.acceptsOnlyPublicPhotos(link.getProjectId())) {
            return PUBLIC_IDENTITY;
        }
        String name = identity == null || identity.name() == null ? "" : identity.name().trim();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > MAX_UPLOADER_NAME_LENGTH) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "请填写上传者姓名（" + MAX_UPLOADER_NAME_LENGTH + " 字以内）");
        }
        if (PublicPhoto.isPublic(name)) {
            // 保留的拍摄者姓名：带着学号报成「公共照片」就能给公共照片申报工时。
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "「" + PublicPhoto.PHOTOGRAPHER_NAME + "」不能作为姓名，要传公共照片请直接勾选");
        }
        return new GuestIdentity(name,
                RecruitmentStudentId.normalize(identity.studentId()).value());
    }

    private ShareLinkView view(ProjectShareLinkEntity link) {
        boolean expired = link.getExpiresAt() != null
                && !link.getExpiresAt().isAfter(LocalDateTime.now(clock));
        Long scope = scopeOf(link);
        // 范围里此刻访客还看得到的张数（移出相册、删除、处理中的不算），与访客页一致。
        long selectedPhotoCount = scope == null ? 0 : jdbc.sql("""
                        SELECT COUNT(*) FROM project_share_link_photo s
                        JOIN photo_project pp ON pp.photo_id = s.photo_id AND pp.project_id = :projectId
                        JOIN photo p ON p.id = s.photo_id
                        WHERE s.link_id = :linkId AND p.deleted = 0 AND p.status = 'AVAILABLE'
                        """)
                .param("projectId", link.getProjectId()).param("linkId", scope)
                .query(Long.class).single();
        return new ShareLinkView(link.getId(), link.getToken(), link.getProjectId(), link.getName(),
                purposeOf(link),
                Boolean.TRUE.equals(link.getAllowDownload()), Boolean.TRUE.equals(link.getAllowAdoption()),
                scope != null, selectedPhotoCount,
                link.getExpiresAt(), expired, link.getViewCount() == null ? 0 : link.getViewCount(),
                link.getLastViewedAt(), link.getUploadCount() == null ? 0 : link.getUploadCount(),
                link.getCreatedBy(), link.getCreatedAt(), link.getVersion());
    }

    private String validatedPassword(String password) {
        String trimmed = password.trim();
        if (trimmed.length() < MIN_PASSWORD_LENGTH || trimmed.length() > MAX_PASSWORD_LENGTH) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "分享密码长度需在 " + MIN_PASSWORD_LENGTH + " 到 " + MAX_PASSWORD_LENGTH + " 位之间");
        }
        return trimmed;
    }

    private LocalDateTime validatedExpiry(LocalDateTime expiresAt) {
        if (expiresAt == null) return null;
        if (!expiresAt.isAfter(LocalDateTime.now(clock))) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "失效时间必须晚于当前时间");
        }
        return expiresAt;
    }

    private static String generatePassword() {
        char[] value = new char[GENERATED_PASSWORD_LENGTH];
        for (int index = 0; index < value.length; index++) {
            value[index] = PASSWORD_ALPHABET[SECURE_RANDOM.nextInt(PASSWORD_ALPHABET.length)];
        }
        return new String(value);
    }

    private static String newSessionToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    /** @param photoIds 只开放这几张；null 或空表示整个相册。仅浏览链接可用。 */
    public record CreateCommand(ShareLinkPurpose purpose, String name, String password,
                                boolean allowDownload, boolean allowAdoption,
                                LocalDateTime expiresAt, List<Long> photoIds) {
        public CreateCommand(ShareLinkPurpose purpose, String name, String password,
                             boolean allowDownload, boolean allowAdoption, LocalDateTime expiresAt) {
            this(purpose, name, password, allowDownload, allowAdoption, expiresAt, null);
        }
    }

    public record UpdateCommand(String name, boolean allowDownload, boolean allowAdoption,
                                LocalDateTime expiresAt, int version) {}

    /**
     * @param selectedPhotosOnly 只开放建链接时指定的那几张
     * @param selectedPhotoCount 范围里访客此刻看得到的张数；整个相册的链接恒为 0
     */
    public record ShareLinkView(Long id, String token, Long projectId, String name,
                                ShareLinkPurpose purpose, boolean allowDownload, boolean allowAdoption,
                                boolean selectedPhotosOnly, long selectedPhotoCount,
                                LocalDateTime expiresAt, boolean expired, long viewCount,
                                LocalDateTime lastViewedAt, long uploadCount, Long createdBy,
                                LocalDateTime createdAt, Integer version) {}

    /** 明文密码只在创建和重置时出现一次，之后系统里只剩哈希。 */
    public record CreatedShareLink(ShareLinkView link, String password) {}

    public record ResetPassword(ShareLinkView link, String password) {}

    /** @param publicPhotosOnly 上传链接所在选题仅接收公共照片：密码页不用再报姓名学号 */
    public record LinkGreeting(boolean requiresPassword, ShareLinkPurpose purpose, boolean publicPhotosOnly) {}

    public record GuestSession(String sessionToken, LocalDateTime expiresAt, GuestAccess access) {}

    public record GuestAccess(String projectTitle, ProjectStatus projectStatus, String linkName,
                              ShareLinkPurpose purpose, boolean allowDownload, boolean allowAdoption,
                              boolean allowUpload, boolean allowWorklog, String uploaderName,
                              String uploaderStudentId, List<String> presetTags,
                              List<String> existingTags,
                              LocalDateTime expiresAt,
                              boolean uploaderPublic,
                              boolean publicPhotosOnly) {}

    /** 一次访客请求解析出来的上下文：当前这一刻的链接行，加上发起请求的那个会话。 */
    public record GuestContext(ProjectShareLinkEntity link, ProjectShareSessionEntity session) {}

    /**
     * 上传链接的访客进门时自报的身份，作为照片上的拍摄者快照。
     *
     * @param publicPhoto 传的是公共照片：不报姓名学号，拍摄者记成「公共照片」
     */
    public record GuestIdentity(String name, String studentId, Boolean publicPhoto) {
        public GuestIdentity(String name, String studentId) {
            this(name, studentId, false);
        }
    }

    /** 公共照片在会话上的身份快照：学号是空串（照片上的学号列 NOT NULL）。 */
    static final GuestIdentity PUBLIC_IDENTITY = new GuestIdentity(
            PublicPhoto.PHOTOGRAPHER_NAME, PublicPhoto.PHOTOGRAPHER_STUDENT_ID, true);

    /**
     * @param tags 图片上的标签。访客页把它们画在卡片上、点一下就按它筛选，与选题详情页一致；
     *             标签名本来就出现在筛选候选和关键字搜索里，多给这一列不多泄露什么。
     * @param imageUrl 成品图的内联签名地址（选图台看大图用）；链接没开下载时为 null。
     */
    public record SharePhotoView(Long id, String title, String description, String photographerName,
                                 LocalDateTime takenAt, Integer width, Integer height, Long size,
                                 String storedFileName, String thumbnailUrl, String imageUrl,
                                 boolean adopted, List<String> tags) {}

    public record SharePhotoAdoption(Long photoId, boolean adopted) {}

    /** 被引筛选：本项目里有没有这张图的采用记录。{@code null} 表示不限。 */
    public enum AdoptionFilter { ADOPTED, NOT_ADOPTED }

    /** 访客图片列表的筛选条件，字段含义见 {@link #photos(ProjectShareLinkEntity, int, int, PhotoFilter)}。 */
    public record PhotoFilter(String keyword, List<String> tags, LocalDate takenFrom, LocalDate takenTo,
                              List<String> photographers, AdoptionFilter adoption) {
        public static final PhotoFilter NONE = new PhotoFilter(null, List.of(), null, null, List.of(), null);
    }

    public record FilterOptions(List<String> tags, List<String> photographers) {}
}
