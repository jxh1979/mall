-- 文件版本：V0.01
-- V1037：第 1184 条，柜台充值录错手机号更正（BSM:833「由原办理人的直接上级凭原收款凭据发起，经再上一级批准、财务复核后，把该笔充值的本金与赠送金改到
-- 正确的充值人名下，不退钱，并全程留痕」）。与撤销共用申请表（V855）：同一笔只有一个待审批、只能撤销或更正一次的两个唯一索引一并管到更正；正确充值人有值
-- 的是更正、为空的是撤销，更正必须带原收款凭据。不回填、不加授权。

ALTER TABLE stored_value_counter_topup_reversal_requests ADD COLUMN correct_customer_id VARCHAR(64) REFERENCES customers (id);
ALTER TABLE stored_value_counter_topup_reversal_requests ADD COLUMN evidence_attachment_ids JSONB NOT NULL DEFAULT '[]';
ALTER TABLE stored_value_counter_topup_reversal_requests ADD CONSTRAINT chk_svctr_correction_evidence
    CHECK (correct_customer_id IS NULL OR jsonb_array_length(evidence_attachment_ids) > 0);
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.correct_customer_id IS '正确的充值人（录错手机号更正）；撤销为空';
COMMENT ON COLUMN stored_value_counter_topup_reversal_requests.evidence_attachment_ids IS '更正所附原收款凭据的附件编号清单；撤销为空清单';
