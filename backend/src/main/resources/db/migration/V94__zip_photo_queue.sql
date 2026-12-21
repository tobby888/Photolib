-- 仅记录已提交、处理线程还没取走的 ZIP 照片。领取后若进程中断，由原有卡单恢复任务接手。
CREATE TABLE photo_zip_queue (
    photo_id BIGINT PRIMARY KEY,
    CONSTRAINT fk_zip_queue_photo FOREIGN KEY (photo_id) REFERENCES photo(id) ON DELETE CASCADE
);
