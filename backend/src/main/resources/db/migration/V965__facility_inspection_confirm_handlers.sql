-- 文件版本：V0.01
-- V965：第十八批 EM 段第 473 条（473-R1、473-R2）。
-- ① 任务表加复检人：楼宇巡检不能自己确认自己（操作员 2026-12-01 判-5「三处都拦，不能自己确认自己」），复检人也不能做最后的主管确认（比照游乐安全巡检推出），
--    此前复检人只在操作留痕里。
-- ② 待办表按任务状态各一行：整改后已复检、等主管确认的任务同样列待办、提醒、升级（第十八批裁决 97②；PGM:846「整改后复检、主管确认闭环」；
--    PGM:529「任一业务审批节点超过后台配置的时限……未处理的，系统自动提醒并升级到该节点的上一级」），与发现异常那一行分开记。
-- 研发期无存量（UD-07），不回填。
ALTER TABLE facility_inspection_tasks ADD COLUMN IF NOT EXISTS rechecked_by VARCHAR(64);
COMMENT ON COLUMN facility_inspection_tasks.rechecked_by IS '复检人账号（access_users.id）；复检人不能再做本任务的主管确认（最高权限除外）';

ALTER TABLE facility_inspection_confirm_todos
    ADD COLUMN IF NOT EXISTS task_status VARCHAR(16) NOT NULL DEFAULT 'abnormal' CHECK (task_status IN ('abnormal', 'rechecked'));
ALTER TABLE facility_inspection_confirm_todos DROP CONSTRAINT IF EXISTS facility_inspection_confirm_todos_pkey;
ALTER TABLE facility_inspection_confirm_todos ADD PRIMARY KEY (task_id, task_status);
COMMENT ON TABLE facility_inspection_confirm_todos IS '楼宇巡检待主管确认的待办，发现异常与已复检各一行（第十八批裁决 97②）：先通知本项目物业主管，超时提醒，再超时升级给其直接上级，各一次';
COMMENT ON COLUMN facility_inspection_confirm_todos.task_status IS '列入时任务的状态：abnormal 发现异常（轻记录）、rechecked 整改后已复检';
COMMENT ON COLUMN facility_inspection_confirm_todos.remind_due_at IS '提醒期限：发现异常从巡检人提交时刻、已复检从复检时刻起，加审批时限 facility.inspection.supervisor_confirm（工作日）';
