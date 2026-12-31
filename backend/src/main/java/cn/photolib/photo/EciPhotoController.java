package cn.photolib.photo;

import cn.photolib.audit.AuditSkip;
import cn.photolib.storage.StorageProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 租约只引用已校验的原片。实例不接触对象键、数据库或用户会话。 */
@RestController
@RequestMapping("/internal/eci")
@RequiredArgsConstructor
class EciPhotoController {
    private final EciSession session;
    private final PhotoProcessingService processing;
    private final StorageProperties storage;
    private final Clock clock;
    private final Map<UUID, Lease> leases = new ConcurrentHashMap<>();

    private record Lease(PhotoProcessingService.RemotePhoto photo, Instant expires) {}

    @GetMapping("/native/{library}")
    void library(@PathVariable String library, HttpServletResponse response) throws IOException {
        String resource = switch (library) {
            case "vips" -> EciCloud.VIPS_RESOURCE;
            case "processor" -> EciCloud.PROCESSOR_RESOURCE;
            default -> null;
        };
        if (resource == null) {
            response.setStatus(404);
            return;
        }
        response.setContentType("application/octet-stream");
        try (var stream = EciPhotoController.class.getResourceAsStream(resource)) {
            if (stream == null) throw new IOException("缺少 Linux 原生图片组件");
            stream.transferTo(response.getOutputStream());
        }
    }

    @PostMapping("/claim")
    @AuditSkip("内网工作进程轮询，上传、完成或失败由主站处理流程记录")
    void claim(HttpServletResponse response) throws IOException {
        if (!session.reserve()) {
            response.setStatus(204);
            return;
        }
        PhotoProcessingService.RemotePhoto photo = null;
        try {
            photo = processing.claimRemote();
            if (photo == null) {
                response.setStatus(204);
                return;
            }
        } finally {
            if (photo == null) session.release();
        }
        UUID id = UUID.randomUUID();
        Lease lease = new Lease(photo, clock.instant().plusSeconds(300));
        leases.put(id, lease);
        try {
            response.setHeader("X-Job-Id", id.toString());
            response.setHeader("X-Target-Bytes", Long.toString(storage.imageTargetBytes()));
            response.setContentType(photo.type());
            response.setContentLengthLong(Files.size(photo.source()));
            Files.copy(photo.source(), response.getOutputStream());
        } catch (IOException failure) {
            finish(id, lease, null);
            throw failure;
        }
    }

    @PostMapping(value = "/jobs/{id}/result", consumes = "image/jpeg")
    @AuditSkip("ECI 返回临时成品，由主站统一校验、落库并记录失败")
    void result(@PathVariable UUID id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        Lease lease = leases.get(id);
        if (lease == null) {
            response.setStatus(409);
            return;
        }
        Path jpeg = null;
        try {
            long size = request.getContentLengthLong();
            if (size <= 0 || size > storage.imageTargetBytes()) {
                response.setStatus(413);
                return;
            }
            Path file = Files.createTempFile(lease.photo().directory(), "eci-", ".jpg");
            try (var out = Files.newOutputStream(file)) {
                var input = request.getInputStream();
                byte[] buffer = new byte[65536];
                long remaining = size;
                while (remaining > 0) {
                    int n = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (n == -1) throw new IOException("ECI 成品传输中断");
                    out.write(buffer, 0, n);
                    remaining -= n;
                }
            }
            jpeg = file;
            response.setStatus(204);
        } finally {
            if (!finish(id, lease, jpeg)) response.setStatus(409);
        }
    }

    @PostMapping("/jobs/{id}/fail")
    @AuditSkip("ECI 放弃租约，主站使用已校验的原片继续本地处理")
    void fail(@PathVariable UUID id, HttpServletResponse response) {
        Lease lease = leases.get(id);
        response.setStatus(lease != null && finish(id, lease, null) ? 204 : 409);
    }

    @Scheduled(fixedDelay = 5000)
    void expire() {
        leases.forEach((id, lease) -> {
            if (!clock.instant().isBefore(lease.expires())) finish(id, lease, null);
        });
    }

    // 回传、超时、主动放弃三者只有一个能提交。直到本地流水线完成才放回名额，限制暂存磁盘用量。
    private boolean finish(UUID id, Lease lease, Path jpeg) {
        if (!leases.remove(id, lease)) return false;
        boolean expired = !clock.instant().isBefore(lease.expires());
        processing.finishRemote(lease.photo(), expired ? null : jpeg)
                .whenComplete((ignored, error) -> session.release());
        return !expired;
    }
}
