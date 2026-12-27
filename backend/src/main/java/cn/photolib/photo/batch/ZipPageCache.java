package cn.photolib.photo.batch;

import cn.photolib.common.system.LinuxMemoryMetrics;
import cn.photolib.common.upload.ImageUploadPolicy;
import cn.photolib.common.upload.SafeImageZipExtractor.DestinationFactory;
import com.sun.jna.Library;
import com.sun.jna.Native;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 每个图库 ZIP 独立使用。解出的图片要等用户确认标签才能处理，大包低内存时可让内核
 * 提早回收旧条目的干净缓存页。提示不保证回收，不同步刷盘，不修改或删除文件。
 */
final class ZipPageCache implements DestinationFactory {
    private static final long CHECK_BYTES = 64L * 1024 * 1024;
    // 以两份内置单图上限留余量，不随管理员的上传设置变化。只看 MemAvailable。
    private static final long RESERVE_BYTES = 2 * ImageUploadPolicy.MAX_IMAGE_BYTES;

    private final DestinationFactory files;
    private final Supplier<Long> availableBytes;
    private final Predicate<Path> advise;
    private final ArrayDeque<Path> pending = new ArrayDeque<>();
    private final ArrayDeque<Path> retry = new ArrayDeque<>();
    private int eligible;
    private long recentBytes;
    private boolean disabled;

    static DestinationFactory guard(DestinationFactory files) {
        String arch = System.getProperty("os.arch", "");
        if (!"Linux".equals(System.getProperty("os.name"))
                || !("amd64".equals(arch) || "x86_64".equals(arch))) return files;
        return new ZipPageCache(files, LinuxMemoryMetrics::availableBytes, ZipPageCache::release);
    }

    ZipPageCache(DestinationFactory files, Supplier<Long> availableBytes, Predicate<Path> advise) {
        this.files = files;
        this.availableBytes = availableBytes;
        this.advise = advise;
    }

    @Override
    public Path create(String extension) throws IOException {
        return files.create(extension);
    }

    @Override
    public void afterClose(Path file, long bytes) {
        if (disabled || bytes == 0) return;
        pending.addLast(file);
        recentBytes += bytes;
        if (recentBytes < CHECK_BYTES) return;
        recentBytes = 0;
        // 只考虑上一个检查点之前的条目，给内核留出后台写回的时间。
        if (eligible > 0) {
            try {
                Long available = availableBytes.get();
                if (available == null) {
                    disabled = true;
                } else if (available < RESERVE_BYTES) {
                    disabled = !adviseOlderFiles();
                } else {
                    retry.clear();
                }
            } catch (LinkageError | RuntimeException unavailable) {
                // 缺少 JNA、libc 符号或 /proc 时，继续常规流式解包。
                disabled = true;
            }
            if (disabled) {
                pending.clear();
                retry.clear();
            }
        }
        eligible = pending.size();
    }

    private boolean adviseOlderFiles() {
        // 第一次建议时脏页可能还在写回。若下一轮仍有压力，再提示一次，之后不再访问此文件。
        while (!retry.isEmpty()) {
            if (!advise.test(retry.removeFirst())) return false;
        }
        for (int i = 0; i < eligible; i++) {
            Path older = pending.removeFirst();
            if (!advise.test(older)) return false;
            retry.addLast(older);
        }
        return true;
    }

    static boolean release(Path file) {
        // Linux x86-64 的 O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK。
        int fd = LibC.INSTANCE.open(file.toString(), 02000000 | 0400000 | 04000);
        if (fd < 0) return false;
        try {
            Path opened = Path.of("/proc/self/fd/" + fd);
            if (!file.equals(Files.readSymbolicLink(opened)) || !Files.isRegularFile(opened)
                    || !Integer.valueOf(1).equals(Files.getAttribute(opened, "unix:nlink"))) return false;
            return LibC.INSTANCE.posix_fadvise(fd, 0L, 0L, 4 /* POSIX_FADV_DONTNEED */) == 0;
        } catch (IOException unavailable) {
            return false;
        } finally {
            LibC.INSTANCE.close(fd);
        }
    }

    interface LibC extends Library {
        LibC INSTANCE = Native.load("c", LibC.class);
        int open(String file, int flags);
        int posix_fadvise(int fd, long offset, long length, int advice);
        int close(int fd);
    }

    static final class Hints implements RuntimeHintsRegistrar {
        @Override
        public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
            hints.proxies().registerJdkProxy(LibC.class);
            hints.reflection().registerType(LibC.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        }
    }
}
