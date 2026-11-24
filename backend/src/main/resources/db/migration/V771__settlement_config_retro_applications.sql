-- 文件版本：V0.01
-- V771（第十八批 CR 段第 395 条 395-R1、395-R2）：涉钱配置「追溯适用到生效日之前」的例外申请、最高权限审批与逐笔留痕。
-- 依据：BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行，追溯的范围与影响金额逐笔留痕。」；
--   BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 82「申请时系统按新版本逐笔重算、列出逐笔影响金额；
--   最高权限批准后（本人提交不需审批）自动补记调整、多退少补；原单锁定版本不改，另记追溯记录」。
-- 申请：追溯范围＝[retro_from, retro_to]，retro_to 为该版本生效起始日期的前一日；状态 pending_review（待最高权限审批）→ executed（批准即执行）
--   或 rejected（驳回）；approved 为批准与执行之间的过渡态（同一事务内完成，不落库停留）。
-- 逐笔明细：每笔受影响单据的原金额（单据现记金额加此前已执行的追溯调整）、按新版本重算金额与影响金额（重算 − 原），adjustment_ref 为补记的调整记录。
-- 研发阶段无存量（UD-07），不回填。

CREATE TABLE IF NOT EXISTS settlement_config_retro_applications (
    id                VARCHAR(48) PRIMARY KEY,
    config_type       VARCHAR(48) NOT NULL,
    config_id         VARCHAR(48) NOT NULL,
    retro_from        DATE        NOT NULL,
    retro_to          DATE        NOT NULL,
    reason            TEXT        NOT NULL,
    status            VARCHAR(24) NOT NULL DEFAULT 'pending_review',
    review_id         VARCHAR(64),
    impact_total_cent BIGINT      NOT NULL DEFAULT 0,
    submitted_by      VARCHAR(64) NOT NULL,
    submitted_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_at        TIMESTAMPTZ,
    executed_at       TIMESTAMPTZ,
    CONSTRAINT chk_scra_status CHECK (status IN ('pending_review', 'approved', 'rejected', 'executed')),
    CONSTRAINT chk_scra_range CHECK (retro_from <= retro_to)
);
CREATE INDEX IF NOT EXISTS idx_scra_config ON settlement_config_retro_applications (config_type, config_id);
COMMENT ON TABLE settlement_config_retro_applications IS '结算配置追溯适用申请（BSM:521 例外：单独申请、说明范围与理由、最高权限审批后执行）';
COMMENT ON COLUMN settlement_config_retro_applications.config_type IS '配置类型（结算配置中心的配置组码，如 commission_rate）';
COMMENT ON COLUMN settlement_config_retro_applications.config_id IS '申请追溯适用的已生效配置版本（该类型配置表的行编号）';
COMMENT ON COLUMN settlement_config_retro_applications.retro_from IS '追溯起始日期（按营业日，须早于该版本生效起始日期）';
COMMENT ON COLUMN settlement_config_retro_applications.retro_to IS '追溯截止日期＝该版本生效起始日期的前一日';
COMMENT ON COLUMN settlement_config_retro_applications.impact_total_cent IS '逐笔影响金额合计（正＝少补，负＝多退）';
COMMENT ON COLUMN settlement_config_retro_applications.review_id IS '最高权限审批单（最高权限本人提交的为空）';

CREATE TABLE IF NOT EXISTS settlement_config_retro_items (
    application_id       VARCHAR(48) NOT NULL REFERENCES settlement_config_retro_applications (id),
    document_type        VARCHAR(48) NOT NULL,
    document_id          VARCHAR(64) NOT NULL,
    business_date        DATE        NOT NULL,
    original_config_id   VARCHAR(48),
    original_amount_cent BIGINT      NOT NULL,
    retro_amount_cent    BIGINT      NOT NULL,
    impact_cent          BIGINT      NOT NULL,
    adjustment_ref       VARCHAR(64),
    PRIMARY KEY (application_id, document_type, document_id),
    CONSTRAINT chk_scri_impact CHECK (impact_cent = retro_amount_cent - original_amount_cent)
);
CREATE INDEX IF NOT EXISTS idx_scri_document ON settlement_config_retro_items (document_type, document_id);
COMMENT ON TABLE settlement_config_retro_items IS '追溯适用逐笔明细（BSM:521「追溯的范围与影响金额逐笔留痕」）；原单据与其锁定的版本不改';
COMMENT ON COLUMN settlement_config_retro_items.original_config_id IS '单据生成时固化的配置版本（单据未固化版本编号的为空）';
COMMENT ON COLUMN settlement_config_retro_items.original_amount_cent IS '原金额＝单据现记金额＋此前已执行的追溯调整';
COMMENT ON COLUMN settlement_config_retro_items.retro_amount_cent IS '按新版本重算的金额';
COMMENT ON COLUMN settlement_config_retro_items.impact_cent IS '影响金额＝重算金额－原金额（正＝少补，负＝多退）';
COMMENT ON COLUMN settlement_config_retro_items.adjustment_ref IS '执行时补记的调整记录编号（卡座提成为提成台账 staff_commission_ledger.id）；未执行为空';

-- 卡座提成的多退少补记提成台账（第 395 条设计第 1 题选项①「员工卡座提成记提成台账」，第十八批裁决 82 选该项）：追溯调整行（source_type='settlement_retro'，
-- source_id＝追溯申请编号）可为负（多退），其余来源仍不得为负。
ALTER TABLE staff_commission_ledger DROP CONSTRAINT IF EXISTS chk_ledger_amount;
ALTER TABLE staff_commission_ledger ADD CONSTRAINT chk_ledger_amount CHECK (amount_cent >= 0 OR source_type = 'settlement_retro');

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON settlement_config_retro_applications TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON settlement_config_retro_items TO complex_app';
    END IF;
END $$;
