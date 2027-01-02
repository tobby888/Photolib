package cn.photolib.photo;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;

/** 只授权当前实例直接从 VPC 发起的请求。缩容与占用处理名额在同一把锁下互斥。 */
@Component
@RequiredArgsConstructor
public class EciSession {
    private static final String GENERATION = EciSession.class.getName();
    private final Clock clock;
    private byte[] bearer;
    private long generation;
    private int workers;
    private int reserved;
    private int inFlight;
    private boolean draining;
    private boolean contacted;
    private Instant lastContact;
    private Instant lastResult;

    synchronized void start(String token, int workers) {
        generation++;
        this.bearer = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.workers = workers;
        reserved = inFlight = 0;
        draining = false;
        contacted = false;
        lastContact = clock.instant();
        lastResult = null;
    }

    public synchronized boolean accepts(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (bearer == null || header == null || !EciProperties.privateIpv4(request.getRemoteAddr())
                || request.getHeader("Forwarded") != null || request.getHeader("X-Forwarded-For") != null
                || !MessageDigest.isEqual(bearer, header.getBytes(StandardCharsets.UTF_8))) return false;
        // 在鉴权与控制器执行之间也可能换实例，后续领取和回传都须匹配本次会话。
        request.setAttribute(GENERATION, generation);
        contacted = true;
        lastContact = clock.instant();
        return true;
    }

    synchronized boolean current(long owner) {
        return bearer != null && generation == owner;
    }

    synchronized boolean owns(HttpServletRequest request, long owner) {
        return current(owner) && Long.valueOf(owner).equals(request.getAttribute(GENERATION));
    }

    // 名额限制原片准备和本地暂存量。只有已交给云端的租约才需要等它回传。
    synchronized long reserve(HttpServletRequest request) {
        if (draining || reserved >= workers || !owns(request, generation)) return 0;
        reserved++;
        return generation;
    }

    synchronized boolean dispatch(long owner) {
        if (draining || !current(owner)) return false;
        inFlight++;
        return true;
    }

    synchronized boolean finish(long owner) {
        if (!current(owner)) return false;
        inFlight--;
        return true;
    }

    synchronized void validated(long owner) {
        if (current(owner)) lastResult = clock.instant();
    }

    synchronized void release(long owner) {
        if (current(owner)) reserved--;
    }

    synchronized void revoke() {
        bearer = null;
        reserved = inFlight = 0;
        draining = true;
    }

    synchronized boolean shouldStop(int waiting) {
        draining = waiting < 3;
        if (bearer == null || !clock.instant().isBefore(lastContact.plusSeconds(300)) || draining && inFlight == 0) {
            revoke();
            return true;
        }
        return false;
    }

    synchronized Instant lastContact() { return lastContact; }
    synchronized Instant lastResult() { return lastResult; }
    synchronized int inFlight() { return inFlight; }
    synchronized boolean draining() { return draining; }
    synchronized boolean contacted() { return contacted; }
}
