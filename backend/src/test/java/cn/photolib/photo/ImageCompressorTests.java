package cn.photolib.photo;

import cn.photolib.common.upload.UnprocessableImageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImageCompressorTests {
    private final ImageCompressor compressor = new ImageCompressor();

    @TempDir
    Path temporaryDirectory;

    @Test
    void keepsSmallPngFormatAndAlpha() throws Exception {
        BufferedImage image = new BufferedImage(20, 20, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, new Color(255, 0, 0, 64).getRGB());
        byte[] sourceBytes = encode(image, "png");
        Path source = writeSource(sourceBytes, ".png");

        ImageCompressor.FileResult result = compress(source, "image/png", 10_000);

        assertThat(Files.readAllBytes(result.path())).isEqualTo(sourceBytes);
        assertThat(result.width()).isEqualTo(20);
        assertThat(result.height()).isEqualTo(20);
        assertThat(result.contentType()).isEqualTo("image/png");
        assertThat(ImageIO.read(result.path().toFile()).getColorModel().hasAlpha()).isTrue();
    }

    @Test
    void compressesJpegBelowTargetWithOneRestartIntervalPerMcuRow() throws Exception {
        BufferedImage image = noisyImage(1000, 1000);
        Path source = writeSource(encode(image, "jpg"), ".jpg");

        ImageCompressor.FileResult result = compress(source, "image/jpeg", 80_000);

        assertThat(result.size()).isLessThanOrEqualTo(80_000);
        assertThat(result.contentType()).isEqualTo("image/jpeg");
        BufferedImage decoded = ImageIO.read(result.path().toFile());
        assertThat(decoded.getWidth()).isEqualTo(result.width());
        assertThat(decoded.getHeight()).isEqualTo(result.height());

        // RawLab 以 4:2:0 的 16×16 MCU 为单位分行编码。拼接后每行的 RST 序号必须连续。
        byte[] bytes = Files.readAllBytes(result.path());
        int interval = (result.width() + 15) / 16;
        assertThat(bytes).containsSequence((byte) 0xff, (byte) 0xdd, (byte) 0, (byte) 4,
                (byte) (interval >>> 8), (byte) interval);
        int restarts = 0;
        for (int i = 1; i < bytes.length; i++) {
            int marker = bytes[i] & 0xff;
            if (bytes[i - 1] == (byte) 0xff && marker >= 0xd0 && marker <= 0xd7) {
                assertThat(marker).isEqualTo(0xd0 + restarts % 8);
                restarts++;
            }
        }
        assertThat(restarts).isEqualTo((result.height() - 1) / 16);
    }

    @Test
    void nativeJpegCompressionPreservesProgressiveBytesWithinBudget() throws Exception {
        // 直接调用原生层，绕过 Java 的小图免压缩。固定的三色 19×259 渐进式 JPEG。
        byte[] jpeg = java.util.Base64.getDecoder().decode(
                "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcp"
                + "LDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIy"
                + "MjIyMjIyMjIyMjIyMjL/wgARCAEDABMDASIAAhEBAxEB/8QAFwABAAMAAAAAAAAAAAAAAAAAAAMEBv/EABgBAQEAAwAAAAAA"
                + "AAAAAAAAAAAEBQYH/9oADAMBAAIQAxAAAAGUUamAAAAAAAABWEvTAAAAAAAAAMoKMAAAAAAAAAAAAAB//8QAFBABAAAAAAAA"
                + "AAAAAAAAAAAAYP/aAAgBAQABBQJH/8QAFBEBAAAAAAAAAAAAAAAAAAAAUP/aAAgBAwEBPwEL/8QAFBEBAAAAAAAAAAAAAAAA"
                + "AAAAUP/aAAgBAgEBPwEL/8QAFBABAAAAAAAAAAAAAAAAAAAAYP/aAAgBAQAGPwJH/8QAFBABAAAAAAAAAAAAAAAAAAAAYP/a"
                + "AAgBAQABPyFH/9oADAMBAAIAAwAAABD77777777773333333330IIIIIIIIIIIIIL//EABQRAQAAAAAAAAAAAAAAAAAAAFD/"
                + "2gAIAQMBAT8QC//EABQRAQAAAAAAAAAAAAAAAAAAAFD/2gAIAQIBAT8QC//EABQQAQAAAAAAAAAAAAAAAAAAAGD/2gAIAQEA"
                + "AT8QR//Z");
        Path source = writeSource(jpeg, ".jpg");
        var processor = NativeImageProcessor.instance();
        Path output = temporaryDirectory.resolve("结果.jpg");

        for (long target : new long[]{890, jpeg.length}) {
            var result = processor.compress(source, output, "image/jpeg", target);
            assertThat(result.width()).isEqualTo(19);
            assertThat(result.height()).isEqualTo(259);
            assertThat(result.length()).isEqualTo(jpeg.length);
            assertThat(Files.readAllBytes(output)).containsExactly(jpeg);
        }

        byte[] oriented = injectExifOrientation(jpeg, 6);
        Path rotated = writeSource(oriented, ".jpg");
        var result = processor.compress(rotated, output, "image/jpeg", 890);
        assertThat(result.width()).isEqualTo(259);
        assertThat(result.height()).isEqualTo(19);
        assertThat(Files.readAllBytes(output)).containsExactly(oriented);
    }

    @Test
    void slightlyOversizedJpegKeepsOriginalDimensions() throws Exception {
        // Previews are WebP now, so the JPEG under test is encoded directly
        // rather than round-tripped through thumbnail().
        Path source = writeSource(encodeJpegAtQuality(noisyImage(1200, 800), 0.82f), ".jpg");
        long target = Files.size(source) - 1;

        ImageCompressor.FileResult result = compress(source, "image/jpeg", target);

        assertThat(result.size()).isLessThanOrEqualTo(target);
        assertThat(result.width()).isEqualTo(1200);
        assertThat(result.height()).isEqualTo(800);
        BufferedImage before = ImageIO.read(source.toFile());
        BufferedImage after = ImageIO.read(result.path().toFile());
        assertThat(after.getRGB(0, 0, 1200, 800, null, 0, 1200))
                .isEqualTo(before.getRGB(0, 0, 1200, 800, null, 0, 1200));
    }

    @Test
    void handlesJpegWhenTheColourProfileAloneExceedsTheBudget() throws Exception {
        byte[] jpeg = encode(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "jpg");
        byte[] profile = java.awt.color.ICC_Profile.getInstance(java.awt.color.ColorSpace.CS_sRGB).getData();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(0xffd8);
        out.writeShort(0xffe2);
        out.writeShort(profile.length + 16);
        out.writeBytes("ICC_PROFILE\0");
        out.writeShort(0x0101);
        out.write(profile);
        out.write(jpeg, 2, jpeg.length - 2);

        Path source = writeSource(injectExifOrientation(bytes.toByteArray(), 6), ".jpg");
        var result = compress(source, "image/jpeg", profile.length);
        assertThat(result.size()).isLessThanOrEqualTo(profile.length);
        BufferedImage image = ImageIO.read(result.path().toFile());
        assertThat(image.getWidth()).isEqualTo(80);
        assertThat(image.getHeight()).isEqualTo(120);
    }

    @Test
    void usesConfiguredJpegQualityForPreview() throws Exception {
        Path source = writeSource(encode(noisyImage(800, 600), "jpg"), ".jpg");

        ImageCompressor.FileResult lowerQuality = thumbnail(source, "image/jpeg", 480, 0.6);
        ImageCompressor.FileResult higherQuality = thumbnail(source, "image/jpeg", 480, 0.9);

        assertThat(lowerQuality.size()).isLessThan(higherQuality.size());
        assertThat(lowerQuality.width()).isEqualTo(480);
        assertThat(lowerQuality.height()).isEqualTo(360);
    }

    /**
     * The regression this locks in: PNG previews were written by a lossless
     * encoder that had no quality knob at all, so every ratio produced a
     * byte-identical file and PREVIEW_COMPRESSION_RATIO looked broken. They now
     * go through libvips' palette quantiser, where the ratio picks the palette
     * bit depth and the dither level.
     */
    @Test
    void usesConfiguredRatioForPngSourcePreview() throws Exception {
        Path source = writeSource(encode(noisyImage(800, 600), "png"), ".png");

        ImageCompressor.FileResult lowerQuality = thumbnail(source, "image/png", 480, 0.4);
        ImageCompressor.FileResult higherQuality = thumbnail(source, "image/png", 480, 0.9);

        assertThat(lowerQuality.size()).isLessThan(higherQuality.size());
        assertThat(lowerQuality.width()).isEqualTo(480);
        assertThat(lowerQuality.height()).isEqualTo(360);
        assertThat(lowerQuality.contentType()).isEqualTo(ImageCompressor.PREVIEW_CONTENT_TYPE);
        assertWebp(lowerQuality.path());
    }

    @Test
    void resizesPngPreviewAndPreservesAlpha() throws Exception {
        BufferedImage image = new BufferedImage(800, 600, BufferedImage.TYPE_INT_ARGB);
        for (int x = 0; x < image.getWidth(); x++) {
            for (int y = 0; y < image.getHeight(); y++) {
                image.setRGB(x, y, new Color(x & 255, y & 255, (x + y) & 255,
                        (x * 3 + y) & 255).getRGB());
            }
        }
        Path source = writeSource(encode(image, "png"), ".png");

        ImageCompressor.FileResult result = thumbnail(source, "image/png", 200, 0.6);

        assertWebp(result.path());
        assertThat(result.width()).isEqualTo(200);
        assertThat(result.height()).isEqualTo(150);
        assertHasAlpha(result.path());
    }

    @Test
    void heavilyCompressedJpegPrefersModerateQualityAndAdaptiveResize() throws Exception {
        Path source = writeSource(encode(noisyImage(1600, 1200), "jpg"), ".jpg");

        ImageCompressor.FileResult result = compress(source, "image/jpeg", 180_000);

        assertThat(result.size()).isLessThanOrEqualTo(180_000);
        assertThat(result.width()).isLessThan(1600).isGreaterThan(320);
        assertThat(result.height()).isLessThan(1200).isGreaterThan(320);
    }

    @Test
    void compressesCameraSizedJpegAndBuildsPreview() throws Exception {
        Path source = writeSource(encode(noisyImage(4000, 3000), "jpg"), ".jpg");

        ImageCompressor.FileResult result = compress(source, "image/jpeg", 1_500_000);
        ImageCompressor.FileResult preview = thumbnail(result.path(), "image/jpeg", 480, 0.6);

        assertThat(result.size()).isLessThanOrEqualTo(1_500_000);
        assertThat(Files.readAllBytes(result.path())).startsWith((byte) 0xff, (byte) 0xd8);
        assertThat(result.width()).isGreaterThan(320).isLessThanOrEqualTo(4000);
        assertThat(result.height()).isGreaterThan(320).isLessThanOrEqualTo(3000);
        assertThat(preview.width()).isEqualTo(480);
        assertThat(preview.height()).isBetween(1, 480);
        assertWebp(preview.path());
    }

    @Test
    void rejectsOversizedPixelDimensionsBeforeDecode() throws Exception {
        byte[] png = encode(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png");
        writeInt(png, 16, ImageCompressor.MAX_DIMENSION + 1);
        writeInt(png, 20, ImageCompressor.MAX_DIMENSION + 1);
        updatePngHeaderCrc(png);
        Path source = writeSource(png, ".png");
        Path destination = temporaryDirectory.resolve("oversized-output.png");

        assertThatThrownBy(() -> compressor.compress(
                source, destination, "image/png", png.length + 1L))
                .isInstanceOf(UnprocessableImageException.class)
                .hasMessageContaining("安全上限");
    }

    @Test
    @Timeout(120)
    void compressesProgressiveJpegThatNeedsTheStreamingPath() throws Exception {
        // 以前"要走流式 + 渐进式"一律拒绝，45 MP 机身经 Lightroom/PS 勾选"渐进式"导出
        // 的图于是永远处理失败。30000 像素宽和 45 MP 触发的是同一个分支
        // （LEGACY_MAX_DIMENSION / LEGACY_MAX_DECODED_BYTES），而这张图只要 24 MP 的堆。
        Path source = writeSource(encodeProgressiveJpeg(noisyImage(30_000, 800)), ".jpg");
        long sourceSize = Files.size(source);

        ImageCompressor.FileResult result = compress(source, "image/jpeg", sourceSize / 2);
        ImageCompressor.FileResult preview = thumbnail(result.path(), "image/jpeg", 480, 0.6);

        assertThat(result.size()).isLessThanOrEqualTo(sourceSize / 2);
        assertThat(Files.readAllBytes(result.path())).startsWith((byte) 0xff, (byte) 0xd8);
        assertThat(result.width()).isGreaterThan(320).isLessThanOrEqualTo(30_000);
        assertThat(preview.width()).isEqualTo(480);
        assertWebp(preview.path());
        // 源图直接出预览（重新生成预览走的就是这条）也必须能过。
        assertWebp(thumbnail(source, "image/jpeg", 480, 0.6).path());
    }

    @Test
    void rejectsProgressiveJpegWhoseCoefficientBufferExceedsTheBudgetBeforeDecode()
            throws Exception {
        // 30000 x 30000 即使按 4:2:0 也需 ~2.5 GiB 的系数缓冲，远超 384 MiB 预算。
        byte[] jpeg = encodeProgressiveJpeg(noisyImage(32, 24));
        int frame = findJpegStartOfFrame(jpeg);
        writeUnsignedShort(jpeg, frame + 5, 30_000);
        writeUnsignedShort(jpeg, frame + 7, 30_000);
        Path source = writeSource(jpeg, ".jpg");

        assertThatThrownBy(() -> compressor.thumbnail(source,
                temporaryDirectory.resolve("progressive-output.jpg"),
                "image/jpeg", 480, 0.6))
                .isInstanceOf(UnprocessableImageException.class)
                .hasMessageContaining("超大渐进式 JPEG")
                .satisfies(error -> assertThat(
                        ((UnprocessableImageException) error).uploaderMessage())
                        .contains("渐进式")
                        .doesNotContain("原生组件"));
    }

    @Test
    void acceptsOneHundredMegapixel420ProgressiveJpegHeaderWithinSubsampledBudget()
            throws Exception {
        // 11648 x 8736 (约 101.8 MP) 在 4:2:0 色度抽样下实际系数缓冲仅 ~291 MiB（< 384 MiB 预算）；
        // 按旧逻辑的 4:4:4 最坏估算会被算成 ~582 MiB 而误杀。
        byte[] jpeg = encodeProgressiveJpeg(noisyImage(32, 24));
        int frame = findJpegStartOfFrame(jpeg);
        // Java ImageIO 写出的默认渐进式 JPEG 就是 4:2:0（Y 采样因子 2x2，Cb/Cr 为 1x1）；
        // 这里显式把第一分量的采样字节写为 0x22、其余为 0x11 以防不同 JDK 默认值差异。
        jpeg[frame + 11] = 0x22;
        jpeg[frame + 14] = 0x11;
        jpeg[frame + 17] = 0x11;
        writeUnsignedShort(jpeg, frame + 5, 8_736);
        writeUnsignedShort(jpeg, frame + 7, 11_648);
        Path source = writeSource(jpeg, ".jpg");

        ImageCompressor.ImageInfo info = compressor.validateStructure(source, "image/jpeg");

        assertThat(info.width()).isEqualTo(11_648);
        assertThat(info.height()).isEqualTo(8_736);
    }

    @Test
    void rejectsOneHundredMegapixel444ProgressiveJpegHeaderOverSubsampledBudget()
            throws Exception {
        // 同样是 11648 x 8736，如果是 4:4:4（未抽样），实际系数缓冲 ~582 MiB，超过 384 MiB 预算必须拦住。
        byte[] jpeg = encodeProgressiveJpeg(noisyImage(32, 24));
        int frame = findJpegStartOfFrame(jpeg);
        jpeg[frame + 11] = 0x11;
        jpeg[frame + 14] = 0x11;
        jpeg[frame + 17] = 0x11;
        writeUnsignedShort(jpeg, frame + 5, 8_736);
        writeUnsignedShort(jpeg, frame + 7, 11_648);
        Path source = writeSource(jpeg, ".jpg");

        assertThatThrownBy(() -> compressor.validateStructure(source, "image/jpeg"))
                .isInstanceOf(UnprocessableImageException.class)
                .hasMessageContaining("超大渐进式 JPEG");
    }

    @Test
    void rejectsInterlacedRgbaPngWhoseDecodedBufferExceedsOneHundredTwentyEightMib()
            throws Exception {
        byte[] png = encodeProgressivePng(new BufferedImage(
                32, 24, BufferedImage.TYPE_INT_ARGB));
        writeInt(png, 16, 6_000);
        writeInt(png, 20, 6_000);
        updatePngHeaderCrc(png);
        Path source = writeSource(png, ".png");

        assertThatThrownBy(() -> compressor.thumbnail(source,
                temporaryDirectory.resolve("interlaced-output.png"),
                "image/png", 480, 0.6))
                .isInstanceOf(UnprocessableImageException.class)
                .hasMessageContaining("超大隔行 PNG");
    }

    @Test
    @Timeout(120)
    void streamsLargeTransparentPngBelowLegacyPixelAndDimensionThresholds()
            throws Exception {
        int width = 6_000;
        int height = 6_000;
        Path source = writeStreamingRgbaPng(width, height);

        ImageCompressor.FileResult result = thumbnail(
                source, "image/png", 480, 0.6);

        assertThat((long) width * height).isLessThan(100_000_000L);
        assertThat((long) width * height * 4).isGreaterThan(128L * 1024 * 1024);
        assertThat(width).isLessThan(30_000);
        assertThat(result.width()).isEqualTo(480);
        assertThat(result.height()).isEqualTo(480);
        assertHasAlpha(result.path());
    }

    @Test
    void nativeBoundaryRejectsInputLargerThanOneHundredMib() throws Exception {
        Path source = writeSource(encode(new BufferedImage(
                1, 1, BufferedImage.TYPE_INT_RGB), "png"), ".png");
        try (RandomAccessFile sparse = new RandomAccessFile(source.toFile(), "rw")) {
            sparse.setLength(ImageCompressor.MAX_INPUT_BYTES + 1);
        }

        assertThatThrownBy(() -> NativeImageProcessor.instance()
                .dimensions(source, "image/png"))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("100 MiB 原生安全上限");
    }

    @Test
    @Timeout(120)
    void compressesRealImageAboveOneHundredMegapixelsWithBoundedFirstCandidate()
            throws Exception {
        int width = 12_000;
        int height = 9_000;
        Path source = writeStreamingRgbPng(width, height);
        long target = Math.max(64_000, Files.size(source) / 3);

        ImageCompressor.FileResult result = compress(source, "image/png", target);

        assertThat((long) width * height).isGreaterThan(100_000_000L);
        assertThat(Files.size(source)).isLessThan(ImageCompressor.MAX_INPUT_BYTES);
        assertThat(result.size()).isLessThanOrEqualTo(target);
        assertThat(result.width()).isLessThan(width).isGreaterThan(320);
        assertThat(result.height()).isLessThan(height).isGreaterThan(320);
        assertThat(Files.readAllBytes(result.path()))
                .startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4e, (byte) 0x47);
    }

    @Test
    void processesUltraWideBaselineJpegThroughVips() throws Exception {
        Path source = writeSource(encode(noisyImage(32_001, 2), "jpg"), ".jpg");

        ImageCompressor.FileResult result = thumbnail(
                source, "image/jpeg", 480, 0.72);

        assertThat(result.width()).isEqualTo(480);
        assertThat(result.height()).isEqualTo(1);
        assertThat(result.size()).isPositive();
        assertWebp(result.path());
    }

    @Test
    void autoRotatesSmallOrientationSixAndEightJpegsForCompressionAndThumbnail()
            throws Exception {
        for (int orientation : new int[]{6, 8}) {
            byte[] jpeg = injectExifOrientation(
                    encodeJpegAtQuality(orientationTestImage(), 1.0f), orientation);
            Path source = writeSource(jpeg, ".jpg");

            ImageCompressor.FileResult compressed = compress(
                    source, "image/jpeg", Files.size(source) - 1);
            ImageCompressor.FileResult thumbnail = thumbnail(
                    source, "image/jpeg", 60, 0.82);

            assertThat(compressed.width()).as("compressed width, orientation " + orientation)
                    .isEqualTo(80);
            assertThat(compressed.height()).as("compressed height, orientation " + orientation)
                    .isEqualTo(120);
            assertThat(thumbnail.width()).as("thumbnail width, orientation " + orientation)
                    .isEqualTo(40);
            assertThat(thumbnail.height()).as("thumbnail height, orientation " + orientation)
                    .isEqualTo(60);
            // Pixel-level rotation is asserted on the finished object, which is
            // still JPEG. The preview is WebP and this JDK has no WebP reader,
            // so its rotation is covered by the swapped dimensions above.
            assertRotatedQuadrants(ImageIO.read(compressed.path().toFile()), orientation);
        }
    }

    @Test
    void preservesSmallJpegFastPathButReportsExifOrientedDimensions() throws Exception {
        byte[] jpeg = injectExifOrientation(
                encodeJpegAtQuality(orientationTestImage(), 1.0f), 6);
        Path source = writeSource(jpeg, ".jpg");
        Path destination = temporaryDirectory.resolve("orientation-fast-copy.jpg");

        ImageCompressor.FileResult result = compressor.compress(
                source, destination, "image/jpeg", Files.size(source));

        assertThat(result.width()).isEqualTo(80);
        assertThat(result.height()).isEqualTo(120);
        assertThat(Files.readAllBytes(destination)).containsExactly(jpeg);
    }

    @Test
    void packagesBothWindowsAndLinuxNativeLibrariesAndLicenseTexts() throws Exception {
        assertThat(ImageCompressor.class.getResource(
                "/native/windows-x86_64/photolib-image.dll")).isNotNull();
        assertThat(ImageCompressor.class.getResource(
                "/native/linux-x86_64/libphotolib-image.so")).isNotNull();
        assertThat(ImageCompressor.class.getResource(
                "/native/windows-x86_64/libvips-42.dll")).isNotNull();
        assertThat(ImageCompressor.class.getResource(
                "/native/linux-x86_64/libvips-cpp.so.8.18.3")).isNotNull();
        assertThat(ImageCompressor.class.getResource(
                "/native/THIRD_PARTY_NOTICES.txt")).isNotNull();
        for (String platform : new String[]{"windows-x64", "linux-x64"}) {
            for (String manifest : new String[]{"README.md", "package.json", "versions.json"}) {
                assertThat(ImageCompressor.class.getResource(
                        "/native/licenses/sharp-libvips/" + platform + "/" + manifest))
                        .as(platform + " " + manifest)
                        .isNotNull();
            }
        }
        assertThat(resourceText("/native/licenses/libjpeg-turbo/LICENSE.md"))
                .contains("Independent JPEG Group", "Redistribution and use");
        assertThat(resourceText("/native/licenses/libjpeg-turbo/README.ijg"))
                .contains("Independent JPEG Group's JPEG software");
        assertThat(resourceText("/native/licenses/jxl/LICENSE")).contains("JPEG XL Project Authors");
        assertThat(resourceText("/native/licenses/libraw/COPYRIGHT")).contains("LibRaw LLC");
        assertThat(resourceText("/native/licenses/libraw/LICENSE.CDDL")).contains("CDDL");
        assertThat(resourceText("/native/licenses/stb/LICENSE"))
                .contains("MIT License", "Permission is hereby granted");
        assertThat(resourceText("/native/licenses/common/GPL-3.0.txt"))
                .contains("GNU GENERAL PUBLIC LICENSE");
        assertThat(resourceText("/native/licenses/common/LGPL-3.0.txt"))
                .contains("GNU LESSER GENERAL PUBLIC LICENSE");
        assertThat(resourceText("/native/licenses/common/MPL-2.0.txt"))
                .contains("Mozilla Public License Version 2.0");
    }

    @Test
    void decodesCmykJpegSourcesFromAdobeStyleExports() throws Exception {
        // Small, upright JPEGs stay on the legacy turbojpeg path (see
        // requiresVips in image_processor.zig) rather than libvips. turbojpeg
        // can only decompress a CMYK/YCCK-colorspace JPEG into CMYK packed
        // pixels, never straight into RGB; a naive TJPF_RGB request fails
        // outright. Adobe-exported CMYK JPEGs are common in a photography
        // department's intake, so the legacy path must detect the colorspace
        // and convert manually. Fixture is a real 64x64 CMYK JPEG
        // (colorspace=CMYK, 4:4:4) encoded with libjpeg-turbo from flat
        // C=200,M=150,Y=100,K=220 samples.
        byte[] cmykJpeg = java.util.Base64.getDecoder().decode(
                "/9j/7gAOQWRvYmUAZAAAAAAA/9sAQwACAQEBAQECAQEBAgICAgIEAwICAgIFBAQDBAYFBgYGBQYGBgcJCAYHCQcGBggLCAkKCgoKCgYICwwLCgwJCgoK"
                + "/8AAFAgAQABABEMRAE0RAFkRAEsRAP/EAB8AAAEFAQEBAQEBAAAAAAAAAAABAgMEBQYHCAkKC//EALUQAAIBAwMCBAMFBQQEAAABfQECAwAEEQUS"
                + "ITFBBhNRYQcicRQygZGhCCNCscEVUtHwJDNicoIJChYXGBkaJSYnKCkqNDU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6g4SF"
                + "hoeIiYqSk5SVlpeYmZqio6Slpqeoqaqys7S1tre4ubrCw8TFxsfIycrS09TV1tfY2drh4uPk5ebn6Onq8fLz9PX29/j5+v/aAA4EQwBNAFkASwAA"
                + "PwD9IK9Yrw+v1woooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooo"
                + "oooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooooo"
                + "oooooooooooooooooooooooooooooooooooooooooooooooooooooooor/2Q==");
        Path source = writeSource(cmykJpeg, ".jpg");

        // The target must be below the source size, otherwise compress() takes
        // its copy shortcut and the finished object is still CMYK — ImageIO
        // decodes those to visibly wrong colours, which is exactly what this
        // test would then be asserting against.
        ImageCompressor.FileResult compressed = compress(
                source, "image/jpeg", Files.size(source) - 1);
        ImageCompressor.FileResult preview = thumbnail(compressed.path(), "image/jpeg", 480, 0.85);

        assertThat(compressed.width()).isEqualTo(64);
        assertThat(compressed.height()).isEqualTo(64);
        assertWebp(preview.path());
        // The colour check reads the finished object: it went through the same
        // CMYK->RGB conversion and, unlike the WebP preview, this JDK can decode
        // it. The preview is only checked for being a well-formed WebP.
        BufferedImage decoded = ImageIO.read(compressed.path().toFile());
        assertThat(decoded).isNotNull();
        // Expected via libjpeg-turbo's own cmyk_to_rgb reference formula:
        // R=C*K/255≈173, G=M*K/255≈129, B=Y*K/255≈86.
        assertColorNear(decoded, decoded.getWidth() / 2, decoded.getHeight() / 2,
                new Color(173, 129, 86));
    }

    @Test
    void processesImagesThroughUnicodeFilePaths() throws Exception {
        Path source = temporaryDirectory.resolve("输入图片-活动现场.jpg");
        Path compressed = temporaryDirectory.resolve("成品图片.jpg");
        Path preview = temporaryDirectory.resolve("预览图片.jpg");
        Files.write(source, encode(noisyImage(1600, 1200), "jpg"));

        ImageCompressor.FileResult result = compressor.compress(
                source, compressed, "image/jpeg", 180_000);
        ImageCompressor.FileResult thumbnail = compressor.thumbnail(
                compressed, preview, "image/jpeg", 480, 0.6);

        assertThat(result.path()).isEqualTo(compressed);
        assertThat(result.size()).isEqualTo(Files.size(compressed)).isLessThanOrEqualTo(180_000);
        assertThat(thumbnail.path()).isEqualTo(preview);
        assertThat(thumbnail.size()).isEqualTo(Files.size(preview));
        assertThat(thumbnail.width()).isEqualTo(480);
        assertWebp(preview);
    }

    private ImageCompressor.FileResult compress(Path source, String contentType,
                                                long targetBytes) throws Exception {
        Path destination = temporaryDirectory.resolve(UUID.randomUUID()
                + ("image/png".equals(contentType) ? ".png" : ".jpg"));
        return compressor.compress(source, destination, contentType, targetBytes);
    }

    /** RIFF container with a WEBP fourcc at offset 8. */
    private void assertWebp(Path path) throws Exception {
        byte[] header = Files.readAllBytes(path);
        assertThat(new String(header, 0, 4, java.nio.charset.StandardCharsets.US_ASCII))
                .isEqualTo("RIFF");
        assertThat(new String(header, 8, 4, java.nio.charset.StandardCharsets.US_ASCII))
                .isEqualTo("WEBP");
    }

    /**
     * There is no WebP reader on this JDK, so transparency is asserted from the
     * container: a lossy WebP carrying alpha is an extended (VP8X) file with an
     * ALPH chunk, and a lossless one (VP8L) stores alpha inline.
     */
    private void assertHasAlpha(Path path) throws Exception {
        assertWebp(path);
        String body = new String(Files.readAllBytes(path),
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(body.contains("ALPH") || body.contains("VP8L"))
                .as("WebP preview carries an alpha channel")
                .isTrue();
    }

    private ImageCompressor.FileResult thumbnail(Path source, String contentType,
                                                 int maxDimension, double quality) throws Exception {
        Path destination = temporaryDirectory.resolve(UUID.randomUUID()
                + ("image/png".equals(contentType) ? ".png" : ".jpg"));
        return compressor.thumbnail(source, destination, contentType, maxDimension, quality);
    }

    private Path writeSource(byte[] bytes, String extension) throws Exception {
        Path source = temporaryDirectory.resolve(UUID.randomUUID() + extension);
        return Files.write(source, bytes);
    }

    private void writeInt(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 24);
        bytes[offset + 1] = (byte) (value >>> 16);
        bytes[offset + 2] = (byte) (value >>> 8);
        bytes[offset + 3] = (byte) value;
    }

    private void writeUnsignedShort(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 8);
        bytes[offset + 1] = (byte) value;
    }

    private void updatePngHeaderCrc(byte[] png) {
        CRC32 crc = new CRC32();
        crc.update(png, 12, 17);
        writeInt(png, 29, (int) crc.getValue());
    }

    private int findJpegStartOfFrame(byte[] jpeg) {
        for (int index = 0; index + 8 < jpeg.length; index++) {
            if ((jpeg[index] & 0xff) == 0xff &&
                    ((jpeg[index + 1] & 0xff) == 0xc0 ||
                            (jpeg[index + 1] & 0xff) == 0xc2)) {
                return index;
            }
        }
        throw new IllegalArgumentException("JPEG 中缺少 SOF 标记");
    }

    private byte[] encodeProgressiveJpeg(BufferedImage image) throws Exception {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        ImageWriter writer = writers.next();
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            var parameters = writer.getDefaultWriteParam();
            parameters.setProgressiveMode(javax.imageio.ImageWriteParam.MODE_DEFAULT);
            writer.write(null, new javax.imageio.IIOImage(image, null, null), parameters);
            output.flush();
            return bytes.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    private byte[] encodeJpegAtQuality(BufferedImage image, float quality) throws Exception {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        ImageWriter writer = writers.next();
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            var parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(quality);
            writer.write(null, new javax.imageio.IIOImage(image, null, null), parameters);
            output.flush();
            return bytes.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    private byte[] injectExifOrientation(byte[] jpeg, int orientation) throws Exception {
        ByteArrayOutputStream exifBytes = new ByteArrayOutputStream();
        try (DataOutputStream exif = new DataOutputStream(exifBytes)) {
            exif.write(new byte[]{'E', 'x', 'i', 'f', 0, 0});
            exif.write(new byte[]{'I', 'I', 0x2a, 0});
            exif.write(new byte[]{8, 0, 0, 0});
            exif.write(new byte[]{1, 0});
            exif.write(new byte[]{0x12, 0x01, 3, 0});
            exif.write(new byte[]{1, 0, 0, 0});
            exif.write(new byte[]{(byte) orientation, 0, 0, 0});
            exif.write(new byte[]{0, 0, 0, 0});
        }
        byte[] payload = exifBytes.toByteArray();
        ByteArrayOutputStream result = new ByteArrayOutputStream(jpeg.length + payload.length + 4);
        try (DataOutputStream output = new DataOutputStream(result)) {
            output.write(jpeg, 0, 2);
            output.writeByte(0xff);
            output.writeByte(0xe1);
            output.writeShort(payload.length + 2);
            output.write(payload);
            output.write(jpeg, 2, jpeg.length - 2);
        }
        return result.toByteArray();
    }

    private BufferedImage orientationTestImage() {
        BufferedImage image = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(Color.RED);
            graphics.fillRect(0, 0, 60, 40);
            graphics.setColor(Color.GREEN);
            graphics.fillRect(60, 0, 60, 40);
            graphics.setColor(Color.BLUE);
            graphics.fillRect(0, 40, 60, 40);
            graphics.setColor(Color.YELLOW);
            graphics.fillRect(60, 40, 60, 40);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    private void assertRotatedQuadrants(BufferedImage image, int orientation) {
        Color[] expected = orientation == 6
                ? new Color[]{Color.BLUE, Color.RED, Color.YELLOW, Color.GREEN}
                : new Color[]{Color.GREEN, Color.YELLOW, Color.RED, Color.BLUE};
        assertColorNear(image, image.getWidth() / 4, image.getHeight() / 4, expected[0]);
        assertColorNear(image, image.getWidth() * 3 / 4, image.getHeight() / 4, expected[1]);
        assertColorNear(image, image.getWidth() / 4, image.getHeight() * 3 / 4, expected[2]);
        assertColorNear(image, image.getWidth() * 3 / 4,
                image.getHeight() * 3 / 4, expected[3]);
    }

    private void assertColorNear(BufferedImage image, int x, int y, Color expected) {
        Color actual = new Color(image.getRGB(x, y));
        int distance = Math.abs(actual.getRed() - expected.getRed())
                + Math.abs(actual.getGreen() - expected.getGreen())
                + Math.abs(actual.getBlue() - expected.getBlue());
        assertThat(distance)
                .as("RGB distance at (%s,%s): actual=%s expected=%s", x, y, actual, expected)
                .isLessThan(90);
    }

    private byte[] encodeProgressivePng(BufferedImage image) throws Exception {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("png");
        ImageWriter writer = writers.next();
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            var parameters = writer.getDefaultWriteParam();
            parameters.setProgressiveMode(javax.imageio.ImageWriteParam.MODE_DEFAULT);
            writer.write(null, new javax.imageio.IIOImage(image, null, null), parameters);
            output.flush();
            return bytes.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    private Path writeStreamingRgbPng(int width, int height) throws Exception {
        return writeStreamingPng(width, height, 3);
    }

    private Path writeStreamingRgbaPng(int width, int height) throws Exception {
        return writeStreamingPng(width, height, 4);
    }

    private Path writeStreamingPng(int width, int height, int channels) throws Exception {
        Path compressedPixels = temporaryDirectory.resolve("large-image-idat.bin");
        byte[] row = new byte[Math.multiplyExact(width, channels) + 1];
        if (channels == 4) {
            for (int x = 0; x < width; x++) {
                row[1 + x * channels + 3] = (byte) 128;
            }
        }
        try (OutputStream file = Files.newOutputStream(compressedPixels);
             DeflaterOutputStream deflated = new DeflaterOutputStream(
                     file, new Deflater(Deflater.BEST_SPEED), 64 * 1024)) {
            for (int y = 0; y < height; y++) {
                row[1] = (byte) y;
                deflated.write(row);
            }
        }

        Path png = temporaryDirectory.resolve(
                "large-" + width + "x" + height + "-" + channels + "ch.png");
        try (DataOutputStream output = new DataOutputStream(Files.newOutputStream(png))) {
            output.write(new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47,
                    0x0d, 0x0a, 0x1a, 0x0a});
            ByteArrayOutputStream headerBytes = new ByteArrayOutputStream(13);
            try (DataOutputStream header = new DataOutputStream(headerBytes)) {
                header.writeInt(width);
                header.writeInt(height);
                header.writeByte(8);
                header.writeByte(channels == 4 ? 6 : 2);
                header.writeByte(0);
                header.writeByte(0);
                header.writeByte(0);
            }
            writePngChunk(output, "IHDR", headerBytes.toByteArray());
            writePngFileChunk(output, "IDAT", compressedPixels);
            writePngChunk(output, "IEND", new byte[0]);
        }
        return png;
    }

    private void writePngChunk(DataOutputStream output, String type, byte[] data)
            throws Exception {
        byte[] typeBytes = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        output.writeInt(data.length);
        output.write(typeBytes);
        output.write(data);
        output.writeInt((int) crc.getValue());
    }

    private void writePngFileChunk(DataOutputStream output, String type, Path data)
            throws Exception {
        long size = Files.size(data);
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("测试 PNG IDAT 过大");
        }
        byte[] typeBytes = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        output.writeInt((int) size);
        output.write(typeBytes);
        try (var input = Files.newInputStream(data)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) continue;
                output.write(buffer, 0, read);
                crc.update(buffer, 0, read);
            }
        }
        output.writeInt((int) crc.getValue());
    }

    private String resourceText(String path) throws Exception {
        try (var input = ImageCompressorTests.class.getResourceAsStream(path)) {
            assertThat(input).as(path).isNotNull();
            return new String(input.readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private BufferedImage noisyImage(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int red = (x * 31 + y) & 255;
                int green = (x + y * 17) & 255;
                int blue = (x * y) & 255;
                pixels[y * width + x] = (red << 16) | (green << 8) | blue;
            }
        }
        return image;
    }

    private byte[] encode(BufferedImage image, String format) throws Exception {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            ImageIO.write(image, format, output);
            return output.toByteArray();
        }
    }
}
