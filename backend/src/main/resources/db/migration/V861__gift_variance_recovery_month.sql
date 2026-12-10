-- 文件版本：V0.01
-- V861：第十八批 DO 段（赠送权益预估成本链，第 520～524 条）。DDL 可重入。

-- 521-R1：赠送权益预估成本规则的「每月封顶」整格下线（操作员 2026-12-01 答追-143「追溯不套，格子删掉，登记」；
-- 第十八批第 11 条「相关选项与说明一起删掉」）。只改列注释、不删列（照 V557 对 pass_gift_cost_variance_ledger.carried_in_cent
-- 只改注释的先例；V373 chk_pgc_cap 留着），不做存量处理（UD-07 / DEC-R6-28：研发阶段无生产存量）。
COMMENT ON COLUMN pass_gift_cost_configs.monthly_cap_amount_cent IS
    '已下线(第 521 条,操作员 2026-12-01 答追-143「格子删掉」):不再写入';

-- 524-R1：原月已结付后撤销核销或退票，按原月重算的赠付预扣与实付之差记在撤销或退款所在月单上的追收行，原月行不改（决策台账 FS-021 裁决 4
-- 「单独列追收、按原月重算」、裁决 6；操作员 2026-12-01 答已-9「自动冲回」；BSM:1760「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）。
-- 只插不改照 V377；研发阶段无存量，不回填（UD-07）。
ALTER TABLE pass_gift_cost_variance_ledger ADD COLUMN IF NOT EXISTS recovery_original_month DATE;
COMMENT ON COLUMN pass_gift_cost_variance_ledger.recovery_original_month IS
    '空＝平时月结行或追溯行；非空＝原月（月初）已结付后在本单所属月撤销核销或退票，按原月重算的赠付预扣与实付之差（第 524 条；FS-021 裁决 4「单独列追收、按原月重算」），不进平时重跑比对与赠付差额列';
