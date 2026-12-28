package cn.photolib.photo;

import com.drew.metadata.Directory;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.exif.makernotes.CanonMakernoteDirectory;
import com.drew.metadata.exif.makernotes.FujifilmMakernoteDirectory;
import com.drew.metadata.exif.makernotes.NikonType2MakernoteDirectory;
import com.drew.metadata.exif.makernotes.SonyType1MakernoteDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static cn.photolib.photo.FocusArea.Kind.*;
import static com.drew.metadata.exif.makernotes.CanonMakernoteDirectory.AFInfo.*;
import static org.assertj.core.api.Assertions.assertThat;

class CameraFocusReaderTests {
    private static List<FocusArea> read(Directory dir) {
        var metadata = new Metadata();
        var ifd = new ExifIFD0Directory();
        ifd.setString(ExifIFD0Directory.TAG_MODEL, "Canon EOS Test");
        metadata.addDirectory(ifd);
        metadata.addDirectory(dir);
        return CameraFocusReader.read(metadata, 1200, 800);
    }

    @Test
    void readsSonyMakerNoteFromJpegBeforeCompressionAndAppliesExifOrientation(@TempDir Path dir) throws Exception {
        var jpeg = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB), "jpeg", jpeg);
        var source = Files.write(dir.resolve("source.jpg"), ExifFixture.withFocus(jpeg.toByteArray(), 120, 80, 6));
        var finished = Files.write(dir.resolve("result.jpg"), jpeg.toByteArray());
        var result = new ImageCompressor.FileResult(finished, Files.size(finished), 80, 120, "image/jpeg");
        var info = PhotoMetadataReader.uploaded(source, Files.size(source), result.contentType(), result, AnimatedImages.Info.STILL);
        assertThat(info.focusAreas()).containsExactly(new FocusArea(POSITION, .5, .25, .1, .1));
        assertThat(info.toJson()).doesNotContain("Private", "Secret!", "SONY DSC", "MakerNote");
        assertThat(PhotoTechnicalInfo.fromJson(info.toJson())).isEqualTo(info);
    }

    @Test
    void allEightExifOrientationsMapBothCenterAndExtent() {
        var box = new FocusArea(IN_FOCUS, .125, .25, .25, .125);
        double[][] centers = {{.125, .25}, {.875, .25}, {.875, .75}, {.125, .75},
                {.25, .125}, {.75, .125}, {.75, .875}, {.25, .875}};
        for (int i = 0; i < 8; i++) {
            assertThat(box.oriented(i + 1)).isEqualTo(new FocusArea(IN_FOCUS, centers[i][0], centers[i][1],
                    i < 4 ? .25 : .125, i < 4 ? .125 : .25));
        }
    }

    @Test
    void canonUsesSignedCenterOffsetsAndAllBitmapWordsWithoutShowingUnusedPoints() {
        var canon = new CanonMakernoteDirectory();
        int count = 19;
        int bits = 8 + 4 * count;
        int[] fields = new int[bits + 4];
        fields[0] = fields.length * 2;
        fields[1] = 2;
        fields[2] = fields[3] = count;
        fields[6] = 2400;
        fields[7] = 1600;
        for (int i = 0; i < count; i++) {
            fields[8 + i] = 120;
            fields[8 + count + i] = 160;
        }
        fields[8 + 2 * count + 15] = 65536 - 600;
        fields[8 + 3 * count + 15] = 400;
        fields[8 + 3 * count + 17] = 65536 - 400;
        fields[bits] = 1 << 15;
        fields[bits + 1] = 2;
        fields[bits + 2] = 1;
        canon.setIntArray(CanonMakernoteDirectory.TAG_AF_INFO_ARRAY_2, fields);
        assertThat(read(canon)).containsExactly(new FocusArea(SELECTED, .5, .5, .05, .1),
                new FocusArea(IN_FOCUS, .25, .25, .05, .1), new FocusArea(IN_FOCUS, .5, .75, .05, .1));
        fields[2] = 65535;
        assertThat(read(canon)).isEmpty();
        fields[2] = count;
        fields[1] = 0;
        assertThat(read(canon)).isEmpty();
    }

    @Test
    void readsOlderCanonLayoutAndSuppressesManualFocus() {
        var canon = new CanonMakernoteDirectory();
        canon.setInt(TAG_NUM_AF_POINTS, 2);
        canon.setInt(TAG_VALID_AF_POINTS, 2);
        canon.setInt(TAG_AF_IMAGE_WIDTH, 1200);
        canon.setInt(TAG_AF_IMAGE_HEIGHT, 800);
        canon.setInt(TAG_AF_AREA_WIDTH, 120);
        canon.setInt(TAG_AF_AREA_HEIGHT, 40);
        canon.setObject(TAG_AF_AREA_X_POSITIONS, new short[]{-300, 300});
        canon.setObject(TAG_AF_AREA_Y_POSITIONS, new short[]{0, -200});
        canon.setObject(TAG_AF_POINTS_IN_FOCUS, new short[]{2});
        assertThat(read(canon)).containsExactly(new FocusArea(IN_FOCUS, .75, .75, .1, .05));
        canon.setInt(CanonMakernoteDirectory.CameraSettings.TAG_FOCUS_MODE_1, 3);
        assertThat(read(canon)).isEmpty();
    }

    @Test
    void nikonUsesVersionedCoordinateRecordsAndRejectsPhasePointBitmaps() {
        var nikon = new NikonType2MakernoteDirectory();
        for (var version : Map.of("0100", 0x10, "0101", 0x46, "0300", 0x2a, "0301", 0x2a,
                "0400", 0x3e, "0401", 0x3e, "0402", 0x3e).entrySet()) {
            for (var order : List.of(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
                int offset = version.getValue();
                var bytes = ByteBuffer.allocate(offset + 13).order(order);
                bytes.put(version.getKey().getBytes(StandardCharsets.US_ASCII));
                boolean contrast = version.getKey().startsWith("01");
                int flag = contrast ? 4 : 7;
                bytes.put(flag, (byte) 1);
                bytes.position(offset);
                for (int n : new int[]{6000, 4000, 4500, 1000, 300, 400}) bytes.putShort((short) n);
                bytes.put((byte) 1);
                nikon.setByteArray(NikonType2MakernoteDirectory.TAG_AF_INFO_2, bytes.array());
                assertThat(read(nikon)).containsExactly(
                        new FocusArea(contrast ? IN_FOCUS : POSITION, .75, .25, .05, .1));
                bytes.put(flag, (byte) 0);
                assertThat(read(nikon)).isEmpty();
            }
        }
        nikon.setByteArray(NikonType2MakernoteDirectory.TAG_AF_INFO_2, "0400".getBytes(StandardCharsets.US_ASCII));
        assertThat(read(nikon)).isEmpty();
    }

    @Test
    void nikonFocusResultIsOnlyConfirmationInAutofocusMode() {
        var nikon = new NikonType2MakernoteDirectory();
        var bytes = ByteBuffer.allocate(0x4b).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put("0401".getBytes(StandardCharsets.US_ASCII)).put(7, (byte) 1).position(0x3e);
        for (int n : new int[]{6000, 4000, 4500, 1000, 300, 400}) bytes.putShort((short) n);
        nikon.setByteArray(NikonType2MakernoteDirectory.TAG_AF_INFO_2, bytes.array());
        nikon.setString(NikonType2MakernoteDirectory.TAG_AF_TYPE, "AF-S  ");
        assertThat(read(nikon)).isEmpty();
        bytes.put(0x4a, (byte) 1);
        assertThat(read(nikon)).containsExactly(new FocusArea(IN_FOCUS, .75, .25, .05, .1));
        nikon.setString(NikonType2MakernoteDirectory.TAG_AF_TYPE, "MF");
        assertThat(read(nikon)).isEmpty();
    }

    @Test
    void fujiPointHasNoInventedSizeAndOutOfFocusOrCroppedExportsAreSkipped() {
        var fuji = new FujifilmMakernoteDirectory();
        fuji.setIntArray(FujifilmMakernoteDirectory.TAG_FOCUS_PIXEL, new int[]{300, 600});
        assertThat(read(fuji)).containsExactly(new FocusArea(POSITION, .25, .75, 0, 0));
        fuji.setInt(FujifilmMakernoteDirectory.TAG_FOCUS_WARNING, 1);
        assertThat(read(fuji)).isEmpty();
        fuji.setInt(FujifilmMakernoteDirectory.TAG_FOCUS_WARNING, 0);
        var metadata = new Metadata();
        metadata.addDirectory(fuji);
        var exif = new ExifSubIFDDirectory();
        exif.setInt(ExifSubIFDDirectory.TAG_EXIF_IMAGE_WIDTH, 1200);
        exif.setInt(ExifSubIFDDirectory.TAG_EXIF_IMAGE_HEIGHT, 800);
        metadata.addDirectory(exif);
        assertThat(CameraFocusReader.read(metadata, 400, 400)).isEmpty();
        assertThat(CameraFocusReader.read(metadata, 600, 400)).isEqualTo(read(fuji));
    }

    @Test
    void noFabricatedSonyCenterOrInvalidBoxes() {
        var sony = new SonyType1MakernoteDirectory();
        for (int[] coords : List.of(new int[]{1200, 800, 600, 400}, new int[]{0, 0, 0, 0},
                new int[]{1200, 800, -5, 50}, new int[]{1200, 800, 1300, 400}, new int[]{12})) {
            sony.setIntArray(0x2027, coords);
            assertThat(read(sony)).isEmpty();
        }
        sony.setIntArray(0x2027, new int[]{1200, 800, 300, 300});
        assertThat(read(sony)).containsExactly(new FocusArea(POSITION, .25, .375, 0, 0));
        sony.setInt(SonyType1MakernoteDirectory.TAG_FOCUS_MODE, 0);
        assertThat(read(sony)).isEmpty();
    }
}
