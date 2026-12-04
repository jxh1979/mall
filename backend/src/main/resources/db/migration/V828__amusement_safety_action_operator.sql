-- 文件版本：V0.01
-- V828：第十八批 CV 段第 442 条 442-R1。依据：BSM:1300「……检修后必须主管确认才能恢复营业（禁止巡检员单人闭环）。」；BSM:940「……收银、核销、收款、
-- 放行等现场动作，一律按执行该动作的设备绑定与该次登录会话定位到操作人并留痕……」。游乐安全巡检动作行记操作人（登录账号）：提交、整改、复检、
-- 批准恢复营业各一行；批准恢复营业时比对本单经手人。研发阶段无存量（UD-07），不回填。
ALTER TABLE amusement_safety_actions ADD COLUMN operator_id VARCHAR(64);
COMMENT ON COLUMN amusement_safety_actions.operator_id IS '动作操作人（登录账号）：submit 提交、rectify 整改、recheck 复检、approve_reopen 批准恢复营业';
