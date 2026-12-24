-- 文件版本：V0.01
-- 第 1139 条 1139-R1：结算规则填生效起始日期时能选的范围，一个综合体一份，用「最早、最晚距今天多少天」定。
-- 依据：PGM:743「切换日期由后台配置（业务参数，按综合体统一可配，须同时配置上下限）」；
--   BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效」。
--   不放出厂行：没配的综合体不限日期，只要求不早于今天。

CREATE TABLE settlement_effective_date_ranges (
    id             VARCHAR(48)  PRIMARY KEY,
    project_id     VARCHAR(64)  NOT NULL REFERENCES projects(id),
    earliest_days  INTEGER      NOT NULL,
    latest_days    INTEGER      NOT NULL,
    effective_from DATE         NOT NULL,
    status         VARCHAR(16)  NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'inactive', 'scheduled')),
    is_draft       BOOLEAN      NOT NULL DEFAULT TRUE,
    updated_by     VARCHAR(64),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_sedr_days CHECK (earliest_days >= 0 AND earliest_days <= latest_days)
);
CREATE UNIQUE INDEX uq_sedr_scope ON settlement_effective_date_ranges (project_id, is_draft) WHERE status = 'active';

COMMENT ON TABLE settlement_effective_date_ranges IS '结算规则生效日期范围：一个综合体一份，按版本留存；填生效起始日期时须落在今天加最早天数至今天加最晚天数之间';
COMMENT ON COLUMN settlement_effective_date_ranges.project_id IS '综合体编号（projects.id）';
COMMENT ON COLUMN settlement_effective_date_ranges.earliest_days IS '最早距今天数（按营业日，含当天）';
COMMENT ON COLUMN settlement_effective_date_ranges.latest_days IS '最晚距今天数（按营业日，含当天）';
COMMENT ON COLUMN settlement_effective_date_ranges.effective_from IS '这份范围自身的生效起始日期';
COMMENT ON COLUMN settlement_effective_date_ranges.status IS 'active 在用（或在审草案）、scheduled 已批准待生效、inactive 已被新版本替换或撤回';
COMMENT ON COLUMN settlement_effective_date_ranges.is_draft IS '是否在审草案';
COMMENT ON COLUMN settlement_effective_date_ranges.updated_by IS '起草人；批准后为批准人';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON settlement_effective_date_ranges TO complex_app';
        EXECUTE 'REVOKE DELETE ON settlement_effective_date_ranges FROM complex_app';
    END IF;
END $$;
