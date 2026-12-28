package cn.photolib.photo;

import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.common.upload.UnprocessableImageException;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Structure;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

final class NativeImageProcessor {
    private static final int FORMAT_JPEG = 1;
    private static final int FORMAT_PNG = 2;
    private static final int FORMAT_WEBP = 3;
    private static final int FORMAT_GIF = 4;
    private static final int FORMAT_RAW = 5;
    private static final int OP_COMPRESS = 1;
    private static final int OP_THUMBNAIL = 2;
    private static final int ERROR_CAPACITY = 256;
    /** photolib_normalize_file：画布超出调用方给的尺寸上限。 */
    private static final int STATUS_TOO_LARGE = 2;

    private final NativeLibrary library;

    private NativeImageProcessor(NativeLibrary library) {
        this.library = library;
    }

    static NativeImageProcessor instance() {
        return Holder.INSTANCE;
    }

    Dimensions dimensions(Path source, String contentType) throws IOException {
        NativeDimensions result = new NativeDimensions();
        int status = library.photolib_dimensions_file(nativePath(source), format(contentType), result);
        result.read();
        if (status != 0) {
            throw failure(result.errorMessage);
        }
        return new Dimensions(result.width, result.height);
    }

    ProcessedFile compress(Path source, Path destination, String contentType,
                           long targetBytes) throws IOException {
        return processFile(source, destination, contentType, ImageUploadPolicy.finishedType(contentType), OP_COMPRESS,
                targetBytes, 0, 0);
    }

    /**
     * @param previewContentType the container to encode into, which for a
     *                           preview need not match the source
     */
    ProcessedFile thumbnail(Path source, Path destination, String contentType,
                            String previewContentType, int maxDimension,
                            double quality) throws IOException {
        return processFile(source, destination, contentType, previewContentType, OP_THUMBNAIL,
                0, maxDimension, quality);
    }

    private ProcessedFile processFile(Path source, Path destination, String contentType,
                                      String outputContentType, int operation, long targetBytes,
                                      int maxDimension, double quality) throws IOException {
        NativeFileResult result = new NativeFileResult();
        int status = library.photolib_process_file(nativePath(source), nativePath(destination),
                format(contentType), format(outputContentType), operation, targetBytes,
                maxDimension, quality, result);
        result.read();
        if (status != 0) {
            throw failure(result.errorMessage);
        }
        if (result.length <= 0 || !Files.isRegularFile(destination)) {
            throw new IOException("原生图片处理器未生成有效的本地文件");
        }
        return new ProcessedFile(destination, result.length, result.width, result.height);
    }

    /**
     * 原样保存的小图（头像、站点图标、占位图、GIF 首帧）重新编码，见 {@link StillImages}。
     *
     * @param contentType       源图格式：JPEG / PNG / GIF，只用对应格式的解码器
     * @param outputContentType 输出格式：JPEG / PNG
     * @throws StillImages.TooLargeException 画布超出 {@code maxDimension} / {@code maxPixels}，
     *                                       在解码像素之前判定
     */
    NormalizedFile normalize(Path source, Path destination, String contentType,
                             String outputContentType, int maxDimension, long maxPixels,
                             int jpegQuality, boolean keepAlpha) throws IOException {
        NativeNormalizeResult result = new NativeNormalizeResult();
        int status = library.photolib_normalize_file(nativePath(source), nativePath(destination),
                format(contentType), format(outputContentType), maxDimension, maxPixels,
                jpegQuality, keepAlpha ? 1 : 0, result);
        result.read();
        if (status == STATUS_TOO_LARGE) {
            throw new StillImages.TooLargeException(result.width, result.height);
        }
        if (status != 0) {
            throw failure(result.errorMessage);
        }
        if (!Files.isRegularFile(destination) || Files.size(destination) <= 0) {
            throw new IOException("原生图片处理器未生成有效的本地文件");
        }
        return new NormalizedFile(destination, result.width, result.height);
    }

    private byte[] nativePath(Path path) {
        String value = path.toAbsolutePath().normalize().toString();
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("本地图片路径包含非法字符");
        }
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        byte[] terminated = java.util.Arrays.copyOf(encoded, encoded.length + 1);
        terminated[encoded.length] = 0;
        return terminated;
    }

    private int format(String contentType) {
        return switch (contentType) {
            case "image/jpeg" -> FORMAT_JPEG;
            case "image/png" -> FORMAT_PNG;
            case "image/webp" -> FORMAT_WEBP;
            case "image/gif" -> FORMAT_GIF;
            case ImageUploadPolicy.RAW -> FORMAT_RAW;
            default -> throw new IllegalArgumentException("不支持的图片类型: " + contentType);
        };
    }

    private IOException failure(byte[] errorMessage) {
        int length = 0;
        while (length < errorMessage.length && errorMessage[length] != 0) {
            length++;
        }
        String detail = length == 0 ? "unknown native error"
                : new String(errorMessage, 0, length, StandardCharsets.UTF_8);
        String uploaderMessage = UPLOADER_MESSAGES.get(detail);
        if (uploaderMessage != null) return new UnprocessableImageException(uploaderMessage, detail);
        return new IOException("原生图片处理失败: " + detail);
    }

    /**
     * 原生层（vips_bridge.c / image_processor.zig）里"图片本身处理不了"的那几句，按原文
     * 精确匹配，换成上传者能照着做的说明。白名单之外的一律按内部错误处理：libvips 的
     * 原文可能带着服务器路径，匹配不上时向"少说"的方向失败。改原生层文案时要同步这里，
     * {@code ImageCompressorTests} 会发现两边对不上。
     */
    private static final Map<String, String> UPLOADER_MESSAGES = Map.of(
            "RAW 图片解码失败",
            "无法解码这张 RAW。请检查文件是否完整，或确认相机型号和压缩模式受支持。",
            "RAW 图片像素尺寸超过安全上限",
            "RAW 尺寸或解码内存超限。单边最多 30000 像素，总计最多 1 亿像素，不支持半尺寸解码时最多 3200 万像素。",
            "超大渐进式 JPEG 超出解码内存上限",
            "这张图片是分辨率很高的渐进式 JPEG，超出了服务器的解码内存上限。"
                    + "请在导出时取消勾选“渐进式”（改为标准/基线 JPEG），或把尺寸缩小后重新上传。",
            "超大隔行 PNG 无法安全流式处理",
            "这张图片是分辨率很高的隔行扫描（Interlaced）PNG，服务器无法安全处理。"
                    + "请导出为非隔行 PNG 或 JPG 后重新上传。",
            "图片像素尺寸超过原生安全上限",
            "图片像素尺寸超过上限（单边不超过 100000 像素、总计不超过 10 亿像素），请缩小后重新上传。",
            "图片像素尺寸超过安全上限",
            "图片像素尺寸超过上限（单边不超过 100000 像素、总计不超过 10 亿像素），请缩小后重新上传。",
            "输入图片为空或超过 100 MiB 原生安全上限",
            "图片为空或超过 100 MiB");

    static final String LEGACY_DIR_PREFIX = "photolib-image-";
    static final String CACHE_DIR_PREFIX = "photolib-image-cache-";
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;
    private static final Duration STALE_NATIVE_DIR_AGE = Duration.ofHours(1);
    private static volatile Path activeCacheDirectory;

    @FunctionalInterface
    interface StreamOpener {
        InputStream open() throws IOException;
    }

    static Path activeCacheDirectory() {
        return activeCacheDirectory;
    }

    private static NativeLibrary loadLibrary() {
        PlatformResource platform = PlatformResource.detect();
        try {
            Path tmpRoot = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
            ExtractedLibraries extracted = prepareNativeDirectory(
                    tmpRoot,
                    platform.vipsFileName(), () -> openResource(platform.vipsResourcePath()),
                    platform.wrapperFileName(), () -> openResource(platform.wrapperResourcePath()));
            activeCacheDirectory = extracted.directory();
            cleanupStaleNativeDirectories(tmpRoot, extracted.directory(), Instant.now().minus(STALE_NATIVE_DIR_AGE));
            System.load(extracted.vipsPath().toAbsolutePath().toString());
            return Native.load(extracted.wrapperPath().toAbsolutePath().toString(), NativeLibrary.class);
        } catch (IOException | UnsatisfiedLinkError ex) {
            throw new IllegalStateException("无法加载当前平台的原生图片组件", ex);
        }
    }

    static ExtractedLibraries prepareNativeDirectory(Path tmpRoot,
                                                     String vipsFileName, byte[] vipsBytes,
                                                     String wrapperFileName, byte[] wrapperBytes) throws IOException {
        return prepareNativeDirectory(
                tmpRoot,
                vipsFileName, () -> new ByteArrayInputStream(vipsBytes),
                wrapperFileName, () -> new ByteArrayInputStream(wrapperBytes));
    }

    static ExtractedLibraries prepareNativeDirectory(Path tmpRoot,
                                                     String vipsFileName, StreamOpener vipsOpener,
                                                     String wrapperFileName, StreamOpener wrapperOpener) throws IOException {
        // 全流式计算 SHA-256 与落盘（固定 64 KiB 缓冲），避免将 20+ MiB libvips 动态库整包读进堆，
        // 降低小内存机器上 GraalVM Native Image 首次加载原生库时的内存峰值。
        StreamDigest vipsDigest = digestStream(vipsOpener);
        StreamDigest wrapperDigest = digestStream(wrapperOpener);
        String fingerprint = combineFingerprint(vipsFileName, vipsDigest.sha256(), wrapperFileName, wrapperDigest.sha256());
        Path directory = tmpRoot.resolve(CACHE_DIR_PREFIX + fingerprint).toAbsolutePath().normalize();
        Files.createDirectories(directory);
        Path vipsPath = ensureExtractedFile(directory, vipsFileName, vipsOpener, vipsDigest);
        Path wrapperPath = ensureExtractedFile(directory, wrapperFileName, wrapperOpener, wrapperDigest);
        return new ExtractedLibraries(directory, vipsPath, wrapperPath);
    }

    static int cleanupStaleNativeDirectories(Path tmpRoot, Path keepDirectory, Instant olderThan) {
        if (tmpRoot == null || !Files.isDirectory(tmpRoot)) return 0;
        Path normalizedKeep = keepDirectory == null ? null : keepDirectory.toAbsolutePath().normalize();
        int removed = 0;
        try (Stream<Path> entries = Files.list(tmpRoot)) {
            for (Path entry : entries.toList()) {
                Path normalized = entry.toAbsolutePath().normalize();
                if (normalized.equals(normalizedKeep)) continue;
                Path fileName = normalized.getFileName();
                if (fileName == null || !fileName.toString().startsWith(LEGACY_DIR_PREFIX)) continue;
                if (!Files.isDirectory(normalized)) continue;
                try {
                    if (Files.getLastModifiedTime(normalized).toInstant().isBefore(olderThan)) {
                        deleteDirectoryQuietly(normalized);
                        if (!Files.exists(normalized)) {
                            removed++;
                        }
                    }
                } catch (IOException ignored) {
                    // 并发进程正在使用或无权限时跳过。
                }
            }
        } catch (IOException ignored) {
            return removed;
        }
        return removed;
    }

    private static InputStream openResource(String resourcePath) {
        InputStream input = NativeImageProcessor.class.getResourceAsStream(resourcePath);
        if (input == null) {
            throw new IllegalStateException("Fat JAR / 原生镜像中缺少原生图片组件: " + resourcePath);
        }
        return input;
    }

    private static Path ensureExtractedFile(Path directory, String fileName,
                                            StreamOpener opener, StreamDigest expected) throws IOException {
        Path target = directory.resolve(fileName);
        if (matchesContent(target, expected)) {
            return target;
        }
        Path temp = directory.resolve("." + fileName + "." + UUID.randomUUID() + ".tmp");
        try {
            try (InputStream input = opener.open();
                 OutputStream output = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[STREAM_BUFFER_BYTES];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read > 0) output.write(buffer, 0, read);
                }
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveConflict) {
                if (matchesContent(target, expected)) {
                    return target;
                }
                throw moveConflict;
            }
            return target;
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 临时文件清理失败不影响已就绪的目标文件。
            }
        }
    }

    private static boolean matchesContent(Path file, StreamDigest expected) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) != expected.size()) {
                return false;
            }
            return digestStream(() -> Files.newInputStream(file)).sha256().equals(expected.sha256());
        } catch (IOException ignored) {
            return false;
        }
    }

    private static StreamDigest digestStream(StreamOpener opener) throws IOException {
        MessageDigest digest = sha256Digest();
        long total = 0L;
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        try (InputStream input = opener.open()) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                    total += read;
                }
            }
        }
        return new StreamDigest(HexFormat.of().formatHex(digest.digest()), total);
    }

    private static String combineFingerprint(String firstName, String firstSha,
                                             String secondName, String secondSha) {
        MessageDigest digest = sha256Digest();
        digest.update(firstName.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(firstSha.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(secondName.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(secondSha.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest.digest()).substring(0, 16);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", ex);
        }
    }

    private static void deleteDirectoryQuietly(Path directory) {
        try (Stream<Path> walk = Files.walk(directory)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // 正在被其他进程映射的动态库无法删除，忽略即可。
        }
    }

    private record StreamDigest(String sha256, long size) {
    }

    record ExtractedLibraries(Path directory, Path vipsPath, Path wrapperPath) {
    }

    record Dimensions(int width, int height) {
    }

    record ProcessedFile(Path path, long length, int width, int height) {
    }

    record NormalizedFile(Path path, int width, int height) {
    }

    @Structure.FieldOrder({"width", "height", "channels", "errorMessage"})
    public static final class NativeDimensions extends Structure {
        public int width;
        public int height;
        public int channels;
        public byte[] errorMessage = new byte[ERROR_CAPACITY];
    }

    @Structure.FieldOrder({"length", "width", "height", "errorMessage"})
    public static final class NativeFileResult extends Structure {
        public long length;
        public int width;
        public int height;
        public byte[] errorMessage = new byte[ERROR_CAPACITY];
    }

    @Structure.FieldOrder({"width", "height", "errorMessage"})
    public static final class NativeNormalizeResult extends Structure {
        public int width;
        public int height;
        public byte[] errorMessage = new byte[ERROR_CAPACITY];
    }

    private interface NativeLibrary extends Library {
        int photolib_dimensions_file(byte[] inputPath, int format, NativeDimensions output);

        int photolib_process_file(byte[] inputPath, byte[] outputPath, int format,
                                  int outputFormat, int operation, long targetBytes,
                                  int maxDimension, double quality, NativeFileResult output);

        int photolib_normalize_file(byte[] inputPath, byte[] outputPath, int format,
                                    int outputFormat, int maxDimension, long maxPixels,
                                    int quality, int keepAlpha, NativeNormalizeResult output);
    }

    private record PlatformResource(String wrapperResourcePath, String wrapperFileName,
                                    String vipsResourcePath, String vipsFileName) {
        private static PlatformResource detect() {
            String architecture = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            // 先判断 macOS："darwin" 里含有 "win"，不能让它落进 Windows 分支。
            if (isMac(os)) {
                if (!isArm64(architecture)) {
                    throw new IllegalStateException("macOS 上的原生图片组件仅支持 Apple Silicon（arm64），当前架构: "
                            + architecture);
                }
                return new PlatformResource(
                        "/native/darwin-aarch64/libphotolib-image.dylib", "libphotolib-image.dylib",
                        "/native/darwin-aarch64/libvips-cpp.8.18.3.dylib",
                        "libvips-cpp.8.18.3.dylib");
            }
            if (!architecture.equals("amd64") && !architecture.equals("x86_64")) {
                throw new IllegalStateException("原生图片组件在 Windows / Linux 上仅支持 x86-64，当前架构: "
                        + architecture);
            }
            if (os.contains("win")) {
                return new PlatformResource(
                        "/native/windows-x86_64/photolib-image.dll", "photolib-image.dll",
                        "/native/windows-x86_64/libvips-42.dll", "libvips-42.dll");
            }
            if (os.contains("linux")) {
                return new PlatformResource(
                        "/native/linux-x86_64/libphotolib-image.so", "libphotolib-image.so",
                        "/native/linux-x86_64/libvips-cpp.so.8.18.3",
                        "libvips-cpp.so.8.18.3");
            }
            throw new IllegalStateException("原生图片组件不支持当前操作系统: " + os);
        }

        private static boolean isMac(String os) {
            return os.startsWith("mac") || os.contains("os x") || os.contains("darwin");
        }

        private static boolean isArm64(String architecture) {
            return architecture.equals("aarch64") || architecture.equals("arm64");
        }
    }

    private static final class Holder {
        private static final NativeImageProcessor INSTANCE = new NativeImageProcessor(loadLibrary());
    }

    static final class Hints implements RuntimeHintsRegistrar {
        @Override
        public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
            // 只把当前构建目标平台对应的原生库打进 Native Image，避免把另一平台近 20 MiB 的动态库带进镜像堆。
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (PlatformResource.isMac(os)) {
                hints.resources()
                        .registerPattern("native/darwin-aarch64/**")
                        .registerPattern("native/THIRD_PARTY_NOTICES.txt")
                        .registerPattern("native/licenses/**");
            } else if (os.contains("linux")) {
                hints.resources()
                        .registerPattern("native/linux-x86_64/**")
                        .registerPattern("native/THIRD_PARTY_NOTICES.txt")
                        .registerPattern("native/licenses/**");
            } else if (os.contains("win")) {
                hints.resources()
                        .registerPattern("native/windows-x86_64/**")
                        .registerPattern("native/THIRD_PARTY_NOTICES.txt")
                        .registerPattern("native/licenses/**");
            } else {
                hints.resources().registerPattern("native/**");
            }
            hints.proxies().registerJdkProxy(NativeLibrary.class);
            hints.reflection()
                    .registerType(NativeLibrary.class, MemberCategory.INVOKE_PUBLIC_METHODS)
                    .registerType(NativeDimensions.class, MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                            MemberCategory.ACCESS_PUBLIC_FIELDS)
                    .registerType(NativeFileResult.class, MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                            MemberCategory.ACCESS_PUBLIC_FIELDS)
                    .registerType(NativeNormalizeResult.class, MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
                            MemberCategory.ACCESS_PUBLIC_FIELDS);
        }
    }
}
