package cn.photolib.photo;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** 合成 EXIF，既有要显示的相机参数，也有不得出现在接口里的作者和序列号。 */
public final class ExifFixture {
    private ExifFixture() {}

    static byte[] tiff() {
        ByteBuffer bytes = ByteBuffer.allocate(136);
        bytes.putInt(0x4d4d002a).putInt(8); // 大端 TIFF，首目录从第 8 字节开始
        bytes.putShort((short) 3);
        field(bytes, 0x0110, 2, 7, 104); // 型号
        field(bytes, 0x013b, 2, 8, 112); // 作者
        field(bytes, 0x8769, 4, 1, 50);  // EXIF 子目录
        bytes.putInt(0);
        bytes.putShort((short) 4);
        field(bytes, 0x829a, 5, 1, 128); // 曝光时间
        field(bytes, 0x8827, 3, 1, 640 << 16);
        field(bytes, 0xa001, 3, 1, 1 << 16);
        field(bytes, 0xa431, 2, 8, 120); // 机身序列号
        bytes.putInt(0);
        bytes.put("Camera\0\0Private\0Secret!\0".getBytes(StandardCharsets.US_ASCII));
        bytes.putInt(1).putInt(250);
        return bytes.array();
    }

    private static void field(ByteBuffer bytes, int tag, int type, int count, int value) {
        bytes.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    public static byte[] withExif(byte[] jpeg) {
        byte[] tiff = tiff();
        return ByteBuffer.allocate(jpeg.length + 10 + tiff.length)
                .put(jpeg, 0, 2).putShort((short) 0xffe1).putShort((short) (8 + tiff.length))
                .put("Exif\0\0".getBytes(StandardCharsets.US_ASCII)).put(tiff)
                .put(jpeg, 2, jpeg.length - 2).array();
    }
}
