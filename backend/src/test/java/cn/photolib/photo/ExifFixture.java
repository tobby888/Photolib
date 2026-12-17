package cn.photolib.photo;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** 合成 EXIF，既有要显示的相机参数，也有不得出现在接口里的作者和序列号。 */
public final class ExifFixture {
    private ExifFixture() {}

    static byte[] tiff() {
        return tiff(0, 0, 1);
    }

    static byte[] tiff(int width, int height, int orientation) {
        ByteBuffer bytes = ByteBuffer.allocate(width > 0 ? 228 : 160);
        bytes.putInt(0x4d4d002a).putInt(8); // 大端 TIFF，首目录从第 8 字节开始
        bytes.putShort((short) 4);
        field(bytes, 0x0110, 2, 7, 128); // 型号
        field(bytes, 0x0112, 3, 1, orientation << 16);
        field(bytes, 0x013b, 2, 8, 136); // 作者
        field(bytes, 0x8769, 4, 1, 62);  // EXIF 子目录
        bytes.putInt(0);
        bytes.putShort((short) (width > 0 ? 5 : 4));
        field(bytes, 0x829a, 5, 1, 152); // 曝光时间
        field(bytes, 0x8827, 3, 1, 640 << 16);
        if (width > 0) field(bytes, 0x927c, 7, 68, 160);
        field(bytes, 0xa001, 3, 1, 1 << 16);
        field(bytes, 0xa431, 2, 8, 144); // 机身序列号
        bytes.putInt(0);
        bytes.position(128);
        bytes.put("Camera\0\0Private\0Secret!\0".getBytes(StandardCharsets.US_ASCII));
        bytes.putInt(1).putInt(250);
        if (width > 0) {
            bytes.put("SONY DSC \0\0\0".getBytes(StandardCharsets.US_ASCII));
            bytes.putShort((short) 3);
            field(bytes, 0x201b, 1, 1, 2 << 24); // AF-S
            field(bytes, 0x2027, 3, 4, 214);
            field(bytes, 0x2037, 3, 3, 222);
            bytes.putInt(0);
            for (int n : new int[]{width, height, width / 4, height / 2, width / 10, height / 10, 257}) {
                bytes.putShort((short) n);
            }
        }
        return bytes.array();
    }

    private static void field(ByteBuffer bytes, int tag, int type, int count, int value) {
        bytes.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    public static byte[] withExif(byte[] jpeg) {
        return withExif(jpeg, tiff());
    }

    public static byte[] withFocus(byte[] jpeg, int width, int height, int orientation) {
        return withExif(jpeg, tiff(width, height, orientation));
    }

    private static byte[] withExif(byte[] jpeg, byte[] tiff) {
        return ByteBuffer.allocate(jpeg.length + 10 + tiff.length)
                .put(jpeg, 0, 2).putShort((short) 0xffe1).putShort((short) (8 + tiff.length))
                .put("Exif\0\0".getBytes(StandardCharsets.US_ASCII)).put(tiff)
                .put(jpeg, 2, jpeg.length - 2).array();
    }
}
