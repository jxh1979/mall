-- 文件版本：V0.01
-- 第十八批 EN 段第 713 条（规矩 48「送审的申请没批的能撤回：申请人自己撤回」）：追溯激励申请状态闭集加 withdrawn（已撤回）；短期经营激励申请已由 V864 放开。
-- 研发阶段无存量，不回填。可重入：先删后加。

ALTER TABLE pass_retro_incentive_applications DROP CONSTRAINT IF EXISTS chk_pria_status;
ALTER TABLE pass_retro_incentive_applications ADD CONSTRAINT chk_pria_status CHECK (status IN ('pending', 'approved', 'rejected', 'withdrawn'));
