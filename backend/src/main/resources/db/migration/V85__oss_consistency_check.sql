-- OSS 文件一致性核对（管理员面板 → OSS 文件核对）。
--
-- 阿里云 OSS 的 HEAD 请求按次计费，而应用会在缓存窗口内被反复重新部署，所以核对结果
-- 必须落库而不是放在内存里：重启之后照样能用上次的结果，不必为同一个对象再付一次钱。
--
-- oss_consistency_setting：只有 id=1 一行。cache_ttl_minutes 是核对记录的保留时长，
--   超过就删除；recheck_interval_minutes 是冷却期，冷却期内的记录直接当结果用、不再 HEAD。
--   冷却期不能长于保留时长，否则记录在可以复查之前就被删掉了。
-- oss_object_check：每张图片一行，记的是「哪一个 object_key 在什么时候查出了什么」。
--   object_key 变了（重新处理过）旧结果就不算数。不对 photo 建外键：它只是缓存，
--   照片删掉以后由过期清理收走即可。
-- oss_consistency_run：每次手动核对一行，进度也写在这里，页面刷新、换一台电脑都能看到；
--   应用重启时还在跑的那次会被标成 INTERRUPTED。
CREATE TABLE oss_consistency_setting (
    id TINYINT NOT NULL PRIMARY KEY,
    cache_ttl_minutes INT NOT NULL,
    recheck_interval_minutes INT NOT NULL,
    updated_by BIGINT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT chk_oss_consistency_setting_singleton CHECK (id = 1),
    CONSTRAINT chk_oss_consistency_setting_ttl CHECK (cache_ttl_minutes > 0),
    CONSTRAINT chk_oss_consistency_setting_recheck
        CHECK (recheck_interval_minutes >= 0 AND recheck_interval_minutes <= cache_ttl_minutes)
);

INSERT INTO oss_consistency_setting (id, cache_ttl_minutes, recheck_interval_minutes)
VALUES (1, 10080, 1440);

CREATE TABLE oss_object_check (
    photo_id BIGINT NOT NULL PRIMARY KEY,
    object_key VARCHAR(512) NOT NULL,
    check_result VARCHAR(16) NOT NULL,
    object_size BIGINT NULL,
    error_message VARCHAR(500) NULL,
    checked_at DATETIME(6) NOT NULL,
    CONSTRAINT chk_oss_object_check_result CHECK (check_result IN ('EXISTS', 'MISSING', 'ERROR')),
    INDEX idx_oss_object_check_checked_at (checked_at),
    INDEX idx_oss_object_check_result (check_result, checked_at)
);

CREATE TABLE oss_consistency_run (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    run_mode VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    total_count INT NOT NULL DEFAULT 0,
    processed_count INT NOT NULL DEFAULT 0,
    cache_hit_count INT NOT NULL DEFAULT 0,
    head_count INT NOT NULL DEFAULT 0,
    exists_count INT NOT NULL DEFAULT 0,
    missing_count INT NOT NULL DEFAULT 0,
    error_count INT NOT NULL DEFAULT 0,
    message VARCHAR(500) NULL,
    started_by BIGINT NULL,
    started_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6) NULL,
    CONSTRAINT chk_oss_consistency_run_mode CHECK (run_mode IN ('INCREMENTAL', 'FORCE')),
    CONSTRAINT chk_oss_consistency_run_status
        CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'INTERRUPTED')),
    INDEX idx_oss_consistency_run_status (status)
);
