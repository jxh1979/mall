-- 文件版本：V0.01
-- 第 1112 条：费用台账来源加 auto_parking（获赠停车抵免券的月结成本自动挂接进其他类）。
-- 依据 BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算」；BSM:1775 归集到这家店的各项费用从净利润里减。
ALTER TABLE merchant_expense_entries DROP CONSTRAINT IF EXISTS chk_mex_source;
ALTER TABLE merchant_expense_entries ADD CONSTRAINT chk_mex_source
    CHECK (source IN ('auto_energy', 'auto_property', 'auto_rent', 'auto_payroll', 'auto_route_fee', 'auto_parking', 'manual'));
