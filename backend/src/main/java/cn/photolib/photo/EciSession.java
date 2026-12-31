package cn.photolib.photo;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** 只授权当前实例直接从 VPC 发起的请求。缩容与占用处理名额在同一把锁下互斥。 */
@Component
@RequiredArgsConstructor
public class EciSession {
    private final Clock clock;
    private byte[] bearer;
    private int workers;
    private int busy;
    private boolean draining;
    private Instant lastContact;

    synchronized void start(String token, int workers) {
        this.bearer = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.workers = workers;
        draining = false;
        lastContact = clock.instant();
    }

    public synchronized boolean accepts(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (bearer == null || header == null || !EciProperties.privateIpv4(request.getRemoteAddr())
                || request.getHeader("Forwarded") != null || request.getHeader("X-Forwarded-For") != null
                || !MessageDigest.isEqual(bearer, header.getBytes(StandardCharsets.UTF_8))) return false;
        lastContact = clock.instant();
        return true;
    }

    synchronized boolean reserve() {
        if (bearer == null || draining || busy >= workers) return false;
        busy++;
        return true;
    }

    synchronized void release() {
        busy--;
    }

    synchronized boolean shouldStop(int waiting) {
        // 实例未正常启动、进程退出或失联时也要释放，避免一直计费。
        draining = waiting < 3 || clock.instant().isAfter(lastContact.plus(Duration.ofMinutes(5)));
        if (draining && busy == 0) {
            bearer = null;
            return true;
        }
        return false;
    }
}
