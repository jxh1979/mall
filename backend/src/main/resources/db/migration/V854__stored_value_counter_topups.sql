-- 文件版本：V0.01
-- V854：第十八批 CT 段第 424 条 424-R3（发卡商户柜台开卡充值）。
-- 依据：BSM:833（第十八批裁决 79 新句）「商户级卡的发行、充值、余额与退款完全由发卡商户自行办理，不经平台」「商户卡仍由发卡商户直接收款和退款」
-- 「充值必须支付成功才入账、不凭空加余额」；BSM:1066、ENUM:107「现金（记收款人）、POS（记流水号+收款人）」；BSM:868「每笔充值（……支付通路）」。
-- 柜台充值不建财务支付意向（钱在发卡商户处，不进平台核算），每笔柜台充值流水在此记收款方式、POS 流水号与收款人。研发阶段无存量（UD-07），不回填。

CREATE TABLE IF NOT EXISTS stored_value_counter_topups (
    txn_id VARCHAR(64) PRIMARY KEY REFERENCES customer_stored_value_transactions (id),
    merchant_id VARCHAR(64) NOT NULL,
    payment_method VARCHAR(16) NOT NULL CHECK (payment_method IN ('cash', 'pos')),
    pos_transaction_no VARCHAR(128),
    cashier_staff_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT chk_svct_pos_transaction_no CHECK (payment_method <> 'pos' OR pos_transaction_no IS NOT NULL)
);
COMMENT ON TABLE stored_value_counter_topups IS '发卡商户柜台开卡充值的收款登记（一笔柜台充值流水一行）';
COMMENT ON COLUMN stored_value_counter_topups.merchant_id IS '发卡商户（办理柜台充值的本商户）';
COMMENT ON COLUMN stored_value_counter_topups.payment_method IS '收款方式：cash 现金、pos POS 刷卡';
COMMENT ON COLUMN stored_value_counter_topups.pos_transaction_no IS 'POS 流水号（POS 收款必填，现金为空）';
COMMENT ON COLUMN stored_value_counter_topups.cashier_staff_id IS '收款人：办理该笔充值的那一次登录会话的操作人';
