-- 文件版本：V0.01
-- V963：第十八批 EC 段第 638 条（2026-12-01 看-26 操作员原话「必须填原因，并且需要批准」，落实句「冻结、解冻客人通用卡必须填原因并经批准。」；
-- 批准人取提交人的直接上级；最高权限可做所有操作、不需任何人批准；BSM:833「账户可冻结/解冻。」）：综合体通用卡冻结、解冻申请。
-- 商户卡由发卡商户自行办理，当场生效，不进本表。同一张卡同时只能有一张待审批的申请。研发阶段无存量（UD-07），不回填。

CREATE TABLE IF NOT EXISTS stored_value_freeze_requests (
    id VARCHAR(64) PRIMARY KEY,
    account_id VARCHAR(64) NOT NULL REFERENCES customer_stored_value_accounts (id),
    customer_id VARCHAR(64) NOT NULL,
    project_id VARCHAR(64) NOT NULL,
    action VARCHAR(32) NOT NULL CHECK (action IN ('freeze', 'unfreeze')),
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('pending_approval', 'approved', 'rejected', 'withdrawn')),
    requested_by VARCHAR(64) NOT NULL,
    review_id VARCHAR(64),
    decided_by VARCHAR(64),
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_svfr_pending ON stored_value_freeze_requests (account_id) WHERE status = 'pending_approval';
CREATE INDEX IF NOT EXISTS idx_svfr_review ON stored_value_freeze_requests (review_id);

COMMENT ON TABLE stored_value_freeze_requests IS '综合体通用卡冻结、解冻申请（填原因、直接上级批准后生效；最高权限本人提交即生效）；商户卡不进本表';
COMMENT ON COLUMN stored_value_freeze_requests.id IS '申请编号';
COMMENT ON COLUMN stored_value_freeze_requests.account_id IS '要冻结或解冻的通用卡账户';
COMMENT ON COLUMN stored_value_freeze_requests.customer_id IS '持卡客人';
COMMENT ON COLUMN stored_value_freeze_requests.project_id IS '通用卡所属综合体';
COMMENT ON COLUMN stored_value_freeze_requests.action IS 'freeze 冻结、unfreeze 解冻';
COMMENT ON COLUMN stored_value_freeze_requests.reason IS '提交人填写的原因';
COMMENT ON COLUMN stored_value_freeze_requests.status IS 'pending_approval 待审批、approved 已批准并已生效、rejected 已驳回、withdrawn 提交人已撤回';
COMMENT ON COLUMN stored_value_freeze_requests.requested_by IS '提交人';
COMMENT ON COLUMN stored_value_freeze_requests.review_id IS '统一审批复核单编号（动作类型 customer.stored_value.freeze_change）；最高权限本人提交即生效的为空';
COMMENT ON COLUMN stored_value_freeze_requests.decided_by IS '作出最终结论的人（批准、驳回的审批人，撤回的提交人；最高权限本人提交即生效的为本人）';
COMMENT ON COLUMN stored_value_freeze_requests.decided_at IS '作出最终结论的时间';
COMMENT ON COLUMN stored_value_freeze_requests.created_at IS '提交时间';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON stored_value_freeze_requests TO complex_app';
    END IF;
END $$;
