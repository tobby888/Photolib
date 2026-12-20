package cn.photolib.share;

import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.common.ratelimit.ClientAddress;
import cn.photolib.common.ratelimit.FixedWindowRateLimiter;
import cn.photolib.common.ratelimit.SharedAddressAllowance;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 分享链接匿名入口的进程内限速，和招募、文档那两处同源（{@link FixedWindowRateLimiter}）。
 *
 * <p>和它们不同的是这里**每个动作都记两个计数器**：一个带客户端地址，一个只带
 * 链接 token。原因是 {@link ClientAddress} 拿不到真实地址时失败开放（代理没把地址
 * 传过来时），只按地址记的话密码校验就等于没有限速——而密码正是这条链路上唯一
 * 一道可猜的门。只按 token 记的那一路把一条链接的猜测总量压住，代价是同一条链接上的
 * 正常访客会互相影响，所以只对写和密码这类低频动作用紧的额度，读列表的额度足够一个班的
 * 人同时看图。按地址的额度是一位访客的量，计数时由 {@link SharedAddressAllowance} 放大；
 * 按链接的额度不放大。</p>
 *
 * <p>这仍然只是纵深防御：进程内状态重启即失，分布式限流由网关负责。</p>
 */
@Component
public class ShareAccessRateLimiter {
    static final int MAX_TRACKED_KEYS = 4_096;
    private static final Pattern TOKEN = Pattern.compile("[0-9A-HJKMNP-TV-Z]{26}");

    private final FixedWindowRateLimiter limiter;
    private final SharedAddressAllowance allowance;

    public ShareAccessRateLimiter(Clock clock, SharedAddressAllowance allowance) {
        this.limiter = new FixedWindowRateLimiter(clock, MAX_TRACKED_KEYS);
        this.allowance = allowance;
    }

    public void requireAllowed(Action action, String token, String remoteAddress) {
        if (action == null) throw new IllegalArgumentException("rate-limit action is required");
        String linkKey = normalizeToken(token);
        if (linkKey == null) return;
        String remoteKey = ClientAddress.normalize(remoteAddress);
        boolean allowed = limiter.tryAcquire(
                action.name() + "|LINK|" + linkKey, action.linkLimit(), action.window());
        if (remoteKey != null) {
            allowed &= limiter.tryAcquire(
                    action.name() + '|' + linkKey + '|' + remoteKey,
                    allowance.perAddress(action.addressLimit()), action.window());
        }
        if (!allowed) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "操作过于频繁，请稍后重试");
        }
    }

    int trackedKeyCount() {
        return limiter.trackedKeyCount();
    }

    private static String normalizeToken(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        return TOKEN.matcher(normalized).matches() ? normalized : null;
    }

    public enum Action {
        /** 密码校验。额度最紧：这是唯一可以被猜的东西。 */
        PASSWORD(30, 10, Duration.ofMinutes(10)),
        /** 浏览图片列表。一条链接可能同时有一整个编辑部在看，额度给得宽。 */
        BROWSE(1_200, 240, Duration.ofMinutes(10)),
        /** 文件分享页等待权限更新，长轮询超时后重新核对版本。 */
        FILE_CHANGES(6_000, 240, Duration.ofMinutes(10)),
        /** 单张下载地址签发。每次都是一次真实的对象存储读取和账单。 */
        DOWNLOAD(600, 120, Duration.ofMinutes(10)),
        /** 打包下载：一次最多 200 张，成本远高于单张。 */
        BATCH_DOWNLOAD(60, 12, Duration.ofMinutes(10)),
        /** 标记/取消被引，会写进项目的采用记录。 */
        ADOPTION(300, 60, Duration.ofMinutes(10)),
        /**
         * 上传链接的写操作（签票据、完成上传）。额度要同时容得下"活动当天一个人
         * 传几百张"和"这是个匿名写入口"：按地址每 10 分钟 600 次约等于 300 张，
         * 再多的量应该走站内批量上传而不是这条链接。收满多少张另有硬上限，
         * 见 {@link ProjectShareUploadService#MAX_UPLOADS_PER_LINK}。
         */
        UPLOAD(3_000, 600, Duration.ofMinutes(10)),
        /** 查自己刚传那张的处理结果。纯读且会被轮询，额度给得比写宽。 */
        UPLOAD_STATUS(6_000, 1_200, Duration.ofMinutes(10)),
        /**
         * 申报工时。一个人一场活动报一两条，所以额度比上传紧得多：每一条都要部长或
         * 管理员逐条看过，这个入口被刷的代价是人的时间，不是存储。
         */
        WORKLOG(300, 20, Duration.ofMinutes(10)),
        /**
         * 切换上传链接会话的拍摄者。一个人替两三个人交图，来回切几次就够了；
         * 额度不必像上传那么宽，但也不能紧到让人在两个身份之间切换时撞上。
         */
        UPLOADER(300, 60, Duration.ofMinutes(10)),
        /**
         * 上传者删除自己传的图片。一次请求最多删 200 张，删错了、传重了才会用到，
         * 额度与切换拍摄者同一档：够一个人分几批删干净，不够把这个匿名写入口当成批量清空工具。
         */
        DELETE_OWN(300, 60, Duration.ofMinutes(10));

        private final int linkLimit;
        private final int addressLimit;
        private final Duration window;

        Action(int linkLimit, int addressLimit, Duration window) {
            this.linkLimit = linkLimit;
            this.addressLimit = addressLimit;
            this.window = window;
        }

        int linkLimit() {
            return linkLimit;
        }

        int addressLimit() {
            return addressLimit;
        }

        Duration window() {
            return window;
        }
    }
}
