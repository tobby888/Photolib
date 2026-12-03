package cn.photolib.admin;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.photo.StillImages;
import cn.photolib.uploadlimit.UploadLimit;
import cn.photolib.uploadlimit.UploadLimitService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class BrandIconValidator {
    private static final int MAX_ICON_PIXELS = 1024;
    private static final int MAX_PLACEHOLDER_PIXELS = 4096;
    /** 与此前 JDK ImageIO 默认的 JPEG 质量（0.75）一致。 */
    private static final int JPEG_QUALITY = 75;
    private static final Set<String> IMAGE_TYPES = Set.of(
            MediaType.IMAGE_PNG_VALUE, MediaType.IMAGE_JPEG_VALUE);
    private final UploadLimitService uploadLimits;

    NormalizedIcon normalize(MultipartFile file) throws IOException {
        return normalize(file, new Limits("图标",
                uploadLimits.value(UploadLimit.BRAND_ICON_MAX_BYTES), MAX_ICON_PIXELS));
    }

    /** 占位图铺在图片卡片上，比图标宽松：默认允许 3 MiB、4096 像素见方。 */
    NormalizedIcon normalizePlaceholder(MultipartFile file) throws IOException {
        return normalize(file, new Limits("占位图",
                uploadLimits.value(UploadLimit.PLACEHOLDER_IMAGE_MAX_BYTES), MAX_PLACEHOLDER_PIXELS));
    }

    /**
     * 按声明的类型（PNG / JPEG）重新编码；源文件只要是能识别的 JPEG / PNG / GIF（取首帧）即可。
     * 损坏的图片以 {@link IOException} 抛出。
     */
    private NormalizedIcon normalize(MultipartFile file, Limits limits) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择" + limits.label() + "文件");
        }
        if (file.getSize() > limits.maxBytes()) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE,
                    limits.label() + "不能超过 " + ImageUploadPolicy.describe(limits.maxBytes()));
        }
        String contentType = file.getContentType();
        if (!IMAGE_TYPES.contains(contentType)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, limits.label() + "仅支持 PNG 或 JPEG");
        }

        byte[] bytes = file.getBytes();
        StillImages.Format source = StillImages.Format.sniff(bytes);
        if (source == null) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, "无法识别" + limits.label() + "图片");
        }
        StillImages.Format target = MediaType.IMAGE_PNG_VALUE.equals(contentType)
                ? StillImages.Format.PNG : StillImages.Format.JPEG;
        try {
            StillImages.Normalized normalized = StillImages.normalize(
                    bytes, source, target, limits.maxPixels(), JPEG_QUALITY, true);
            return new NormalizedIcon(normalized.bytes(), contentType);
        } catch (StillImages.TooLargeException exception) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    limits.label() + "尺寸不能超过 " + limits.maxPixels() + " × " + limits.maxPixels() + " 像素");
        }
    }

    private record Limits(String label, long maxBytes, int maxPixels) {
    }

    record NormalizedIcon(byte[] bytes, String contentType) {
    }
}
