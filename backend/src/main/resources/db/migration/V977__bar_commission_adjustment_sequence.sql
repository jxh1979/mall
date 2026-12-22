-- 文件版本：V0.01
-- 第 819 条。一单可以多次退款，差额改按流水先后排，并记下计入哪个月的工资和拨付。账单那天已锁日结的计入变动当月。
DROP VIEW bar_commission_current;
ALTER TABLE bar_bill_commission_adjustments
    DROP COLUMN reopen_count,
    ADD COLUMN seq bigint GENERATED ALWAYS AS IDENTITY,
    ADD COLUMN month varchar(7) NOT NULL,
    ADD PRIMARY KEY (commission_id, seq);

-- 截至某月已计入的提成，工资和派驻拨付按月取。
CREATE FUNCTION bar_commission_as_of(p_month varchar)
RETURNS TABLE(id varchar, bill_id varchar, sales_staff_id varchar, sales_role_type varchar, commission_base_cent bigint,
              commission_rate_bp integer, commission_amount_cent bigint, status varchar, created_at timestamptz)
LANGUAGE sql STABLE AS $$
    SELECT c.id,c.bill_id,c.sales_staff_id,c.sales_role_type,
           COALESCE(r.after_base_cent, c.commission_base_cent),
           c.commission_rate_bp,COALESCE(r.after_amount_cent, c.commission_amount_cent),
           c.status,c.created_at
      FROM bar_commission_calculations c
      LEFT JOIN LATERAL (
          SELECT a.after_base_cent, a.after_amount_cent FROM bar_bill_commission_adjustments a
           WHERE a.commission_id=c.id AND a.month<=p_month ORDER BY a.seq DESC LIMIT 1
      ) r ON TRUE
$$;

CREATE VIEW bar_commission_current AS
SELECT c.id,c.bill_id,c.sales_staff_id,c.sales_role_type,c.commission_base_cent,c.commission_rate_bp,
       c.commission_amount_cent,c.status,c.created_at
  FROM bar_commission_as_of('9999-12') c;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT ON bar_commission_current TO complex_app;
        GRANT EXECUTE ON FUNCTION bar_commission_as_of(varchar) TO complex_app;
    END IF;
END $$;
