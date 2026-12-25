-- 文件版本：V0.01
-- V1048（第十八批 GR 段第 885 条）：酒吧消费的积分、成长值按每一笔是谁付的分。
-- 依据：BSM:822「卡座消费的积分和成长值只归实际付款人」「POS、现金等其他付款方式，由收银在收款时现场录入会员号累计」；
--   BSM:1060「同一张账单允许多笔、多种支付方式分笔收款」；BSM:1070 反结「现金、POS 等收款记录作废、按更正后的账单重新收款」；
--   BSM:1065「留款实际抵用商品并完成履约的部分，按既有商户消费规则计算积分和成长值」。研发阶段没有存量，不搬数据；试跑库里旧的按账单记的行不校验、不再使用。

-- ① 付款会员记在每一笔收款流水上（原来一张账单只记一个）。
ALTER TABLE merchant_consumption_members
    DROP CONSTRAINT merchant_consumption_members_source_type_check,
    ADD CONSTRAINT merchant_consumption_members_source_type_check CHECK (source_type IN ('bar_settlement', 'service_order')) NOT VALID;

-- ② 一张单据每个付款会员一条；全额冲回过的不挡同一个人反结重付后再得一条。
ALTER TABLE merchant_consumption_rewards DROP CONSTRAINT merchant_consumption_rewards_source_type_source_id_key;
CREATE UNIQUE INDEX uq_merchant_rewards_source_customer ON merchant_consumption_rewards (source_type, source_id, customer_id)
    WHERE refunded_amount_cent < effective_amount_cent;

-- ③ 按留款来源账单找抵用过它的账单。
CREATE INDEX idx_bar_bill_adjustments_retained_source ON bar_bill_adjustments USING gin ((snapshot_json -> 'retained_source_bill_ids'))
    WHERE adjustment_type = 'min_spend_retained_applied';
