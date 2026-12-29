package cn.photolib.photo;

import cn.photolib.common.upload.ImageSignature;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.common.upload.UnprocessableImageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** RawDB 的 ILCE-7M5 真机样本由本地提供，测试不联网。 */
@EnabledIfEnvironmentVariable(named = "PHOTOLIB_A7M5_SAMPLES", matches = ".+")
class SonyA7M5RawTests {
    private static final long TARGET_BYTES = 10L * 1024 * 1024;
    private static final String PREFIX = "ILCE-7M5_ISO_100_14bits_";
    private final Path samples = Path.of(System.getenv("PHOTOLIB_A7M5_SAMPLES"));
    private final ImageCompressor compressor = new ImageCompressor();
    @TempDir Path dir;

    @ParameterizedTest
    @CsvSource({
            "ARW6.ARW,                         7028, 4688",
            "ARW6_HQ.ARW,                      7028, 4688",
            "Lossless Compressed RAW.ARW,      7028, 4688",
            "APSC_ARW6.ARW,                    4628, 3088",
            "APSC_ARW6_HQ.ARW,                 4628, 3088",
            "APSC_Lossless Compressed RAW.ARW, 4628, 3088"
    })
    void developsAtFullSizeAndGeneratesWebp(String name, int width, int height) throws Exception {
        Path source = samples.resolve(PREFIX + name);
        String hash = ImageSignature.sha256(source);
        PhotoProcessingService.validateMagic(source, ImageUploadPolicy.RAW);
        var jpeg = compressor.prepareUpload(source, dir.resolve("finished.jpg"), ImageUploadPolicy.RAW,
                TARGET_BYTES, AnimatedImages.Info.STILL);
        assertThat(ImageSignature.sha256(source)).isEqualTo(hash);
        assertThat(jpeg.contentType()).isEqualTo("image/jpeg");
        assertThat(ImageSignature.detect(jpeg.path())).isEqualTo("image/jpeg");
        assertThat(Files.size(jpeg.path())).isEqualTo(jpeg.size()).isLessThanOrEqualTo(TARGET_BYTES);
        var dimensions = compressor.validateStructure(jpeg.path(), jpeg.contentType());
        assertThat(dimensions.width()).isEqualTo(jpeg.width()).isEqualTo(width);
        assertThat(dimensions.height()).isEqualTo(jpeg.height()).isEqualTo(height);

        var preview = compressor.thumbnail(jpeg.path(), dir.resolve("preview.webp"), jpeg.contentType(), 480, 0.8);
        assertThat(preview.contentType()).isEqualTo("image/webp");
        assertThat(preview.width()).isEqualTo(480);
        assertThat(new String(Files.readAllBytes(preview.path()), 8, 4, StandardCharsets.US_ASCII)).isEqualTo("WEBP");
    }

    @Test
    void truncatedHqCannotFallBackToEmbeddedJpeg() throws Exception {
        Path broken = Files.copy(samples.resolve(PREFIX + "ARW6_HQ.ARW"), dir.resolve("truncated.ARW"));
        try (var file = Files.newByteChannel(broken, StandardOpenOption.WRITE)) {
            file.truncate(file.size() / 2);
        }
        PhotoProcessingService.validateMagic(broken, ImageUploadPolicy.RAW);
        Path destination = dir.resolve("finished.jpg");
        assertThatThrownBy(() -> compressor.prepareUpload(broken, destination, ImageUploadPolicy.RAW,
                TARGET_BYTES, AnimatedImages.Info.STILL)).isInstanceOf(UnprocessableImageException.class)
                .hasMessageContaining("RAW");
        assertThat(destination).doesNotExist();
    }
}
