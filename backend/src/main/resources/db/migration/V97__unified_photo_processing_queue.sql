-- 同一事务提交照片和待办。队列只存编号，原片仍在对象存储或 ZIP 工作目录。
CREATE TABLE photo_processing_queue (
    sequence_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    photo_id BIGINT NOT NULL UNIQUE,
    interactive TINYINT NOT NULL DEFAULT 0,
    CONSTRAINT fk_processing_queue_photo FOREIGN KEY (photo_id) REFERENCES photo(id) ON DELETE CASCADE
);
CREATE INDEX idx_photo_processing_order ON photo_processing_queue (interactive DESC, sequence_id);

INSERT INTO photo_processing_queue (photo_id)
SELECT photo_id FROM photo_zip_queue UNION SELECT photo_id FROM photo_ftp_queue ORDER BY photo_id;

DROP TABLE photo_zip_queue;
DROP TABLE photo_ftp_queue;
