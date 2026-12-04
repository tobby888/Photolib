package cn.photolib.storage.consistency;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/** 测试用的可拨动时钟：验证冷却期与保留时长时把时间往前拨，而不是真的等。 */
public final class MutableClock extends Clock {
    private final ZoneId zone;
    private Instant now;

    public MutableClock(LocalDateTime start) {
        this.zone = OssObjectCheckStore.ZONE;
        this.now = start.atZone(zone).toInstant();
    }

    public void advance(Duration duration) {
        now = now.plus(duration);
    }

    public LocalDateTime localNow() {
        return LocalDateTime.ofInstant(now, zone);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Instant instant() {
        return now;
    }
}
