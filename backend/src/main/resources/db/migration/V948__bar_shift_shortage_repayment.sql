-- 文件版本：V0.01
-- 第十八批 ED 段第 640 条：短款复核录入补款。
-- 依据：2026-12-01 看-17 操作员原话「要求录入补足实际金额，补款人、补款方式和凭证……金额不足不允许平账」；BSM:1082「不补足不能结账交班」。
-- 补款人沿用 V597 的 responsible_user_id，为空＝当班组共同补足。研发期无存量（UD-07），不回填。
ALTER TABLE bar_shifts
    ADD COLUMN shortage_repaid_cent BIGINT CHECK (shortage_repaid_cent > 0),
    ADD COLUMN shortage_repay_method VARCHAR(16) CHECK (shortage_repay_method IN ('cash', 'pos', 'aggregate_pay', 'bank_transfer')),
    ADD COLUMN shortage_evidence_attachment_ids JSONB
        CHECK (jsonb_typeof(shortage_evidence_attachment_ids) = 'array' AND shortage_evidence_attachment_ids <> '[]'::jsonb),
    ADD CONSTRAINT chk_bar_shifts_shortage_repayment
        CHECK (num_nulls(shortage_repaid_cent, shortage_repay_method, shortage_evidence_attachment_ids) IN (0, 3));
