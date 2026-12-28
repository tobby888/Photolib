package cn.photolib.photo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.color.ColorSpace;
import java.awt.color.ICC_Profile;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class PhotoMetadataReaderTests {
    @Test
    void keepsOnlyAllowedExifAndReadsTheFinishedProfile(@TempDir Path dir) throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
        byte[] jpeg = bytes.toByteArray();
        byte[] profile = ICC_Profile.getInstance(ColorSpace.CS_sRGB).getData();
        byte[] withProfile = ByteBuffer.allocate(jpeg.length + 18 + profile.length)
                .put(jpeg, 0, 2).putShort((short) 0xffe2).putShort((short) (16 + profile.length))
                .put("ICC_PROFILE\0\1\1".getBytes(StandardCharsets.US_ASCII)).put(profile)
                .put(jpeg, 2, jpeg.length - 2).array();
        Path source = Files.write(dir.resolve("original.jpg"), ExifFixture.withExif(withProfile));
        var info = PhotoMetadataReader.readPath(source, "image/jpeg");
        assertThat(info.bitDepth()).isEqualTo(8);
        assertThat(info.iccProfile()).isNotBlank();
        assertThat(info.capture().model()).isEqualTo("Camera");
        assertThat(info.capture().exposureSeconds()).isEqualTo(1.0 / 250);
        assertThat(info.capture().iso()).isEqualTo(640);
        assertThat(info.capture().colorSpace()).isEqualTo("sRGB");
        assertThat(info.toJson()).doesNotContain("Private", "Secret!", "serial", "gps");
        assertThat(PhotoTechnicalInfo.fromJson(info.toJson())).isEqualTo(info);

        Path processed = Files.write(dir.resolve("processed.jpg"), jpeg);
        var result = new ImageCompressor.FileResult(processed, jpeg.length, 2, 2, "image/jpeg");
        var saved = PhotoMetadataReader.uploaded(source, Files.size(source), result.contentType(), result, AnimatedImages.Info.STILL);
        assertThat(saved.capture()).isEqualTo(info.capture());
        assertThat(saved.iccProfile()).isNull();
    }

    @Test
    void readsIndexedPngWithTransparencyAndUncompressedExif() throws Exception {
        var bytes = png(4, 3);
        chunk(bytes, "eXIf", ExifFixture.tiff());
        chunk(bytes, "tRNS", new byte[]{0, -1});
        chunk(bytes, "iCCP", "Display P3\0\0".getBytes(StandardCharsets.US_ASCII));
        chunk(bytes, "IDAT", new byte[0]);
        var info = readPng(bytes);
        assertThat(info.bitDepth()).isEqualTo(4);
        assertThat(info.indexed()).isTrue();
        assertThat(info.hasAlpha()).isTrue();
        assertThat(info.iccProfile()).isEqualTo("Display P3");
        assertThat(info.capture().iso()).isEqualTo(640);
        assertThat(info.frames()).isNull();
    }

    @Test
    void keepsCameraCoordinatesInStaticPngButNotForAnimations() throws Exception {
        var bytes = png(8, 2, 1200, 800);
        chunk(bytes, "eXIf", ExifFixture.tiff(1200, 800, 2));
        var still = new ByteArrayOutputStream();
        bytes.writeTo(still);
        chunk(still, "IDAT", new byte[0]);
        assertThat(readPng(still).focusAreas()).containsExactly(
                new FocusArea(FocusArea.Kind.POSITION, .75, .5, .1, .1));

        chunk(bytes, "acTL", ByteBuffer.allocate(8).putInt(2).array());
        chunk(bytes, "IDAT", new byte[]{42});
        chunk(bytes, "IEND", new byte[0]);
        assertThat(readPng(bytes).focusAreas()).isEmpty();
    }

    @Test
    void sumsApngFrameDelaysWithTheSameLowerBoundAsThePlayer() throws Exception {
        var bytes = png(16, 6);
        chunk(bytes, "acTL", ByteBuffer.allocate(8).putInt(2).array());
        chunk(bytes, "fcTL", ByteBuffer.allocate(26).putInt(20, 1 << 16).array()); // 分母 0 → 100，10ms → 100ms
        chunk(bytes, "IDAT", new byte[]{42});
        chunk(bytes, "fcTL", ByteBuffer.allocate(26).putInt(20, (1 << 16) | 4).array()); // 250ms
        chunk(bytes, "IEND", new byte[0]);
        var info = readPng(bytes);
        assertThat(info.frames()).isEqualTo(2);
        assertThat(info.durationMs()).isEqualTo(350);
        assertThat(info.bitDepth()).isEqualTo(16);
        assertThat(info.hasAlpha()).isTrue();
        assertThat(info.indexed()).isFalse();
        assertThat(readPng(AnimatedFixtures.withActl(AnimatedFixtures.noisyPng(2, 2), 3, false))
                .durationMs()).isNull();
    }

    @Test
    void gifWithoutExplicitDelaysMatchesThePlayer() throws Exception {
        byte[] bytes = AnimatedFixtures.gif(4, 4, Color.GREEN, Color.BLUE);
        var info = PhotoMetadataReader.read(new ByteArrayInputStream(bytes), "image/gif");
        assertThat(info.indexed()).isTrue();
        assertThat(info.bitDepth()).isBetween(1, 8);
        assertThat(info.frames()).isEqualTo(2);
        assertThat(info.durationMs()).isEqualTo(200);
    }

    @Test
    void truncatedOrUnsupportedFilesDoNotBreakTheProcessingPipeline(@TempDir Path dir) throws Exception {
        Path path = Files.write(dir.resolve("broken"), new byte[]{(byte) 0xff, (byte) 0xd8});
        for (String type : new String[]{"image/jpeg", "image/png", "image/gif", "image/unknown"}) {
            assertThat(PhotoMetadataReader.readPath(path, type).bitDepth()).isNull();
        }
        assertThat(PhotoTechnicalInfo.fromJson("not-json")).isNull();
    }

    private static ByteArrayOutputStream png(int depth, int type) throws IOException {
        return png(depth, type, 1, 1);
    }

    private static ByteArrayOutputStream png(int depth, int type, int width, int height) throws IOException {
        var bytes = new ByteArrayOutputStream();
        new DataOutputStream(bytes).writeLong(0x89504e470d0a1a0aL);
        chunk(bytes, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte) depth).put((byte) type).array());
        return bytes;
    }

    private static void chunk(ByteArrayOutputStream bytes, String name, byte[] data) throws IOException {
        var out = new DataOutputStream(bytes);
        out.writeInt(data.length);
        out.writeBytes(name);
        out.write(data);
        out.writeInt(0); // 结构读取不校验 CRC
    }

    private static PhotoTechnicalInfo readPng(ByteArrayOutputStream bytes) throws IOException {
        return readPng(bytes.toByteArray());
    }

    private static PhotoTechnicalInfo readPng(byte[] bytes) throws IOException {
        return PhotoMetadataReader.read(new ByteArrayInputStream(bytes), "image/png");
    }
}
