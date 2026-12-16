-- 文件版本：V0.01
-- V865：第十八批 DT 段第 504 条 504-R1、504-R3（ENUM:32「其余各域份额自收款之日起即为应付给对应域主管公司的款项」；ENUM:195「选“其他”的商户，
--   必须在商户档案里指定一家主管公司并说明理由」；规矩 18「到期归属：「其他」业态按商户档案的主管公司」；18DT 控制席判定 JDT-08「「其他」份额按核销那一刻
--   商户档案的主管公司归属」）：结算单业态份额行「其他」按主管公司各出一行（business_format 仍记 other，主管公司记 beneficiary_entity_id），唯一键由
--   （单, 业态）改为（单, 业态, 受益主体）；追溯行唯一键加 entity_id，两家主管公司的「其他」差额行不相撞。核销事实对「其他」商户在
--   beneficiary_entity_id 记核销那一刻的主管公司（列已有，只改说明）。研发阶段无存量，不回填。可重入。

ALTER TABLE settlement_bill_format_shares DROP CONSTRAINT IF EXISTS pk_sbfs;
CREATE UNIQUE INDEX IF NOT EXISTS uq_sbfs_format_entity ON settlement_bill_format_shares
    (bill_id, business_format, (COALESCE(beneficiary_entity_id, '')));

DROP INDEX IF EXISTS uq_sbrl_line;
CREATE UNIQUE INDEX IF NOT EXISTS uq_sbrl_line ON settlement_bill_retro_lines
    (bill_id, application_id, line_type, kind, COALESCE(merchant_id, ''), COALESCE(business_format, ''), COALESCE(entity_id, ''), sign(amount_cent));

COMMENT ON COLUMN settlement_transactions.beneficiary_entity_id IS
    'beneficiary_type=entity 时的收款主体 business_entities.id(如未核销权益款归娱乐平台公司、游乐通票未核销款归游乐公司);「其他」商户的核销与冲正事实记核销那一刻商户档案的主管公司(504-R1);其余 merchant/project 时为空';
