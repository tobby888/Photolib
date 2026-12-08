-- 统计导出信息邮件（数据统计面板「发送导出信息」）。
--
-- 1. STATISTICS_EXPORT_MAIL_SEND：持有此权限的全局账号可在数据统计面板自定义时间范围和成员范围，
--    生成清算周期内的工时排名、被引用排名、有记录名单、无记录名单、无工时名单，以及对应的 Excel
--    表格下载链接，通过邮件服务发到触发者本人邮箱。默认授予管理员组和部长组。
-- 2. statistics_export_mail_setting：单行配置（id=1），由管理员设置邮件中下发的 Excel CDN/存储
--    签名下载链接的有效期（分钟，5 分钟 ～ 30 天，默认 24 小时 = 1440 分钟）。
-- 3. statistics_export_mail：记录每次发送的统计导出邮件摘要、对象存储路径前缀与链接过期时间，
--    供站内「发送记录」查看与重新下载。

CREATE TABLE statistics_export_mail_setting (
    id TINYINT NOT NULL PRIMARY KEY,
    download_ttl_minutes INT NOT NULL,
    updated_by BIGINT NULL,
    updated_by_name VARCHAR(100) NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT chk_statistics_export_mail_setting_singleton CHECK (id = 1),
    CONSTRAINT chk_statistics_export_mail_setting_ttl
        CHECK (download_ttl_minutes >= 5 AND download_ttl_minutes <= 43200)
);

INSERT INTO statistics_export_mail_setting (id, download_ttl_minutes)
VALUES (1, 1440);

CREATE TABLE statistics_export_mail (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    -- SENT / FAILED
    status VARCHAR(16) NOT NULL,
    from_date DATE NOT NULL,
    to_date DATE NOT NULL,
    created_by BIGINT NOT NULL,
    created_by_name VARCHAR(100) NOT NULL,
    recipient_email VARCHAR(255) NOT NULL,
    selected_count INT NOT NULL DEFAULT 0,
    with_records_count INT NOT NULL DEFAULT 0,
    without_records_count INT NOT NULL DEFAULT 0,
    without_worklog_count INT NOT NULL DEFAULT 0,
    worklog_ranked_count INT NOT NULL DEFAULT 0,
    adoption_ranked_count INT NOT NULL DEFAULT 0,
    total_confirmed_minutes INT NOT NULL DEFAULT 0,
    total_adopted_photos INT NOT NULL DEFAULT 0,
    object_prefix VARCHAR(255) NOT NULL,
    download_ttl_minutes INT NOT NULL DEFAULT 1440,
    download_expires_at DATETIME(6) NOT NULL,
    subject VARCHAR(200) NOT NULL,
    error_message VARCHAR(1000) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    sent_at DATETIME(6) NULL
);
CREATE INDEX idx_statistics_export_mail_created ON statistics_export_mail(created_by, created_at);

INSERT INTO permission_group_permission(group_id, permission_code)
SELECT id, 'STATISTICS_EXPORT_MAIL_SEND' FROM permission_group
WHERE code IN ('ADMIN', 'MINISTER');
