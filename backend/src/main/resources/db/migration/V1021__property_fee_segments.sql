-- 文件版本：V0.01
-- 第 1115 条 1115-R2（BSM:1689「首期与末期按实际占用天数折算……经批准的面积变更按变更生效日拆分前后两段分别计算」）：物业费账单存分段（合同、起止日、天数、面积、金额）。
ALTER TABLE property_fee_bills ADD COLUMN segments JSONB NOT NULL DEFAULT '[]'::jsonb;
