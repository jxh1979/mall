-- 文件版本：V0.01
-- 835：盘点期间业务照常办，差异按清点那一刻的账面数算。应用层必填。
ALTER TABLE inventory_variance ADD COLUMN counted_at TIMESTAMPTZ;
COMMENT ON COLUMN inventory_variance.counted_at IS '清点时刻；book_qty 为系统按这一刻算出的账面数';
