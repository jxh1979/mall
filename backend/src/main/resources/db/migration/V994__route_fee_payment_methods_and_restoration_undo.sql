-- 文件版本：V0.01
-- 第十八批 FY 段 511-R10：锁账收付款补录的收付方式由线下四种放宽到登记收款的八种（PaymentChannelPolicy.requireReceiptChannel 同一闭集），
-- 微信、支付宝、银联、聚合支付照实登记才算得出通路费（BSM:749）。
-- 511-R12：消费退款撤回照原恢复行各写一条取反的恢复行（ENUM:86「原消费、退款恢复及调整记录分别保留」），本金可为负。
ALTER TABLE ar_ap_adjustments DROP CONSTRAINT chk_ar_ap_adj_payment;
ALTER TABLE ar_ap_adjustments ADD CONSTRAINT chk_ar_ap_adj_payment CHECK (
  (kind = 'amount' AND payment_method IS NULL)
  OR (kind = 'payment' AND adjustment_amount_cent > 0
      AND payment_method IN ('cash','bank_transfer','pos','other','wechat','alipay','unionpay','aggregate_pay'))
  OR (kind = 'refund' AND adjustment_amount_cent > 0 AND payment_method IS NOT NULL));

ALTER TABLE stored_value_consume_restorations DROP CONSTRAINT chk_svcr_principal;
ALTER TABLE stored_value_consume_restorations ADD CONSTRAINT chk_svcr_principal CHECK (principal_cent <> 0);
