-- 空值表示永久有效，保留已有分享链接的访问范围和地址。
ALTER TABLE doc_file_share ADD COLUMN expires_at DATETIME(3) NULL;
