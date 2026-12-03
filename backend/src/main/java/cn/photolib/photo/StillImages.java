package cn.photolib.photo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * 原样保存的小图（头像、站点图标、占位图）的解码校验与重新编码，交给原生 libvips 组件。
 *
 * <p>重新编码的目的是只信任解码出来的像素：原文件里的元数据、夹带的数据都不会落盘。
 * 只运行声明格式对应的解码器；画布尺寸在解码像素之前就按上限拒绝；输出统一为 8 位 sRGB。</p>
 *
 * <p>这里以前用 JDK ImageIO / Java2D。GraalVM Native Image 在 macOS 上不提供 AWT
 * （AWT 的 JNI 注册只覆盖 Linux / Windows），这些上传在 macOS 原生镜像里会直接失败；
 * 改走原生组件后，JVM 与各平台原生镜像用的是同一套解码器和编码器。</p>
 */
public final class StillImages {
    private static final byte[] PNG_SIGNATURE = {
            (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a
    };

    private StillImages() {
    }

    public enum Format {
        JPEG("image/jpeg"),
        PNG("image/png"),
        GIF("image/gif");

        private final String contentType;

        Format(String contentType) {
            this.contentType = contentType;
        }

        public String contentType() {
            return contentType;
        }

        /** 按文件头识别格式；不是 JPEG / PNG / GIF 时返回 {@code null}。 */
        public static Format sniff(byte[] bytes) {
            if (bytes == null) return null;
            if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xff
                    && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff) {
                return JPEG;
            }
            if (bytes.length >= PNG_SIGNATURE.length
                    && Arrays.equals(PNG_SIGNATURE, Arrays.copyOf(bytes, PNG_SIGNATURE.length))) {
                return PNG;
            }
            if (bytes.length >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F'
                    && bytes[3] == '8' && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a') {
                return GIF;
            }
            return null;
        }
    }

    /** @param width 源图画布宽度（输出不缩放，与之相同） */
    public record Normalized(byte[] bytes, int width, int height) {
    }

    /** 画布超出调用方给的尺寸上限；在解码像素之前判定。 */
    public static final class TooLargeException extends IOException {
        private final int width;
        private final int height;

        TooLargeException(int width, int height) {
            super("图片尺寸 " + width + " × " + height + " 超出上限");
            this.width = width;
            this.height = height;
        }

        public int width() {
            return width;
        }

        public int height() {
            return height;
        }
    }

    /**
     * @param maxDimension 单边像素上限
     * @param jpegQuality  输出为 JPEG 时的质量（1–100）；输出 PNG 时不用
     * @param keepAlpha    输出为 PNG 时是否保留透明通道；JPEG 一律去掉
     * @throws TooLargeException 画布超出 {@code maxDimension}
     * @throws IOException       不是声明格式的图片、内容损坏或无法编码
     */
    public static Normalized normalize(byte[] source, Format input, Format output, int maxDimension,
                                       int jpegQuality, boolean keepAlpha) throws IOException {
        if (output == Format.GIF) {
            throw new IllegalArgumentException("不支持输出 GIF");
        }
        Path directory = Files.createTempDirectory("photolib-still-");
        Path sourceFile = directory.resolve("source");
        Path normalizedFile = directory.resolve("normalized");
        try {
            Files.write(sourceFile, source);
            NativeImageProcessor.NormalizedFile normalized = NativeImageProcessor.instance().normalize(
                    sourceFile, normalizedFile, input.contentType(), output.contentType(),
                    maxDimension, (long) maxDimension * maxDimension, jpegQuality, keepAlpha);
            return new Normalized(Files.readAllBytes(normalizedFile), normalized.width(), normalized.height());
        } finally {
            Files.deleteIfExists(normalizedFile);
            Files.deleteIfExists(sourceFile);
            Files.deleteIfExists(directory);
        }
    }
}
