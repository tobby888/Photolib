package cn.photolib.mail;

/** 发一封邮件。失败抛 {@link MailDeliveryException}，消息是可以直接给人看的原因。 */
public interface MailSender {
    boolean configured();

    /** 发件邮箱地址，未配置时为 {@code null}。 */
    String fromAddress();

    void send(OutgoingMail mail);

    /**
     * 未配置或远程服务异常时返回面向管理员的明确原因；本地 SMTP 未配置时返回 {@code null} 以沿用默认文案。
     */
    default String unconfiguredReason() {
        return null;
    }
}
