-- 文件版本：V0.01
-- 第 1136 条 1136-R1、1136-R2：物业费单价按版本留存，草案经另一人转正后按生效起始日期起用；账单记所用的那一版。
-- 依据：BSM:521「所有涉及钱的配置一律版本化……已发生的业务一律按当时生效的版本计算；每一笔单据在生成时就把所用配置版本固化在单上」；
--   BSM:1759「按项目公司设物业费单价（每平米单价，可设生效起始期）」。研发阶段无存量（UD-07），不回填。

DROP INDEX uq_property_fee_rates_project_period;
ALTER TABLE property_fee_rates DROP COLUMN effective_period;
ALTER TABLE property_fee_rates ADD COLUMN effective_from DATE,
    ADD COLUMN is_draft BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN updated_by VARCHAR(64),
    ADD COLUMN activated_at TIMESTAMPTZ;
ALTER TABLE property_fee_rates DROP CONSTRAINT chk_pfr_status;
ALTER TABLE property_fee_rates ADD CONSTRAINT chk_pfr_status CHECK (status IN ('active', 'inactive', 'scheduled'));
CREATE UNIQUE INDEX uq_property_fee_rates_scope ON property_fee_rates (project_id, is_draft) WHERE status = 'active';

COMMENT ON COLUMN property_fee_rates.effective_from IS '生效起始日期（按营业日）；空＝自始有效';
COMMENT ON COLUMN property_fee_rates.is_draft IS '是否草案（在审或已撤回）';
COMMENT ON COLUMN property_fee_rates.updated_by IS '起草人；批准后为批准人';
COMMENT ON COLUMN property_fee_rates.activated_at IS '启用（转正为生效）那一刻；空＝没有真正用过';
COMMENT ON COLUMN property_fee_rates.status IS 'active 在用（或在审草案）、scheduled 已批准待生效、inactive 已被新版本替换或撤回';

CREATE TRIGGER trg_property_fee_rates_activated_ins BEFORE INSERT ON property_fee_rates FOR EACH ROW
    WHEN (NEW.status = 'active' AND NEW.is_draft = FALSE AND NEW.activated_at IS NULL)
    EXECUTE FUNCTION settlement_config_mark_activated();
CREATE TRIGGER trg_property_fee_rates_activated_upd BEFORE UPDATE ON property_fee_rates FOR EACH ROW
    WHEN (NEW.status = 'active' AND NEW.is_draft = FALSE AND NOT (OLD.status = 'active' AND OLD.is_draft = FALSE))
    EXECUTE FUNCTION settlement_config_mark_activated();

ALTER TABLE property_fee_bills ADD COLUMN rate_id VARCHAR(64) REFERENCES property_fee_rates(id);
COMMENT ON COLUMN property_fee_bills.rate_id IS '出账时所用的物业费单价版本编号（property_fee_rates.id）';
