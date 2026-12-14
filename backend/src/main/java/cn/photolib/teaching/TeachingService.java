package cn.photolib.teaching;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.util.PublicId;
import cn.photolib.notification.NotificationService;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.storage.StorageProperties;
import cn.photolib.teaching.mapper.TeachingMaterialMapper;
import cn.photolib.teaching.model.TeachingMaterialEntity;
import cn.photolib.teaching.model.TeachingMaterialFormat;
import cn.photolib.uploadlimit.UploadLimit;
import cn.photolib.uploadlimit.UploadLimitService;
import cn.photolib.user.UserLookupCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * 教学资料。两条访问路径的规则分开：
 *
 * <ul>
 *   <li><b>读取/下载</b>由控制器上的 {@code PHOTO_VIEW} 把门：凡是图库成员都能看、能下。</li>
 *   <li><b>上传/替换/编辑/删除</b>由控制器上的 {@code TEACHING_MANAGE} 把门：默认只有管理员和部长。</li>
 * </ul>
 *
 * <p>支持 PDF / Word(.docx) / PPT(.pptx)：上传时按文件字节嗅探格式（见
 * {@link TeachingFileUpload}），一份资料只含一个文件、格式在创建时固定，换文件必须同格式。
 * PDF 可在线预览，Word/PPT 仅下载。</p>
 *
 * <p>上传即发布：没有草稿态，新建完成立刻对图库成员可见，并给所有 {@code PHOTO_VIEW} 账户
 * 发一条站内通知（见 {@link #notifyPublished}）。</p>
 */
@Service
public class TeachingService {
    static final int MAX_TITLE_CHARS = 200;
    static final int MAX_DESCRIPTION_CHARS = 1000;
    static final int MAX_CATEGORY_CHARS = 100;
    /** 人手维护的资料库上限，理由同 {@code DocService.MAX_NODES}：列表在内存里过滤，规模要可控。 */
    static final int MAX_MATERIALS = 1_000;
    /** 预览地址前缀，必须和 {@code TeachingReaderController} 的映射一致。 */
    public static final String FILE_URL_PREFIX = "/api/v1/teaching/materials/";
    public static final String FILE_URL_SUFFIX = "/file";
    public static final String DOWNLOAD_URL_SUFFIX = "/download";
    static final String EVENT_PUBLISHED = "TEACHING_PUBLISHED";
    private static final String CATALOG_KEY = "all";
    /**
     * 「图库成员」的定义：启用、未删除，且权限组带 {@code PHOTO_VIEW}。
     * 作者选择、发布通知、作者校验三处都从这一份里取，避免三份 SQL 慢慢走样。
     */
    private static final String GALLERY_MEMBERS_FROM = """
            FROM app_user u
            JOIN permission_group pg
              ON pg.id = COALESCE(u.permission_group_id,
                  (SELECT legacy_pg.id FROM permission_group legacy_pg
                   WHERE legacy_pg.code = u.role))
            JOIN permission_group_permission p
              ON p.group_id = pg.id AND p.permission_code = 'PHOTO_VIEW'
            WHERE u.enabled = TRUE AND u.deleted = FALSE AND pg.deleted = FALSE
            """;

    private final TeachingMaterialMapper mapper;
    private final ObjectStorageService storage;
    private final NotificationService notifications;
    private final JdbcClient jdbc;
    private final StorageProperties storageProperties;
    private final UploadLimitService uploadLimits;
    private final TransactionalCache<String, CatalogSnapshot> catalogCache;
    private final UserLookupCache userLookupCache;

    @Autowired
    public TeachingService(TeachingMaterialMapper mapper, ObjectStorageService storage,
                           NotificationService notifications, JdbcClient jdbc,
                           StorageProperties storageProperties, UploadLimitService uploadLimits,
                           AppCacheRegistry cacheRegistry, UserLookupCache userLookupCache) {
        this.mapper = mapper;
        this.storage = storage;
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.storageProperties = storageProperties;
        this.uploadLimits = uploadLimits;
        this.catalogCache = cacheRegistry.create("teaching-materials", 4,
                cacheRegistry.properties().teachingTtl(), false);
        this.userLookupCache = userLookupCache;
    }

    // ------------------------------------------------------------------
    // 读取（图库成员）
    // ------------------------------------------------------------------

    /** 列表按上传时间倒序；分类与标题/简介关键字在内存里过滤（资料量用手维护的规模）。 */
    public List<Material> list(String category, String query) {
        String cleanCategory = category == null ? "" : category.trim();
        String cleanQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        return catalog().all().stream()
                .filter(material -> cleanCategory.isEmpty()
                        || cleanCategory.equals(material.getCategory()))
                .filter(material -> cleanQuery.isEmpty()
                        || contains(material.getTitle(), cleanQuery)
                        || contains(material.getDescription(), cleanQuery))
                .map(this::toMaterial)
                .toList();
    }

    public Material get(String publicId) {
        return toMaterial(requireReadable(publicId));
    }

    public List<String> categories() {
        return catalog().categories();
    }

    /** 作者下拉的候选：全体图库成员。 */
    public List<AuthorOption> authorOptions() {
        return userLookupCache.get("teachingAuthorOptions", () ->
                jdbc.sql("SELECT DISTINCT u.id, u.display_name " + GALLERY_MEMBERS_FROM
                                + " ORDER BY u.display_name ASC")
                        .query((resultSet, rowNum) -> new AuthorOption(
                                resultSet.getLong("id"), resultSet.getString("display_name")))
                        .list());
    }

    /** 预览与下载共用的定位：既要存在，也要真的有文件。 */
    public TeachingMaterialEntity requireReadable(String publicId) {
        TeachingMaterialEntity material = publicId == null ? null
                : catalog().byPublicId().get(publicId.trim());
        if (material == null || !StringUtils.hasText(material.getObjectKey())) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "教学资料不存在");
        }
        return material;
    }

    public InputStream open(TeachingMaterialEntity material) {
        return storage.open(material.getObjectKey());
    }

    /**
     * 下载：确认对象确实在存储里之后计数 +1，再签一个短时的下载地址，由浏览器直接去存储取，
     * 不经后端转发。预览读同一个对象，不走这里，所以不计数。
     */
    @Transactional
    public Download download(String publicId) {
        TeachingMaterialEntity material = requireReadable(publicId);
        if (storage.find(material.getObjectKey()).isEmpty()) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "教学资料的文件不存在");
        }
        mapper.incrementDownloadCount(material.getId());
        catalogCache.invalidateAll();
        String fileName = material.getTitle() + "." + material.getFormat().extension();
        ObjectStorageService.SignedUrl signed = storage.presignGet(
                material.getObjectKey(), fileName, storageProperties.downloadUrlTtl());
        return new Download(signed.url().toString(), signed.expiresAt(), fileName);
    }

    // ------------------------------------------------------------------
    // 管理（TEACHING_MANAGE）
    // ------------------------------------------------------------------

    @Transactional
    public Material create(String title, String description, String category, Long authorId,
                           MultipartFile file, AuthenticatedUser user) throws IOException {
        TeachingMaterialFormat format = TeachingFileUpload.detectAndValidate(file, fileLimits());
        if (mapper.countAll() >= MAX_MATERIALS) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "教学资料数量已达上限（" + MAX_MATERIALS + "），请先清理不再需要的资料");
        }
        String cleanTitle = normalizeTitle(title);
        requireUniqueTitle(cleanTitle, null);
        TeachingMaterialEntity material = new TeachingMaterialEntity();
        material.setPublicId(PublicId.next());
        material.setTitle(cleanTitle);
        material.setDescription(normalizeDescription(description));
        material.setCategory(normalizeCategory(category));
        material.setAuthorId(requireGalleryMemberAuthor(authorId));
        material.setFormat(format);
        material.setObjectKey(objectKey(material.getPublicId(), format));
        material.setContentSize(file.getSize());
        material.setDownloadCount(0L);
        material.setCreatedBy(user.id());
        material.setUpdatedBy(user.id());
        mapper.insert(material);
        storeFile(material.getObjectKey(), file, format);
        catalogCache.invalidateAll();
        notifyPublished(material);
        return getFresh(material.getPublicId());
    }

    @Transactional
    public Material updateMetadata(long id, String title, String description, String category,
                                   Long authorId, int version, AuthenticatedUser user) {
        TeachingMaterialEntity material = requireMaterial(id);
        String cleanTitle = normalizeTitle(title);
        requireUniqueTitle(cleanTitle, id);
        // 只校验新选的作者：原作者后来被禁用或移出图库，不该挡住改错别字这类编辑。
        Long cleanAuthorId = Objects.equals(authorId, material.getAuthorId())
                ? authorId : requireGalleryMemberAuthor(authorId);
        requireUpdated(mapper.updateMetadata(id, cleanTitle, normalizeDescription(description),
                normalizeCategory(category), cleanAuthorId, user.id(),
                version, LocalDateTime.now()));
        catalogCache.invalidateAll();
        return getFresh(material.getPublicId());
    }

    @Transactional
    public Material replaceFile(long id, MultipartFile file, int version, AuthenticatedUser user)
            throws IOException {
        TeachingMaterialEntity material = requireMaterial(id);
        TeachingMaterialFormat format = material.getFormat() == null
                ? TeachingMaterialFormat.PDF : material.getFormat();
        TeachingMaterialFormat detected = TeachingFileUpload.detectAndValidate(file, fileLimits());
        if (detected != format) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "只能替换为相同格式的文件（当前是 " + format.extension() + "）");
        }
        String objectKey = objectKey(material.getPublicId(), format);
        requireUpdated(mapper.updateFile(id, objectKey, file.getSize(),
                format.name(), user.id(), version, LocalDateTime.now()));
        storeFile(objectKey, file, format);
        catalogCache.invalidateAll();
        return getFresh(material.getPublicId());
    }

    @Transactional
    public void delete(long id, int version, AuthenticatedUser user) {
        requireMaterial(id);
        requireUpdated(mapper.softDelete(id, version, LocalDateTime.now()));
        catalogCache.invalidateAll();
    }

    /** 重命名分类：把这一类资料批量改到新名字。返回受影响的资料数。 */
    @Transactional
    public int renameCategory(String from, String to) {
        String cleanFrom = normalizeCategory(from);
        String cleanTo = normalizeCategory(to);
        if (cleanFrom.equals(cleanTo)) return 0;
        int updated = mapper.renameCategory(cleanFrom, cleanTo, LocalDateTime.now());
        if (updated > 0) {
            catalogCache.invalidateAll();
        }
        return updated;
    }

    private CatalogSnapshot catalog() {
        return catalogCache.get(CATALOG_KEY, ignored -> {
            List<TeachingMaterialEntity> all = List.copyOf(mapper.findAll());
            Map<String, TeachingMaterialEntity> byPublicId = new HashMap<>(all.size() * 2);
            TreeSet<String> categorySet = new TreeSet<>();
            for (TeachingMaterialEntity item : all) {
                if (item.getPublicId() != null) byPublicId.put(item.getPublicId(), item);
                if (StringUtils.hasText(item.getCategory())) categorySet.add(item.getCategory());
            }
            return new CatalogSnapshot(all, Collections.unmodifiableMap(byPublicId), List.copyOf(categorySet));
        });
    }

    private Material getFresh(String publicId) {
        TeachingMaterialEntity material = publicId == null ? null : mapper.findByPublicId(publicId.trim());
        if (material == null || !StringUtils.hasText(material.getObjectKey())) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "教学资料不存在");
        }
        return toMaterial(material);
    }

    private record CatalogSnapshot(List<TeachingMaterialEntity> all,
                                   Map<String, TeachingMaterialEntity> byPublicId,
                                   List<String> categories) {
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private TeachingMaterialEntity requireMaterial(long id) {
        TeachingMaterialEntity material = mapper.selectById(id);
        if (material == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "教学资料不存在");
        }
        return material;
    }

    /**
     * 作者必须是一位图库成员（持有 {@code PHOTO_VIEW} 的启用账户）。可选：不填就留空。
     */
    private Long requireGalleryMemberAuthor(Long authorId) {
        if (authorId == null) return null;
        Long found = jdbc.sql("SELECT u.id " + GALLERY_MEMBERS_FROM + " AND u.id = :id")
                .param("id", authorId).query(Long.class).optional().orElse(null);
        if (found == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "作者必须是图库成员");
        }
        return found;
    }

    /** 新建即发布：给所有图库成员发一条站内通知。只发站内信，不走企业微信/邮件。 */
    private void notifyPublished(TeachingMaterialEntity material) {
        String subject = "新的教学资料：" + material.getTitle();
        String body = NotificationService.paragraphs(material.getTitle(), material.getCategory());
        notifications.notifyInApp(galleryMemberIds(), EVENT_PUBLISHED, subject, body);
    }

    private List<Long> galleryMemberIds() {
        return jdbc.sql("SELECT DISTINCT u.id " + GALLERY_MEMBERS_FROM)
                .query(Long.class).list();
    }

    private void requireUniqueTitle(String title, Long excludeId) {
        if (mapper.countByTitle(title, excludeId) > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "已经有同名的教学资料");
        }
    }

    private void requireUpdated(int updated) {
        if (updated != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT,
                    "教学资料已被其他操作修改，请刷新后重试");
        }
    }

    private String normalizeTitle(String title) {
        String cleaned = title == null ? "" : title.trim().replaceAll("\\s+", " ");
        if (cleaned.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "标题不能为空");
        }
        if (cleaned.length() > MAX_TITLE_CHARS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "标题不能超过 " + MAX_TITLE_CHARS + " 个字符");
        }
        return cleaned;
    }

    private String normalizeDescription(String description) {
        if (description == null || description.isBlank()) return null;
        String cleaned = description.trim();
        if (cleaned.length() > MAX_DESCRIPTION_CHARS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "简介不能超过 " + MAX_DESCRIPTION_CHARS + " 个字符");
        }
        return cleaned;
    }

    private String normalizeCategory(String category) {
        String cleaned = category == null ? "" : category.trim().replaceAll("\\s+", " ");
        if (cleaned.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "分类不能为空");
        }
        if (cleaned.length() > MAX_CATEGORY_CHARS) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "分类不能超过 " + MAX_CATEGORY_CHARS + " 个字符");
        }
        return cleaned;
    }

    private boolean contains(String value, String lowercaseNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowercaseNeedle);
    }

    private String objectKey(String publicId, TeachingMaterialFormat format) {
        return "teaching/" + publicId + "/document." + format.extension();
    }

    private void storeFile(String objectKey, MultipartFile file, TeachingMaterialFormat format)
            throws IOException {
        try (InputStream input = file.getInputStream()) {
            storage.put(objectKey, input, file.getSize(), format.contentType());
        }
    }

    private Material toMaterial(TeachingMaterialEntity material) {
        TeachingMaterialFormat format = material.getFormat() == null
                ? TeachingMaterialFormat.PDF : material.getFormat();
        return new Material(
                material.getId(),
                material.getPublicId(),
                material.getTitle(),
                material.getDescription(),
                material.getCategory(),
                material.getAuthorId(),
                material.getAuthorDisplayName(),
                material.getUploaderDisplayName(),
                format.name(),
                material.getContentSize() == null ? 0L : material.getContentSize(),
                material.getDownloadCount() == null ? 0L : material.getDownloadCount(),
                material.getCreatedAt(),
                material.getUpdatedAt(),
                material.getVersion() == null ? 1 : material.getVersion(),
                FILE_URL_PREFIX + material.getPublicId() + FILE_URL_SUFFIX,
                FILE_URL_PREFIX + material.getPublicId() + DOWNLOAD_URL_SUFFIX);
    }

    /** 列表与详情共用的视图。fileUrl 供预览，downloadUrl 供计数下载。 */
    public record Material(long id, String publicId, String title, String description,
                           String category, Long authorId, String authorName, String uploaderName,
                           String format,
                           long size, long downloadCount, LocalDateTime createdAt,
                           LocalDateTime updatedAt, int version, String fileUrl,
                           String downloadUrl) {
    }

    /** 作者下拉的一个候选项。 */
    public record AuthorOption(long id, String displayName) {
    }

    /** 一次下载的签名地址。 */
    public record Download(String downloadUrl, Instant expiresAt, String fileName) {
    }

    private TeachingFileUpload.Limits fileLimits() {
        return new TeachingFileUpload.Limits(
                uploadLimits.value(UploadLimit.TEACHING_PDF_MAX_BYTES),
                uploadLimits.value(UploadLimit.TEACHING_WORD_MAX_BYTES),
                uploadLimits.value(UploadLimit.TEACHING_PPT_MAX_BYTES));
    }
}
