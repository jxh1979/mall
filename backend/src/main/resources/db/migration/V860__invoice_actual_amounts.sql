-- 文件版本：V0.01
-- V860：第十八批 DN 段第 696 条 696-R1 与控制席判定第 2、3、4 点（JDN2-27、JDN2-35、JDN2-36）：登记已开票、已红冲时原样存开票平台的结果，登记录错的改正留痕。
-- 依据：PGM:302「涉税金额，包括……发票金额和红冲金额……平台必须原样保存依法形成的涉税结果」；BSM:1760「专业财税或开票系统依法形成的结果，作为平台对接、
--   核对和留痕的依据」「保留凭证关联」；BSM:1750「本系统不自建开票引擎，只做状态对接与留痕」；规矩 32、53、14（登记错了填理由、直接上级批准后改正并留痕）、
--   规矩 3（最高权限本人直接改）。
-- ① settlement_invoice_items 加开票平台开出的蓝字票实际金额与税额（登记已开票时必填），红字发票号、红冲金额与税额（登记已红冲时必填，红字票为负数）。
-- ② 新表 settlement_invoice_corrections：已开票、已红冲登记录错的改正申请，改前改后都记；同一行同时只能有一个待审批的申请。
-- 研发阶段无存量（UD-07），不回填。
ALTER TABLE settlement_invoice_items ADD COLUMN actual_amount_cent BIGINT;
ALTER TABLE settlement_invoice_items ADD COLUMN actual_tax_cent BIGINT;
ALTER TABLE settlement_invoice_items ADD COLUMN red_invoice_no VARCHAR(64);
ALTER TABLE settlement_invoice_items ADD COLUMN reversed_amount_cent BIGINT;
ALTER TABLE settlement_invoice_items ADD COLUMN reversed_tax_cent BIGINT;
ALTER TABLE settlement_invoice_items ADD CONSTRAINT chk_sii_actual_amount CHECK (actual_amount_cent IS NULL OR actual_amount_cent > 0);
ALTER TABLE settlement_invoice_items ADD CONSTRAINT chk_sii_actual_tax CHECK (actual_tax_cent IS NULL OR actual_tax_cent >= 0);
ALTER TABLE settlement_invoice_items ADD CONSTRAINT chk_sii_reversed_amount CHECK (reversed_amount_cent IS NULL OR reversed_amount_cent < 0);
ALTER TABLE settlement_invoice_items ADD CONSTRAINT chk_sii_reversed_tax CHECK (reversed_tax_cent IS NULL OR reversed_tax_cent <= 0);
COMMENT ON COLUMN settlement_invoice_items.actual_amount_cent IS '开票平台开出的蓝字票实际开票金额（分），登记已开票时原样存（PGM:302）';
COMMENT ON COLUMN settlement_invoice_items.actual_tax_cent IS '开票平台开出的蓝字票实际税额（分），登记已开票时原样存；与系统计算税额之差只显示（PGM:302、BSM:1760）';
COMMENT ON COLUMN settlement_invoice_items.red_invoice_no IS '开票平台开出的红字发票号，登记已红冲时原样存（BSM:1760 保留凭证关联）';
COMMENT ON COLUMN settlement_invoice_items.reversed_amount_cent IS '红字票红冲金额（分，负数），登记已红冲时原样存（PGM:302）';
COMMENT ON COLUMN settlement_invoice_items.reversed_tax_cent IS '红字票红冲税额（分，负数或 0），登记已红冲时原样存（PGM:302）';

CREATE TABLE IF NOT EXISTS settlement_invoice_corrections (
    id VARCHAR(64) PRIMARY KEY,
    item_id VARCHAR(64) NOT NULL REFERENCES settlement_invoice_items (id),
    project_id VARCHAR(64),
    registration VARCHAR(16) NOT NULL CHECK (registration IN ('issued', 'reversed')),
    before_invoice_no VARCHAR(64),
    before_invoice_amount_cent BIGINT,
    before_invoice_tax_cent BIGINT,
    after_invoice_no VARCHAR(64) NOT NULL,
    after_invoice_amount_cent BIGINT NOT NULL,
    after_invoice_tax_cent BIGINT NOT NULL,
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('pending_approval', 'approved', 'rejected', 'withdrawn')),
    requested_by VARCHAR(64) NOT NULL,
    review_id VARCHAR(64),
    decided_by VARCHAR(64),
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_sic_pending ON settlement_invoice_corrections (item_id) WHERE status = 'pending_approval';
CREATE INDEX IF NOT EXISTS idx_sic_review ON settlement_invoice_corrections (review_id);

COMMENT ON TABLE settlement_invoice_corrections IS '开票登记改正申请（第十八批 DN 段 JDN2-36：办理人填理由、直接上级批准后改正并留痕，改前改后都记；最高权限本人申请即生效）';
COMMENT ON COLUMN settlement_invoice_corrections.item_id IS '要改正的开票清单条目（settlement_invoice_items.id）';
COMMENT ON COLUMN settlement_invoice_corrections.project_id IS '该条目的综合体（抄自开票清单条目，可空）';
COMMENT ON COLUMN settlement_invoice_corrections.registration IS '改哪一次登记：issued 已开票登记（发票号、实际开票金额、实际税额），reversed 已红冲登记（红字发票号、红冲金额、红冲税额）';
COMMENT ON COLUMN settlement_invoice_corrections.before_invoice_no IS '改前发票号（已红冲登记为红字发票号）';
COMMENT ON COLUMN settlement_invoice_corrections.before_invoice_amount_cent IS '改前金额（分）';
COMMENT ON COLUMN settlement_invoice_corrections.before_invoice_tax_cent IS '改前税额（分）';
COMMENT ON COLUMN settlement_invoice_corrections.after_invoice_no IS '改后发票号（已红冲登记为红字发票号）';
COMMENT ON COLUMN settlement_invoice_corrections.after_invoice_amount_cent IS '改后金额（分）';
COMMENT ON COLUMN settlement_invoice_corrections.after_invoice_tax_cent IS '改后税额（分）';
COMMENT ON COLUMN settlement_invoice_corrections.reason IS '申请人填写的改正理由';
COMMENT ON COLUMN settlement_invoice_corrections.status IS 'pending_approval 待审批、approved 已批准并已改正、rejected 已驳回、withdrawn 申请人已撤回';
COMMENT ON COLUMN settlement_invoice_corrections.requested_by IS '申请人';
COMMENT ON COLUMN settlement_invoice_corrections.review_id IS '统一审批复核单编号（动作类型 settlement.invoice.registration_correction）；最高权限本人申请即生效的为空';
COMMENT ON COLUMN settlement_invoice_corrections.decided_by IS '作出最终结论的人（批准、驳回的审批人，撤回的人；最高权限本人申请即生效的为本人）';
COMMENT ON COLUMN settlement_invoice_corrections.decided_at IS '作出最终结论的时间';
COMMENT ON COLUMN settlement_invoice_corrections.created_at IS '申请时间';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON settlement_invoice_corrections TO complex_app';
    END IF;
END $$;
