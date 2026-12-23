-- 文件版本：V0.01
-- V969：第十八批 FS 段第 679 条。游乐人工改判入口已由 V433 整体下线（枚举速查「系统不提供人工放行」），V099 为它配的超合同范围准入策略
--   没有任何入口在用，停用（同 V612、V628 只改启用标志，历史迁移不回改）。
UPDATE supervisor_review_policies SET enabled = false, updated_at = now() WHERE policy_code = 'amusement_manual_override_over_scope';
