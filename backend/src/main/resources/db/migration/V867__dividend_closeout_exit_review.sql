-- 文件版本：V0.01
-- 18DW 第 627 条。退租被驳回时，只撤销本次退出自动登记且尚未送核的关停单。
ALTER TABLE dividend_closeouts
    ADD COLUMN source_settlement_id varchar(80),
    ADD COLUMN exit_rejected_at timestamptz,
    ADD COLUMN exit_review_required boolean NOT NULL DEFAULT false,
    ADD COLUMN exit_review_note text,
    ADD COLUMN exit_reviewed_by varchar(80),
    ADD COLUMN exit_reviewed_at timestamptz,
    DROP CONSTRAINT chk_dco_status,
    DROP CONSTRAINT dividend_closeouts_merchant_id_key,
    ADD CONSTRAINT chk_dco_status CHECK (status IN ('open','pending_review','verified','closed','voided')),
    ADD CONSTRAINT chk_dco_voided CHECK (status <> 'voided' OR
        (source_settlement_id IS NOT NULL AND submitted_at IS NULL AND exit_rejected_at IS NOT NULL AND NOT exit_review_required));

CREATE UNIQUE INDEX ux_dividend_closeouts_current ON dividend_closeouts (merchant_id) WHERE status <> 'voided';

COMMENT ON TABLE dividend_closeouts IS '酒吧关停结算登记，每店至多一条未作废记录。作废记录仅供追溯，不再截止计期。';
COMMENT ON COLUMN dividend_closeouts.source_settlement_id IS '自动登记时关联的退租或到期结算单。财务手动登记为空。';
COMMENT ON COLUMN dividend_closeouts.exit_review_required IS '退租驳回后已提交核实或手工登记的关停单须交财务复核，保留原处理状态。';
