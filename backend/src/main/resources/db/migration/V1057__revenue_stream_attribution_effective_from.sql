-- 文件版本：V0.01
-- 第 1267 条 NEW4-R1：收入归属改版必填生效起始日期，批准后到日才换公司。
-- 依据：BSM:521「每次改动生成新版本，必须填写生效起始日期……不即改即生效」；PGM:498「所有调整一律只对生效时间之后的业务有效，不追溯改变历史」。
--   研发阶段无存量（UD-07），不回填。

ALTER TABLE revenue_stream_attribution ADD COLUMN effective_from DATE;
ALTER TABLE revenue_stream_attribution DROP CONSTRAINT chk_rsa_status;
ALTER TABLE revenue_stream_attribution ADD CONSTRAINT chk_rsa_status CHECK (status IN ('active', 'inactive', 'scheduled'));

COMMENT ON COLUMN revenue_stream_attribution.effective_from IS '生效起始日期（按营业日）；空＝自始有效（出厂行）';
COMMENT ON COLUMN revenue_stream_attribution.status IS 'active 在用（或在审草案）、scheduled 已批准待生效、inactive 已被新版本替换、下线或撤回';
