-- 文件版本：V0.01
-- 第 569 条：调拨可拆分多个批次，手录批号不唯一，退供按最初的实收入库批次认定。
ALTER TABLE inventory_stock_batches
    ADD COLUMN origin_batch_id varchar(80) REFERENCES inventory_stock_batches(id);
CREATE INDEX idx_inventory_stock_batches_origin ON inventory_stock_batches(origin_batch_id)
    WHERE origin_batch_id IS NOT NULL;
