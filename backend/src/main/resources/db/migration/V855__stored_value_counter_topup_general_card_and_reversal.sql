-- 文件版本：V0.01
-- V855：第十八批 CT 段第 424 条，第十八批裁决 105 A3、A4 与推出项 D5。
-- A3（J424-129 操作员选「服务台可办」：「项目公司服务台员工按手机号给已注册客人开通用卡，收现金或POS（记收款人、POS流水号），即时入账、发到账短信，
-- 钱记长沙项目公司预收款，写法同商户柜台。」；ENUM:86「充值资金由长沙项目公司统一收取并作为预收款挂账」）：柜台充值登记兼记综合体通用卡——
-- 商户卡记 merchant_id、通用卡记 project_id，二者恰有一个；通用卡另记该笔预收台账行（撤销冲正回指）。
-- A4（J424-111＋J424-133 操作员选「主管批准撤销该笔」：「办理人填理由、本店主管（直接上级）批准后撤销该笔：本金与赠送金一并扣回，钱当面退还，留痕；
-- 这笔钱已经用掉的不能撤，只能走退卡。」）：柜台充值撤销申请。同一笔只能有一个进行中的申请、只能撤一次。
-- D5（规矩 37）：权限码 customer.stored_value.topup 的中文名与实际一致（客人端充值与柜台开卡充值都用它；V251 原值「充值储值账户(绑定支付意图)」）。
-- 研发阶段无存量（UD-07），不回填。

ALTER TABLE stored_value_counter_topups ALTER COLUMN merchant_id DROP NOT NULL;
ALTER TABLE stored_value_counter_topups ADD COLUMN project_id VARCHAR(64);
ALTER TABLE stored_value_counter_topups ADD COLUMN prepaid_item_id VARCHAR(128) REFERENCES ar_ap_items (id);
ALTER TABLE stored_value_counter_topups ADD CONSTRAINT chk_svct_card_scope CHECK ((merchant_id IS NULL) <> (project_id IS NULL));
CREATE INDEX IF NOT EXISTS idx_svct_cashier ON stored_value_counter_topups (cashier_staff_id, created_at DESC);
COMMENT ON COLUMN stored_value_counter_topups.merchant_id IS '发卡商户（商户卡：办理柜台充值的本商户）；综合体通用卡为空';
COMMENT ON COLUMN stored_value_counter_topups.project_id IS '所办综合体（综合体通用卡：服务台按所选综合体办理）；商户卡为空';
COMMENT ON COLUMN stored_value_counter_topups.prepaid_item_id IS '通用卡该笔的项目公司预收台账行（ar_ap_items，内部核算 stored_value_topup）；商户卡为空';

CREATE TABLE IF NOT EXISTS stored_value_counter_topup_reversal_requests (
    id VARCHAR(64) PRIMARY KEY,
    txn_id VARCHAR(64) NOT NULL REFERENCES stored_value_counter_topups (txn_id),
    account_id VARCHAR(64) NOT NULL REFERENCES customer_stored_value_accounts (id),
    merchant_id VARCHAR(64),
    project_id VARCHAR(64),
    principal_cent BIGINT NOT NULL CHECK (principal_cent > 0),
    bonus_cent BIGINT NOT NULL CHECK (bonus_cent >= 0),
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('pending_approval', 'approved', 'rejected', 'withdrawn')),
    requested_by VARCHAR(64) NOT NULL,
    review_id VARCHAR(64),
    decided_by VARCHAR(64),
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_svctr_scope CHECK ((merchant_id IS NULL) <> (project_id IS NULL))
);
-- 同一笔柜台充值同时只能有一个待审批的申请，且只能撤销一次。
CREATE UNIQUE INDEX IF NOT EXISTS uq_svctr_pending ON stored_value_counter_topup_reversal_requests (txn_id) WHERE status = 'pending_approval';
CREATE UNIQUE INDEX IF NOT EXISTS uq_svctr_approved ON stored_value_counter_topup_reversal_requests (txn_id) WHERE status = 'approved';
CREATE INDEX IF NOT EXISTS idx_svctr_review ON stored_value_counter_topup_reversal_requests (review_id);

COMMENT ON TABLE stored_value_counter_topup_reversal_requests IS '柜台开卡充值录错撤销申请（第十八批裁决 105 A4：办理人填理由、直接上级批准后撤销该笔，本金与赠送金一并扣回；最高权限本人申请即生效）';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.txn_id IS '要撤销的柜台充值流水（stored_value_counter_topups.txn_id）';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.account_id IS '该笔入账的储值卡账户';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.merchant_id IS '商户卡的发卡商户（抄自柜台充值登记）；通用卡为空';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.project_id IS '通用卡所办综合体（抄自柜台充值登记）；商户卡为空';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.principal_cent IS '该笔本金（分），撤销时扣回';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.bonus_cent IS '该笔赠送金（分），撤销时扣回';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.reason IS '申请人填写的撤销理由';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.status IS 'pending_approval 待审批、approved 已批准并已撤销、rejected 已驳回、withdrawn 申请人已撤回';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.requested_by IS '申请人：该笔的办理人（收款人）本人';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.review_id IS '统一审批复核单编号（动作类型 customer.stored_value.counter_topup_reversal）；最高权限本人申请即生效的为空';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.decided_by IS '作出最终结论的人（批准、驳回的审批人，撤回的申请人；最高权限本人申请即生效的为本人）';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.decided_at IS '作出最终结论的时间';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.created_at IS '申请时间';

UPDATE permissions SET permission_name = '充值储值账户' WHERE permission_code = 'customer.stored_value.topup';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON stored_value_counter_topups, stored_value_counter_topup_reversal_requests TO complex_app';
    END IF;
END $$;
