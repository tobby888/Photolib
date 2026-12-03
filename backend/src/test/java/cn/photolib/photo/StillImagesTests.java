package cn.photolib.photo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StillImagesTests {

    @Test
    void sniffsJpegPngAndGifSignatures() throws Exception {
        assertThat(StillImages.Format.sniff(encode(image(4, 4, false), "jpeg"))).isEqualTo(StillImages.Format.JPEG);
        assertThat(StillImages.Format.sniff(encode(image(4, 4, true), "png"))).isEqualTo(StillImages.Format.PNG);
        assertThat(StillImages.Format.sniff(offsetFrameGif())).isEqualTo(StillImages.Format.GIF);
        assertThat(StillImages.Format.sniff("RIFF....WEBP".getBytes(StandardCharsets.US_ASCII))).isNull();
        assertThat(StillImages.Format.sniff(new byte[0])).isNull();
    }

    @Test
    void reencodesJpegAndDropsTrailingPayload() throws Exception {
        ByteArrayOutputStream source = new ByteArrayOutputStream();
        source.write(encode(image(320, 240, false), "jpeg"));
        source.write("TRAILING-PAYLOAD".getBytes(StandardCharsets.US_ASCII));

        StillImages.Normalized normalized = StillImages.normalize(source.toByteArray(),
                StillImages.Format.JPEG, StillImages.Format.JPEG, 1024, 90, true);

        assertThat(normalized.width()).isEqualTo(320);
        assertThat(normalized.height()).isEqualTo(240);
        assertThat(StillImages.Format.sniff(normalized.bytes())).isEqualTo(StillImages.Format.JPEG);
        assertThat(new String(normalized.bytes(), StandardCharsets.ISO_8859_1)).doesNotContain("TRAILING-PAYLOAD");
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(normalized.bytes()));
        assertThat(decoded.getWidth()).isEqualTo(320);
    }

    @Test
    void keepsPngTransparencyOnlyWhenAsked() throws Exception {
        byte[] png = encode(image(16, 16, true), "png");

        BufferedImage kept = decode(StillImages.normalize(png, StillImages.Format.PNG,
                StillImages.Format.PNG, 1024, 90, true));
        BufferedImage dropped = decode(StillImages.normalize(png, StillImages.Format.PNG,
                StillImages.Format.PNG, 1024, 90, false));

        assertThat(kept.getColorModel().hasAlpha()).isTrue();
        assertThat(new Color(kept.getRGB(1, 1), true).getAlpha()).isEqualTo(80);
        assertThat(dropped.getColorModel().hasAlpha()).isFalse();
    }

    @Test
    void transcodesPngToJpeg() throws Exception {
        StillImages.Normalized normalized = StillImages.normalize(encode(image(16, 8, true), "png"),
                StillImages.Format.PNG, StillImages.Format.JPEG, 1024, 75, true);

        assertThat(StillImages.Format.sniff(normalized.bytes())).isEqualTo(StillImages.Format.JPEG);
        assertThat(decode(normalized).getWidth()).isEqualTo(16);
    }

    @Test
    void rejectsOversizedCanvasBeforeDecoding() throws Exception {
        byte[] wide = encode(image(1025, 1, false), "png");

        assertThatThrownBy(() -> StillImages.normalize(wide, StillImages.Format.PNG,
                StillImages.Format.PNG, 1024, 90, true))
                .isInstanceOfSatisfying(StillImages.TooLargeException.class, exception -> {
                    assertThat(exception.width()).isEqualTo(1025);
                    assertThat(exception.height()).isEqualTo(1);
                });
    }

    @Test
    void rejectsContentThatIsNotTheDeclaredFormat() throws Exception {
        byte[] png = encode(image(8, 8, false), "png");
        byte[] truncated = java.util.Arrays.copyOf(encode(image(64, 64, false), "jpeg"), 200);

        assertThatThrownBy(() -> StillImages.normalize(png, StillImages.Format.JPEG,
                StillImages.Format.JPEG, 1024, 90, true))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(StillImages.TooLargeException.class);
        assertThatThrownBy(() -> StillImages.normalize(truncated, StillImages.Format.JPEG,
                StillImages.Format.JPEG, 1024, 90, true))
                .isInstanceOf(IOException.class);
    }

    @Test
    void gifFirstFrameIsPlacedAtItsOffsetOnATransparentCanvas(@TempDir Path directory) throws Exception {
        Path gif = Files.write(directory.resolve("offset.gif"), offsetFrameGif());
        Path png = directory.resolve("first-frame.png");

        GifFirstFrame.writePng(gif, png);

        BufferedImage frame = ImageIO.read(png.toFile());
        assertThat(frame.getWidth()).isEqualTo(4);
        assertThat(frame.getHeight()).isEqualTo(4);
        assertThat(new Color(frame.getRGB(0, 0), true).getAlpha()).isZero();
        assertThat(new Color(frame.getRGB(2, 2), true)).isEqualTo(new Color(255, 0, 0, 255));
        assertThat(new Color(frame.getRGB(3, 3), true)).isEqualTo(new Color(255, 0, 0, 255));
    }

    /**
     * 4×4 的逻辑画布上只有一帧 2×2 的红块，贴在 (2, 2)，调色板 0 号色声明为透明。手工编码：
     * 两色全局调色板，LZW 最小码长 2，码流为 CLEAR,1,1,1,1,EOI（第 5 个码起码长升到 4 位）。
     */
    private static byte[] offsetFrameGif() throws IOException {
        ByteArrayOutputStream gif = new ByteArrayOutputStream();
        gif.write("GIF89a".getBytes(StandardCharsets.US_ASCII));
        gif.write(new byte[] {4, 0, 4, 0, (byte) 0x80, 0, 0});           // 逻辑画布 4×4，2 色全局调色板
        gif.write(new byte[] {0, 0, 0, (byte) 255, 0, 0});                // 0 = 黑，1 = 红
        gif.write(new byte[] {0x21, (byte) 0xf9, 4, 1, 0, 0, 0, 0});      // 图形控制扩展：0 号色透明
        gif.write(new byte[] {0x2c, 2, 0, 2, 0, 2, 0, 2, 0, 0});         // 图像描述符：(2,2) 起 2×2
        gif.write(new byte[] {2, 3, 0x4c, 0x12, 0x05, 0});                // LZW 数据
        gif.write(0x3b);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(gif.toByteArray()));
        assertThat(decoded).as("手工编码的 GIF 应能被 JDK 解码").isNotNull();
        return gif.toByteArray();
    }

    private static BufferedImage image(int width, int height, boolean alpha) {
        BufferedImage image = new BufferedImage(width, height,
                alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) image.setRGB(x, y, new Color(38, 103, 178).getRGB());
        }
        if (alpha) image.setRGB(1, 1, new Color(20, 40, 60, 80).getRGB());
        return image;
    }

    private static byte[] encode(BufferedImage image, String format) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, format, output)).isTrue();
        return output.toByteArray();
    }

    private static BufferedImage decode(StillImages.Normalized normalized) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(normalized.bytes()));
    }
}
