package cn.photolib.common.upload;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Lightweight JPEG/PNG/GIF magic-byte detection without decoding image pixels. */
public final class ImageSignature {
    private static final byte[] PNG = {
            (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a
    };

    private ImageSignature() {
    }

    public static String detect(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            return detect(input);
        }
    }

    public static String detect(InputStream input) throws IOException {
        byte[] header = input.readNBytes(PNG.length);
        if (header.length >= 3
                && (header[0] & 0xff) == 0xff
                && (header[1] & 0xff) == 0xd8
                && (header[2] & 0xff) == 0xff) {
            return "image/jpeg";
        }
        if (header.length >= PNG.length) {
            boolean matches = true;
            for (int index = 0; index < PNG.length; index++) {
                matches &= header[index] == PNG[index];
            }
            if (matches) return "image/png";
        }
        if (header.length >= 6 && header[0] == 'G' && header[1] == 'I' && header[2] == 'F'
                && header[3] == '8' && (header[4] == '7' || header[4] == '9') && header[5] == 'a') {
            return "image/gif";
        }
        return null;
    }

    public static boolean matches(Path path, String declaredContentType) throws IOException {
        if (ImageUploadPolicy.RAW.equals(declaredContentType)) {
            try (InputStream input = Files.newInputStream(path)) {
                return cameraContainer(input.readNBytes(16));
            }
        }
        return declaredContentType != null && declaredContentType.equals(detect(path));
    }

    /** 这里只筛掉伪造扩展名的文件。TIFF 族容器还必须由 RawLab 成功识别并解码传感器数据。 */
    private static boolean cameraContainer(byte[] header) {
        if (header.length < 16) return false;
        String bytes = new String(header, StandardCharsets.ISO_8859_1);
        return bytes.startsWith("II*\0") || bytes.startsWith("MM\0*")  // TIFF、DNG、CR2、NEF、ARW 等
                || bytes.startsWith("IIRO") || bytes.startsWith("IIRS") || bytes.startsWith("MMOR")
                || bytes.startsWith("IIU\0")                          // Panasonic RW2
                || bytes.startsWith("II\032\0\0\0HEAPCCDR")           // Canon CRW
                || bytes.startsWith("ftypcrx ", 4)                     // Canon CR3
                || bytes.startsWith("FUJIFILMCCD-RAW ")
                || bytes.startsWith("FOVb") || bytes.startsWith("\0MRM")
                || bytes.startsWith("IIII") || bytes.startsWith("MMMM"); // Phase One
    }

    public static String sha256(Path path) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JVM 不支持 SHA-256", impossible);
        }
        try (InputStream input = new DigestInputStream(Files.newInputStream(path), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
