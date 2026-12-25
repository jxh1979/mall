-- 文件版本：V0.01
-- 第 1191 条（BSM:1071「所有冲回都生成一笔反向结算记录，不覆盖原归属、原计算与原结算记录」）：退品按剩下的消费退回的服务费记一条负数分项；小费仍只记正数。
ALTER TABLE bar_payroll_bill_components DROP CONSTRAINT bar_payroll_bill_components_amount_cent_check;
ALTER TABLE bar_payroll_bill_components ADD CONSTRAINT bar_payroll_bill_components_amount_cent_check
    CHECK (amount_cent > 0 OR (amount_cent < 0 AND component_type = 'service_fee'));
