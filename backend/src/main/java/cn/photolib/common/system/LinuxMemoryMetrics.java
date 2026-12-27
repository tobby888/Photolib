package cn.photolib.common.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Linux 内存指标，单位为字节。RSS、VmSwap 只看本进程。
 * /proc/meminfo 的可用内存、文件缓存和交换空间反映系统视图，可能与容器限额不同。
 * 仅采集指定的数值，字段缺失时留空，真实的零值保留。
 */
public record LinuxMemoryMetrics(Long processRss, Long memoryAvailable, Long fileCache,
                                 Long swapTotal, Long swapFree, Long processSwap) {
    private static final LinuxMemoryMetrics EMPTY = new LinuxMemoryMetrics(null, null, null, null, null, null);
    private static final Pattern KILOBYTES = Pattern.compile("\\s*([0-9]+)\\s+kB\\s*");
    private static final Set<String> PROCESS = Set.of("VmRSS", "VmSwap");
    private static final Set<String> SYSTEM = Set.of("MemAvailable", "Cached", "SwapTotal", "SwapFree");
    private static final Set<String> AVAILABLE = Set.of("MemAvailable");

    private static boolean isLinux() {
        try {
            return "Linux".equalsIgnoreCase(System.getProperty("os.name"));
        } catch (SecurityException unavailable) {
            return false;
        }
    }

    public static LinuxMemoryMetrics read() {
        return isLinux() ? read(Path.of("/proc")) : EMPTY;
    }

    /** 仅读系统可用内存估值。缺失时返回 null，避免将可回收缓存误判为内存不足。 */
    public static Long availableBytes() {
        return isLinux() ? availableBytes(Path.of("/proc")) : null;
    }

    static Long availableBytes(Path proc) {
        return collect(proc.resolve("meminfo"), AVAILABLE).get("MemAvailable");
    }

    static LinuxMemoryMetrics read(Path proc) {
        var process = collect(proc.resolve("self/status"), PROCESS);
        var system = collect(proc.resolve("meminfo"), SYSTEM);
        return new LinuxMemoryMetrics(process.get("VmRSS"), system.get("MemAvailable"), system.get("Cached"),
                system.get("SwapTotal"), system.get("SwapFree"), process.get("VmSwap"));
    }

    private static Map<String, Long> collect(Path file, Set<String> fields) {
        Map<String, Long> values = new HashMap<>();
        // 只匹配 ASCII 字段，避免进程名称里的非 UTF-8 字节影响后面的数值。
        try (var reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            var match = KILOBYTES.matcher("");
            for (String line; (line = reader.readLine()) != null; ) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String key = line.substring(0, colon);
                if (!fields.contains(key) || !match.reset(line).region(colon + 1, line.length()).matches()) continue;
                try {
                    values.put(key, Math.multiplyExact(Long.parseLong(match.group(1)), 1024L));
                    if (values.size() == fields.size()) break;
                } catch (NumberFormatException | ArithmeticException ignored) {
                    // 单个值溢出不影响其他字段。
                }
            }
        } catch (IOException | SecurityException ignored) {
            // /proc 可能没有挂载，或只允许读取其中一份文件。
        }
        return values;
    }
}
