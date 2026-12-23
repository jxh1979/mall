-- 文件版本：V0.01
-- V991：退供批准后、没交接前可以申请作废，没批的可以撤回（第 1049 条）。
-- 依据：BSM:1162「已批准但尚未交接的退供，可由申请人写明理由申请作废，经原审批流程批准后释放所占数量；已交接的不得作废。」；规矩 48、106。不回填。

ALTER TABLE purchase_returns DROP CONSTRAINT purchase_returns_status_check;
ALTER TABLE purchase_returns ADD CONSTRAINT purchase_returns_status_check
    CHECK (status IN ('pending_approval', 'approved', 'rejected', 'handed_over', 'voided', 'withdrawn'));
ALTER TABLE purchase_returns
    ADD COLUMN void_reason TEXT,
    ADD COLUMN void_review_id VARCHAR(80) REFERENCES supervisor_review_decisions(review_id);

COMMENT ON COLUMN purchase_returns.void_reason IS '最近一次申请作废的理由；没申请过时为空';
COMMENT ON COLUMN purchase_returns.void_review_id IS '最近一次作废申请的复核单；没申请过、或最高权限直接作废时为空';
