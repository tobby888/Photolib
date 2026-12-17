-- 仅缓存白名单拍摄参数及成品文件属性。旧图在首次查看详情时按需读取，列表不查此列。
ALTER TABLE photo ADD COLUMN technical_json TEXT;
