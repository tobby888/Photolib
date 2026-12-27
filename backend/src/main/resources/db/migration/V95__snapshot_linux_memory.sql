-- 旧快照或非 Linux 运行环境缺少这些计数器。NULL 表示未采到，0 表示读数为零。
ALTER TABLE perf_snapshot_sample ADD COLUMN process_rss BIGINT NULL;
ALTER TABLE perf_snapshot_sample ADD COLUMN memory_available BIGINT NULL;
ALTER TABLE perf_snapshot_sample ADD COLUMN file_cache BIGINT NULL;
ALTER TABLE perf_snapshot_sample ADD COLUMN swap_total BIGINT NULL;
ALTER TABLE perf_snapshot_sample ADD COLUMN swap_free BIGINT NULL;
ALTER TABLE perf_snapshot_sample ADD COLUMN process_swap BIGINT NULL;
