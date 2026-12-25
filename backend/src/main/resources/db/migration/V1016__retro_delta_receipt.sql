-- 文件版本：V0.01
-- V1016（第十八批 GF 段第 1113 条 1113-R2）：手续费费率追溯延伸到门票以外的收款，差额逐笔记在追溯差额表，目标类型加 receipt（门票以外的一笔第三方支付收款）。
-- 依据：BSM:521「追溯的范围与影响金额逐笔留痕」；BSM:749「退款时，退掉部分的通路费一并冲回」——执行以后再退款要按执行时的净额按比例冲回，receipt 行因此必填 base_cent。
-- 原有各行都满足新约束，不回填、不动数据。

ALTER TABLE ticket_retro_deltas DROP CONSTRAINT IF EXISTS chk_trd_target_type;
ALTER TABLE ticket_retro_deltas ADD CONSTRAINT chk_trd_target_type
    CHECK (target_type IN ('payment', 'pool_snapshot', 'settlement_fact', 'ticket', 'receipt'));
ALTER TABLE ticket_retro_deltas DROP CONSTRAINT IF EXISTS chk_trd_base;
ALTER TABLE ticket_retro_deltas ADD CONSTRAINT chk_trd_base
    CHECK (((target_type IN ('ticket', 'receipt')) = (base_cent IS NOT NULL)) AND (base_cent IS NULL OR base_cent > 0));
COMMENT ON COLUMN ticket_retro_deltas.base_cent IS '只 ticket、receipt 行有：ticket 是该票本轮执行时还没落账的非池未退金额，以后落账的事实按比例摊这行差额；receipt 是该笔收款本轮执行时扣掉已退的净额，以后退款按比例冲回这行差额';
