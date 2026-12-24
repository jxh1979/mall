-- 文件版本：V0.01
-- 第 1120 条（ENUM:257、BSM:1348「第三方收银未按约定回流的……」；2026-12-25 操作员答复）：抽成规则按合同存参照期；租金账单固化抽成额与没按约定回传时的取数，
-- 抽成算出 0 元的月份也留一行、不挂应收。
ALTER TABLE turnover_rent_rules
    ADD COLUMN reference_months INTEGER,
    ADD COLUMN reference_months_min INTEGER,
    ADD COLUMN reference_months_max INTEGER,
    ADD CONSTRAINT chk_turnover_rent_rule_reference_months CHECK (
        num_nonnulls(reference_months, reference_months_min, reference_months_max) = 0
        OR (num_nonnulls(reference_months, reference_months_min, reference_months_max) = 3
            AND reference_months_min >= 1 AND reference_months BETWEEN reference_months_min AND reference_months_max)
    );

ALTER TABLE contract_rent_bills
    ADD COLUMN turnover_share_cent BIGINT,
    ADD COLUMN reflow_missing_reason TEXT,
    ADD COLUMN reference_months INTEGER,
    ADD COLUMN reference_period VARCHAR(7),
    DROP CONSTRAINT chk_crb_amount_pos,
    ADD CONSTRAINT chk_crb_amount_pos CHECK (
        amount_cent > 0 OR (amount_cent = 0 AND turnover_rule_id IS NOT NULL AND ar_ap_item_id IS NULL)
    );

COMMENT ON COLUMN contract_rent_bills.turnover_share_cent IS '本月抽成额（保底之前的数，分）；没按约定回传的月份存取用的那个月的抽成额，按保底额两倍计收的为空';
COMMENT ON COLUMN contract_rent_bills.reflow_missing_reason IS '标没按约定回传的理由，非空即本月收银没按约定回传';
COMMENT ON COLUMN contract_rent_bills.reference_months IS '没按约定回传时采用的参照期月数，随规则版本固化';
COMMENT ON COLUMN contract_rent_bills.reference_period IS '取用的真实回传月份（YYYY-MM），按保底额两倍计收的为空';

-- 第 1187 条（ENUM:257、BSM:1348「原账期按抽成计租的，累计最多冲到该月保底金额为止」）：出账时算好这个月最多能冲回多少；冲正应付记冲的是哪个账期，才算得出累计。
ALTER TABLE turnover_rent_sale_snapshots ADD COLUMN reversal_cap_cent BIGINT;
ALTER TABLE ar_ap_items ADD COLUMN origin_period VARCHAR(7);

COMMENT ON COLUMN turnover_rent_sale_snapshots.reversal_cap_cent IS '原账期累计最多冲回多少（抽成额减当月保底额，分）；叠加合同、没有保底的为空，不封顶';
COMMENT ON COLUMN ar_ap_items.origin_period IS '营业额抽成冲正冲的是哪个原账期（YYYY-MM），其他来源为空';
