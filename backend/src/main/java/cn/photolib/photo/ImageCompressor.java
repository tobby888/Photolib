package cn.photolib.photo;

import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.performance.PerformanceMonitor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

@Component
@ImportRuntimeHints(NativeImageProcessor.Hints.class)
public class ImageCompressor {
    /** Every preview is encoded into this container; see {@link #thumbnail}. */
    public static final String PREVIEW_CONTENT_TYPE = "image/webp";
    /** File extension matching {@link #PREVIEW_CONTENT_TYPE}. */
    public static final String PREVIEW_EXTENSION = ".webp";

    static final long MAX_PIXELS = 1_000_000_000L;
    static final int MAX_DIMENSION = 100_000;
    static final long MAX_INPUT_BYTES = 100L * 1024 * 1024;

    private final NativeImageProcessor nativeProcessor;
    /** 管理员面板「性能分析」：每次压缩 / 生成缩略图的耗时。单元测试里直接 new 出来时为空。 */
    private volatile PerformanceMonitor performance;

    public ImageCompressor() {
        this(NativeImageProcessor.instance());
    }

    ImageCompressor(NativeImageProcessor nativeProcessor) {
        this.nativeProcessor = nativeProcessor;
    }

    @Autowired(required = false)
    public void setPerformanceMonitor(PerformanceMonitor performance) {
        this.performance = performance;
    }

    /**
     * Parses the image with the native decoder/header pipeline and enforces the
     * same dimension/pixel safety limits as normal processing, without writing
     * or changing a single source byte.
     */
    public ImageInfo validateStructure(Path source, String contentType) throws IOException {
        requireSafeInputSize(source);
        NativeImageProcessor.Dimensions dimensions =
                dimensions(source, contentType, AnimatedImages.inspect(source, contentType));
        if (dimensions.width() <= 0 || dimensions.height() <= 0) {
            throw new IOException("图片尺寸无效");
        }
        return new ImageInfo(dimensions.width(), dimensions.height(), contentType);
    }

    public FileResult compress(Path source, Path destination, String contentType,
                               long targetBytes) throws IOException {
        long started = System.nanoTime();
        FileResult result = null;
        try {
            result = doCompress(source, destination, contentType, targetBytes);
            return result;
        } finally {
            report(PerformanceMonitor.IMAGE_COMPRESS, started, source, contentType, result);
        }
    }

    /**
     * 单图下载或 ZIP 解包后的本地文件由处理线程独占，直到成品和预览均已使用完才会清理。
     * 无需编码时直接借用源路径，仍检查尺寸，省去任务目录中的整份副本。
     */
    FileResult prepareUpload(Path source, Path destination, String contentType,
                             long targetBytes, AnimatedImages.Info animation) throws IOException {
        if (ImageUploadPolicy.RAW.equals(contentType) || (!animation.keepAsIs() && Files.size(source) > targetBytes)) {
            return compress(source, destination, contentType, targetBytes);
        }
        long started = System.nanoTime();
        FileResult result = null;
        try {
            long size = requireSafeInputSize(source);
            var dimensions = dimensions(source, contentType, animation);
            result = new FileResult(source, size, dimensions.width(), dimensions.height(), contentType);
            return result;
        } finally {
            report(PerformanceMonitor.IMAGE_COMPRESS, started, source, contentType, result);
        }
    }

    private FileResult doCompress(Path source, Path destination, String contentType,
                                  long targetBytes) throws IOException {
        if (targetBytes <= 0) {
            throw new IllegalArgumentException("目标图片大小必须大于 0");
        }
        requireDistinctPaths(source, destination);
        long sourceSize = requireSafeInputSize(source);
        AnimatedImages.Info animation = AnimatedImages.inspect(source, contentType);
        if (animation.keepAsIs()) return doKeepAsIs(source, destination, contentType, animation);
        // RAW 即便小于目标体积也要解码。直接在原生转换时控制 JPEG 大小，避免二次有损编码。
        if (!ImageUploadPolicy.RAW.equals(contentType)) {
            NativeImageProcessor.Dimensions dimensions = nativeProcessor.dimensions(source, contentType);
            if (sourceSize <= targetBytes) {
                Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
                return new FileResult(destination, Files.size(destination), dimensions.width(),
                        dimensions.height(), contentType);
            }
        }
        NativeImageProcessor.ProcessedFile processed = nativeProcessor.compress(
                source, destination, contentType, targetBytes);
        validateOutput(processed);
        return new FileResult(processed.path(), processed.length(), processed.width(),
                processed.height(), ImageUploadPolicy.finishedType(contentType));
    }

    /**
     * 动图的成品图：原样复制，不做质量压缩，也不受成品目标体积约束（上限仍是上传上限）。
     * 尺寸照样过安全检查：GIF 由 {@link AnimatedImages} 读画布，APNG 由原生层读 IHDR。
     */
    public FileResult keepAsIs(Path source, Path destination, String contentType,
                               AnimatedImages.Info animation) throws IOException {
        long started = System.nanoTime();
        FileResult result = null;
        try {
            requireDistinctPaths(source, destination);
            requireSafeInputSize(source);
            result = doKeepAsIs(source, destination, contentType, animation);
            return result;
        } finally {
            report(PerformanceMonitor.IMAGE_COMPRESS, started, source, contentType, result);
        }
    }

    private FileResult doKeepAsIs(Path source, Path destination, String contentType,
                                  AnimatedImages.Info animation) throws IOException {
        NativeImageProcessor.Dimensions dimensions = dimensions(source, contentType, animation);
        Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
        return new FileResult(destination, Files.size(destination), dimensions.width(),
                dimensions.height(), contentType);
    }

    private NativeImageProcessor.Dimensions dimensions(Path source, String contentType,
                                                       AnimatedImages.Info animation) throws IOException {
        if (animation.gif()) {
            return new NativeImageProcessor.Dimensions(animation.width(), animation.height());
        }
        return nativeProcessor.dimensions(source, contentType);
    }

    /**
     * Encodes a preview. The output container is {@link #PREVIEW_CONTENT_TYPE}
     * regardless of the source: previews are re-encoded from scratch, and WebP
     * is both smaller and better looking than re-using the source format. A
     * 480px preview of a real photo measures ~20 KB as WebP against ~30 KB as
     * JPEG at matched quality and ~305 KB as lossless PNG, and WebP carries
     * alpha so transparent sources need no separate path.
     *
     * <p>The returned {@code contentType} is the preview's, not the source's.
     * Callers must persist and serve that value.</p>
     */
    public FileResult thumbnail(Path source, Path destination, String contentType,
                                int maxDimension, double compressionRatio) throws IOException {
        long started = System.nanoTime();
        FileResult result = null;
        try {
            result = doThumbnail(source, destination, contentType, maxDimension, compressionRatio);
            return result;
        } finally {
            report(PerformanceMonitor.IMAGE_THUMBNAIL, started, source, contentType, result);
        }
    }

    /**
     * 记一次图片处理的耗时，附上源文件大小、格式和输出尺寸，方便判断慢是因为图大还是机器慢。
     * 统计本身出任何问题都不能让图片处理失败。
     */
    private void report(String key, long started, Path source, String contentType, FileResult result) {
        PerformanceMonitor monitor = performance;
        if (monitor == null) return;
        try {
            long elapsed = System.nanoTime() - started;
            long sourceBytes = -1;
            try {
                sourceBytes = Files.size(source);
            } catch (IOException ignored) {
                // 源文件已被清理时不影响记录。
            }
            String detail = "源 " + contentType + " " + sourceBytes + " B"
                    + (result == null ? "，处理失败"
                    : " → " + result.width() + "×" + result.height() + " " + result.size() + " B");
            monitor.recordImage(key, elapsed, result != null, detail);
        } catch (RuntimeException ignored) {
            // 同上：只是统计。
        }
    }

    private FileResult doThumbnail(Path source, Path destination, String contentType,
                                   int maxDimension, double compressionRatio) throws IOException {
        if (compressionRatio <= 0 || compressionRatio > 1) {
            throw new IllegalArgumentException("预览图压缩比率必须大于 0 且不超过 1");
        }
        if (maxDimension <= 0) {
            throw new IllegalArgumentException("预览图最大边长必须大于 0");
        }
        requireDistinctPaths(source, destination);
        requireSafeInputSize(source);
        if (AnimatedImages.GIF.equals(contentType)) {
            return gifThumbnail(source, destination, maxDimension, compressionRatio);
        }
        // APNG 不用特殊处理：libvips 只读 IDAT，也就是默认图像（通常就是第一帧）。
        NativeImageProcessor.ProcessedFile processed = nativeProcessor.thumbnail(
                source, destination, contentType, PREVIEW_CONTENT_TYPE, maxDimension,
                compressionRatio);
        validateOutput(processed);
        return new FileResult(processed.path(), processed.length(), processed.width(),
                processed.height(), PREVIEW_CONTENT_TYPE);
    }

    /** GIF 的静态首帧缩略图：首帧先存成 PNG（见 {@link GifFirstFrame}），再走原生 WebP 编码。 */
    private FileResult gifThumbnail(Path source, Path destination, int maxDimension,
                                    double compressionRatio) throws IOException {
        AnimatedImages.inspectGif(source);
        Path firstFrame = destination.resolveSibling(destination.getFileName() + ".first-frame.png");
        try {
            GifFirstFrame.writePng(source, firstFrame);
            requireSafeInputSize(firstFrame);
            NativeImageProcessor.ProcessedFile processed = nativeProcessor.thumbnail(
                    firstFrame, destination, AnimatedImages.PNG, PREVIEW_CONTENT_TYPE, maxDimension,
                    compressionRatio);
            validateOutput(processed);
            return new FileResult(processed.path(), processed.length(), processed.width(),
                    processed.height(), PREVIEW_CONTENT_TYPE);
        } finally {
            Files.deleteIfExists(firstFrame);
        }
    }

    private void requireDistinctPaths(Path source, Path destination) throws IOException {
        Path normalizedSource = source.toAbsolutePath().normalize();
        Path normalizedDestination = destination.toAbsolutePath().normalize();
        if (normalizedSource.equals(normalizedDestination)) {
            throw new IllegalArgumentException("原图和输出图片路径不能相同");
        }
        Path parent = normalizedDestination.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("输出图片路径缺少父目录");
        }
        Files.createDirectories(parent);
    }

    private long requireSafeInputSize(Path source) throws IOException {
        long size = Files.size(source);
        if (size <= 0 || size > MAX_INPUT_BYTES) {
            throw new IOException("图片为空或超过 100 MiB 安全上限");
        }
        return size;
    }

    private void validateOutput(NativeImageProcessor.ProcessedFile processed) throws IOException {
        long actual = Files.size(processed.path());
        if (actual != processed.length()) {
            throw new IOException("原生图片输出大小不一致");
        }
    }

    public record FileResult(Path path, long size, int width, int height, String contentType) {
    }

    public record ImageInfo(int width, int height, String contentType) {
    }
}
