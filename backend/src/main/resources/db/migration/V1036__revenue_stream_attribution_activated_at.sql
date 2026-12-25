-- 文件版本：V0.01
-- 第 1202 条 1202-R1：收入归属记下每一版的启用时刻，旧账期的收入、手续费与发票按当时那家公司算。
-- 依据：PGM:498「所有调整一律只对生效时间之后的业务有效，不追溯改变历史合同、订单、票据和结算快照」；BSM:521「已发生的业务一律按当时生效的版本计算」；
--   BSM:1761「已封账历史账单不回改」。研发阶段无存量（UD-07），不回填。
ALTER TABLE revenue_stream_attribution ADD COLUMN activated_at TIMESTAMPTZ;
COMMENT ON COLUMN revenue_stream_attribution.activated_at IS '启用（转正为生效）那一刻；空＝一直在用（出厂行）';

CREATE TRIGGER trg_revenue_stream_attribution_activated_ins BEFORE INSERT ON revenue_stream_attribution FOR EACH ROW
    WHEN (NEW.status = 'active' AND NEW.is_draft = FALSE AND NEW.activated_at IS NULL)
    EXECUTE FUNCTION settlement_config_mark_activated();
CREATE TRIGGER trg_revenue_stream_attribution_activated_upd BEFORE UPDATE ON revenue_stream_attribution FOR EACH ROW
    WHEN (NEW.status = 'active' AND NEW.is_draft = FALSE AND NOT (OLD.status = 'active' AND OLD.is_draft = FALSE))
    EXECUTE FUNCTION settlement_config_mark_activated();
