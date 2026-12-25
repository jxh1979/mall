-- 文件版本：V0.01
-- 第 1210 条 1210-R1（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」）：抽成规则按合同存抽成比例、保底、分档金额的上下限，由填规则的人填，不预置。
-- 没有保底的规则没有保底那一对，只有一档的没有分档金额那一对。研发阶段无存量（UD-07），不回填。
ALTER TABLE turnover_rent_rules
    ADD COLUMN rate_bps_min INTEGER,
    ADD COLUMN rate_bps_max INTEGER,
    ADD COLUMN min_amount_min_cent BIGINT,
    ADD COLUMN min_amount_max_cent BIGINT,
    ADD COLUMN tier_upper_min_cent BIGINT,
    ADD COLUMN tier_upper_max_cent BIGINT,
    ADD CONSTRAINT chk_turnover_rent_rule_bounds CHECK (
        num_nonnulls(rate_bps_min, rate_bps_max) IN (0, 2)
        AND COALESCE(rate_bps_min >= 0 AND rate_bps_min <= rate_bps_max AND rate_bps_max <= 10000, TRUE)
        AND num_nonnulls(min_amount_min_cent, min_amount_max_cent) IN (0, 2)
        AND COALESCE(min_amount_min_cent >= 0 AND min_amount_min_cent <= min_amount_max_cent, TRUE)
        AND num_nonnulls(tier_upper_min_cent, tier_upper_max_cent) IN (0, 2)
        AND COALESCE(tier_upper_min_cent >= 0 AND tier_upper_min_cent <= tier_upper_max_cent, TRUE));

COMMENT ON COLUMN turnover_rent_rules.rate_bps_min IS '抽成比例下限（万分比），每一档都按它核';
COMMENT ON COLUMN turnover_rent_rules.rate_bps_max IS '抽成比例上限（万分比），每一档都按它核';
COMMENT ON COLUMN turnover_rent_rules.min_amount_min_cent IS '保底额下限（分），没有保底的为空';
COMMENT ON COLUMN turnover_rent_rules.min_amount_max_cent IS '保底额上限（分），没有保底的为空';
COMMENT ON COLUMN turnover_rent_rules.tier_upper_min_cent IS '分档金额下限（分），只有一档的为空';
COMMENT ON COLUMN turnover_rent_rules.tier_upper_max_cent IS '分档金额上限（分），只有一档的为空';
