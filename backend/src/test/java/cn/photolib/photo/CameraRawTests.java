package cn.photolib.photo;

import cn.photolib.common.upload.ImageSignature;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.common.upload.UnprocessableImageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CameraRawTests {
    @TempDir Path dir;
    private final ImageCompressor compressor = new ImageCompressor();

    @Test
    void cameraTimeFallsBackForInvalidOrFutureExif() {
        LocalDateTime received = LocalDateTime.of(2026, 12, 28, 10, 0);
        assertThat(PhotoMetadataReader.cameraTime("2026:12:27 10:00:00", received)).isEqualTo(received.minusDays(1));
        for (String invalid : List.of("2026:02:30 00:00:00", "2026:12:29 11:22:33", "0000:00:00 00:00:00", "")) {
            assertThat(PhotoMetadataReader.cameraTime(invalid, received)).isEqualTo(received);
        }
    }

    @Test
    void rawIsOnlyAcceptedInTheGallery() {
        for (String name : List.of("DSC.ARW", "a.NEF", "a.CR2", "a.CR3", "a.dng", "a.RAF", "a.RW2")) {
            assertThat(ImageUploadPolicy.galleryContentTypeFromFileName(name)).isEqualTo(ImageUploadPolicy.RAW);
            assertThat(ImageUploadPolicy.contentTypeFromFileName(name)).isNull();
            assertThat(ImageUploadPolicy.galleryFileNameMatchesContentType(name, "image/jpeg")).isFalse();
        }
        assertThat(ImageUploadPolicy.galleryContentTypeFromFileName("picture.DNG.exe")).isNull();
    }

    @Test
    void developsEvenSmallBayerFilesAndUsesTheOrientedJpegForPreviews() throws Exception {
        // 合成的 96×64、16 位 Bayer DNG，方向 6。无内嵌预览图，必须实际解码感光数据。
        Path source = dir.resolve("source.raw");
        try (var in = getClass().getResourceAsStream("/camera/portrait.dng")) {
            Files.copy(in, source);
        }
        String hash = ImageSignature.sha256(source);
        PhotoProcessingService.validateMagic(source, ImageUploadPolicy.RAW);
        var jpeg = compressor.prepareUpload(source, dir.resolve("finished.jpg"), ImageUploadPolicy.RAW,
                1024 * 1024, AnimatedImages.Info.STILL);
        assertThat(ImageSignature.sha256(source)).isEqualTo(hash);
        assertThat(jpeg.contentType()).isEqualTo("image/jpeg");
        assertThat(ImageSignature.detect(jpeg.path())).isEqualTo("image/jpeg");
        var decoded = ImageIO.read(jpeg.path().toFile());
        assertThat(decoded.getWidth()).isEqualTo(jpeg.width()).isEqualTo(64);
        assertThat(decoded.getHeight()).isEqualTo(jpeg.height()).isEqualTo(96);
        var info = PhotoMetadataReader.uploaded(source, Files.size(source), ImageUploadPolicy.RAW,
                jpeg, AnimatedImages.Info.STILL);
        assertThat(info.capture().make()).isEqualTo("PhotoLib");
        var thumbnail = compressor.thumbnail(jpeg.path(), dir.resolve("preview.webp"), jpeg.contentType(), 48, 0.8);
        assertThat(new String(Files.readAllBytes(thumbnail.path()), 8, 4, StandardCharsets.US_ASCII)).isEqualTo("WEBP");
        assertThatThrownBy(() -> PhotoProcessingService.validateMagic(jpeg.path(), ImageUploadPolicy.RAW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void corruptTiffIsNotPublishedAsJpeg() throws Exception {
        byte[] header = new byte[128];
        header[0] = header[1] = 'I';
        header[2] = 42;
        header[4] = 8;
        Path source = Files.write(dir.resolve("broken.raw"), header);
        PhotoProcessingService.validateMagic(source, ImageUploadPolicy.RAW);
        assertThatThrownBy(() -> compressor.compress(source, dir.resolve("result.jpg"),
                ImageUploadPolicy.RAW, 10000)).isInstanceOf(UnprocessableImageException.class)
                .hasMessageContaining("RAW");
    }
}
