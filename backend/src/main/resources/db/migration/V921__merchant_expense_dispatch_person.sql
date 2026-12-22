-- 第十八批 EY 段第 785 条 785-R1：费用台账的「其他」费用可以记到派驻人员。
-- 依据：BSM「派驻人员的成本与报酬」：「除此之外的一切费用一律由使用方酒吧承担——包括但不限于……该酒吧要求的专用服装、专属培训、专用物料，
--       以及其他因在该酒吧工作而发生的费用」；「每一名派驻人员的……由酒吧承担并拨付的各项金额，均须分别记录、可分别统计，不得只保存合并后的净额」。
-- 自动挂接的行与派驻人员无关的费用两列为空；表级授权（V298）覆盖新列，不另授权。
ALTER TABLE merchant_expense_entries
    ADD COLUMN dispatch_record_id VARCHAR(64) REFERENCES staff_dispatch_records (id),
    ADD COLUMN dispatch_cost_kind VARCHAR(16),
    ADD CONSTRAINT chk_mex_dispatch_pair CHECK ((dispatch_record_id IS NULL) = (dispatch_cost_kind IS NULL)),
    ADD CONSTRAINT chk_mex_dispatch_cost_kind CHECK (dispatch_cost_kind IN ('uniform', 'training', 'supplies', 'other')),
    ADD CONSTRAINT chk_mex_dispatch_expense_type CHECK (dispatch_record_id IS NULL OR expense_type = 'other');

CREATE INDEX idx_mex_dispatch_record
    ON merchant_expense_entries (merchant_id, period, dispatch_record_id)
 WHERE dispatch_record_id IS NOT NULL;

COMMENT ON COLUMN merchant_expense_entries.dispatch_record_id IS '派驻登记（为哪名派驻人员花的；与派驻人员无关的费用为空）';
COMMENT ON COLUMN merchant_expense_entries.dispatch_cost_kind IS '派驻人员费用种类：uniform 专用服装、training 专属培训、supplies 专用物料、other 其他';
