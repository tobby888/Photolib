-- 为后台配置的每个 SMTP 发信服务增加可选的回信地址（Reply-To）与多个默认抄送地址（Cc，按换行符分隔存储）。
ALTER TABLE smtp_account ADD COLUMN reply_to VARCHAR(255) NULL;
ALTER TABLE smtp_account ADD COLUMN cc_addresses TEXT NULL;
