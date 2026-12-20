-- 保留已有分享地址，版本号用于防止覆盖其他人的修改，并通知已打开的分享页。
ALTER TABLE doc_file_share ADD COLUMN version INT NOT NULL DEFAULT 1;
