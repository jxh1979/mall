-- 文件版本：V0.01
-- V1045：第十八批 GU 段第 1182 条（PGM:529「任一业务审批节点超过后台配置的时限……未处理的，系统自动提醒并升级到该节点的上一级，不得默认通过，也不得默认拒绝」
-- 「上一级收到后须先催办原审批人……选择时须写明是用什么方式催办的……不写明不能代批」「「催办不成功」连同催办方式逐次记在原审批人名下」）。
-- 不走统一复核单的单步审批（类型见 SingleStepApproval）的待办，每张待审单每一步一行：由 SingleStepApprovalTodoJob 列入、提醒、升级、关闭；上一级代批时把
-- 代批人、结论、催过谁、怎么催的记在同一行。研发期无存量，不回填。
CREATE TABLE IF NOT EXISTS single_step_approval_todos (
    id VARCHAR(64) PRIMARY KEY,
    action_type VARCHAR(64) NOT NULL,
    object_id VARCHAR(128) NOT NULL,
    parent_object_id VARCHAR(128),
    step VARCHAR(32) NOT NULL DEFAULT '',
    project_id VARCHAR(64),
    merchant_id VARCHAR(100),
    applicant_user_id VARCHAR(128),
    summary TEXT NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL,
    due_at TIMESTAMPTZ NOT NULL,
    next_remind_at TIMESTAMPTZ,
    approver_user_ids TEXT[] NOT NULL DEFAULT '{}',
    escalated_to TEXT[] NOT NULL DEFAULT '{}',
    decided_by VARCHAR(64),
    decision VARCHAR(16),
    decided_at TIMESTAMPTZ,
    urged_user_ids TEXT[] NOT NULL DEFAULT '{}',
    urge_method VARCHAR(200),
    closed_at TIMESTAMPTZ,
    CONSTRAINT chk_single_step_todo_decision CHECK (num_nonnulls(decided_by, decision, decided_at) IN (0, 3)),
    CONSTRAINT chk_single_step_todo_decision_value CHECK (decision IN ('approve', 'reject')),
    CONSTRAINT chk_single_step_todo_urge CHECK (cardinality(urged_user_ids) = 0 OR (urge_method IS NOT NULL AND btrim(urge_method) <> ''))
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_single_step_todo_open ON single_step_approval_todos (action_type, object_id, step) WHERE closed_at IS NULL;
COMMENT ON TABLE single_step_approval_todos IS '单步审批待办：不走统一复核单的审批到期提醒、逐级升级与上一级代批，每张待审单每一步一行';
COMMENT ON COLUMN single_step_approval_todos.parent_object_id IS '上级单据号：盘点差异的盘点单、要货差异处理的要货单';
COMMENT ON COLUMN single_step_approval_todos.step IS '审批步；没有分步的为空串';
COMMENT ON COLUMN single_step_approval_todos.merchant_id IS '所属商户：只在该类由商户侧审批且单上有商户时填';
COMMENT ON COLUMN single_step_approval_todos.due_at IS '到期时刻：提交时刻加审批时限（工作日），列入时算好，以后不变';
COMMENT ON COLUMN single_step_approval_todos.next_remind_at IS '下次提醒时刻：初值等于到期时刻，每提醒一次往后推一个时限；只认最高权限本人批的为空，不提醒';
COMMENT ON COLUMN single_step_approval_todos.approver_user_ids IS '原审批人账号：到期那一轮才算';
COMMENT ON COLUMN single_step_approval_todos.escalated_to IS '已升级到的账号：这些账号可在超时待批页代批这一张单';
COMMENT ON COLUMN single_step_approval_todos.urged_user_ids IS '代批时勾选的、实际催办过的原审批人账号；「催办不成功」只记在这些人名下';
COMMENT ON COLUMN single_step_approval_todos.urge_method IS '催办方式（电话、内部通讯系统、微信等）';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON single_step_approval_todos TO complex_app';
    END IF;
END $$;
