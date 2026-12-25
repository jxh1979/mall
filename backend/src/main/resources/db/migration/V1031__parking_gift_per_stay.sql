-- 文件版本：V0.01
-- 第 1186 条（BSM:1437「获赠券按次数抵扣，一张抵一次停车」「从车辆入场起免费，最多免费 24 小时，并且最晚免费到赠送时间后满 24 小时」「赠送时间后满 24 小时车辆仍未入场的，这张券作废」）。
-- 研发阶段无存量，不回填。

-- ① 赠券按次抵、不记分钟；兑换、购买的券按时长抵，必须有分钟
ALTER TABLE parking_vouchers
    ALTER COLUMN credit_minutes DROP NOT NULL,
    DROP CONSTRAINT chk_pv_minutes;
ALTER TABLE parking_vouchers
    ADD CONSTRAINT chk_pv_minutes CHECK (CASE WHEN bar_id IS NOT NULL THEN credit_minutes IS NULL
        ELSE credit_minutes IS NOT NULL AND credit_minutes > 0 END);
COMMENT ON COLUMN parking_vouchers.credit_minutes IS '兑换、购买的券发券时锁定的抵扣分钟；开台赠券按次抵，为空';
COMMENT ON COLUMN parking_vouchers.entered_until IS '开台赠券的入场上限：赠送后满 24 小时，也是最晚免费到的时刻';

-- ② 缴费单记赠券免费到几点、赠券抵掉几小时：付款期间券可能被作废、参数可能被改，付成时不能再算
ALTER TABLE parking_payments
    ADD COLUMN free_until TIMESTAMPTZ,
    ADD COLUMN gift_offset_hours INTEGER,
    DROP CONSTRAINT chk_ppay_credit;
ALTER TABLE parking_payments
    ADD CONSTRAINT chk_ppay_credit CHECK (
        (voucher_count = 0 AND credit_minutes = 0 AND num_nonnulls(credit_offset_hours, free_until, gift_offset_hours) = 0)
        OR (voucher_count > 0 AND credit_offset_hours IS NOT NULL AND credit_minutes >= 0 AND (credit_minutes > 0 OR free_until IS NOT NULL)
            AND num_nonnulls(free_until, gift_offset_hours) IN (0, 2) AND COALESCE(gift_offset_hours, 0) BETWEEN 0 AND credit_offset_hours));
COMMENT ON COLUMN parking_payments.credit_minutes IS '所用兑换、购买的停车抵免券合计抵扣分钟，不含开台赠券';
COMMENT ON COLUMN parking_payments.free_until IS '这次停车所用开台赠券的免费截止时刻，没用赠券为空';
COMMENT ON COLUMN parking_payments.gift_offset_hours IS '合计抵掉的计费小时里归开台赠券的部分，没用赠券为空';
