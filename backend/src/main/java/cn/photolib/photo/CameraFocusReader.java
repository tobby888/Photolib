package cn.photolib.photo;

import com.drew.metadata.Directory;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.exif.makernotes.CanonMakernoteDirectory;
import com.drew.metadata.exif.makernotes.FujifilmMakernoteDirectory;
import com.drew.metadata.exif.makernotes.NikonType2MakernoteDirectory;
import com.drew.metadata.exif.makernotes.SonyType1MakernoteDirectory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static cn.photolib.photo.FocusArea.Kind.*;
import static com.drew.metadata.exif.makernotes.CanonMakernoteDirectory.AFInfo.*;

/**
 * 只读取 MakerNotes 中有明确坐标语义的白名单字段。标签布局参考
 * https://exiftool.org/TagNames/ 下的 Canon、Sony、Nikon、FujiFilm。
 * SubjectArea / SubjectLocation 描述的是拍摄主体，不能当作 AF 点。
 */
final class CameraFocusReader {
    private CameraFocusReader() {}

    static List<FocusArea> read(Metadata metadata, Integer width, Integer height) {
        if (width == null || height == null || width <= 0 || height <= 0) return List.of();
        try {
            var ifd = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
            var exif = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory.class);
            int orientation = integer(ifd, ExifIFD0Directory.TAG_ORIENTATION, 1);
            if (orientation < 1 || orientation > 8) return List.of();
            var frame = new Frame(width, height);
            int originalWidth = integer(exif, ExifSubIFDDirectory.TAG_EXIF_IMAGE_WIDTH, width);
            int originalHeight = integer(exif, ExifSubIFDDirectory.TAG_EXIF_IMAGE_HEIGHT, height);
            if (!frame.matches(originalWidth, originalHeight)) return List.of();
            String model = ifd == null ? null : ifd.getString(ExifIFD0Directory.TAG_MODEL);
            var canon = metadata.getFirstDirectoryOfType(CanonMakernoteDirectory.class);
            var nikon = metadata.getFirstDirectoryOfType(NikonType2MakernoteDirectory.class);
            var sony = metadata.getFirstDirectoryOfType(SonyType1MakernoteDirectory.class);
            var fuji = metadata.getFirstDirectoryOfType(FujifilmMakernoteDirectory.class);
            List<FocusArea> result;
            if (canon != null) result = canon(canon, frame, model == null ? "" : model.toUpperCase(Locale.ROOT));
            else if (nikon != null) result = nikon(nikon, frame);
            else if (sony != null) result = sony(sony, frame);
            else if (fuji != null) result = fuji(fuji, new Frame(originalWidth, originalHeight));
            else return List.of();
            return result.stream().map(area -> area.oriented(orientation)).toList();
        } catch (RuntimeException malformed) {
            // 机型格式不兼容或字段损坏只影响对焦标记，不丢失其它拍摄参数。
            return List.of();
        }
    }

    private static int integer(Directory dir, int tag, int fallback) {
        Integer value = dir == null ? null : dir.getInteger(tag);
        return value == null ? fallback : value;
    }

    private record Frame(int width, int height) {
        boolean matches(int w, int h) {
            // 允许等比例缩放及取整，遇到明显裁切、横竖方向不符的后期导出文件不猜位置。
            return w > 0 && h > 0 && Math.abs((double) w * height / ((double) h * width) - 1) < .02;
        }

        List<FocusArea> position(double x, double y, double w, double h, FocusArea.Kind kind) {
            if (x <= 0 || y <= 0 || x >= width || y >= height || w < 0 || h < 0
                    || w > width || h > height || (w == 0) != (h == 0)) return List.of();
            return List.of(new FocusArea(kind, x / width, y / height, w / width, h / height));
        }
    }

    private static List<FocusArea> fuji(FujifilmMakernoteDirectory dir, Frame frame) {
        if (integer(dir, FujifilmMakernoteDirectory.TAG_FOCUS_MODE, 0) != 0
                || integer(dir, FujifilmMakernoteDirectory.TAG_FOCUS_WARNING, 0) != 0) return List.of();
        int[] p = dir.getIntArray(FujifilmMakernoteDirectory.TAG_FOCUS_PIXEL);
        return p != null && p.length == 2 ? frame.position(p[0], p[1], 0, 0, POSITION) : List.of();
    }

    private static List<FocusArea> sony(SonyType1MakernoteDirectory dir, Frame frame) {
        if (integer(dir, SonyType1MakernoteDirectory.TAG_FOCUS_MODE, -1) == 0) return List.of();
        int[] p = dir.getIntArray(0x2027); // FocusLocation: 宽、高、中心 x、中心 y
        if (p == null || p.length != 4 || !frame.matches(p[0], p[1])) return List.of();
        int[] size = dir.getIntArray(0x2037); // FocusFrameSize，第三个值标记是否有效
        boolean hasSize = size != null && size.length == 3 && size[2] != 0 && size[0] > 0 && size[1] > 0;
        // FocusLocation 还用于回放放大，无数据时部分机身默认填中心点。
        if (!hasSize && p[2] * 2 == p[0] && p[3] * 2 == p[1]) return List.of();
        return new Frame(p[0], p[1]).position(p[2], p[3], hasSize ? size[0] : 0, hasSize ? size[1] : 0, POSITION);
    }

    private static List<FocusArea> nikon(NikonType2MakernoteDirectory dir, Frame frame) {
        String value = dir.getString(NikonType2MakernoteDirectory.TAG_AF_TYPE);
        String mode = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        if (mode.startsWith("M")) return List.of();
        byte[] bytes = dir.getByteArray(NikonType2MakernoteDirectory.TAG_AF_INFO_2);
        if (bytes == null || bytes.length < 8) return List.of();
        // 单反只取对比度检测区域。Z 系列用第 7 字节区分位置和机型相关的点号位图。
        int offset = switch (new String(bytes, 0, 4, StandardCharsets.US_ASCII)) {
            case "0100" -> 0x10;
            case "0101" -> 0x46;
            case "0300", "0301" -> 0x2a;
            case "0400", "0401", "0402" -> 0x3e;
            default -> -1;
        };
        if (offset < 0 || bytes.length < offset + 12) return List.of();
        FocusArea.Kind kind = POSITION;
        if (bytes[1] == '1') {
            if (bytes[4] != 1 || bytes.length <= offset + 12 || bytes[offset + 12] != 1) return List.of();
            kind = IN_FOCUS;
        } else {
            if (bytes[7] != 1) return List.of();
            // 04xx 的 FocusResult 在手动模式下只代表取景器提示，限于明确的 AF-S / AF-C。
            if (bytes[1] == '4' && bytes.length > 0x4a && (mode.equals("AF-S") || mode.equals("AF-C"))) {
                if (bytes[0x4a] == 0) return List.of();
                if (bytes[0x4a] == 1) kind = IN_FOCUS;
            }
        }
        // metadata-extractor 保留了这段原始字节，未暴露 MakerNote 自身的字节序。
        // 优先采用与图像尺寸完全一致的记录。两种端序都符合比例、坐标却不同时放弃。
        List<FocusArea> candidate = List.of();
        for (ByteOrder order : List.of(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            var data = ByteBuffer.wrap(bytes).order(order);
            int w = data.getChar(offset), h = data.getChar(offset + 2);
            if (!frame.matches(w, h)) continue;
            var areas = new Frame(w, h).position(data.getChar(offset + 4), data.getChar(offset + 6),
                    data.getChar(offset + 8), data.getChar(offset + 10), kind);
            if (areas.isEmpty()) continue;
            if (w == frame.width && h == frame.height) return areas;
            if (!candidate.isEmpty() && !candidate.equals(areas)) return List.of();
            candidate = areas;
        }
        return candidate;
    }

    private static List<FocusArea> canon(CanonMakernoteDirectory dir, Frame frame, String model) {
        int mode = integer(dir, CanonMakernoteDirectory.CameraSettings.TAG_FOCUS_MODE_1, -1);
        if (mode == 3 || mode == 6 || mode == 16) return List.of();
        boolean eos = model.contains("EOS");
        if (!eos && !model.contains("POWERSHOT")) return List.of();
        // AFInfo2 / AFInfo3 在 metadata-extractor 2.22 中仍是 unsigned SHORT 数组。
        int[] raw = dir.getIntArray(CanonMakernoteDirectory.TAG_AF_INFO_ARRAY_2);
        if (raw == null) raw = dir.getIntArray(0x003c);
        int count, valid, w, h;
        int[] xs, ys, focused, selected = null;
        int areaWidth = 0, areaHeight = 0;
        if (raw != null) {
            if (raw.length < 8 || raw[0] != raw.length * 2 || raw[1] == 0) return List.of();
            count = raw[2];
            valid = raw[3];
            w = raw[6];
            h = raw[7];
            int words = (count + 15) / 16;
            int bits = 8 + count * 4;
            if (count <= 0 || count > 1024 || raw.length < bits + words) return List.of();
            xs = java.util.Arrays.copyOfRange(raw, 8 + 2 * count, 8 + 3 * count);
            ys = java.util.Arrays.copyOfRange(raw, 8 + 3 * count, bits);
            focused = java.util.Arrays.copyOfRange(raw, bits, bits + words);
            if (eos && raw.length >= bits + 2 * words) {
                selected = java.util.Arrays.copyOfRange(raw, bits + words, bits + 2 * words);
            }
        } else {
            count = integer(dir, TAG_NUM_AF_POINTS, 0);
            valid = integer(dir, TAG_VALID_AF_POINTS, 0);
            w = integer(dir, TAG_AF_IMAGE_WIDTH, 0);
            h = integer(dir, TAG_AF_IMAGE_HEIGHT, 0);
            areaWidth = integer(dir, TAG_AF_AREA_WIDTH, 0);
            areaHeight = integer(dir, TAG_AF_AREA_HEIGHT, 0);
            xs = dir.getIntArray(TAG_AF_AREA_X_POSITIONS);
            ys = dir.getIntArray(TAG_AF_AREA_Y_POSITIONS);
            focused = dir.getIntArray(TAG_AF_POINTS_IN_FOCUS);
        }
        if (!frame.matches(w, h) || valid < 1 || valid > count || count > 1024 || xs == null || ys == null
                || xs.length < count || ys.length < count || focused == null || focused.length < (count + 15) / 16) {
            return List.of();
        }
        var bounds = new Frame(w, h);
        var result = new ArrayList<FocusArea>();
        for (int i = 0; i < valid; i++) {
            // 只提取实际合焦或选中的点，不能把相机的整个可选布局当成合焦区域。
            int bit = 1 << (i % 16);
            boolean inFocus = (focused[i / 16] & bit) != 0;
            if (!inFocus && (selected == null || (selected[i / 16] & bit) == 0)) continue;
            // 原点在画幅中心；EOS 的 Y 正方向向上，PowerShot 向下。
            double x = w * .5 + (short) xs[i], y = h * .5 + (eos ? -1 : 1) * (short) ys[i];
            result.addAll(bounds.position(x, y, raw == null ? areaWidth : raw[8 + i],
                    raw == null ? areaHeight : raw[8 + count + i], inFocus ? IN_FOCUS : SELECTED));
            // 对异常位图放弃整组，避免超出 TEXT 预算或在界面上叠满方框。
            if (result.size() > 128) return List.of();
        }
        return result;
    }
}
