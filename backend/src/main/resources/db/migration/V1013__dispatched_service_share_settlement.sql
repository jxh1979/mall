-- 文件版本：V0.01
-- 第 1166 条 1166-R1（BSM:1144「应付给本人的提成、服务费等报酬，由该酒吧按月拨付给人员所属主体……均须分别记录、可分别统计，不得只保存合并后的净额」）：
-- 派驻月结分两项各记一行：bar_commission 卡座提成，service_share 服务点单份额。
ALTER TABLE bar_commission_settlements ADD COLUMN component VARCHAR(24) NOT NULL DEFAULT 'bar_commission'
    CONSTRAINT chk_bar_commission_settlement_component CHECK (component IN ('bar_commission', 'service_share'));
ALTER TABLE bar_commission_settlements DROP CONSTRAINT uq_bar_commission_settlement;
ALTER TABLE bar_commission_settlements ADD CONSTRAINT uq_bar_commission_settlement UNIQUE (month, merchant_id, company_id, component);
COMMENT ON COLUMN bar_commission_settlements.component IS '拨付项目：bar_commission 卡座提成，service_share 服务点单份额';
