-- 文件版本：V0.01
-- 第十八批 DS 段第 729 条 729-R2、729-R3（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」；2026-12-15 18DS 控制席判定第 3、4 点：
-- 撤回＝起草人本人或最高权限作废自己没批的草案，挂着的复核单、超池申请、首次激励申请一并记「已撤回」；JDS-32 激励申请写明「方案草案已撤回」）：
-- 分红方案版本、通票分账方案版本、短期经营激励申请三处状态闭集加 withdrawn（已撤回）。撤回的方案草案没有通告与生效时刻，通告约束放过 withdrawn。
-- 研发阶段无存量，不回填。可重入：先删后加。

ALTER TABLE dividend_plans DROP CONSTRAINT IF EXISTS chk_dp_status;
ALTER TABLE dividend_plans ADD CONSTRAINT chk_dp_status
    CHECK (status IN ('pending_review', 'active', 'ended', 'rejected', 'expired', 'withdrawn'));

ALTER TABLE ticket_distribution_scheme_versions DROP CONSTRAINT IF EXISTS chk_tdsv_status;
ALTER TABLE ticket_distribution_scheme_versions ADD CONSTRAINT chk_tdsv_status CHECK (status IN ('draft', 'notified', 'withdrawn'));
ALTER TABLE ticket_distribution_scheme_versions DROP CONSTRAINT IF EXISTS chk_tdsv_notified;
ALTER TABLE ticket_distribution_scheme_versions ADD CONSTRAINT chk_tdsv_notified
    CHECK (status IN ('draft', 'withdrawn') OR (notified_at IS NOT NULL AND effective_at IS NOT NULL));

ALTER TABLE pass_incentive_applications DROP CONSTRAINT IF EXISTS chk_pia_status;
ALTER TABLE pass_incentive_applications ADD CONSTRAINT chk_pia_status CHECK (status IN ('pending', 'approved', 'rejected', 'withdrawn'));
