package cn.photolib.user;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.photo.StillImages;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

@Component
class UserAvatarValidator {
    static final int MAX_DIMENSION = 1024;
    private static final int JPEG_QUALITY = 90;
    private static final Set<String> IMAGE_TYPES = Set.of(
            MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE);

    /** @param maxBytes 管理员设的头像上限（{@code AVATAR_MAX_BYTES}），原图和规范化后的结果都受它约束 */
    ValidatedAvatar validate(MultipartFile file, long maxBytes) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择头像图片");
        }
        if (file.getSize() > maxBytes) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE, "头像图片不能超过 " + ImageUploadPolicy.describe(maxBytes));
        }

        String contentType = file.getContentType() == null
                ? "" : file.getContentType().trim().toLowerCase(Locale.ROOT);
        if (!IMAGE_TYPES.contains(contentType)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, "头像仅支持 JPEG 或 PNG 图片");
        }

        byte[] bytes = file.getBytes();
        if (bytes.length == 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请选择头像图片");
        }
        if (bytes.length > maxBytes) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE, "头像图片不能超过 " + ImageUploadPolicy.describe(maxBytes));
        }
        StillImages.Format format = MediaType.IMAGE_PNG_VALUE.equals(contentType)
                ? StillImages.Format.PNG : StillImages.Format.JPEG;
        if (StillImages.Format.sniff(bytes) != format) {
            throw unsupported("头像内容与声明的图片类型不匹配");
        }

        StillImages.Normalized normalized = normalize(bytes, format);
        if (normalized.bytes().length > maxBytes) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE,
                    "规范化后的头像不能超过 " + ImageUploadPolicy.describe(maxBytes) + "，请降低图片质量后重试");
        }
        String extension = format == StillImages.Format.PNG ? "png" : "jpg";
        return new ValidatedAvatar(normalized.bytes(), contentType, extension,
                normalized.width(), normalized.height());
    }

    /** 重新编码成同一格式：PNG 保留透明通道，JPEG 质量 90；原文件的元数据一律不保留。 */
    private StillImages.Normalized normalize(byte[] bytes, StillImages.Format format) {
        try {
            return StillImages.normalize(bytes, format, format, MAX_DIMENSION, JPEG_QUALITY, true);
        } catch (StillImages.TooLargeException exception) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "头像尺寸不能超过 1024 × 1024 像素");
        } catch (IOException exception) {
            throw unsupported("头像图片已损坏或无法解码");
        }
    }

    private BusinessException unsupported(String message) {
        return new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE, message);
    }

    record ValidatedAvatar(byte[] bytes, String contentType, String extension, int width, int height) {
    }
}
