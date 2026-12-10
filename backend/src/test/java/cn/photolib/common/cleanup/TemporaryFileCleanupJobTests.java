package cn.photolib.common.cleanup;

import cn.photolib.photo.PhotoProcessingProperties;
import cn.photolib.photo.PhotoProcessingWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class TemporaryFileCleanupJobTests {

    @Test
    void cleansStaleTasksTempArtifactsAndInactiveTomcatDirsOnly(@TempDir Path root) throws Exception {
        Instant now = Instant.parse("2026-12-10T12:00:00Z");
        Path workspaceDir = root.resolve("workspace");
        Path tmpRoot = root.resolve("tmp");
        Files.createDirectories(tmpRoot);

        PhotoProcessingWorkspace workspace = new PhotoProcessingWorkspace(
                new PhotoProcessingProperties(1, workspaceDir.toString()));

        // 1. photo-processing/tasks 目录：超 6 小时的清，新鲜的留
        Path staleTask = workspace.createTaskDirectory(101L);
        Path staleTaskFile = staleTask.resolve("source.jpg");
        Files.writeString(staleTaskFile, "old");
        Files.setLastModifiedTime(staleTaskFile, FileTime.from(now.minusSeconds(7 * 3600)));
        Files.setLastModifiedTime(staleTask, FileTime.from(now.minusSeconds(7 * 3600)));

        Path freshTask = workspace.createTaskDirectory(102L);
        Path freshTaskFile = freshTask.resolve("source.jpg");
        Files.writeString(freshTaskFile, "fresh");
        Files.setLastModifiedTime(freshTaskFile, FileTime.from(now.minusSeconds(600)));
        Files.setLastModifiedTime(freshTask, FileTime.from(now.minusSeconds(600)));

        // 2. /tmp 下 PhotoLib 自身前缀的临时文件/目录：超 24 小时的清，新鲜和非受控前缀留
        Path staleExport = Files.writeString(tmpRoot.resolve("photolib-export-123.zip"), "zip");
        Files.setLastModifiedTime(staleExport, FileTime.from(now.minusSeconds(30 * 3600)));

        Path stalePerf = Files.createDirectory(tmpRoot.resolve("photolib-perf-123"));
        Path stalePerfCsv = Files.writeString(stalePerf.resolve("events.csv"), "csv");
        Files.setLastModifiedTime(stalePerfCsv, FileTime.from(now.minusSeconds(30 * 3600)));
        Files.setLastModifiedTime(stalePerf, FileTime.from(now.minusSeconds(30 * 3600)));

        // 旧版随机原生库目录（纯数字后缀）超过 24 小时应清理；新版确定性缓存目录绝不误删。
        Path staleLegacyNative = Files.createDirectory(tmpRoot.resolve("photolib-image-10651882164101769796"));
        Path staleLegacySo = Files.writeString(staleLegacyNative.resolve("libvips.so"), "old");
        Files.setLastModifiedTime(staleLegacySo, FileTime.from(now.minusSeconds(48 * 3600)));
        Files.setLastModifiedTime(staleLegacyNative, FileTime.from(now.minusSeconds(48 * 3600)));

        Path deterministicNativeCache = Files.createDirectory(tmpRoot.resolve("photolib-image-cache-0123456789abcdef"));
        Files.setLastModifiedTime(deterministicNativeCache, FileTime.from(now.minusSeconds(72 * 3600)));

        Path freshBackup = Files.writeString(tmpRoot.resolve("photolib-backup-456.jsonl.gz"), "gz");
        Files.setLastModifiedTime(freshBackup, FileTime.from(now.minusSeconds(3600)));

        Path unrelatedFile = Files.writeString(tmpRoot.resolve("other-app.tmp"), "keep");
        Files.setLastModifiedTime(unrelatedFile, FileTime.from(now.minusSeconds(72 * 3600)));

        // 3. /tmp 下 tomcat.<port>.<id>：老的清，活跃目录即使 30 天未改也绝对保留，新鲜的也保留
        Path activeTomcat = Files.createDirectory(tmpRoot.resolve("tomcat.8080.111111"));
        Files.setLastModifiedTime(activeTomcat, FileTime.from(now.minusSeconds(30L * 86400)));

        Path staleTomcat = Files.createDirectory(tmpRoot.resolve("tomcat.8080.222222"));
        Path staleTomcatWork = Files.createDirectories(staleTomcat.resolve("work/Tomcat/localhost/ROOT"));
        Files.setLastModifiedTime(staleTomcatWork, FileTime.from(now.minusSeconds(48 * 3600)));
        Files.setLastModifiedTime(staleTomcat.resolve("work/Tomcat/localhost"), FileTime.from(now.minusSeconds(48 * 3600)));
        Files.setLastModifiedTime(staleTomcat.resolve("work/Tomcat"), FileTime.from(now.minusSeconds(48 * 3600)));
        Files.setLastModifiedTime(staleTomcat.resolve("work"), FileTime.from(now.minusSeconds(48 * 3600)));
        Files.setLastModifiedTime(staleTomcat, FileTime.from(now.minusSeconds(48 * 3600)));

        Path freshTomcat = Files.createDirectory(tmpRoot.resolve("tomcat.8080.333333"));
        Files.setLastModifiedTime(freshTomcat, FileTime.from(now.minusSeconds(2 * 3600)));

        TemporaryFileCleanupJob job = new TemporaryFileCleanupJob(
                workspace,
                Clock.fixed(now, ZoneOffset.UTC),
                new StaticListableBeanFactory().getBeanProvider(jakarta.servlet.ServletContext.class));

        TemporaryFileCleanupJob.CleanupResult result = job.clean(tmpRoot, activeTomcat, now);

        assertThat(result.taskDirs()).isEqualTo(1);
        assertThat(result.tempEntries()).isEqualTo(3);
        assertThat(result.tomcatDirs()).isEqualTo(1);

        assertThat(staleTask).doesNotExist();
        assertThat(freshTask).exists();
        assertThat(staleExport).doesNotExist();
        assertThat(stalePerf).doesNotExist();
        assertThat(staleLegacyNative).doesNotExist();
        assertThat(deterministicNativeCache).exists();
        assertThat(freshBackup).exists();
        assertThat(unrelatedFile).exists();
        assertThat(activeTomcat).exists();
        assertThat(staleTomcat).doesNotExist();
        assertThat(freshTomcat).exists();
    }

    @Test
    void skipsTomcatCleanupWhenActiveTomcatDirectoryIsUnknown(@TempDir Path root) throws Exception {
        Instant now = Instant.parse("2026-12-10T12:00:00Z");
        Path workspaceDir = root.resolve("workspace");
        Path tmpRoot = root.resolve("tmp");
        Files.createDirectories(tmpRoot);
        Path staleTomcat = Files.createDirectory(tmpRoot.resolve("tomcat.8080.999999"));
        Files.setLastModifiedTime(staleTomcat, FileTime.from(now.minusSeconds(72 * 3600)));

        PhotoProcessingWorkspace workspace = new PhotoProcessingWorkspace(
                new PhotoProcessingProperties(1, workspaceDir.toString()));
        TemporaryFileCleanupJob job = new TemporaryFileCleanupJob(
                workspace,
                Clock.fixed(now, ZoneOffset.UTC),
                new StaticListableBeanFactory().getBeanProvider(jakarta.servlet.ServletContext.class));

        TemporaryFileCleanupJob.CleanupResult result = job.clean(tmpRoot, null, now);

        assertThat(result.tomcatDirs()).isZero();
        assertThat(staleTomcat).exists();
    }
}
