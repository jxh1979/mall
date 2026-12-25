-- 文件版本：V0.01
-- V1047（第十八批 GR 段第 745 条 745-R2）：酒吧事故免单送三方批的准入策略。
-- 依据：BSM:1070「发生重大责任事故，或客人在店内受伤、遭受严重骚扰的，可以考虑免单，须经店长、夜班值班经理与娱乐平台公司负责人三方批准」。
-- 三位审批人由 BarAccidentWaiverApprovers 逐单找出，所以层级写 specific_role（按指定的人）。
-- 不要把这条加进 SupervisorReviewService 代码里的策略清单：清单里的 specific_role 会再核一次最后审批人的角色，三位各有各的认定办法，会被错拒。
INSERT INTO supervisor_review_policies
    (policy_code, action_type, object_type, trigger_mode, outcome, approval_level, required_level, enabled)
VALUES ('bar_bill_accident_waiver_block', 'bar.bill_accident_waiver', 'bar_bill', 'always', 'block', 'specific_role', 2, true)
ON CONFLICT (policy_code) DO NOTHING;
