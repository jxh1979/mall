-- 文件版本：V0.01
-- 第 1106 条 1106-R1（BSM:1080「合单时，销售提成归订台人员……依据各付款客人各自所属的台位分别确定」）：合单后的提成按客人原账单各计一行。
-- 账单号仍是收款账单，管结清、作废和退款；来源账单管归谁、按哪一档费率、算哪天。
DROP VIEW bar_commission_current;
DROP FUNCTION bar_commission_as_of(varchar);

ALTER TABLE bar_commission_calculations ADD COLUMN source_bill_id varchar(64) REFERENCES bar_bills(id);
-- 拆出来的子单只收一张原账单的钱，已有的行记那张原账单；其余记自己。
UPDATE bar_commission_calculations c SET source_bill_id = COALESCE((
    SELECT min(l.source_bill_id) FROM bar_payroll_collection_links l WHERE l.collection_bill_id = c.bill_id AND l.active HAVING count(*) = 1), c.bill_id);
ALTER TABLE bar_commission_calculations ALTER COLUMN source_bill_id SET NOT NULL;
DROP INDEX uq_bar_commission_calculations_bill;
CREATE UNIQUE INDEX uq_bar_commission_calculations_bill_source ON bar_commission_calculations (bill_id, source_bill_id);
CREATE INDEX idx_bar_commission_calculations_source ON bar_commission_calculations (source_bill_id);

-- 该原账单在这张收款账单里占的商品小计。空＝只有一张原账单，直接用账单小计。
ALTER TABLE bar_payroll_collection_links ADD COLUMN goods_cent bigint CHECK (goods_cent >= 0);
CREATE INDEX idx_bar_payroll_collection_links_collection ON bar_payroll_collection_links (collection_bill_id);

CREATE FUNCTION bar_commission_as_of(p_month varchar)
RETURNS TABLE(id varchar, bill_id varchar, sales_staff_id varchar, sales_role_type varchar, commission_base_cent bigint,
              commission_rate_bp integer, commission_amount_cent bigint, status varchar, created_at timestamptz, source_bill_id varchar)
LANGUAGE sql STABLE AS $$
    SELECT c.id,c.bill_id,c.sales_staff_id,c.sales_role_type,
           COALESCE(r.after_base_cent, c.commission_base_cent),
           c.commission_rate_bp,COALESCE(r.after_amount_cent, c.commission_amount_cent),
           c.status,c.created_at,c.source_bill_id
      FROM bar_commission_calculations c
      LEFT JOIN LATERAL (
          SELECT a.after_base_cent, a.after_amount_cent FROM bar_bill_commission_adjustments a
           WHERE a.commission_id=c.id AND a.month<=p_month ORDER BY a.seq DESC LIMIT 1
      ) r ON TRUE
$$;

CREATE VIEW bar_commission_current AS
SELECT c.id,c.bill_id,c.sales_staff_id,c.sales_role_type,c.commission_base_cent,c.commission_rate_bp,
       c.commission_amount_cent,c.status,c.created_at,c.source_bill_id
  FROM bar_commission_as_of('9999-12') c;

-- 第 1107 条（BSM:1065「该笔金额留在本台位账上」）：留款记在退酒那桌的原账单上，钱在合单后的收款账单里。
-- 取一张收款账单名下的调整：它自己和一路合进它的各张账单的，连同钱收在这里、记在客人原账单名下的（快照里写着收款账单）。
CREATE FUNCTION bar_collection_adjustments(p_bill varchar) RETURNS SETOF bar_bill_adjustments
LANGUAGE sql STABLE AS $$
    WITH RECURSIVE merged(id) AS (
        SELECT p_bill
        UNION
        SELECT o.secondary_bill_id FROM bar_bill_operations o JOIN merged m ON m.id=o.primary_bill_id WHERE o.operation_type='merge')
    SELECT a.* FROM bar_bill_adjustments a
     WHERE a.bill_id IN (SELECT id FROM merged
                         UNION SELECT l.source_bill_id FROM bar_payroll_collection_links l JOIN merged m ON m.id=l.collection_bill_id)
       AND COALESCE(a.snapshot_json->>'bill_id', a.bill_id) IN (SELECT id FROM merged)
$$;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT ON bar_commission_current TO complex_app;
        GRANT EXECUTE ON FUNCTION bar_commission_as_of(varchar), bar_collection_adjustments(varchar) TO complex_app;
    END IF;
END $$;
