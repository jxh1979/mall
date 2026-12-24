-- 文件版本：V0.01
-- 第 1136 条 1136-R1、1136-R3：退款额度、退款自动放行规则按版本留存，草案经另一人转正后按生效起始日期起用。
-- 依据：BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」，
--   同段点名「退款与授权的额度上限」。综合体可空（空＝全国通用），照 V174 折成一个确定值参与唯一约束。研发阶段无存量（UD-07），不回填。

DROP INDEX uq_refund_authority_project;
DROP INDEX uq_refund_auto_rule_project;
ALTER TABLE refund_authority_limits DROP CONSTRAINT chk_refund_authority_status;
ALTER TABLE refund_auto_rules DROP CONSTRAINT chk_refund_auto_rule_status;
ALTER TABLE refund_authority_limits ADD CONSTRAINT chk_refund_authority_status CHECK (status IN ('active', 'inactive', 'scheduled'));
ALTER TABLE refund_auto_rules ADD CONSTRAINT chk_refund_auto_rule_status CHECK (status IN ('active', 'inactive', 'scheduled'));

DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['refund_authority_limits', 'refund_auto_rules'] LOOP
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

CREATE UNIQUE INDEX uq_refund_authority_scope
    ON refund_authority_limits (subject_type, subject_id, refund_domain, COALESCE(project_id, '__global__'), is_draft) WHERE status = 'active';
CREATE UNIQUE INDEX uq_refund_auto_rule_scope
    ON refund_auto_rules (refund_domain, rule_type, COALESCE(project_id, '__global__'), is_draft) WHERE status = 'active';
