-- 文件版本：V0.01
-- V858：第十八批 DN 段第 694 条 694-R1、694-R2（开票项目、税目与「哪类往来对应哪条开票规则」改由财务经三审加最高确认维护）。
-- 依据：BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置并保留凭证关联」「所有税费规则和税费调整均须经过财务审核、税务审核、法务审核，
--   再由顶层平台公司的老板最终确认后生效」；ENUM:201「税率、税目不属于普通后台配置项」；BSM:1803「平台内部各主体之间的往来需要开具发票，开票的具体规则
--   一律按国家财税相关规定执行」；BSM:521「每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效」。
-- ① invoice_subject_rules 按往来来源、按生效起始日版本化（source_key、effective_from、is_draft、reason、review_id、evidence_attachment_ids、created_by）；
--    现有种子与 Java 里写死的「来源 → 收入类型」按来源抄成初值（生效日为空＝自始有效）、照常生效；旧的按收入类型行停用（isr_marketing、isr_nonstd、
--    isr_rent 没有生成路径用到，不抄）。状态加 withdrawn：审批未完的版本申请人撤回（第十八批 DN 段控制席判定第 5 点，规矩 48）。
-- ② settlement_invoice_items 加来源键 source_key；收入类型、开票项目可空——来源没有开票规则的照样出行、标「开票项目未配置」（BSM:1803）；
--    结算单来源的占额唯一键改按来源键。研发阶段无存量（UD-07），既有清单行不回填来源键。
ALTER TABLE invoice_subject_rules
    ADD COLUMN source_key VARCHAR(48),
    ADD COLUMN effective_from DATE,
    ADD COLUMN is_draft BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN reason VARCHAR(500),
    ADD COLUMN review_id VARCHAR(64),
    ADD COLUMN evidence_attachment_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN created_by VARCHAR(64),
    DROP CONSTRAINT chk_isr_status,
    ADD CONSTRAINT chk_isr_status CHECK (status IN ('active', 'inactive', 'withdrawn'));

-- 旧唯一键按（项目、收入类型）至多一条在用行；按来源抄的初值多个来源共用同一收入类型，先撤旧键再抄。
DROP INDEX IF EXISTS uq_isr_project_income;

INSERT INTO invoice_subject_rules
    (id, project_id, source_key, income_type, revenue_stream, invoice_item_name, tax_category, evidence_required, invoiceable,
     status, updated_by, updated_at, created_by)
SELECT 'isr_src_' || replace(k.source_key, ':', '_'), r.project_id, k.source_key, r.income_type, r.revenue_stream, r.invoice_item_name,
       r.tax_category, r.evidence_required, r.invoiceable, 'active', 'system', now(), 'system'
  FROM (VALUES
        ('ticket_service_fee', 'isr_ticket'),
        ('pass_pool_share', 'isr_spvsvc'),
        ('pass_format_share:amusement', 'isr_game'),
        ('pass_format_share:media', 'isr_show'),
        ('pass_format_share:catering', 'isr_catering'),
        ('pass_format_share:retail', 'isr_retail'),
        ('media_performance_settlement', 'isr_show'),
        ('points_issuance', 'isr_points_issuance'),
        ('single_bar_service_fee', 'isr_ticket'),
        ('single_bar_service_fee_retro', 'isr_ticket'),
        ('inventory_transfer', 'isr_goods'),
        ('inventory_lending', 'isr_goods'),
        ('dispatch_commission_transfer', 'isr_staff_remuneration'),
        ('bar_payroll_transfer', 'isr_staff_remuneration'),
        ('parking_credit_cost', 'isr_parking'),
        ('pass_drink_settlement', 'isr_spvsvc'),
        ('compensation_fulfillment', 'isr_spvsvc'),
        ('general_card_consume:bar', 'isr_catering'),
        ('general_card_consume:amusement', 'isr_game'),
        ('general_card_consume:performance', 'isr_show'),
        ('general_card_consume:other', 'isr_ticket')
       ) AS k(source_key, from_id)
  JOIN invoice_subject_rules r ON r.id = k.from_id
ON CONFLICT (id) DO NOTHING;

UPDATE invoice_subject_rules SET status = 'inactive', updated_by = 'system', updated_at = now()
 WHERE source_key IS NULL AND status = 'active';

-- 同（项目、来源、生效起始日）至多一条在用版本（草案或已生效；驳回置 inactive、撤回置 withdrawn 后释放），写法同 V658 uq_dtrv_effective。
CREATE UNIQUE INDEX IF NOT EXISTS uq_isr_source_version
    ON invoice_subject_rules (COALESCE(project_id, '__DEFAULT__'), source_key, COALESCE(effective_from, DATE '1900-01-01'))
 WHERE status = 'active' AND source_key IS NOT NULL;

COMMENT ON TABLE invoice_subject_rules IS
    '开票规则：按往来来源（source_key）、按生效起始日版本化的发票项目名称、税目口径、凭证要件、是否对外开票与收入类型；新版本由财务提交，'
    '经 finance.tax_rule.adjust 财务、税务、法务三审加最高确认后自生效起始日起用（第十八批 DN 段第 694 条）；主体解析复用 revenue_stream_attribution，'
    '税率按规则行收入类型取 settlement_tax_configs';
COMMENT ON COLUMN invoice_subject_rules.source_key IS
    '往来来源键（如 parking_credit_cost、pass_format_share:catering、general_card_consume:bar）；为空的是 V858 前按收入类型的旧行，已停用';

ALTER TABLE settlement_invoice_items
    ADD COLUMN source_key VARCHAR(48),
    ALTER COLUMN income_type DROP NOT NULL,
    ALTER COLUMN invoice_item_name DROP NOT NULL;

DROP INDEX IF EXISTS uq_sii_source_open;
-- 「开票金额 ≤ 已收 − 已退 − 已开」的 DB 侧兜底：同一结算单来源（结算单 × 来源键 × 分账行）在占额三态下至多一条。
CREATE UNIQUE INDEX IF NOT EXISTS uq_sii_source_open
    ON settlement_invoice_items (bill_id, source_key, COALESCE(settlement_item_id, '__BILL__'))
 WHERE status IN ('pending', 'issuing', 'issued') AND bill_id IS NOT NULL AND source_key IS NOT NULL;

COMMENT ON COLUMN settlement_invoice_items.source_key IS
    '往来来源键：生成时按它取该行所属月末生效的开票规则（invoice_subject_rules.source_key）';
COMMENT ON COLUMN settlement_invoice_items.invoice_item_name IS
    '发票项目名称快照；为空即该来源没有开票规则、标「开票项目未配置」（此时收入类型、税目、凭证为空，税率、税额、文建费为 0）';
