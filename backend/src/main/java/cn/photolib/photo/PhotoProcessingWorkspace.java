package cn.photolib.photo;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Comparator;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Component
public class PhotoProcessingWorkspace {
    // UUID.randomUUID() 只产生小写 v4 UUID，扩展名由 ImageUploadPolicy.extension 生成。
    private static final Pattern BATCH_IMAGE = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\.(jpg|png|gif|raw)");
    private final Path root;
    private final Path batchesRoot;
    private final Path tasksRoot;

    public PhotoProcessingWorkspace(PhotoProcessingProperties properties) {
        this.root = properties.temporaryRoot();
        this.batchesRoot = root.resolve("batches");
        this.tasksRoot = root.resolve("tasks");
        try {
            Files.createDirectories(batchesRoot);
            Files.createDirectories(tasksRoot);
        } catch (IOException exception) {
            throw new IllegalStateException("无法初始化图片处理临时目录: " + root, exception);
        }
    }

    public Path createBatchFile(String batchId, String extension) throws IOException {
        Path directory = batchDirectory(batchId);
        if (!Files.isDirectory(batchesRoot, NOFOLLOW_LINKS)) {
            throw new IOException("批次临时目录不存在或已被替换");
        }
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw new IOException("批次临时目录不允许链接到其他位置");
        }
        return requireManaged(directory.resolve(UUID.randomUUID() + normalizeExtension(extension)));
    }

    private Path batchDirectory(String batchId) {
        if (batchId == null || !batchId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("批次 ID 不能用于本地临时路径");
        }
        return requireManaged(batchesRoot.resolve(batchId));
    }

    /**
     * 仅在串行解包器重试同一批次之前调用。强杀留下的文件还没有条目可供常规清理任务查询。
     * 仅对已打开目录的直接子文件操作，不递归，也不在缺少安全目录句柄时回退为按路径删除。
     */
    public int purgeInterruptedBatchFiles(String batchId, BooleanSupplier unreferenced) throws IOException {
        Path directory = batchDirectory(batchId);
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || !Files.isDirectory(batchesRoot, NOFOLLOW_LINKS)
                || !root.toRealPath().equals(root)) return 0;
        Object rootKey = Files.readAttributes(root, BasicFileAttributes.class, NOFOLLOW_LINKS).fileKey();
        try (DirectoryStream<Path> opened = Files.newDirectoryStream(root)) {
            if (!(opened instanceof SecureDirectoryStream<Path> base) || rootKey == null
                    || !rootKey.equals(base.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey())) {
                return 0;
            }
            try (var batches = base.newDirectoryStream(batchesRoot.getFileName(), NOFOLLOW_LINKS);
                 var files = batches.newDirectoryStream(directory.getFileName(), NOFOLLOW_LINKS)) {
                int removed = 0;
                for (Path path : files) {
                    Path name = path.getFileName();
                    if (!BATCH_IMAGE.matcher(name.toString()).matches()) continue;
                    var attributes = files.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS);
                    if (attributes == null || !attributes.readAttributes().isRegularFile()) continue;
                    // 只在确有遗留文件时查一次跨批次引用，正常解包不扫描条目表。
                    if (removed == 0 && !unreferenced.getAsBoolean()) return 0;
                    files.deleteFile(name);
                    removed++;
                }
                return removed;
            }
        }
    }

    public Path createTaskDirectory(long photoId) throws IOException {
        Files.createDirectories(tasksRoot);
        return requireManaged(Files.createTempDirectory(tasksRoot, "photo-" + photoId + "-"));
    }

    public Path taskFile(Path taskDirectory, String fileName) {
        return requireManaged(taskDirectory.resolve(fileName));
    }

    public Path resolveStoredPath(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("图片本地临时路径为空");
        }
        return requireManaged(Path.of(value));
    }

    public void deleteBatchFile(Path file) {
        Path managed = requireManaged(file);
        try {
            Files.deleteIfExists(managed);
            Path batchDirectory = managed.getParent();
            if (batchDirectory != null && batchDirectory.getParent() != null
                    && batchDirectory.getParent().equals(batchesRoot)) {
                try {
                    Files.deleteIfExists(batchDirectory);
                } catch (DirectoryNotEmptyException ignored) {
                    // Other entries from this batch are still waiting or processing.
                }
            }
        } catch (IOException exception) {
            throw new IllegalStateException("清理批次临时文件失败: " + managed, exception);
        }
    }

    public void deleteRecursively(Path target) {
        Path managed = requireManaged(target);
        if (!Files.exists(managed)) return;
        try (Stream<Path> paths = Files.walk(managed)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("清理图片处理临时目录失败: " + managed, exception);
        }
    }

    /**
     * 清理 {@code tasks/} 下超过宽限期仍残留的孤儿处理目录（例如原生崩溃、OOM 或发版强杀时未能走完
     * {@code finally} 块遗留的目录）。正常在途任务会在几秒到几分钟内完成并自行删除，调用方只需传入
     * 足够宽的截止时间（如数小时前）即可避免误伤活跃任务。
     */
    public int purgeStaleTaskDirectories(Instant olderThan) {
        if (!Files.isDirectory(tasksRoot)) return 0;
        int removed = 0;
        try (Stream<Path> entries = Files.list(tasksRoot)) {
            for (Path entry : entries.toList()) {
                try {
                    Instant latest = latestModifiedTime(entry);
                    if (latest != null && latest.isBefore(olderThan)) {
                        deleteRecursively(entry);
                        removed++;
                    }
                } catch (RuntimeException | IOException ignored) {
                    // 单个目录正在被并发读写或无权限时跳过，下轮再收。
                }
            }
        } catch (IOException ignored) {
            return removed;
        }
        return removed;
    }

    private Instant latestModifiedTime(Path rootPath) throws IOException {
        if (!Files.exists(rootPath)) return null;
        Instant latest = Files.getLastModifiedTime(rootPath).toInstant();
        if (!Files.isDirectory(rootPath)) return latest;
        try (Stream<Path> paths = Files.walk(rootPath)) {
            for (Path path : paths.toList()) {
                try {
                    FileTime time = Files.getLastModifiedTime(path);
                    if (time.toInstant().isAfter(latest)) {
                        latest = time.toInstant();
                    }
                } catch (IOException ignored) {
                    // 文件可能已被并发删除，忽略即可。
                }
            }
        }
        return latest;
    }

    Path root() {
        return root;
    }

    private Path requireManaged(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || normalized.equals(root)) {
            throw new IllegalArgumentException("拒绝访问图片处理临时目录之外的路径");
        }
        return normalized;
    }

    private String normalizeExtension(String extension) {
        if (extension == null || !extension.matches("\\.[a-z0-9]{1,8}")) {
            throw new IllegalArgumentException("无效的图片临时文件扩展名");
        }
        return extension;
    }
}
