-- 文件版本：V0.01
-- 第 839 条：通票赠饮（含撤销后的应收）和按月结的内部价券，核销时只挂账，到期日由每日出账补定。其余来源的到期日要求不变。
ALTER TABLE ar_ap_items DROP CONSTRAINT chk_ar_ap_due_date_contract_event;
ALTER TABLE ar_ap_items ADD CONSTRAINT chk_ar_ap_due_date_contract_event CHECK (
    due_date IS NOT NULL OR source_type IN ('dealer_order','purchase_inbound','purchase_consignment')
    OR (accounting_period IS NOT NULL AND accounting_period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'
        AND (source_type IN ('pass_drink_settlement','partner_voucher')
             OR (source_type IN ('property_fee','work_order_material','termination_penalty') AND direction='receivable'
                 AND merchant_id IS NOT NULL AND btrim(merchant_id)<>'' AND merchant_id=counterparty_id)))
);
