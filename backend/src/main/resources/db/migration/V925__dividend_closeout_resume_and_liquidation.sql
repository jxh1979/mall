-- 文件版本：V0.01
-- 18FE 第 810、813 条。退租驳回后经批准可作废关停单、恢复计期；公司已转入法定清算的登记说明与凭证。
ALTER TABLE dividend_closeouts
    ADD COLUMN exit_decision varchar(16),
    ADD COLUMN resume_review_id varchar(80),
    ADD COLUMN liquidation_note text,
    ADD COLUMN liquidation_evidence_ids jsonb,
    ADD COLUMN liquidation_registered_by varchar(80),
    ADD COLUMN liquidation_registered_at timestamptz,
    ADD CONSTRAINT chk_dco_exit_decision CHECK (exit_decision IN ('keep', 'continue')),
    DROP CONSTRAINT chk_dco_voided,
    ADD CONSTRAINT chk_dco_voided CHECK (status <> 'voided' OR (exit_rejected_at IS NOT NULL AND NOT exit_review_required
        AND (exit_decision IS NOT DISTINCT FROM 'continue' OR (source_settlement_id IS NOT NULL AND submitted_at IS NULL))));

COMMENT ON COLUMN dividend_closeouts.exit_decision IS '退租驳回后的财务复核结果，keep 保留关停，continue 继续经营、恢复计期。';
COMMENT ON COLUMN dividend_closeouts.resume_review_id IS '继续经营申请的复核单，批准后关停单作废，驳回后清空由财务重选。';
COMMENT ON COLUMN dividend_closeouts.liquidation_registered_at IS '登记公司已转入法定清算的时间。登记后结案不要求既有分红应付与保护线留存付清，款项不核销。';
