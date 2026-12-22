-- 文件版本：V0.01
-- V945：第十八批 EH 段第 705 条 705-R1～705-R4、第 709 条 709-R1、第 707 条 707-R1（开票清单按付款分次出行；单店门票与指定店直付单列来源）。
-- 依据：BSM:1751「开票金额≤已收−已退−已开」；追-63「待红冲」；BSM:1761「税率、税目、发票对象和红冲流程由系统按有效规则配置」；BSM:749「其份额由
--   跨域组合通票的收款主体（娱乐平台公司）直接与实际提供的餐饮、零售商户结算」；ENUM:201「每个主体 × 每类收入 × 每种税」；规矩 9「收到多少进清单多少」；
--   第 617 条「付多少开多少，余款到账后另出差额行」；追-63「待红冲……对应原月单」。
-- ① 同一来源分次付款分次开票，占额三态内可有多行：撤 uq_sii_source_open、uq_sii_arap_open 两条唯一索引，按来源取数改普通索引；并发重复生成改由来源行
--    （结算单、演出结算行）加锁串行保证，见 SettlementInvoiceService。
-- ② 业态份额行记各原月单的撤销追收额，开票清单据此把净额为负的撤销追收扣在原月单上。
-- ③ 七个来源的开票规则初值（生效日为空＝自始有效）：专属直付六种业态抄各业态现行初值，不带收入流（开票主体一律是该商户收款主体）；代付直付是垫付款，
--    不对外开票。研发阶段无存量（UD-07），不回填。
DROP INDEX IF EXISTS uq_sii_source_open;
DROP INDEX IF EXISTS uq_sii_arap_open;

CREATE INDEX IF NOT EXISTS idx_sii_bill_source
    ON settlement_invoice_items (bill_id, source_key, settlement_item_id) WHERE bill_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_sii_ar_ap_item
    ON settlement_invoice_items (ar_ap_item_id) WHERE ar_ap_item_id IS NOT NULL;

ALTER TABLE settlement_bill_format_shares
    ADD COLUMN recovery_by_original JSONB NOT NULL DEFAULT '{}'::jsonb;

COMMENT ON COLUMN settlement_bill_format_shares.recovery_by_original IS
    '撤销追收按原月结算单拆分：{原月结算单号: {"net": 域间份额之差（分）, "internal": 按内部结算价应直付额之差（分）}}，合计即 recovery_net_cent 与 recovery_internal_settled_cent（BSM:1751；追-63）';

INSERT INTO invoice_subject_rules
    (id, project_id, source_key, income_type, revenue_stream, invoice_item_name, tax_category, evidence_required, invoiceable,
     status, updated_by, updated_at, created_by)
SELECT 'isr_src_' || replace(k.source_key, ':', '_'), r.project_id, k.source_key, r.income_type, NULL, r.invoice_item_name,
       r.tax_category, r.evidence_required, r.invoiceable, 'active', 'system', now(), 'system'
  FROM (VALUES
        ('exclusive_direct_share:bar', 'isr_src_ticket_service_fee'),
        ('exclusive_direct_share:amusement', 'isr_src_pass_format_share_amusement'),
        ('exclusive_direct_share:media', 'isr_src_pass_format_share_media'),
        ('exclusive_direct_share:catering', 'isr_src_pass_format_share_catering'),
        ('exclusive_direct_share:retail', 'isr_src_pass_format_share_retail'),
        ('exclusive_direct_share:other', 'isr_src_ticket_service_fee')
       ) AS k(source_key, from_id)
  JOIN invoice_subject_rules r ON r.id = k.from_id
ON CONFLICT (id) DO NOTHING;

INSERT INTO invoice_subject_rules
    (id, project_id, source_key, income_type, revenue_stream, invoice_item_name, tax_category, evidence_required, invoiceable,
     status, updated_by, updated_at, created_by)
VALUES ('isr_src_pass_domain_direct_settlement', NULL, 'pass_domain_direct_settlement', 'ticket', NULL, '代付垫款（不对外开票）', '代付往来', '', FALSE,
        'active', 'system', now(), 'system')
ON CONFLICT (id) DO NOTHING;
