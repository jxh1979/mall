-- 文件版本：V0.01
-- 第 886 条：停车抵免券（BSM:1437「停车费只能用停车抵免券抵扣，不按当天消费金额判断」；规矩 87、100）。
-- 本迁移只加新结构，旧的消费抵免在 V998 拆。

-- ① 停车抵免券走统一券台账：券种、核销方式、来源各加取值
ALTER TABLE voucher_definitions DROP CONSTRAINT chk_vd_kind;
ALTER TABLE voucher_definitions ADD CONSTRAINT chk_vd_kind
    CHECK (voucher_kind IN ('merchant_discount', 'in_store_goods', 'external_partner', 'parking'));
ALTER TABLE voucher_definitions DROP CONSTRAINT chk_vd_method;
ALTER TABLE voucher_definitions ADD CONSTRAINT chk_vd_method
    CHECK (redeem_method IN ('in_store_staff', 'onsite_code', 'external_reflow', 'parking_payment'));
ALTER TABLE voucher_instances DROP CONSTRAINT chk_vi_source;
ALTER TABLE voucher_instances ADD CONSTRAINT chk_vi_source
    CHECK (source_type IN ('points_redemption', 'marketing_grant', 'parking_open_gift', 'purchase'));

-- ② 停车抵免券附表，与券实例一对一
CREATE TABLE parking_vouchers (
    voucher_instance_id VARCHAR(64) PRIMARY KEY REFERENCES voucher_instances(id),
    project_id VARCHAR(64) NOT NULL REFERENCES projects(id),
    customer_id VARCHAR(64) NOT NULL REFERENCES customers(id),
    credit_minutes INTEGER NOT NULL,
    -- 只有开台赠券填：哪家酒吧、哪张订台、哪个营业日，以及能抵哪段时间入场的车
    bar_id VARCHAR(64),
    reservation_id VARCHAR(64),
    business_date DATE,
    entered_from TIMESTAMPTZ,
    entered_until TIMESTAMPTZ,
    bearer_entity_id VARCHAR(64),
    hour_price_cent BIGINT,
    price_entry_id VARCHAR(80),
    settlement_cent BIGINT,
    cost_month DATE,
    receiver_entity_id VARCHAR(64),
    pending_payment_id VARCHAR(64),
    used_session_id VARCHAR(64) REFERENCES parking_sessions(id),
    used_at TIMESTAMPTZ,
    offset_hours INTEGER,
    settled_at TIMESTAMPTZ,
    settlement_ref VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_pv_minutes CHECK (credit_minutes > 0),
    CONSTRAINT chk_pv_gift CHECK (num_nonnulls(bar_id, reservation_id, business_date, entered_from, entered_until) IN (0, 5)),
    CONSTRAINT chk_pv_used CHECK (num_nonnulls(used_session_id, used_at, offset_hours) IN (0, 3)),
    CONSTRAINT chk_pv_amounts CHECK (offset_hours >= 0 AND hour_price_cent >= 0 AND settlement_cent >= 0)
);
CREATE UNIQUE INDEX uq_parking_vouchers_gift_day ON parking_vouchers (customer_id, bar_id, business_date) WHERE bar_id IS NOT NULL;
CREATE UNIQUE INDEX uq_parking_vouchers_reservation ON parking_vouchers (reservation_id) WHERE reservation_id IS NOT NULL;
CREATE INDEX idx_parking_vouchers_pending ON parking_vouchers (pending_payment_id);
CREATE INDEX idx_parking_vouchers_session ON parking_vouchers (used_session_id);
COMMENT ON TABLE parking_vouchers IS '停车抵免券附表：发券时锁定的抵扣分钟、赠券归哪家酒吧哪个场次、用在哪次停车、实际抵掉几小时与结算';
COMMENT ON COLUMN parking_vouchers.pending_payment_id IS '占着这张券的待付停车缴费单，几张券可以指向同一张';
COMMENT ON COLUMN parking_vouchers.offset_hours IS '这张券实际抵掉的计费小时，每日封顶时可能为 0';
COMMENT ON COLUMN parking_vouchers.settlement_ref IS '赠券记月表编号，兑换券记应付编号；出钱与收款是同一主体的只记已结算时刻';

-- ③ 购买单；退款现状由财务退款单查，不另存
CREATE TABLE parking_voucher_orders (
    id VARCHAR(64) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL REFERENCES projects(id),
    customer_id VARCHAR(64) NOT NULL REFERENCES customers(id),
    amount_cent BIGINT NOT NULL,
    credit_minutes INTEGER NOT NULL,
    payment_intent_id VARCHAR(80) NOT NULL UNIQUE,
    receiver_entity_id VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    paid_at TIMESTAMPTZ,
    voucher_instance_id VARCHAR(64) REFERENCES voucher_instances(id),
    idempotency_key VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_pvo_amount CHECK (amount_cent > 0 AND credit_minutes > 0),
    CONSTRAINT chk_pvo_status CHECK (status IN ('pending', 'paid')),
    CONSTRAINT chk_pvo_paid CHECK (num_nonnulls(paid_at, voucher_instance_id) = CASE WHEN status = 'paid' THEN 2 ELSE 0 END)
);
CREATE INDEX idx_parking_voucher_orders_customer ON parking_voucher_orders (customer_id, project_id);
COMMENT ON TABLE parking_voucher_orders IS '停车抵免券购买单：一单一张，售价与抵扣分钟按下单时锁定';

-- ④ 停车参数：兑换所需积分、购买售价；空＝还没填，停车业务按未配置处理
ALTER TABLE parking_policies
    ADD COLUMN voucher_points_cost BIGINT, ADD COLUMN voucher_points_cost_min BIGINT, ADD COLUMN voucher_points_cost_max BIGINT,
    ADD COLUMN voucher_price_cent BIGINT, ADD COLUMN voucher_price_cent_min BIGINT, ADD COLUMN voucher_price_cent_max BIGINT,
    ADD CONSTRAINT chk_pp_voucher_points CHECK (num_nulls(voucher_points_cost, voucher_points_cost_min, voucher_points_cost_max) = 3
        OR (num_nulls(voucher_points_cost, voucher_points_cost_min, voucher_points_cost_max) = 0
            AND 1 <= voucher_points_cost_min AND voucher_points_cost_min <= voucher_points_cost AND voucher_points_cost <= voucher_points_cost_max)),
    ADD CONSTRAINT chk_pp_voucher_price CHECK (num_nulls(voucher_price_cent, voucher_price_cent_min, voucher_price_cent_max) = 3
        OR (num_nulls(voucher_price_cent, voucher_price_cent_min, voucher_price_cent_max) = 0
            AND 1 <= voucher_price_cent_min AND voucher_price_cent_min <= voucher_price_cent AND voucher_price_cent <= voucher_price_cent_max));
COMMENT ON COLUMN parking_policies.voucher_points_cost IS '兑换一张停车抵免券所需积分';
COMMENT ON COLUMN parking_policies.voucher_price_cent IS '停车抵免券售价，分';
COMMENT ON COLUMN parking_policies.credit_minutes IS '每张停车抵免券抵扣的时长，分钟';
COMMENT ON COLUMN parking_policies.credit_minutes_min IS '每张停车抵免券抵扣时长的下限，分钟';
COMMENT ON COLUMN parking_policies.credit_minutes_max IS '每张停车抵免券抵扣时长的上限，分钟';

-- ⑤ 虚拟券没有货品：兑换目录项与兑换记录的货品、库位、数量要么全填要么全空
ALTER TABLE customer_redemption_catalog_items
    ALTER COLUMN inventory_item_id DROP NOT NULL, ALTER COLUMN stock_location_id DROP NOT NULL, ALTER COLUMN stock_quantity DROP NOT NULL,
    ADD CONSTRAINT chk_crci_goods CHECK (num_nonnulls(inventory_item_id, stock_location_id, stock_quantity) IN (0, 3));
ALTER TABLE customer_points_redemptions
    ALTER COLUMN inventory_item_id DROP NOT NULL, ALTER COLUMN stock_location_id DROP NOT NULL, ALTER COLUMN stock_quantity DROP NOT NULL,
    ADD CONSTRAINT chk_cpr_goods CHECK (num_nonnulls(inventory_item_id, stock_location_id, stock_quantity) IN (0, 3));

-- ⑥ 停车费退款：退券、没用于本次停车的付款退回共用一个来源；付款确认的支付类型同步加一项
ALTER TABLE finance_refunds DROP CONSTRAINT chk_finance_refund_source;
ALTER TABLE finance_refunds ADD CONSTRAINT chk_finance_refund_source CHECK (
 source_type IN ('ar_ap_payment','stored_value_account','ticket_payment_rejection','channel_ticket_rejection','dealer_order_refund',
                 'bar_deposit_rejection','bar_scan_order_rejection','parking_refund')
);
ALTER TABLE payment_confirmations DROP CONSTRAINT chk_payment_confirmations_payment_type;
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
    'finance_refund_bar_scan_order_rejection', 'finance_refund_parking_refund', 'ticket_refund', 'saved_bottle_compensation'));
ALTER TABLE payment_confirmation_flows DROP CONSTRAINT chk_payment_confirmation_flows_payment_type;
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
    'finance_refund_bar_scan_order_rejection', 'finance_refund_parking_refund', 'ticket_refund', 'saved_bottle_compensation'));

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON parking_vouchers, parking_voucher_orders TO complex_app';
    END IF;
END $$;
