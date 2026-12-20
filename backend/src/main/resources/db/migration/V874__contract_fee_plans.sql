-- 文件版本：V0.02
-- 634：原账期唯一索引同时保护计划和正式单。既有账单不改、不补写计划。
ALTER TABLE contract_rent_bills
    ADD COLUMN planned_at timestamptz,
    ADD COLUMN billed_at timestamptz,
    ADD CONSTRAINT chk_contract_fee_plan_state CHECK (
        planned_at IS NULL OR (
            fee_type IN ('rent','property_fee','parking_monthly') AND turnover_rule_id IS NULL
            AND ((ar_ap_item_id IS NULL) = (billed_at IS NULL))
        )
    );

CREATE INDEX idx_contract_fee_plans_open ON contract_rent_bills(period,project_id)
    WHERE planned_at IS NOT NULL AND ar_ap_item_id IS NULL AND voided_at IS NULL;

-- 已发生的商户费用先记入明细。正式出账前未定到期日，不是当天到期或已逾期。
ALTER TABLE ar_ap_items DROP CONSTRAINT chk_ar_ap_due_date_contract_event;
ALTER TABLE ar_ap_items ADD CONSTRAINT chk_ar_ap_due_date_contract_event CHECK (
    due_date IS NOT NULL OR source_type IN ('dealer_order','purchase_inbound','purchase_consignment')
    OR (source_type IN ('property_fee','work_order_material','termination_penalty') AND direction='receivable'
        AND merchant_id IS NOT NULL AND btrim(merchant_id)<>'' AND merchant_id=counterparty_id
        AND accounting_period IS NOT NULL AND accounting_period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$')
);

CREATE VIEW contract_fee_plans AS
SELECT id, contract_id, merchant_id, project_id, period, fee_type, amount_cent, planned_at AS created_at,
       ar_ap_item_id, billed_at, voided_at, void_reason
  FROM contract_rent_bills WHERE planned_at IS NOT NULL;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT ON contract_fee_plans TO complex_app;
    END IF;
END $$;
