-- 文件版本：V0.01
-- 第 660 条：商户专区按本店查通票逐票分账结果，不再扫全表。
CREATE INDEX idx_ppur_merchant_bill ON pass_pool_unit_results (merchant_id, bill_id);
