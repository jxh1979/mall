-- 文件版本：V0.01
-- V859：第十八批 DN 段第 695 条 695-R1、695-R2（涉税金额的舍入方式随税率版本，开票清单税额、文建费是系统计算金额）。
-- 依据：PGM:302「涉税金额……不适用本平台统一的金额舍入规则；其计算精度、舍入方式、申报与开票口径，一律按照……专业财税、开票系统要求执行。
--   平台必须原样保存依法形成的涉税结果、计算依据和规则版本」；ENUM:201「涉税金额的计算精度、舍入方式……不适用平台统一的金额舍入规则」；
--   BSM:1760「专业财税或开票系统依法形成的结果，作为平台对接、核对和留痕的依据」。
-- ① settlement_tax_configs 加舍入方式（闭集 HALF_UP 四舍五入、DOWN 直接舍去、UP 见分进一，精度到分）：现有版本迁成 HALF_UP 当初值、照常生效
--    （第十八批 DN 段控制席判定第 11 点）；不设默认值，新版本必须写明。写成可重入（第 699 条共用此列，谁先合并都不冲突）。
-- ② settlement_invoice_items 的税额、文建费列注释改写（V362 文件不改，免得 Flyway 校验和变）。
ALTER TABLE settlement_tax_configs ADD COLUMN IF NOT EXISTS rounding_mode VARCHAR(16);
UPDATE settlement_tax_configs SET rounding_mode = 'HALF_UP' WHERE rounding_mode IS NULL;
ALTER TABLE settlement_tax_configs ALTER COLUMN rounding_mode SET NOT NULL;
ALTER TABLE settlement_tax_configs DROP CONSTRAINT IF EXISTS chk_stc_rounding_mode;
ALTER TABLE settlement_tax_configs ADD CONSTRAINT chk_stc_rounding_mode CHECK (rounding_mode IN ('HALF_UP', 'DOWN', 'UP'));
COMMENT ON COLUMN settlement_tax_configs.rounding_mode IS
    '该税率版本的涉税金额舍入方式（精度到分）：HALF_UP 四舍五入、DOWN 直接舍去、UP 见分进一；PGM:302';
COMMENT ON COLUMN settlement_invoice_items.vat_amount_cent IS
    '系统计算税额＝含税额×率÷(10000＋率)，按所用税率版本的舍入方式到分；不是发票税额，以开票平台结果为准（PGM:302、BSM:1760）';
COMMENT ON COLUMN settlement_invoice_items.cultural_fee_cent IS
    '系统计算文化事业建设费＝含税额×率÷10000，按所用版本的舍入方式到分；不是发票税额，以开票平台结果为准（PGM:302、BSM:1760）';
