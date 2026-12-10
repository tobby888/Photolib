package cn.photolib.common.cleanup;

import cn.photolib.photo.PhotoProcessingWorkspace;
import jakarta.servlet.ServletContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 清理本地磁盘上的孤儿临时目录与文件，防止服务多次重启、OOM 或进程被强杀后持续堆积。
 *
 * <ul>
 *   <li>图片处理工作区 {@code photo-processing/tasks/*} 中超过 6 小时未更新的残留目录；</li>
 *   <li>系统临时目录（{@code java.io.tmpdir}）下超过 24 小时未更新的 PhotoLib 自身临时产物
 *       （{@code photolib-export-*}、{@code photolib-backup-*}、{@code photolib-perf-*}、
 *       {@code photolib-featured-*}、{@code photolib-still-*}）；</li>
 *   <li>系统临时目录下属于历史停机进程的 {@code tomcat.<port>.<id>} 残留目录：
 *       仅在已通过标准 {@link ServletContext#TEMPDIR} 精确识别当前活跃 Tomcat 根目录时执行，
 *       且严格跳过当前活跃目录与 24 小时内修改过的目录。</li>
 * </ul>
 */
@Slf4j
@Component
public class TemporaryFileCleanupJob {
    static final Duration TASK_DIR_MAX_AGE = Duration.ofHours(6);
    static final Duration TEMP_ENTRY_MAX_AGE = Duration.ofHours(24);

    private static final List<String> TEMP_PREFIXES = List.of(
            "photolib-export-",
            "photolib-backup-",
            "photolib-perf-",
            "photolib-featured-",
            "photolib-still-"
    );
    /** 旧版每次启动生成的随机原生库目录（新版已改用确定性缓存目录 photolib-image-cache-*）。 */
    private static final Pattern LEGACY_NATIVE_IMAGE_DIR_PATTERN = Pattern.compile("^photolib-image-\\d+$");
    private static final Pattern TOMCAT_DIR_PATTERN = Pattern.compile("^tomcat\\.\\d+\\.\\d+$");

    private final PhotoProcessingWorkspace workspace;
    private final Clock clock;
    private final ObjectProvider<ServletContext> servletContextProvider;

    @Value("${photolib.cleanup.temp-files-enabled:true}")
    private boolean enabled = true;

    public TemporaryFileCleanupJob(PhotoProcessingWorkspace workspace,
                                   Clock clock,
                                   ObjectProvider<ServletContext> servletContextProvider) {
        this.workspace = workspace;
        this.clock = clock;
        this.servletContextProvider = servletContextProvider;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void cleanOnStartup() {
        if (!enabled) return;
        runCleanup();
    }

    @Scheduled(fixedDelay = 21_600_000L, initialDelay = 300_000L)
    public void cleanPeriodically() {
        if (!enabled) return;
        runCleanup();
    }

    private void runCleanup() {
        Instant now = clock.instant();
        Path tmpRoot = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
        Path activeTomcat = resolveActiveTomcatDirectory(tmpRoot);
        CleanupResult result = clean(tmpRoot, activeTomcat, now);
        if (result.total() > 0) {
            log.info("本地临时目录清理完成: tasks={}, tempEntries={}, oldTomcatDirs={}",
                    result.taskDirs(), result.tempEntries(), result.tomcatDirs());
        }
    }

    CleanupResult clean(Path tmpRoot, Path activeTomcatDir, Instant now) {
        int tasks = workspace.purgeStaleTaskDirectories(now.minus(TASK_DIR_MAX_AGE));
        int tempEntries = 0;
        int tomcatDirs = 0;
        if (tmpRoot == null || !Files.isDirectory(tmpRoot)) {
            return new CleanupResult(tasks, 0, 0);
        }
        Path normalizedRoot = tmpRoot.toAbsolutePath().normalize();
        Path normalizedActiveTomcat = activeTomcatDir == null ? null : activeTomcatDir.toAbsolutePath().normalize();
        Instant tempCutoff = now.minus(TEMP_ENTRY_MAX_AGE);

        try (Stream<Path> entries = Files.list(normalizedRoot)) {
            for (Path entry : entries.toList()) {
                Path normalized = entry.toAbsolutePath().normalize();
                Path namePath = normalized.getFileName();
                if (namePath == null) continue;
                String name = namePath.toString();

                if (matchesManagedPrefix(name) || LEGACY_NATIVE_IMAGE_DIR_PATTERN.matcher(name).matches()) {
                    if (isOlderThan(normalized, tempCutoff) && deleteQuietly(normalized)) {
                        tempEntries++;
                    }
                } else if (normalizedActiveTomcat != null
                        && TOMCAT_DIR_PATTERN.matcher(name).matches()
                        && Files.isDirectory(normalized)
                        && !normalized.equals(normalizedActiveTomcat)) {
                    if (isOlderThan(normalized, tempCutoff) && deleteQuietly(normalized)) {
                        tomcatDirs++;
                    }
                }
            }
        } catch (IOException ex) {
            log.warn("扫描临时目录 {} 失败", normalizedRoot, ex);
        }
        return new CleanupResult(tasks, tempEntries, tomcatDirs);
    }

    private Path resolveActiveTomcatDirectory(Path tmpRoot) {
        ServletContext context = servletContextProvider.getIfAvailable();
        if (context == null) return null;
        Object attr = context.getAttribute(ServletContext.TEMPDIR);
        Path dir;
        if (attr instanceof File file) {
            dir = file.toPath();
        } else if (attr instanceof Path path) {
            dir = path;
        } else {
            return null;
        }
        Path current = dir.toAbsolutePath().normalize();
        Path normalizedRoot = tmpRoot.toAbsolutePath().normalize();
        while (current != null && !current.equals(normalizedRoot)) {
            Path parent = current.getParent();
            if (normalizedRoot.equals(parent)) {
                Path name = current.getFileName();
                if (name != null && TOMCAT_DIR_PATTERN.matcher(name.toString()).matches()) {
                    return current;
                }
                return null;
            }
            current = parent;
        }
        return null;
    }

    private static boolean matchesManagedPrefix(String name) {
        for (String prefix : TEMP_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean isOlderThan(Path target, Instant cutoff) {
        try {
            if (!Files.exists(target)) return false;
            Instant latest = Files.getLastModifiedTime(target).toInstant();
            if (Files.isDirectory(target)) {
                try (Stream<Path> walk = Files.walk(target)) {
                    for (Path path : walk.toList()) {
                        try {
                            FileTime time = Files.getLastModifiedTime(path);
                            if (time.toInstant().isAfter(latest)) {
                                latest = time.toInstant();
                            }
                        } catch (IOException ignored) {
                            // 并发删除的文件忽略。
                        }
                    }
                }
            }
            return latest.isBefore(cutoff);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean deleteQuietly(Path target) {
        try {
            if (!Files.exists(target)) return false;
            if (Files.isDirectory(target)) {
                try (Stream<Path> walk = Files.walk(target)) {
                    for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            } else {
                Files.deleteIfExists(target);
            }
            return !Files.exists(target);
        } catch (IOException ignored) {
            return false;
        }
    }

    record CleanupResult(int taskDirs, int tempEntries, int tomcatDirs) {
        int total() {
            return taskDirs + tempEntries + tomcatDirs;
        }
    }
}
