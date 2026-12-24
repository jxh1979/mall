-- 文件版本：V0.01
-- 第 1136 条 1136-R1、1136-R4、1136-R5：会员等级、连续签到奖励、生日加倍规则按版本留存，草案经另一人转正后按生效起始日期起用；发积分的单据记所用的那一版。
-- 依据：BSM:521「所有涉及钱的配置一律版本化……已发生的业务一律按当时生效的版本计算；每一笔单据在生成时就把所用配置版本固化在单上」；
--   BSM:820「会员共六个等级」；BSM:831「生日倍率与生日窗口全国平台统一规定」「同时保存适用时点和规则版本」。
-- 范围：等级＝等级编码，签到＝综合体（空＝全国，照 V174 折成一个确定值）与连续天数，生日规则全国只一份。研发阶段无存量（UD-07），不回填。

ALTER TABLE customer_member_levels DROP CONSTRAINT uq_cml_level_code, DROP CONSTRAINT chk_cml_status;
ALTER TABLE customer_check_in_tiers DROP CONSTRAINT uq_ccit_project_streak, DROP CONSTRAINT chk_ccit_status;
ALTER TABLE customer_birthday_rules DROP CONSTRAINT uq_cbr_rule_name, DROP CONSTRAINT chk_cbr_status;
ALTER TABLE customer_member_levels ADD CONSTRAINT chk_cml_status CHECK (status IN ('active', 'inactive', 'scheduled'));
ALTER TABLE customer_check_in_tiers ADD CONSTRAINT chk_ccit_status CHECK (status IN ('active', 'inactive', 'scheduled'));
ALTER TABLE customer_birthday_rules ADD CONSTRAINT chk_cbr_status CHECK (status IN ('active', 'inactive', 'scheduled'));

DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['customer_member_levels', 'customer_check_in_tiers', 'customer_birthday_rules'] LOOP
        EXECUTE format('ALTER TABLE %I ADD COLUMN effective_from DATE, ADD COLUMN is_draft BOOLEAN NOT NULL DEFAULT FALSE,'
            || ' ADD COLUMN updated_by VARCHAR(64), ADD COLUMN activated_at TIMESTAMPTZ', t);
        EXECUTE format('COMMENT ON COLUMN %I.effective_from IS %L', t, '生效起始日期（按营业日）；空＝自始有效');
        EXECUTE format('COMMENT ON COLUMN %I.is_draft IS %L', t, '是否草案（在审或已撤回）');
        EXECUTE format('COMMENT ON COLUMN %I.updated_by IS %L', t, '起草人；批准后为批准人');
        EXECUTE format('COMMENT ON COLUMN %I.activated_at IS %L', t, '启用（转正为生效）那一刻；空＝没有真正用过');
        EXECUTE format('COMMENT ON COLUMN %I.status IS %L', t, 'active 在用（或在审草案）、scheduled 已批准待生效、inactive 已被新版本替换或撤回');
        EXECUTE format('CREATE TRIGGER trg_%s_activated_ins BEFORE INSERT ON %I FOR EACH ROW'
            || ' WHEN (NEW.status = ''active'' AND NEW.is_draft = FALSE AND NEW.activated_at IS NULL)'
            || ' EXECUTE FUNCTION settlement_config_mark_activated()', t, t);
        EXECUTE format('CREATE TRIGGER trg_%s_activated_upd BEFORE UPDATE ON %I FOR EACH ROW'
            || ' WHEN (NEW.status = ''active'' AND NEW.is_draft = FALSE AND NOT (OLD.status = ''active'' AND OLD.is_draft = FALSE))'
            || ' EXECUTE FUNCTION settlement_config_mark_activated()', t, t);
    END LOOP;
END $$;

CREATE UNIQUE INDEX uq_customer_member_levels_scope ON customer_member_levels (level_code, is_draft) WHERE status = 'active';
CREATE UNIQUE INDEX uq_customer_check_in_tiers_scope
    ON customer_check_in_tiers (COALESCE(project_id, '__global__'), streak_days, is_draft) WHERE status = 'active';
CREATE UNIQUE INDEX uq_customer_birthday_rules_scope ON customer_birthday_rules (is_draft) WHERE status = 'active';

ALTER TABLE merchant_consumption_rewards
    ADD COLUMN level_id VARCHAR(64) REFERENCES customer_member_levels(id),
    ADD COLUMN birthday_rule_id VARCHAR(64) REFERENCES customer_birthday_rules(id);
COMMENT ON COLUMN merchant_consumption_rewards.level_id IS '等级倍率取自哪一版会员等级（customer_member_levels.id，按付款时刻）；空＝那一刻没有版本，按 1 倍';
COMMENT ON COLUMN merchant_consumption_rewards.birthday_rule_id IS '生日倍率取自哪一版生日加倍规则（customer_birthday_rules.id，按付款时刻）；空＝没命中生日窗口';
ALTER TABLE customer_check_ins ADD COLUMN tier_id VARCHAR(64) REFERENCES customer_check_in_tiers(id);
COMMENT ON COLUMN customer_check_ins.tier_id IS '签到奖励取自哪一版档位（customer_check_in_tiers.id）；空＝没够上任何一档';
