-- 文件版本：V0.01
-- 第 1119 条 1119-R1（BSM:1348「欠缴超过约定月数的一律清退、以押金清偿（业务参数，按项目可配，出厂默认两个月，须同时配置上下限）」）。
-- 和押金退还等待期同一处配置，并进同一行；上下限照 V499 留空，首次配置必须同时填写。研发阶段无存量（UD-07），不回填。
ALTER TABLE contract_deposit_refund_wait_policy
    ADD COLUMN arrears_months INTEGER NOT NULL DEFAULT 2,
    ADD COLUMN min_arrears_months INTEGER,
    ADD COLUMN max_arrears_months INTEGER,
    ADD CONSTRAINT chk_contract_deposit_refund_wait_policy_arrears_months CHECK (
        (min_arrears_months IS NULL AND max_arrears_months IS NULL)
        OR (min_arrears_months IS NOT NULL AND max_arrears_months IS NOT NULL
            AND min_arrears_months >= 1 AND min_arrears_months <= arrears_months AND arrears_months <= max_arrears_months));
COMMENT ON COLUMN contract_deposit_refund_wait_policy.arrears_months IS '欠费清退月数：欠费超过这么多个月的应缴费用就清退';
COMMENT ON COLUMN contract_deposit_refund_wait_policy.min_arrears_months IS '欠费清退月数下限';
COMMENT ON COLUMN contract_deposit_refund_wait_policy.max_arrears_months IS '欠费清退月数上限';

UPDATE permissions SET permission_name = '配置押金退还等待期和欠费清退月数（按项目）' WHERE permission_code = 'contract.deposit_refund_wait.manage';
