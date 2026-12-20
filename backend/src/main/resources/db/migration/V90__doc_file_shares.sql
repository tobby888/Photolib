-- 一个文件可以有多条独立链接。指定成员的名单复用 resource_access_grant，类型为 FILE_SHARE。
CREATE TABLE doc_file_share (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    token CHAR(26) NOT NULL UNIQUE,
    file_id BIGINT NOT NULL,
    created_by BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    member_visibility VARCHAR(16) NULL,
    password_hash VARCHAR(100) NULL,
    allow_download BOOLEAN NOT NULL,
    CONSTRAINT fk_file_share_file FOREIGN KEY (file_id) REFERENCES doc_file(id),
    CONSTRAINT fk_file_share_creator FOREIGN KEY (created_by) REFERENCES app_user(id),
    CONSTRAINT ck_file_share_members CHECK (member_visibility IN ('MEMBERS', 'RESTRICTED')),
    CONSTRAINT ck_file_share_access CHECK (member_visibility IS NOT NULL OR password_hash IS NOT NULL),
    INDEX idx_file_shares (file_id, id)
);

-- 密码会话只用于一条分享链接，预览票据只用于一个文件的内联读取。撤销链接同步作废两者。
CREATE TABLE doc_file_ticket (
    token_hash CHAR(64) PRIMARY KEY,
    purpose VARCHAR(12) NOT NULL,
    file_id BIGINT NOT NULL,
    share_id BIGINT NULL,
    expires_at_ms BIGINT NOT NULL,
    CONSTRAINT fk_file_ticket_file FOREIGN KEY (file_id) REFERENCES doc_file(id),
    CONSTRAINT fk_file_ticket_share FOREIGN KEY (share_id) REFERENCES doc_file_share(id) ON DELETE CASCADE,
    INDEX idx_file_ticket_expiry (expires_at_ms)
);
