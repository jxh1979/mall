-- 文件版本：V0.01
-- 第 886 条：拆旧的消费抵免（BSM:1437「不按当天消费金额判断」）。研发阶段无存量，不搬数据。

-- ① 停车缴费单：用了哪几张券、每张什么价都记在券上，缴费单只记合计
ALTER TABLE parking_payments
    DROP CONSTRAINT chk_ppay_amount, DROP CONSTRAINT chk_ppay_credit, DROP CONSTRAINT chk_ppay_status,
    DROP COLUMN credit_id, DROP COLUMN credit_hour_price_cent, DROP COLUMN credit_price_entry_id,
    ADD COLUMN voucher_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN credit_minutes INTEGER NOT NULL DEFAULT 0;
-- refunding＝钱付成了但没有用于本次停车，已登记按原付款方式退回，不算本次停车已缴
ALTER TABLE parking_payments
    ADD CONSTRAINT chk_ppay_status CHECK (status IN ('pending', 'paid', 'refunding')),
    ADD CONSTRAINT chk_ppay_amount CHECK (amount_cent > 0 OR (amount_cent = 0 AND voucher_count >= 1)),
    ADD CONSTRAINT chk_ppay_credit CHECK ((voucher_count = 0 AND credit_minutes = 0 AND credit_offset_hours IS NULL)
        OR (voucher_count > 0 AND credit_minutes > 0 AND credit_offset_hours IS NOT NULL AND credit_offset_hours >= 0));
COMMENT ON COLUMN parking_payments.voucher_count IS '这次停车合计用几张停车抵免券';
COMMENT ON COLUMN parking_payments.credit_minutes IS '所用停车抵免券合计抵扣分钟';
COMMENT ON COLUMN parking_payments.credit_offset_hours IS '所用停车抵免券合计抵掉的计费小时';

-- ② 旧抵免三张表
DROP TABLE parking_credit_cost_allocations;
DROP TABLE parking_credit_components;
DROP TABLE parking_credits;

-- ③ 停车参数去掉消费门槛
ALTER TABLE parking_policies
    DROP CONSTRAINT chk_pp_threshold,
    DROP COLUMN credit_threshold_cent, DROP COLUMN credit_threshold_cent_min, DROP COLUMN credit_threshold_cent_max;

-- ④ 同店当月换公司要按承担主体各记一行（规矩 90），后补齐主体或内部价的券还会给同一主体再记一行
ALTER TABLE parking_credit_cost_months DROP CONSTRAINT uq_parking_credit_cost_months;
COMMENT ON TABLE parking_credit_cost_months IS '获赠停车抵免券的月度成本，同店当月换公司的按承担主体各一行';
