-- 按审核人和操作查看历程。先按工时归并，再把每条工时计入当前状态一次。
CREATE INDEX idx_worklog_review_actor_action ON worklog_review_log(actor_id, action, worklog_id, created_at);
