package cn.photolib.common.system;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class LinuxMemoryMetricsTests {
    @TempDir Path proc;

    @Test
    void collectsOnlyTheRequestedMetricsAndConvertsKilobytesToBytes() throws IOException {
        Files.writeString(Files.createDirectory(proc.resolve("self")).resolve("status"), """
                Name:\tÿ
                VmHWM:\t 1000 kB
                VmRSS:\t  300 kB
                VmSwap:     0 kB
                """, StandardCharsets.ISO_8859_1);
        Files.writeString(proc.resolve("meminfo"), """
                MemFree:        100 kB
                MemAvailable:  4096 kB
                Cached:        2048 kB
                SwapCached:    1024 kB
                SwapTotal:  8388608 kB
                SwapFree:   7340032 kB
                """);

        assertThat(LinuxMemoryMetrics.read(proc)).isEqualTo(new LinuxMemoryMetrics(
                300L * 1024, 4096L * 1024, 2048L * 1024, 8388608L * 1024, 7340032L * 1024, 0L));
    }

    @Test
    void missingFilesAndFieldsDoNotTurnIntoZeros() throws IOException {
        assertThat(LinuxMemoryMetrics.read(proc))
                .isEqualTo(new LinuxMemoryMetrics(null, null, null, null, null, null));
        Files.writeString(Files.createDirectory(proc.resolve("self")).resolve("status"), "VmRSS: 4 kB\n");
        assertThat(LinuxMemoryMetrics.read(proc))
                .isEqualTo(new LinuxMemoryMetrics(4096L, null, null, null, null, null));
    }

    @Test
    void availableBytesOnlyUsesTheKernelsEstimateAndReadsItFresh() throws IOException {
        Path meminfo = proc.resolve("meminfo");
        assertThat(LinuxMemoryMetrics.availableBytes(proc)).isNull();
        Files.writeString(meminfo, "MemFree: 7 kB\nCached: 90 kB\n");
        assertThat(LinuxMemoryMetrics.availableBytes(proc)).isNull();
        Files.writeString(meminfo, "MemFree: 7 kB\nMemAvailable: 40 kB\n");
        assertThat(LinuxMemoryMetrics.availableBytes(proc)).isEqualTo(40960L);
        Files.writeString(meminfo, "MemAvailable: 0 kB\n");
        assertThat(LinuxMemoryMetrics.availableBytes(proc)).isZero();
    }

    @Test
    void invalidUnitsNegativeValuesAndOverflowDoNotDiscardOtherMetrics() throws IOException {
        Files.writeString(proc.resolve("meminfo"), """
                MemAvailable: -1 kB
                Cached: 100 MB
                SwapTotal: 9223372036854775807 kB
                SwapFree: 0 kB
                """);
        assertThat(LinuxMemoryMetrics.read(proc))
                .isEqualTo(new LinuxMemoryMetrics(null, null, null, null, 0L, null));
    }
}
