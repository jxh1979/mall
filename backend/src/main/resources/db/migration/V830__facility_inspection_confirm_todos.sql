-- 文件版本：V0.01
-- V830：第十八批 CV 段第 427 条（第十八批裁决 97②「待办＋可配期限升级」：列进楼宇主管的待办，超过可配天数先提醒主管，再超期升级给他的直接上级；
-- PGM:529「任一业务审批节点超过后台配置的时限……未处理的，系统自动提醒并升级到该节点的上一级……不得默认通过，也不得默认拒绝」）。
-- 楼宇巡检轻记录停在「发现异常」待主管确认的待办，每张任务一行：由 FacilityInspectionConfirmTodoJob 列入（listed_at；提醒期限＝巡检人提交时刻加审批时限
-- facility.inspection.supervisor_confirm，升级期限＝提醒期限再加同样时限，列入时算好存下），到期各提醒、升级一次（reminded_at、escalated_at）；
-- escalated_to 记升级给了谁（物业主管的直接上级账号），这些账号在该任务上不持楼宇巡检权限也可主管确认或转整改工单（同第十八批裁决 37 包厢关台待办升级后店长能办）。
-- 研发期无存量（UD-07），不回填。
CREATE TABLE IF NOT EXISTS facility_inspection_confirm_todos (
    task_id VARCHAR(64) PRIMARY KEY REFERENCES facility_inspection_tasks (id) ON DELETE CASCADE,
    project_id VARCHAR(64),
    listed_at TIMESTAMPTZ NOT NULL,
    remind_due_at TIMESTAMPTZ NOT NULL,
    escalate_due_at TIMESTAMPTZ NOT NULL,
    reminded_at TIMESTAMPTZ,
    escalated_at TIMESTAMPTZ,
    escalated_to TEXT[]
);
COMMENT ON TABLE facility_inspection_confirm_todos IS '楼宇巡检轻记录待主管确认的待办（第十八批裁决 97②）：先通知本项目物业主管，超时提醒，再超时升级给其直接上级，各一次';
COMMENT ON COLUMN facility_inspection_confirm_todos.listed_at IS '列进待办并通知物业主管的时刻';
COMMENT ON COLUMN facility_inspection_confirm_todos.remind_due_at IS '提醒期限：巡检人提交时刻加审批时限 facility.inspection.supervisor_confirm（工作日）';
COMMENT ON COLUMN facility_inspection_confirm_todos.escalate_due_at IS '升级期限：提醒期限再加同样审批时限';
COMMENT ON COLUMN facility_inspection_confirm_todos.escalated_to IS '升级对象：物业主管的直接上级账号（access_users.id）；这些账号在该任务上可主管确认或转整改工单';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON facility_inspection_confirm_todos TO complex_app';
    END IF;
END $$;
