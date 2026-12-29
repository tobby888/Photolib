-- 原件由 FTP 服务直传至对象存储。这里只保存已提交、处理线程还没领取的相机照片编号。
CREATE TABLE photo_ftp_queue (
    photo_id BIGINT PRIMARY KEY,
    CONSTRAINT fk_ftp_queue_photo FOREIGN KEY (photo_id) REFERENCES photo(id) ON DELETE CASCADE
);
