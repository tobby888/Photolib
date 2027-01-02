-- 单主站。创建前记录保护期限，避免响应丢失或重启后重复申请。不保存令牌或签名地址。
CREATE TABLE eci_schedule (
    id TINYINT PRIMARY KEY,
    paused BOOLEAN NOT NULL,
    pending_until_ms BIGINT NOT NULL,
    CHECK (id = 1)
);
INSERT INTO eci_schedule (id, paused, pending_until_ms) VALUES (1, FALSE, 0);
