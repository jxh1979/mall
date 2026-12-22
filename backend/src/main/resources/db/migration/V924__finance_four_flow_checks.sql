-- 文件版本：V0.01
-- V924（第十八批 ET 段第 753 条 753-R2、753-R3）：封账四流逐类核对结果，按综合体＋月份＋业务类型＋项次一行，全平台配置见 V923。
-- 依据：BSM:1804「封账时对本期实际发生的每一类业务逐项核对，缺少生效配置、缺任一项核对结果或差异未清的，一律不得封账。」；
--   BSM:2036「未配置或核对未通过不得封账。」。行里存当时的核对项名称与方法，已封账月份永远按它显示。研发阶段无存量（UD-07）。
CREATE TABLE finance_four_flow_checks (
    project_id VARCHAR(64) NOT NULL,
    period_month DATE NOT NULL,
    type_key VARCHAR(64) NOT NULL,
    item_no SMALLINT NOT NULL,
    item_name VARCHAR(64) NOT NULL,
    method VARCHAR(500) NOT NULL,
    result VARCHAR(16) NOT NULL,
    note VARCHAR(500),
    checked_by VARCHAR(64) NOT NULL,
    checked_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (project_id, period_month, type_key, item_no),
    CONSTRAINT chk_fffc_item_no CHECK (item_no BETWEEN 1 AND 4),
    CONSTRAINT chk_fffc_result CHECK (result IN ('passed', 'difference'))
);
COMMENT ON TABLE finance_four_flow_checks IS '封账四流核对结果（BSM:1804）：按综合体＋月份，本期每类业务的四个核对项各一行，passed 核对通过、difference 差异未清';
COMMENT ON TABLE finance_period_closes IS '财务封账（第十八批裁决 41、BSM:1804）：按综合体＋月份；封账时本期每类业务的四流核对项都已核对通过';

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT, INSERT, UPDATE ON finance_four_flow_checks TO complex_app;
    END IF;
END $$;
