-- 第十八批 DH 段第 395 条 EC-R10（2026-12-03 EC-Q5a、EC-Q5a-4、EC-Q5a-5、EC-Q5a-6）：离职员工提成追收（卡座提成追溯扣回转成的员工应收）转坏账记录。
-- 每转一次一行；原应收与已锁日结的行一律不改，记账另追加冲正行与重述行（V344 红冲范式）。归属经 receivable_item_id 回到该应收的综合体。
CREATE TABLE IF NOT EXISTS staff_retro_bad_debts (
    id                      VARCHAR(64)  PRIMARY KEY,
    receivable_item_id      VARCHAR(128) NOT NULL REFERENCES ar_ap_items (id),
    amount_cent             BIGINT       NOT NULL,
    reason                  TEXT         NOT NULL,
    evidence_attachment_ids TEXT[]       NOT NULL DEFAULT '{}',
    confirmed_by            VARCHAR(64)  NOT NULL,
    confirmed_at            TIMESTAMPTZ  NOT NULL,
    reversal_item_id        VARCHAR(128) NOT NULL UNIQUE REFERENCES ar_ap_items (id),
    revoked_by              VARCHAR(64),
    revoked_at              TIMESTAMPTZ,
    revoke_item_id          VARCHAR(128) UNIQUE REFERENCES ar_ap_items (id),
    CONSTRAINT chk_srbd_amount CHECK (amount_cent > 0),
    CONSTRAINT chk_srbd_reason CHECK (btrim(reason) <> ''),
    CONSTRAINT chk_srbd_revoke CHECK ((revoked_by IS NULL) = (revoked_at IS NULL) AND (revoked_at IS NULL) = (revoke_item_id IS NULL))
);
CREATE INDEX IF NOT EXISTS idx_srbd_receivable ON staff_retro_bad_debts (receivable_item_id);

COMMENT ON TABLE staff_retro_bad_debts IS '离职员工提成追收转坏账记录（EC-Q5a-5 可只确认一部分收不回、其余继续追；EC-Q5a-6 最高权限能撤，留痕）';
COMMENT ON COLUMN staff_retro_bad_debts.receivable_item_id IS '应收链的原始行（origin_item_id 为空的那条）';
COMMENT ON COLUMN staff_retro_bad_debts.amount_cent IS '本次转坏账金额（分），不超过当时未收';
COMMENT ON COLUMN staff_retro_bad_debts.reason IS '理由（EC-Q5a-4 必填）';
COMMENT ON COLUMN staff_retro_bad_debts.evidence_attachment_ids IS '附件（EC-Q5a-4 可选）';
COMMENT ON COLUMN staff_retro_bad_debts.reversal_item_id IS '本次转坏账追加的冲正行，会计期间为转坏账当月';
COMMENT ON COLUMN staff_retro_bad_debts.revoke_item_id IS '撤销追加的重述行，会计期间为撤销当月（EC-Q5a-6 撤后应收恢复待收款）';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON staff_retro_bad_debts TO complex_app';
    END IF;
END $$;
