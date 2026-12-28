package cn.photolib.photo;

import cn.photolib.common.upload.ImageUploadPolicy;
import com.drew.imaging.jpeg.JpegMetadataReader;
import com.drew.lang.ByteArrayReader;
import com.drew.metadata.Directory;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifReader;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.icc.IccDirectory;
import com.drew.metadata.icc.IccReader;
import com.drew.metadata.jpeg.JpegDirectory;
import com.drew.metadata.jpeg.JpegReader;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.input.BoundedInputStream;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;

import static com.drew.metadata.exif.ExifDirectoryBase.*;

/** 只读文件结构，不解码像素。额外元数据损坏不能打断上传、压缩或裁切。 */
@Slf4j
final class PhotoMetadataReader {
    private static final int HEADER_BUDGET = 2 * 1024 * 1024;
    private static final DateTimeFormatter EXIF_TIME = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);
    private PhotoMetadataReader() {}

    static LocalDateTime cameraTime(String exif, LocalDateTime received) {
        if (exif == null) return received;
        try {
            LocalDateTime taken = LocalDateTime.parse(exif, EXIF_TIME);
            return taken.getYear() < 1970 || taken.isAfter(received) ? received : taken;
        } catch (DateTimeParseException ignored) {
            return received;
        }
    }

    static PhotoTechnicalInfo uploaded(Path source, long sourceSize, String sourceType,
                                       ImageCompressor.FileResult result,
                                       AnimatedImages.Info animation) {
        if (animation.gif()) return gif(animation);
        PhotoTechnicalInfo original = readPath(source, sourceType);
        // 未超过目标体积的文件逐字节复制，只有实际重编码后才需要再读一次成品文件头。
        if (sourceType.equals(result.contentType()) && sourceSize == result.size()) return original;
        return readPath(result.path(), result.contentType()).withCamera(original.capture(), original.focusAreas());
    }

    static PhotoTechnicalInfo readPath(Path file, String contentType) {
        try (InputStream input = Files.newInputStream(file)) {
            return read(input, contentType);
        } catch (Exception e) {
            log.debug("读取照片附加信息失败：{}", e.getClass().getSimpleName());
            return PhotoTechnicalInfo.UNKNOWN;
        }
    }

    static PhotoTechnicalInfo read(InputStream source, String type) throws IOException {
        long limit = "image/jpeg".equals(type) ? HEADER_BUDGET : ImageCompressor.MAX_INPUT_BYTES;
        var input = new BufferedInputStream(BoundedInputStream.builder()
                .setInputStream(source).setMaxCount(limit).get(), 16 * 1024);
        try {
            return switch (type) {
                case "image/jpeg" -> jpeg(input);
                case AnimatedImages.GIF -> gif(AnimatedImages.inspectGif(input));
                case AnimatedImages.PNG -> png(new DataInputStream(input));
                case ImageUploadPolicy.RAW -> raw(input);
                default -> PhotoTechnicalInfo.UNKNOWN;
            };
        } catch (com.drew.imaging.jpeg.JpegProcessingException | RuntimeException corrupted) {
            return PhotoTechnicalInfo.UNKNOWN;
        }
    }

    // 相机 RAW 里的 TIFF/EXIF 元数据只作可选补充。只读有界文件头，不加载整张 RAW。
    private static PhotoTechnicalInfo raw(InputStream input) throws IOException {
        byte[] header = input.readNBytes(HEADER_BUDGET);
        if (header.length < 8 || (header[0] != 'I' && header[0] != 'M') || header[0] != header[1]) {
            return PhotoTechnicalInfo.UNKNOWN;
        }
        Metadata metadata = new Metadata();
        new ExifReader().extract(new ByteArrayReader(header), metadata);
        return PhotoTechnicalInfo.UNKNOWN.withCamera(capture(metadata, null, null), List.of());
    }

    private static PhotoTechnicalInfo gif(AnimatedImages.Info info) {
        return new PhotoTechnicalInfo(null, info.paletteBits() > 0 ? info.paletteBits() : null, true,
                info.transparent(), null, info.frames(), info.animated() ? (double) info.durationMs() : null, List.of());
    }

    private static PhotoTechnicalInfo jpeg(InputStream input)
            throws IOException, com.drew.imaging.jpeg.JpegProcessingException {
        Metadata metadata = JpegMetadataReader.readMetadata(input,
                List.of(new JpegReader(), new ExifReader(), new IccReader()));
        var jpeg = metadata.getFirstDirectoryOfType(JpegDirectory.class);
        var icc = metadata.getFirstDirectoryOfType(IccDirectory.class);
        String profile = icc == null ? null : clean(icc.getDescription(IccDirectory.TAG_TAG_desc));
        // ICC v4 单语言 mluc 在提取器中形如「1 enUS(sRGB built-in)」。
        if (profile != null) profile = profile.replaceFirst("^1 [a-zA-Z]{4}\\((.+)\\)$", "$1");
        if (icc != null && profile == null) profile = "已嵌入 ICC";
        return new PhotoTechnicalInfo(capture(metadata, profile, null),
                jpeg == null ? null : jpeg.getInteger(JpegDirectory.TAG_DATA_PRECISION),
                false, false, profile, null, null, jpeg == null ? List.of() : CameraFocusReader.read(metadata,
                jpeg.getInteger(JpegDirectory.TAG_IMAGE_WIDTH), jpeg.getInteger(JpegDirectory.TAG_IMAGE_HEIGHT)));
    }

    // PNG 的压缩文本、ICC 数据可能极大，只取 iCCP 的名称，不展开压缩负载。
    // 静态图读到 IDAT 停；动图跳过像素数据，只累加 fcTL 声明的帧时长。
    private static PhotoTechnicalInfo png(DataInputStream input) throws IOException {
        if (input.readLong() != 0x89504e470d0a1a0aL) return PhotoTechnicalInfo.UNKNOWN;
        Metadata metadata = new Metadata();
        Integer depth = null, frames = null, width = null, height = null;
        boolean indexed = false, alpha = false;
        String icc = null, space = null;
        int delays = 0;
        double total = 0;
        long offset = 8;
        boolean imageData = false;
        for (int chunks = 0; chunks < 100_000; chunks++) {
            long length = Integer.toUnsignedLong(input.readInt());
            String name = new String(input.readNBytes(4), StandardCharsets.US_ASCII);
            offset += 12 + length;
            if (offset > ImageCompressor.MAX_INPUT_BYTES || name.equals("IEND")) break;
            if (name.equals("IDAT")) {
                if (frames == null) break;
                imageData = true;
            }
            int used = 0;
            if (name.equals("IHDR") && length == 13) {
                width = input.readInt();
                height = input.readInt();
                depth = input.readUnsignedByte();
                int colorType = input.readUnsignedByte();
                indexed = colorType == 3;
                alpha = colorType == 4 || colorType == 6;
                used = 10;
            } else if (name.equals("tRNS")) {
                alpha = true;
            } else if (name.equals("sRGB")) {
                space = "sRGB";
            } else if (name.equals("iCCP") && length > 0) {
                used = (int) Math.min(80, length);
                String value = new String(input.readNBytes(used), StandardCharsets.ISO_8859_1);
                int end = value.indexOf(0);
                icc = end > 0 ? clean(value.substring(0, end)) : "已嵌入 ICC";
            } else if (name.equals("eXIf") && length <= 65536 && offset <= HEADER_BUDGET
                    && metadata.getDirectoryCount() == 0) {
                used = (int) length;
                new ExifReader().extract(new ByteArrayReader(input.readNBytes(used)), metadata);
            } else if (name.equals("acTL") && length == 8 && !imageData) {
                int count = input.readInt();
                if (count > 1) frames = count;
                used = 4;
            } else if (name.equals("fcTL") && length == 26) {
                input.skipNBytes(20);
                int numerator = input.readUnsignedShort(), denominator = input.readUnsignedShort();
                double millis = numerator * 1000.0 / (denominator == 0 ? 100 : denominator);
                total += millis <= 10 ? 100 : millis;
                delays++;
                used = 24;
            }
            if (!imageData && offset > HEADER_BUDGET) break;
            input.skipNBytes(length - used + 4);
        }
        return new PhotoTechnicalInfo(capture(metadata, icc, space), depth, indexed, alpha, icc, frames,
                frames != null && delays == frames ? total : null,
                frames == null ? CameraFocusReader.read(metadata, width, height) : List.of());
    }

    private static PhotoTechnicalInfo.Capture capture(Metadata metadata, String icc, String space) {
        var camera = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
        var exif = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory.class);
        if (camera == null && exif == null && icc == null && space == null) return null;
        if (camera == null) camera = new ExifIFD0Directory();
        if (exif == null) exif = new ExifSubIFDDirectory();
        Integer color = exif.getInteger(TAG_COLOR_SPACE);
        if (color != null) space = switch (color) {
            case 1 -> "sRGB";
            case 2 -> "Adobe RGB";
            case 65535 -> "未校准";
            default -> space;
        };
        Integer iso = exif.getInteger(TAG_ISO_EQUIVALENT);
        if (iso == null || iso == 65535) iso = exif.getInteger(TAG_ISO_SPEED);
        return new PhotoTechnicalInfo.Capture(
                text(camera, TAG_MAKE), text(camera, TAG_MODEL), text(exif, TAG_LENS_MAKE),
                text(exif, TAG_LENS_MODEL), number(exif, TAG_FNUMBER), number(exif, TAG_EXPOSURE_TIME),
                iso, number(exif, TAG_FOCAL_LENGTH), exif.getInteger(TAG_35MM_FILM_EQUIV_FOCAL_LENGTH),
                number(exif, TAG_EXPOSURE_BIAS), exif.getInteger(TAG_EXPOSURE_PROGRAM),
                exif.getInteger(TAG_EXPOSURE_MODE), exif.getInteger(TAG_METERING_MODE),
                exif.getInteger(TAG_WHITE_BALANCE_MODE), exif.getInteger(TAG_FLASH),
                text(exif, TAG_DATETIME_ORIGINAL), text(camera, TAG_SOFTWARE), space, icc);
    }

    private static Double number(Directory directory, int tag) {
        Double value = directory.getDoubleObject(tag);
        return value != null && Double.isFinite(value) && Math.abs(value) < 1_000_000 ? value : null;
    }

    private static String text(Directory dir, int tag) {
        return clean(dir.getString(tag));
    }

    private static String clean(String value) {
        if (value == null) return null;
        String text = value.replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        if (text.isEmpty()) return null;
        return text.substring(0, text.offsetByCodePoints(0, Math.min(120, text.codePointCount(0, text.length()))));
    }
}
