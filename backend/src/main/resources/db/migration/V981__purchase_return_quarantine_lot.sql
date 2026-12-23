-- 文件版本：V0.01
-- V981：退供应商可以指到一批隔离实物（经销质量退货），交接时扣隔离余额（第 793 条）。
-- 依据：BSM:1242「确认有质量问题的隔离禁售，后续一律退回供应商处理（不得转为普通报损，也不得回流可售库存）」。不回填。

ALTER TABLE purchase_returns ADD COLUMN quarantine_lot_id VARCHAR(128) REFERENCES inventory_quarantine_lots(id);
CREATE INDEX idx_purchase_returns_quarantine_lot ON purchase_returns(quarantine_lot_id);

COMMENT ON COLUMN purchase_returns.quarantine_lot_id IS '退的是哪一批隔离实物；退正常库存时为空';
