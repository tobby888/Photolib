package cn.photolib.photo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class NativeImageProcessorCacheTests {

    @Test
    void reusesDeterministicCacheDirectoryForSameLibraryBytes(@TempDir Path tmpRoot) throws Exception {
        byte[] vipsV1 = "vips-binary-v1".getBytes(StandardCharsets.UTF_8);
        byte[] wrapperV1 = "wrapper-binary-v1".getBytes(StandardCharsets.UTF_8);

        NativeImageProcessor.ExtractedLibraries first = NativeImageProcessor.prepareNativeDirectory(
                tmpRoot, "libvips.so", vipsV1, "libwrapper.so", wrapperV1);
        NativeImageProcessor.ExtractedLibraries second = NativeImageProcessor.prepareNativeDirectory(
                tmpRoot, "libvips.so", vipsV1, "libwrapper.so", wrapperV1);

        assertThat(second.directory()).isEqualTo(first.directory());
        assertThat(Files.readAllBytes(first.vipsPath())).isEqualTo(vipsV1);
        assertThat(Files.readAllBytes(first.wrapperPath())).isEqualTo(wrapperV1);

        // 版本更新后使用新指纹目录，不会覆盖旧目录里可能正在被映射的动态库。
        byte[] wrapperV2 = "wrapper-binary-v2".getBytes(StandardCharsets.UTF_8);
        NativeImageProcessor.ExtractedLibraries updated = NativeImageProcessor.prepareNativeDirectory(
                tmpRoot, "libvips.so", vipsV1, "libwrapper.so", wrapperV2);
        assertThat(updated.directory()).isNotEqualTo(first.directory());
        assertThat(Files.readAllBytes(updated.wrapperPath())).isEqualTo(wrapperV2);
    }

    @Test
    void repairsCorruptedCachedBinaryWithSameFileSizeViaStreamingDigestCheck(@TempDir Path tmpRoot) throws Exception {
        byte[] vipsBytes = "vips-binary-expected".getBytes(StandardCharsets.UTF_8);
        byte[] wrapperBytes = "wrapper-expected".getBytes(StandardCharsets.UTF_8);

        NativeImageProcessor.ExtractedLibraries initial = NativeImageProcessor.prepareNativeDirectory(
                tmpRoot, "libvips.so", vipsBytes, "libwrapper.so", wrapperBytes);
        // 写入同长度但内容被破坏的字节，验证流式 SHA-256 校验会识别并自动修复。
        Files.write(initial.vipsPath(), "vips-binary-CORRUPT!".getBytes(StandardCharsets.UTF_8));

        NativeImageProcessor.ExtractedLibraries repaired = NativeImageProcessor.prepareNativeDirectory(
                tmpRoot, "libvips.so", vipsBytes, "libwrapper.so", wrapperBytes);

        assertThat(repaired.directory()).isEqualTo(initial.directory());
        assertThat(Files.readAllBytes(repaired.vipsPath())).isEqualTo(vipsBytes);
    }

    @Test
    void cleansStaleLegacyAndOldCacheDirectoriesWhileKeepingActiveAndRecentOnes(@TempDir Path tmpRoot) throws Exception {
        Instant now = Instant.parse("2026-12-10T12:00:00Z");
        Instant cutoff = now.minusSeconds(3600);

        Path active = Files.createDirectory(tmpRoot.resolve("photolib-image-cache-active0000000001"));
        Files.writeString(active.resolve("libvips.so"), "active");
        Files.setLastModifiedTime(active, FileTime.from(now.minusSeconds(86400)));

        Path staleLegacy = Files.createDirectory(tmpRoot.resolve("photolib-image-10651882164101769796"));
        Files.writeString(staleLegacy.resolve("libvips.so"), "legacy");
        Files.setLastModifiedTime(staleLegacy, FileTime.from(now.minusSeconds(7200)));

        Path staleOldCache = Files.createDirectory(tmpRoot.resolve("photolib-image-cache-old0000000000001"));
        Files.writeString(staleOldCache.resolve("libvips.so"), "old");
        Files.setLastModifiedTime(staleOldCache, FileTime.from(now.minusSeconds(7200)));

        Path recentLegacy = Files.createDirectory(tmpRoot.resolve("photolib-image-9999999999"));
        Files.writeString(recentLegacy.resolve("libvips.so"), "recent");
        Files.setLastModifiedTime(recentLegacy, FileTime.from(now.minusSeconds(300)));

        Path unrelated = Files.createDirectory(tmpRoot.resolve("other-service-dir"));
        Files.setLastModifiedTime(unrelated, FileTime.from(now.minusSeconds(86400)));

        int removed = NativeImageProcessor.cleanupStaleNativeDirectories(tmpRoot, active, cutoff);

        assertThat(removed).isEqualTo(2);
        assertThat(active).exists();
        assertThat(staleLegacy).doesNotExist();
        assertThat(staleOldCache).doesNotExist();
        assertThat(recentLegacy).exists();
        assertThat(unrelated).exists();
    }
}
