-- 「开放项目上传」：登录成员向进行中的选题上传自己的照片、申报自己的工时。
--
-- 新权限 PROJECT_OPEN_UPLOAD（向开放的项目上传图片和申报工时）。与上传链接不同，这里的上传者是站内账号：
-- 照片和工时一律记在本人名下（拍摄者 / 申报人 = 当前账号的姓名 + 统一认证中心登记的学号），
-- 不能替别人传、替别人报。学号只存在统一认证中心（PhotolibIdp），本库不加学号列；
-- 照片和工时行上照旧落一份姓名学号快照（photographer_student_id / member_student_id）。
--
-- 1. 管理员组持有全部权限（PermissionGroupServiceTests 断言），补上新码；其他组由管理员按需分配。
INSERT INTO permission_group_permission(group_id, permission_code)
SELECT id, 'PROJECT_OPEN_UPLOAD' FROM permission_group
WHERE code IN ('ADMIN');

-- 2. 工时的第四种来历：在开放项目上传页申报，挂在选题上（没有需求、没有上传链接）。
--    所属选题由 WorklogProjectSql 取 COALESCE(需求的选题, 链接的选题, open_project_id)。
ALTER TABLE worklog ADD COLUMN open_project_id BIGINT NULL;
ALTER TABLE worklog ADD CONSTRAINT fk_worklog_open_project
    FOREIGN KEY (open_project_id) REFERENCES project(id);
CREATE INDEX idx_worklog_open_project ON worklog(open_project_id, user_id, work_date);

-- DROP CONSTRAINT：MySQL 8.0.19+ 与 H2 都支持（见 V79）。
ALTER TABLE worklog DROP CONSTRAINT chk_worklog_origin;
ALTER TABLE worklog ADD CONSTRAINT chk_worklog_origin
    CHECK (request_id IS NOT NULL OR share_link_id IS NOT NULL OR custom_project_title IS NOT NULL
        OR open_project_id IS NOT NULL);

-- 3. 开放项目上传页开的 ZIP 批次。标签规则与上传链接一致（不限预设、只拒保留标签），
--    且这种批次不能从站内批量上传接口继续操作——那里可以从通讯录任选拍摄者。
ALTER TABLE photo_upload_batch ADD COLUMN open_project_upload BOOLEAN NOT NULL DEFAULT FALSE;
