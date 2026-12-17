package cn.photolib.photo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * 拍摄信息来自上传文件，随裁切保留。其余字段描述当前成品，替换成品时重新提取。
 * 不存原始 EXIF、位置、作者或序列号，也不把对象 key 暴露给客户端。
 */
public record PhotoTechnicalInfo(Capture capture, Integer bitDepth, boolean indexed,
                                 Boolean hasAlpha, String iccProfile, Integer frames, Double durationMs,
                                 List<FocusArea> focusAreas) {
    private static final ObjectMapper JSON = new ObjectMapper();
    // 老缓存缺少 focusAreas，反序列化成 null；新记录即使没有可用的对焦坐标也写入空列表。
    static final PhotoTechnicalInfo UNKNOWN = new PhotoTechnicalInfo(null, null, false, null, null, null, null, List.of());

    public record Capture(String make, String model, String lensMake, String lens,
                          Double aperture, Double exposureSeconds, Integer iso,
                          Double focalLength, Integer equivalent35mm, Double exposureBias,
                          Integer exposureProgram, Integer exposureMode, Integer metering,
                          Integer whiteBalance, Integer flash, String dateTimeOriginal,
                          String software, String colorSpace, String iccProfile) {}

    PhotoTechnicalInfo withCamera(Capture original, List<FocusArea> areas) {
        return new PhotoTechnicalInfo(original != null ? original : capture, bitDepth, indexed, hasAlpha,
                iccProfile, frames, durationMs, areas);
    }

    boolean hasCameraSettings() {
        return capture != null && (capture.make != null || capture.model != null || capture.lens != null
                || capture.aperture != null || capture.exposureSeconds != null || capture.iso != null
                || capture.focalLength != null || capture.dateTimeOriginal != null);
    }

    String toJson() {
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法序列化照片参数", ex);
        }
    }

    static PhotoTechnicalInfo fromJson(String value) {
        if (value == null) return null;
        try {
            return JSON.readValue(value, PhotoTechnicalInfo.class);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }
}
