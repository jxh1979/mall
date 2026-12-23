-- 文件版本：V0.01
-- 527（ENUM:81「发券时扣积分、锁定项目、价格、方案和成本承担版本」）：积分兑换券发券时锁定出钱公司与当时生效的全国积分参数。
ALTER TABLE voucher_instances
    ADD COLUMN settlement_payer_entity_id varchar(64),
    ADD COLUMN settlement_payer_config_id varchar(128);
COMMENT ON COLUMN voucher_instances.settlement_payer_entity_id IS '发券时锁定的出钱公司（全国积分结算中心）；空＝营销赠发、不按内部结算价结，或发券时没有生效的全国积分参数';
COMMENT ON COLUMN voucher_instances.settlement_payer_config_id IS '发券时生效的全国积分参数（ticket_reward_config_versions.id，不建外键），即成本承担版本';

-- 531（BSM:1757「费用承担方必须锁定到具体法律主体」；BSM:1070 券面规则含出资方）：营销赠券由哪家公司出钱，随券定义固化。
ALTER TABLE voucher_definitions
    ADD COLUMN funding_entity_id varchar(64) REFERENCES business_entities (id);
COMMENT ON COLUMN voucher_definitions.funding_entity_id IS '营销赠发由哪家公司出钱；空＝只用于积分兑换，或不按内部结算价结';
COMMENT ON COLUMN voucher_redemption_records.payer_entity_id IS '出这笔钱的公司：积分兑换券＝发券时锁定的全国积分结算中心；营销赠券＝券定义的出资公司';
