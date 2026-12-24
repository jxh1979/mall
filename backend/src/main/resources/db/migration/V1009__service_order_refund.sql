-- 文件版本：V0.01
-- 第 1105 条 1105-R1（BSM:1141「已收款后取消：由点单员点击取消服务，系统自动按原收款路径退款」）：财务退款来源加服务点单；退到哪一步直接读退款单，原来只写一句「已收款待退」的列不再要。
ALTER TABLE finance_refunds DROP CONSTRAINT chk_finance_refund_source;
ALTER TABLE finance_refunds ADD CONSTRAINT chk_finance_refund_source CHECK (
 source_type IN ('ar_ap_payment','stored_value_account','ticket_payment_rejection','channel_ticket_rejection','dealer_order_refund',
                 'bar_deposit_rejection','bar_scan_order_rejection','parking_refund','service_order')
);
ALTER TABLE service_orders DROP COLUMN refund_note;
