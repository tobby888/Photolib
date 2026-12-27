package cn.photolib.photo.batch;

import cn.photolib.common.upload.SafeImageZipExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ZipPageCacheTests {
    private static final long MIB = 1024L * 1024;

    @Test
    void advisesOnlyOlderClosedFilesUnderPressureAndRetriesAtMostOnce() {
        var samples = new ArrayDeque<>(List.of(512 * MIB, 100 * MIB, 100 * MIB, 100 * MIB));
        var advised = new ArrayList<Path>();
        var cache = new ZipPageCache(Path::of, samples::removeFirst, advised::add);
        cache.afterClose(Path.of("a"), 32 * MIB);
        cache.afterClose(Path.of("b"), 32 * MIB);
        assertThat(samples).hasSize(4);
        cache.afterClose(Path.of("c"), 64 * MIB);
        assertThat(samples).hasSize(3);
        assertThat(advised).isEmpty();
        cache.afterClose(Path.of("d"), 64 * MIB);
        assertThat(advised).containsExactly(Path.of("a"), Path.of("b"), Path.of("c"));
        advised.clear();
        cache.afterClose(Path.of("e"), 64 * MIB);
        assertThat(advised).containsExactly(Path.of("a"), Path.of("b"), Path.of("c"), Path.of("d"));
        advised.clear();
        cache.afterClose(Path.of("f"), 64 * MIB);
        assertThat(advised).containsExactly(Path.of("d"), Path.of("e"));
    }

    @Test
    void recoveryCancelsRetryAndFailedAdviceStopsFurtherCalls() {
        var samples = new ArrayDeque<>(List.of(0L, 512 * MIB, 0L));
        var advised = new ArrayList<Path>();
        var cache = new ZipPageCache(Path::of, samples::removeFirst, path -> {
            advised.add(path);
            return !path.equals(Path.of("b"));
        });
        for (String name : List.of("a", "b", "c", "d", "e")) {
            cache.afterClose(Path.of(name), 64 * MIB);
        }
        assertThat(advised).containsExactly(Path.of("a"), Path.of("b"));
    }

    @Test
    void missingMetricOrNativeLibraryDisablesAdviceForThisArchiveOnly() {
        var calls = new AtomicInteger();
        var missing = new ZipPageCache(Path::of, () -> null, path -> { throw new AssertionError(); });
        var unavailable = new ZipPageCache(Path::of, () -> 0L, path -> {
            calls.incrementAndGet();
            throw new UnsatisfiedLinkError("libc");
        });
        for (int i = 0; i < 5; i++) {
            missing.afterClose(Path.of("missing" + i), 80 * MIB);
            unavailable.afterClose(Path.of("unavailable" + i), 80 * MIB);
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void extractorReportsOnlyCompletedImagesWithActualByteCounts(@TempDir Path dir) throws Exception {
        var data = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(data)) {
            for (String name : List.of("a.jpg", "readme.txt", "b.png")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(new byte[17]);
                zip.closeEntry();
            }
        }
        var sizes = new ArrayList<Long>();
        var files = new SafeImageZipExtractor.DestinationFactory() {
            public Path create(String extension) { return dir.resolve("file" + extension); }
            public void afterClose(Path path, long bytes) {
                assertThat(path).hasSize(bytes);
                sizes.add(bytes);
            }
        };
        new SafeImageZipExtractor().extractKeepingNames(new ByteArrayInputStream(data.toByteArray()),
                files, SafeImageZipExtractor.Limits.gallery());
        assertThat(sizes).containsExactly(17L, 17L);
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, architectures = {"amd64", "x86_64"})
    void linuxAdviceLeavesTheFileReadableAndRejectsLinks(@TempDir Path directory) throws Exception {
        var file = Files.writeString(directory.toRealPath().resolve("图.jpg"), "original");
        assertThat(ZipPageCache.release(file)).isTrue();
        var alias = Files.createSymbolicLink(directory.resolve("alias.jpg"), file);
        assertThat(ZipPageCache.release(alias)).isFalse();
        Files.createLink(directory.resolve("copy.jpg"), file);
        assertThat(ZipPageCache.release(file)).isFalse();
        assertThat(Files.readString(file)).isEqualTo("original");
    }
}
