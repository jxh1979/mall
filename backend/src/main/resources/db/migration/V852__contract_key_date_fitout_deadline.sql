-- 文件版本：V0.01
-- V852：第十八批 DB 段第 440 条 440-R3（第十八批裁决 103 问 2「合同生效时自动生成一条「装修截止日」关键日期，提醒招商和商户，只提醒不阻断，
--   提前量按类型单独配；……面积变更、位置变更、续租另约定了新装修截止日的，跟着换成新日期」；规矩 45）。
-- 1) 合同关键日期类型加 fitout_deadline（装修截止日）；2) 来源加 contract（合同派生，只由合同生效与面积／位置变更、续租终审生成）；
-- 3) 按类型配置加 fitout_deadline（只用预警提前月数，宽限不适用；未配置按出厂 3 个月，同 PGM:531 证照先例）。
-- 范式同 V568 对 chk_compliance_reminder_type 的删后重建。不为存量回填（UD-07）。

ALTER TABLE contract_key_dates DROP CONSTRAINT IF EXISTS chk_contract_key_dates_type;
ALTER TABLE contract_key_dates ADD CONSTRAINT chk_contract_key_dates_type CHECK (date_type IN ('contract_start', 'contract_end',
    'renewal_notice', 'deposit_return', 'rent_free_end', 'fitout_deadline', 'custom'));

ALTER TABLE contract_key_dates DROP CONSTRAINT IF EXISTS chk_contract_key_dates_source;
ALTER TABLE contract_key_dates ADD CONSTRAINT chk_contract_key_dates_source
    CHECK (source_type IN ('manual', 'ai_suggestion', 'imported', 'contract'));

ALTER TABLE compliance_item_type_configs DROP CONSTRAINT IF EXISTS chk_citc_item_type;
ALTER TABLE compliance_item_type_configs ADD CONSTRAINT chk_citc_item_type CHECK (item_type IN ('business_license', 'food_license',
    'alcohol_license', 'fire_certificate', 'special_equipment', 'insurance', 'supplier_qualification', 'inspection_certificate', 'custom',
    'fitout_deadline'));
