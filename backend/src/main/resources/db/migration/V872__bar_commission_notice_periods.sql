-- 文件版本：V0.01
-- 第 727 条。各酒吧独立维护天数及上下限，无通告期时不允许改动该店实际费率。
CREATE TABLE bar_commission_notice_periods (
    id varchar(64) PRIMARY KEY,
    project_id varchar(64),
    merchant_id varchar(64) NOT NULL REFERENCES merchants(id),
    notice_days integer NOT NULL,
    min_days integer NOT NULL,
    max_days integer NOT NULL,
    effective_from date NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'active' CHECK (status IN ('active','inactive','scheduled')),
    is_draft boolean NOT NULL DEFAULT false,
    updated_by varchar(64) NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK (0 < min_days AND min_days <= notice_days AND notice_days <= max_days)
);
CREATE UNIQUE INDEX uq_bar_commission_notice_period ON bar_commission_notice_periods(merchant_id,is_draft)
    WHERE status='active';

-- 批准当时每家实际受影响酒吧各一份。到日进度独立保存，后续修改通告期不改已发通告。
CREATE TABLE bar_commission_rate_notices (
    config_id varchar(48) NOT NULL REFERENCES bar_commission_rate_configs(id),
    merchant_id varchar(64) NOT NULL REFERENCES merchants(id),
    project_id varchar(64),
    is_archive boolean NOT NULL,
    period_id varchar(64) NOT NULL REFERENCES bar_commission_notice_periods(id),
    notice_days integer NOT NULL CHECK (notice_days > 0),
    notified_on date NOT NULL,
    effective_from date NOT NULL,
    previous_bp integer NOT NULL CHECK (previous_bp BETWEEN 0 AND 10000),
    next_bp integer NOT NULL CHECK (next_bp BETWEEN 0 AND 10000),
    approved_by varchar(64) NOT NULL,
    notified_at timestamptz NOT NULL,
    archive_reason text,
    applied_at timestamptz,
    PRIMARY KEY (config_id, merchant_id, is_archive),
    CHECK (effective_from >= notified_on + notice_days)
);
CREATE INDEX idx_bar_commission_notice_due ON bar_commission_rate_notices(effective_from) WHERE applied_at IS NULL;

-- 范围配置在最后一店到期后才整体转正。中间各店按自己的到期进度取版本，仍先比较项目与商户特例。
CREATE FUNCTION effective_bar_commission_rates(p_project varchar, p_bar varchar)
RETURNS TABLE(id varchar, role_type varchar, rate_bp integer) LANGUAGE sql STABLE AS $$
    SELECT DISTINCT ON (r.role_type) r.id, r.role_type, r.rate_bp
      FROM bar_commission_rate_configs r
      LEFT JOIN bar_commission_rate_notices n ON n.config_id=r.id AND n.merchant_id=p_bar AND NOT n.is_archive
     WHERE NOT r.is_draft AND (r.status='active' OR (r.status='scheduled' AND n.applied_at IS NOT NULL))
       AND (r.project_id IS NULL OR r.project_id=p_project)
       AND (r.merchant_id IS NULL OR r.merchant_id=p_bar)
       AND NOT EXISTS (SELECT 1 FROM bar_commission_rate_notices ax
                        WHERE ax.config_id=r.id AND ax.merchant_id=p_bar AND ax.is_archive AND ax.applied_at IS NOT NULL)
     ORDER BY r.role_type, (r.project_id IS NOT NULL) DESC, (r.merchant_id IS NOT NULL) DESC,
              COALESCE(n.effective_from, r.effective_from) DESC NULLS LAST,
              COALESCE(n.notified_at, r.updated_at) DESC, r.id DESC
$$;

CREATE OR REPLACE FUNCTION snapshot_bar_order_commission_rates() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    store varchar := COALESCE(NEW.merchant_id, NEW.bar_id);
BEGIN
    SELECT COALESCE(jsonb_object_agg(r.role_type, jsonb_build_object('id', r.id, 'rate_bp', r.rate_bp)), '{}'::jsonb)
      INTO NEW.commission_rate_snapshot
      FROM effective_bar_commission_rates((SELECT m.project_id FROM merchants m WHERE m.id=store),store) r;
    RETURN NEW;
END;
$$;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT, INSERT, UPDATE ON bar_commission_notice_periods, bar_commission_rate_notices TO complex_app;
        GRANT EXECUTE ON FUNCTION effective_bar_commission_rates(varchar,varchar) TO complex_app;
    END IF;
END $$;
