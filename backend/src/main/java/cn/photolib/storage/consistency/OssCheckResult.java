package cn.photolib.storage.consistency;

/** 一次精确 HEAD 的结论。 */
public enum OssCheckResult {
    /** 对象存在。 */
    EXISTS,
    /** 存储明确回答「不存在」（OSS 的 NoSuchKey）。数据库里有记录、桶里没有文件。 */
    MISSING,
    /**
     * HEAD 本身失败（网络、权限、限流……），什么也证明不了。这类结果只用来展示，
     * 不当缓存命中：下一次核对一定会重新 HEAD，免得一次抖动把对象「冷冻」成未知状态一整个冷却期。
     */
    ERROR;

    /** 冷却期内能不能直接拿它当结论、不再发 HEAD。 */
    public boolean cacheable() {
        return this != ERROR;
    }
}
