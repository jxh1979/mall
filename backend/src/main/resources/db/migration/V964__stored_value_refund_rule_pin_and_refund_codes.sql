-- 文件版本：V0.01
-- V964：第十八批 EC 段第 467 条、第 637 条。
-- 1) 467-R1、467-R2（ENUM:86「每笔充值固化当时的收款主体、发行主体、各通路的通道费率和退款规则版本。」；BSM:521「每一笔单据在生成时就把所用配置
--    版本固化在单上」；裁决 87「规则管新账，旧账逐笔改」）：发卡商户退款规则带版本号；商户卡每笔充值也写批次，记下当时的规则版本、可否退与比例。
-- 2) 637-R1（2026-12-01 看-25 落实句「办退卡须客人短信验证码或动态码确认。」；BSM:585「凡是出示出来给人验证的二维码……都不是一张固定的图」）：
--    客人出示的动态退卡码，只存 SHA-256，一卡一枚有效码。
-- 研发阶段无存量（UD-07），不回填。

ALTER TABLE stored_value_merchant_refund_rules ADD COLUMN IF NOT EXISTS refund_rule_version INTEGER NOT NULL DEFAULT 1;
COMMENT ON COLUMN stored_value_merchant_refund_rules.refund_rule_version IS '退款规则版本号：可否退或比例改动时加 1，只改发卡开关、扣款顺序时不变';

ALTER TABLE stored_value_topup_batches ADD COLUMN IF NOT EXISTS refund_rule_version INTEGER;
ALTER TABLE stored_value_topup_batches ADD COLUMN IF NOT EXISTS refund_allowed BOOLEAN;
ALTER TABLE stored_value_topup_batches ADD COLUMN IF NOT EXISTS refund_ratio_bps INTEGER
    CONSTRAINT chk_svtb_refund_ratio CHECK (refund_ratio_bps BETWEEN 0 AND 10000);
COMMENT ON TABLE stored_value_topup_batches IS '储值卡充值批次（通用卡与商户卡）：剩余本金、支付通路、支付成功时固化的通路费率（ENUM「储值卡类型与收款主体」）；商户卡另记充值当时的退款规则';
COMMENT ON COLUMN stored_value_topup_batches.refund_rule_version IS '退款规则版本号，商户卡充值入账时抄自发卡商户退款规则（没设过规则为 0）；通用卡为空';
COMMENT ON COLUMN stored_value_topup_batches.refund_allowed IS '可否退，商户卡充值入账时抄自发卡商户退款规则（没设过规则为可退）；通用卡为空';
COMMENT ON COLUMN stored_value_topup_batches.refund_ratio_bps IS '退还比例（万分比），商户卡充值入账时抄自发卡商户退款规则（没设过规则为 10000）；通用卡为空';

CREATE TABLE IF NOT EXISTS stored_value_refund_codes (
    id VARCHAR(64) PRIMARY KEY,
    account_id VARCHAR(64) NOT NULL REFERENCES customer_stored_value_accounts (id),
    customer_id VARCHAR(64) NOT NULL,
    code_hash VARCHAR(128) NOT NULL,
    issued_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    refresh_interval_seconds INTEGER NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('active', 'consumed', 'revoked')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    consumed_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_svrc_active ON stored_value_refund_codes (account_id) WHERE status = 'active';

COMMENT ON TABLE stored_value_refund_codes IS '客人出示的动态退卡码：办储值卡退卡时由客人本人确认用，明文只在取码响应里，库里只存摘要';
COMMENT ON COLUMN stored_value_refund_codes.id IS '退卡码记录编号';
COMMENT ON COLUMN stored_value_refund_codes.account_id IS '要退的储值卡账户';
COMMENT ON COLUMN stored_value_refund_codes.customer_id IS '持卡客人（取码人）';
COMMENT ON COLUMN stored_value_refund_codes.code_hash IS '退卡码的 SHA-256 摘要，不存明文';
COMMENT ON COLUMN stored_value_refund_codes.issued_at IS '取码时间';
COMMENT ON COLUMN stored_value_refund_codes.expires_at IS '失效时间：取码时间加全场统一刷新间隔';
COMMENT ON COLUMN stored_value_refund_codes.refresh_interval_seconds IS '取码时的全场统一刷新间隔（秒）';
COMMENT ON COLUMN stored_value_refund_codes.status IS 'active 有效、consumed 已用于退卡、revoked 被新码作废';
COMMENT ON COLUMN stored_value_refund_codes.created_at IS '写入时间';
COMMENT ON COLUMN stored_value_refund_codes.consumed_at IS '用于退卡的时间';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON stored_value_refund_codes TO complex_app';
    END IF;
END $$;
