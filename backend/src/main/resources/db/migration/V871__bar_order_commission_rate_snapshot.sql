-- 文件版本：V0.01
-- ENUM:108。改派销售可能改变岗位档，两个档都取同一下单时点的生效版本。拆出的账单仍引用原订单。
ALTER TABLE bar_orders ADD COLUMN commission_rate_snapshot jsonb NOT NULL DEFAULT '{}';

CREATE FUNCTION snapshot_bar_order_commission_rates() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT COALESCE(jsonb_object_agg(r.role_type, jsonb_build_object('id', r.id, 'rate_bp', r.rate_bp)), '{}'::jsonb)
      INTO NEW.commission_rate_snapshot
      FROM (
          SELECT DISTINCT ON (role_type) role_type, id, rate_bp
            FROM bar_commission_rate_configs
           WHERE status = 'active' AND NOT is_draft
             AND (project_id IS NULL OR project_id = (SELECT m.project_id FROM merchants m WHERE m.id = COALESCE(NEW.merchant_id, NEW.bar_id)))
             AND (merchant_id IS NULL OR merchant_id = COALESCE(NEW.merchant_id, NEW.bar_id))
           ORDER BY role_type, (project_id IS NOT NULL) DESC, (merchant_id IS NOT NULL) DESC
      ) r;
    RETURN NEW;
END;
$$;

CREATE TRIGGER bar_order_commission_rates_at_insert BEFORE INSERT ON bar_orders
    FOR EACH ROW EXECUTE FUNCTION snapshot_bar_order_commission_rates();

-- 反结形成追加差额，保留原始计提和每次收款更正前后的基数、费率及金额。
CREATE TABLE bar_bill_commission_adjustments (
    commission_id varchar(64) NOT NULL REFERENCES bar_commission_calculations(id),
    bill_id varchar(64) NOT NULL REFERENCES bar_bills(id),
    reopen_count integer NOT NULL CHECK (reopen_count > 0),
    before_base_cent bigint NOT NULL CHECK (before_base_cent >= 0),
    after_base_cent bigint NOT NULL CHECK (after_base_cent >= 0),
    commission_rate_bp integer NOT NULL CHECK (commission_rate_bp BETWEEN 0 AND 10000),
    before_amount_cent bigint NOT NULL CHECK (before_amount_cent >= 0),
    after_amount_cent bigint NOT NULL CHECK (after_amount_cent >= 0),
    adjusted_by varchar(80) NOT NULL,
    adjusted_at timestamptz NOT NULL,
    PRIMARY KEY (commission_id, reopen_count)
);

CREATE VIEW bar_commission_current AS
SELECT c.id,c.bill_id,c.sales_staff_id,c.sales_role_type,
       COALESCE(r.after_base_cent, c.commission_base_cent) AS commission_base_cent,
       c.commission_rate_bp,COALESCE(r.after_amount_cent, c.commission_amount_cent) AS commission_amount_cent,
       c.status,c.created_at
  FROM bar_commission_calculations c
  LEFT JOIN LATERAL (
      SELECT after_base_cent, after_amount_cent FROM bar_bill_commission_adjustments
       WHERE commission_id=c.id ORDER BY reopen_count DESC LIMIT 1
  ) r ON TRUE;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT, INSERT ON bar_bill_commission_adjustments TO complex_app;
        GRANT SELECT ON bar_commission_current TO complex_app;
    END IF;
END $$;
