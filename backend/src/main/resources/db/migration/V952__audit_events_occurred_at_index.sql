-- 文件版本：V0.01
-- V952：第十八批 EQ 段第 541 条 541-R1（PGM:682「内部稽核可查看本综合体全部数据」）：操作留痕查询按页取、导出分批取，都按发生时间倒序、同刻按主键；
-- 原有索引没有以发生时间打头的，每次都要全表排序。
CREATE INDEX IF NOT EXISTS idx_audit_events_occurred_at ON audit_events (occurred_at DESC, id);
