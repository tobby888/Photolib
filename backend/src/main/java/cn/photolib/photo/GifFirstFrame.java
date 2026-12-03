package cn.photolib.photo;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 把 GIF 的第一帧按逻辑画布存成 PNG，交给原生层照常编码成 WebP 缩略图。
 *
 * <p>由原生 libvips 的 GIF 解码器完成：首帧可能比画布小、带偏移（只画了变化的那一块），
 * 解码器会按图像描述符里的位置把它贴到画布上；首帧带透明色时画布其余部分透明，否则按 GIF89a
 * 填逻辑画布的背景色。画布尺寸在调用前已经由
 * {@link AnimatedImages#inspectGif} 卡在 4096×4096 像素以内，这里再按同一上限校验一次。</p>
 *
 * <p>以前用 JDK ImageIO / Java2D 解码，GraalVM Native Image 在 macOS 上没有 AWT，
 * 见 {@link StillImages}。</p>
 */
final class GifFirstFrame {
    /** 输出是 PNG，质量参数不起作用，只需落在原生层接受的范围内。 */
    private static final int UNUSED_JPEG_QUALITY = 100;

    private GifFirstFrame() {
    }

    static void writePng(Path gif, Path png) throws IOException {
        NativeImageProcessor.instance().normalize(gif, png, AnimatedImages.GIF, AnimatedImages.PNG,
                AnimatedImages.MAX_GIF_DIMENSION, AnimatedImages.MAX_GIF_PIXELS,
                UNUSED_JPEG_QUALITY, true);
    }
}
