-- 文件版本：V0.01
-- 第 889 条（规矩 102）：员工换了发薪公司，原公司多发的由新公司工资扣下付给原公司，少发的由新公司补发、原公司付给新公司。
-- 这笔往来单列来源 former_payer_transfer，付款确认类型加它，开票规则初值照派驻提成拨付。
ALTER TABLE payment_confirmations DROP CONSTRAINT IF EXISTS chk_payment_confirmations_payment_type;
ALTER TABLE payment_confirmations ADD CONSTRAINT chk_payment_confirmations_payment_type CHECK (payment_type IN (
    'dividend_payout', 'dividend_reserve_released', 'staff_payroll', 'deposit_refund', 'deposit_adjustment',
    'purchase_inbound', 'purchase_consignment', 'purchase_prepayment', 'ticket_distribution', 'platform_incentive_subsidy',
    'single_bar_service_fee', 'compensation_fulfillment', 'pass_domain_share', 'pass_domain_direct_settlement',
    'pass_unverified_attribution', 'dispatch_commission_transfer', 'bar_payroll_transfer', 'inventory_transfer',
    'pass_drink_settlement', 'media_performance_settlement', 'refund', 'bar_deposit_refund', 'stored_value_consume',
    'partner_voucher', 'reconciliation_difference', 'inventory_difference', 'turnover_rent_reversal', 'manual', 'bar_loan',
    'general_card_consume', 'amusement_domain_settlement', 'former_payer_transfer',
    'compensation_fulfillment_recovery', 'ticket_distribution_recovery', 'saved_bottle_remedy_recovery',
    'finance_refund_ar_ap_payment', 'finance_refund_stored_value_account', 'finance_refund_ticket_payment_rejection',
    'finance_refund_channel_ticket_rejection', 'finance_refund_dealer_order_refund', 'finance_refund_bar_deposit_rejection',
    'finance_refund_bar_scan_order_rejection', 'ticket_refund', 'saved_bottle_compensation'));

ALTER TABLE payment_confirmation_flows DROP CONSTRAINT IF EXISTS chk_payment_confirmation_flows_payment_type;
ALTER TABLE payment_confirmation_flows ADD CONSTRAINT chk_payment_confirmation_flows_payment_type CHECK (payment_type IN (
    'dividend_payout', 'dividend_reserve_released', 'staff_payroll', 'deposit_refund', 'deposit_adjustment',
    'purchase_inbound', 'purchase_consignment', 'purchase_prepayment', 'ticket_distribution', 'platform_incentive_subsidy',
    'single_bar_service_fee', 'compensation_fulfillment', 'pass_domain_share', 'pass_domain_direct_settlement',
    'pass_unverified_attribution', 'dispatch_commission_transfer', 'bar_payroll_transfer', 'inventory_transfer',
    'pass_drink_settlement', 'media_performance_settlement', 'refund', 'bar_deposit_refund', 'stored_value_consume',
    'partner_voucher', 'reconciliation_difference', 'inventory_difference', 'turnover_rent_reversal', 'manual', 'bar_loan',
    'general_card_consume', 'amusement_domain_settlement', 'former_payer_transfer',
    'compensation_fulfillment_recovery', 'ticket_distribution_recovery', 'saved_bottle_remedy_recovery',
    'finance_refund_ar_ap_payment', 'finance_refund_stored_value_account', 'finance_refund_ticket_payment_rejection',
    'finance_refund_channel_ticket_rejection', 'finance_refund_dealer_order_refund', 'finance_refund_bar_deposit_rejection',
    'finance_refund_bar_scan_order_rejection', 'ticket_refund', 'saved_bottle_compensation'));

INSERT INTO invoice_subject_rules
    (id, project_id, source_key, income_type, revenue_stream, invoice_item_name, tax_category, evidence_required, invoiceable,
     status, updated_by, updated_at, created_by)
SELECT 'isr_src_former_payer_transfer', r.project_id, 'former_payer_transfer', r.income_type, r.revenue_stream, r.invoice_item_name,
       r.tax_category, r.evidence_required, r.invoiceable, 'active', 'system', now(), 'system'
  FROM invoice_subject_rules r WHERE r.id = 'isr_src_dispatch_commission_transfer'
ON CONFLICT (id) DO NOTHING;
