-- 文件版本：V0.01
-- 第 1101 条：下单支付时限做成后台参数（ENUM:40「支付时限为业务参数，全平台统一可配，出厂默认 5 分钟，上下限出厂为 1 至 30 分钟」）。
-- 与二维码刷新间隔同是全平台一行（id＝default），放在同一张表。

ALTER TABLE ticket_qr_refresh_config
    ADD COLUMN payment_limit_minutes     INTEGER NOT NULL DEFAULT 5,
    ADD COLUMN payment_limit_min_minutes INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN payment_limit_max_minutes INTEGER NOT NULL DEFAULT 30,
    ADD CONSTRAINT chk_ticket_payment_limit CHECK (
        payment_limit_min_minutes >= 1
        AND payment_limit_min_minutes <= payment_limit_minutes
        AND payment_limit_minutes <= payment_limit_max_minutes);

COMMENT ON TABLE ticket_qr_refresh_config IS '全平台票务参数（一行）';
COMMENT ON COLUMN ticket_qr_refresh_config.payment_limit_minutes IS '门票下单支付时限，分钟；超过没付款的订单由系统自动关闭并放回库存';
COMMENT ON COLUMN ticket_qr_refresh_config.payment_limit_min_minutes IS '下单支付时限下限，分钟';
COMMENT ON COLUMN ticket_qr_refresh_config.payment_limit_max_minutes IS '下单支付时限上限，分钟';
