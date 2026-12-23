-- 文件版本：V0.01
-- 第十八批 FY 段 511-R1：费用台账来源加 auto_route_fee（酒吧账单、扫码点单、订台定金、挂账回款、服务点单的收款通路费自动挂接进其他类）。
-- 依据 BSM:749「通路费由收款的一方承担，计入其成本，计算净利润与分红时扣除」。
ALTER TABLE merchant_expense_entries DROP CONSTRAINT IF EXISTS chk_mex_source;
ALTER TABLE merchant_expense_entries ADD CONSTRAINT chk_mex_source
    CHECK (source IN ('auto_energy', 'auto_property', 'auto_rent', 'auto_payroll', 'auto_route_fee', 'manual'));
-- 归集时每笔扫码点单按酒吧单号找付款记录取真实通路。
CREATE INDEX IF NOT EXISTS idx_bar_scan_order_payments_order
    ON bar_scan_order_payments (bar_order_id);
