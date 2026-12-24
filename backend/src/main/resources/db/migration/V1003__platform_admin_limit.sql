-- 文件版本：V0.01
-- 第 1103 条 1103-R1（BSM:588 平台管理员人数上限后台可配）：员工管理参数表多放一项「平台管理员人数上限」，全平台一行、下限不小于 1。
-- 不预置出厂值，由最高权限本人填；没填之前不能设平台管理员。
ALTER TABLE staff_policy_settings DROP CONSTRAINT staff_policy_settings_policy_key_check;
ALTER TABLE staff_policy_settings ADD CONSTRAINT staff_policy_settings_policy_key_check
    CHECK (policy_key IN ('shift_visible_days', 'payroll_penalty_cap_bps', 'platform_admin_limit'));
ALTER TABLE staff_policy_settings DROP CONSTRAINT staff_policy_settings_check1;
ALTER TABLE staff_policy_settings ADD CONSTRAINT staff_policy_settings_check1 CHECK (
    (policy_key = 'shift_visible_days' AND min_value >= 1)
    OR (policy_key = 'payroll_penalty_cap_bps' AND scope_id = 'global' AND min_value >= 0 AND max_value <= 10000)
    OR (policy_key = 'platform_admin_limit' AND scope_id = 'global' AND min_value >= 1));
