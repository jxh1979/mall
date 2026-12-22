-- 文件版本：V0.01
-- V923（第十八批 ET 段第 753 条 753-R1）：封账四流核对配置，按版本存，全平台一套。
-- 依据：BSM:1804「四流的四个核对项及各自的核对方法，由财务按业务类型逐类配置，经审批后生效」；BSM:2036「未配置或核对未通过不得封账。」；
--   BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效」。
-- 核对项名称与方法全由财务填，不预置（HTML 没给名称）；待审的版本即草案，批准即转正。研发阶段无存量（UD-07）。
CREATE TABLE finance_four_flow_config_versions (
    id VARCHAR(64) PRIMARY KEY,
    types JSONB NOT NULL,
    effective_from DATE NOT NULL,
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(16) NOT NULL,
    submitted_by VARCHAR(64) NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    review_id VARCHAR(64),
    decided_by VARCHAR(64),
    decided_at TIMESTAMPTZ,
    CONSTRAINT chk_fffcv_status CHECK (status IN ('pending_review', 'approved', 'rejected', 'withdrawn'))
);
CREATE UNIQUE INDEX uq_fffcv_single_pending ON finance_four_flow_config_versions (status) WHERE status = 'pending_review';
COMMENT ON TABLE finance_four_flow_config_versions IS '封账四流核对配置版本（BSM:1804）：全平台一套，每类业务四个核对项与核对方法，按生效起始日期生效';

-- 新权限码：财务域、高风险（同 V611 finance.period_close.execute）；授给哪个模板由平台管理员配置
-- （PGM:664「平台管理员配置各岗位权限模板」），本迁移不分配。
INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status)
VALUES ('finance.four_flow_config.manage', '封账四流核对配置', 'finance', 'high', TRUE, 'active')
ON CONFLICT (permission_code) DO NOTHING;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT, INSERT, UPDATE ON finance_four_flow_config_versions TO complex_app;
    END IF;
END $$;
