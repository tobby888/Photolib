-- 核心业务高频查询的复合索引补齐与重复索引清理。
--
-- 1. photo.sha256 上传查重索引：避免每次上传（单张、批量、开放项目、分享链接、编辑保存）全表扫描 photo。
CREATE INDEX idx_photo_sha256_deleted ON photo (sha256, deleted, status);

-- 2. photo 图库分页与原图过期清理复合索引。
CREATE INDEX idx_photo_deleted_status_created_id ON photo (deleted, status, created_at, id);
CREATE INDEX idx_photo_deleted_status_campus_created_id ON photo (deleted, status, campus_id, created_at, id);
CREATE INDEX idx_photo_deleted_status_uploader_created_id ON photo (deleted, status, uploaded_by, created_at, id);
CREATE INDEX idx_photo_deleted_original_cleanup ON photo (deleted, original_delete_after);

-- 3. worklog 审核列表、工时分析与统计范围查询复合索引。
CREATE INDEX idx_worklog_deleted_status_date_id ON worklog (deleted, status, work_date, id);
CREATE INDEX idx_worklog_deleted_date_id ON worklog (deleted, work_date, id);

-- 4. notification_log 定时失败重试与时间排序索引。
CREATE INDEX idx_notification_log_status_retry ON notification_log (status, retry_count);
CREATE INDEX idx_notification_log_status_created ON notification_log (status, created_at);

-- 5. adoption 被引统计时间范围与按照片查重索引。
CREATE INDEX idx_adoption_deleted_adopted_at ON adoption (deleted, adopted_at);
CREATE INDEX idx_adoption_photo_deleted ON adoption (photo_id, deleted);

-- 6. auth_session 活跃会话统计与过期清理索引。
CREATE INDEX idx_auth_session_revoked_idle ON auth_session (revoked_at, idle_expires_at);
CREATE INDEX idx_auth_session_idle_expires ON auth_session (idle_expires_at);

-- 7. project_share_session 访客令牌校验索引。
CREATE INDEX idx_project_share_session_link_token ON project_share_session (link_id, token_hash);

-- 8. request_participant 按成员反查参与需求索引。
CREATE INDEX idx_request_participant_user_request ON request_participant (user_id, request_id);

-- 9. 清理 V11 与 V1 重复创建的 (resource_type, resource_id) 索引（保留 V1 的 idx_audit_resource）。
DROP INDEX idx_audit_log_resource ON audit_log;
