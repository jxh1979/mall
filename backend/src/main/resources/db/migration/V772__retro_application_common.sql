-- 文件版本：V0.01
-- V772（第十八批 DH 段第 395 条共用框架 E1-R1）：追溯适用申请前向改造，加各家汇总、事件、对方结清、日结关联、追溯台账登记、票务差额、结算单追溯行各表；
--   五张配置表加启用时刻；应收应付台账加款项中文名。研发阶段无存量（UD-07），不回填。
-- 依据：追-2、追-10、追-11、追-17、追-27、追-32、追-34、追-35、追-36、追-38、追-45、追-64、追-94、已-11、已-13、已-14②③；
--   2026-12-02 E1-Q1（按登记金额等比例分）、E1-Q2（最高权限「不执行了」）、RF-Q1/E1C-Q1（对方已按此费率结过，登记 0 元）。

-- ① 申请
ALTER TABLE settlement_config_retro_applications ALTER COLUMN config_id TYPE VARCHAR(80);
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS all_projects BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS project_ids TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS retro_before TIMESTAMPTZ;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS reason_category VARCHAR(24);
UPDATE settlement_config_retro_applications SET reason_category = 'late_contract' WHERE reason_category IS NULL;
ALTER TABLE settlement_config_retro_applications ALTER COLUMN reason_category SET NOT NULL;
ALTER TABLE settlement_config_retro_applications ADD CONSTRAINT chk_scra_reason_category
    CHECK (reason_category IN ('late_contract', 'entry_error', 'missing_config'));
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS evidence_attachment_ids TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE settlement_config_retro_applications RENAME COLUMN impact_total_cent TO submitted_impact_cent;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS submitted_item_count INT NOT NULL DEFAULT 0;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS submitted_unaffected_count INT NOT NULL DEFAULT 0;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS executed_impact_cent BIGINT;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS executed_item_count INT;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS executed_unaffected_count INT;
UPDATE settlement_config_retro_applications SET executed_impact_cent = submitted_impact_cent WHERE status = 'executed';
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS version_label VARCHAR(255) NOT NULL DEFAULT '';
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS fee_label VARCHAR(64) NOT NULL DEFAULT '';
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS remainder_closed_at TIMESTAMPTZ;
ALTER TABLE settlement_config_retro_applications ADD COLUMN IF NOT EXISTS remainder_closed_by VARCHAR(64);
-- 旧 CHECK 不含 returned：先删约束、再改值、最后加新约束（留有驳回行的共享测试库上先改后删会失败）。
ALTER TABLE settlement_config_retro_applications DROP CONSTRAINT IF EXISTS chk_scra_status;
UPDATE settlement_config_retro_applications SET status = 'returned' WHERE status = 'rejected';
UPDATE settlement_config_retro_applications SET status = 'pending_review' WHERE status = 'approved';
ALTER TABLE settlement_config_retro_applications ADD CONSTRAINT chk_scra_status
    CHECK (status IN ('pending_execute', 'pending_review', 'approved', 'returned', 'withdrawn', 'executed', 'abandoned'));
CREATE INDEX IF NOT EXISTS idx_scra_status ON settlement_config_retro_applications (status);
CREATE INDEX IF NOT EXISTS idx_scra_executed_at ON settlement_config_retro_applications (executed_at);
COMMENT ON COLUMN settlement_config_retro_applications.retro_to IS '追溯截止日期，申请时填，最晚为生效起始日期当天（当天只收启用那一刻之前的单；追-34）';
COMMENT ON COLUMN settlement_config_retro_applications.retro_from IS '追溯起始日期（按营业日；不设最早期限，已-14①）';
COMMENT ON COLUMN settlement_config_retro_applications.all_projects IS '版本本身是全平台默认（追-35）';
COMMENT ON COLUMN settlement_config_retro_applications.project_ids IS '涉及综合体：全平台版本为申请时勾选的那几个，其余为版本自带的那一个（追-35）';
COMMENT ON COLUMN settlement_config_retro_applications.retro_before IS '该版本启用那一刻；单据时刻须早于它，空＝不另限（追-34）';
COMMENT ON COLUMN settlement_config_retro_applications.reason_category IS '原因分类：late_contract 合同晚签、entry_error 录错、missing_config 漏配（追-10）';
COMMENT ON COLUMN settlement_config_retro_applications.evidence_attachment_ids IS '合同或凭证附件（必传由服务层拦；已-14③、追-9）';
COMMENT ON COLUMN settlement_config_retro_applications.submitted_impact_cent IS '提交（改交）时逐笔影响合计（正＝少补，负＝多退；已-13）';
COMMENT ON COLUMN settlement_config_retro_applications.executed_impact_cent IS '执行时逐笔影响合计（已-13、追-5）';
COMMENT ON COLUMN settlement_config_retro_applications.version_label IS '申请当时的版本中文说明（定格；追-12）';
COMMENT ON COLUMN settlement_config_retro_applications.fee_label IS '申请当时的费种中文名（定格；追-66）';
COMMENT ON COLUMN settlement_config_retro_applications.remainder_closed_at IS '还差对方补来的部分由最高权限点「不执行了」关闭的时刻（2026-12-02 E1-Q2 类比）';
COMMENT ON COLUMN settlement_config_retro_applications.status IS 'pending_execute 已算好待最高权限执行；pending_review 待最高权限审批；approved 已批准等登记对方结清；returned 已退回；withdrawn 已撤回；executed 已执行；abandoned 已作废（已-12、追-7、追-94、2026-12-02 E1-Q2）';

-- ② 逐笔明细：提交时与执行时两份并存（已-13）；影响为 0 的也存（追-11、追-38）
ALTER TABLE settlement_config_retro_items ALTER COLUMN original_config_id TYPE VARCHAR(80);
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS phase VARCHAR(12);
UPDATE settlement_config_retro_items i SET phase = CASE WHEN a.status = 'executed' THEN 'executed' ELSE 'submitted' END
  FROM settlement_config_retro_applications a WHERE a.id = i.application_id AND i.phase IS NULL;
ALTER TABLE settlement_config_retro_items ALTER COLUMN phase SET NOT NULL;
ALTER TABLE settlement_config_retro_items ADD CONSTRAINT chk_scri_phase CHECK (phase IN ('submitted', 'executed'));
ALTER TABLE settlement_config_retro_items DROP CONSTRAINT IF EXISTS settlement_config_retro_items_pkey;
ALTER TABLE settlement_config_retro_items ADD PRIMARY KEY (application_id, phase, document_type, document_id);
DROP INDEX IF EXISTS idx_scri_document;
CREATE INDEX IF NOT EXISTS idx_scri_document ON settlement_config_retro_items (document_type, document_id, phase);
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS reversal_ref VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_scri_adjustment_ref ON settlement_config_retro_items (adjustment_ref) WHERE adjustment_ref IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_scri_reversal_ref ON settlement_config_retro_items (reversal_ref) WHERE reversal_ref IS NOT NULL;
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS document_label VARCHAR(255) NOT NULL DEFAULT '';
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS project_id VARCHAR(64);
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS merchant_id VARCHAR(64);
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS payee_user_id VARCHAR(64);
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS close_scope_type VARCHAR(16);
ALTER TABLE settlement_config_retro_items ADD CONSTRAINT chk_scri_close_scope CHECK (close_scope_type IN ('bar', 'project'));
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS close_scope_id VARCHAR(64);
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS original_label VARCHAR(255);
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS original_fee_cent BIGINT;
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS retro_fee_cent BIGINT;
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS self_only BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE settlement_config_retro_items ADD COLUMN IF NOT EXISTS collected_by_others BOOLEAN NOT NULL DEFAULT FALSE;
COMMENT ON COLUMN settlement_config_retro_items.phase IS 'submitted 提交（改交）时的预览；executed 执行时（按最近一轮刷新）；两份并存（已-13）';
COMMENT ON COLUMN settlement_config_retro_items.reversal_ref IS '卡座提成作废冲回写的提成台账行编号（scrv_）';
COMMENT ON COLUMN settlement_config_retro_items.document_label IS '给人看的单据：店名、人名、单号（已-15）';
COMMENT ON COLUMN settlement_config_retro_items.original_label IS '原来按哪一版、什么数，如「15%」「8%（已追溯）」（追-36）';
COMMENT ON COLUMN settlement_config_retro_items.self_only IS '自收，不产生补退（追-84）';
COMMENT ON COLUMN settlement_config_retro_items.collected_by_others IS '别家自收（只有游乐、传媒自己收款的票）：不进对方结清的系统应结数，按系统数全额改（E1-R21 二、2026-12-02 RF-Q3）';

-- ③ 每家、每公司汇总（追-45）：补和退分开、不相抵；executed 阶段为各轮累计
CREATE TABLE IF NOT EXISTS settlement_config_retro_parties (
    application_id VARCHAR(48) NOT NULL REFERENCES settlement_config_retro_applications (id),
    phase          VARCHAR(12) NOT NULL,
    bucket         VARCHAR(8)  NOT NULL,
    party_type     VARCHAR(12) NOT NULL,
    party_id       VARCHAR(64) NOT NULL,
    money_kind     VARCHAR(32) NOT NULL,
    pay_cent       BIGINT      NOT NULL DEFAULT 0,
    collect_cent   BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (application_id, phase, bucket, party_type, party_id, money_kind),
    CONSTRAINT chk_scrp_phase CHECK (phase IN ('submitted', 'executed')),
    CONSTRAINT chk_scrp_bucket CHECK (bucket IN ('paid', 'self', 'pending')),
    CONSTRAINT chk_scrp_party_type CHECK (party_type IN ('merchant', 'entity', 'employee', 'none')),
    CONSTRAINT chk_scrp_amounts CHECK (pay_cent >= 0 AND collect_cent >= 0)
);
COMMENT ON TABLE settlement_config_retro_parties IS '追溯申请每家、每公司补多少退多少（追-45）；bucket paid 付给各家各公司、self 归娱乐平台公司自己、pending 客人还没入场先挂着';

-- ④ 事件时间线（追-8）
CREATE TABLE IF NOT EXISTS settlement_config_retro_events (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    application_id VARCHAR(48) NOT NULL REFERENCES settlement_config_retro_applications (id),
    event          VARCHAR(32) NOT NULL,
    actor_id       VARCHAR(64) NOT NULL,
    note           TEXT,
    impact_cent    BIGINT,
    item_count     INT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT chk_scre_event CHECK (event IN ('submitted', 'resubmitted', 'returned', 'withdrawn', 'approved',
        'counterparty_settled', 'executed', 'topped_up', 'abandoned', 'finance_lead_missing'))
);
CREATE INDEX IF NOT EXISTS idx_scre_application ON settlement_config_retro_events (application_id);
COMMENT ON TABLE settlement_config_retro_events IS '追溯申请时间线：谁提、谁批、谁执行（追-8）；topped_up 对方补来再补、abandoned 最高权限不执行了、finance_lead_missing 该公司没找到财务负责人（E1-R15）';

-- ⑤ 对方结清登记（追-94、2026-12-02 RF-Q1/E1C-Q1、E1-Q1）
CREATE TABLE IF NOT EXISTS settlement_config_retro_counterparty_settlements (
    id                      VARCHAR(48) PRIMARY KEY,
    application_id          VARCHAR(48) NOT NULL REFERENCES settlement_config_retro_applications (id),
    already_at_rate         BOOLEAN     NOT NULL DEFAULT FALSE,
    refunded_cent           BIGINT      NOT NULL DEFAULT 0,
    paid_cent               BIGINT      NOT NULL DEFAULT 0,
    settled_on              DATE        NOT NULL,
    evidence_attachment_ids TEXT[]      NOT NULL,
    note                    TEXT,
    registered_by           VARCHAR(64) NOT NULL,
    registered_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_scrcs_amounts CHECK (refunded_cent >= 0 AND paid_cent >= 0),
    CONSTRAINT chk_scrcs_kind CHECK (CASE WHEN already_at_rate THEN refunded_cent = 0 AND paid_cent = 0
                                          ELSE refunded_cent + paid_cent > 0 END)
);
CREATE INDEX IF NOT EXISTS idx_scrcs_application ON settlement_config_retro_counterparty_settlements (application_id);
COMMENT ON TABLE settlement_config_retro_counterparty_settlements IS '对方结清登记：对方真退回或我们真补付的金额与凭证；already_at_rate＝对方已按此费率结过（0 元登记，RF-Q1/E1C-Q1）';

-- ⑥ 日结关联（追-27）
CREATE TABLE IF NOT EXISTS settlement_config_retro_days (
    application_id VARCHAR(48) NOT NULL REFERENCES settlement_config_retro_applications (id),
    scope_type     VARCHAR(16) NOT NULL,
    scope_id       VARCHAR(64) NOT NULL,
    business_date  DATE        NOT NULL,
    doc_count      INT         NOT NULL DEFAULT 0,
    pay_cent       BIGINT      NOT NULL DEFAULT 0,
    collect_cent   BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (application_id, scope_type, scope_id, business_date),
    CONSTRAINT chk_scrd_scope CHECK (scope_type IN ('bar', 'project'))
);
CREATE INDEX IF NOT EXISTS idx_scrd_scope ON settlement_config_retro_days (scope_type, scope_id, business_date);
COMMENT ON TABLE settlement_config_retro_days IS '追溯差额挂到原营业日的日结上（追-27）：每份申请每个日结范围每个营业日一行';

-- ⑦ 追溯台账登记（追-46、追-47、追-52、追-55、追-64）
CREATE TABLE IF NOT EXISTS settlement_config_retro_ledger (
    ar_ap_item_id    VARCHAR(128) PRIMARY KEY REFERENCES ar_ap_items (id),
    application_id   VARCHAR(48)  NOT NULL REFERENCES settlement_config_retro_applications (id),
    entry            VARCHAR(8)   NOT NULL,
    base_side        VARCHAR(8)   NOT NULL,
    reverses_item_id VARCHAR(128),
    money_kind       VARCHAR(32),
    original_months  TEXT[]       NOT NULL,
    retro_cent       BIGINT,
    our_entity_id    VARCHAR(64),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_scrl_entry CHECK (entry IN ('adjust', 'reversal')),
    CONSTRAINT chk_scrl_base_side CHECK (base_side IN ('pay', 'collect'))
);
CREATE INDEX IF NOT EXISTS idx_scrl_application ON settlement_config_retro_ledger (application_id);
CREATE INDEX IF NOT EXISTS idx_scrl_reverses ON settlement_config_retro_ledger (reverses_item_id);
COMMENT ON TABLE settlement_config_retro_ledger IS '每一条追溯台账登记：补一条、退一条（追-52），冲回另记一行（追-55）；original_months 所属原月，会计月一律执行月（追-47）';
COMMENT ON COLUMN settlement_config_retro_ledger.retro_cent IS '这一行里属于追溯的金额，空＝整行都是追溯（只服务费作废重开填）';
COMMENT ON COLUMN settlement_config_retro_ledger.our_entity_id IS '我方承担或收款的主体，空＝按来源取';

-- ⑧ 款项中文名（追-64）
ALTER TABLE ar_ap_items ADD COLUMN IF NOT EXISTS display_label VARCHAR(128);
COMMENT ON COLUMN ar_ap_items.display_label IS '款项中文名（追-64），空＝按来源类型取名';

-- ⑨ 票务固化额追溯共用表（只插不改；E1-R21 分轮）
CREATE TABLE IF NOT EXISTS ticket_retro_deltas (
    application_id VARCHAR(48) NOT NULL REFERENCES settlement_config_retro_applications (id),
    round_no       SMALLINT    NOT NULL DEFAULT 1,
    component      VARCHAR(16) NOT NULL,
    target_type    VARCHAR(16) NOT NULL,
    target_id      VARCHAR(64) NOT NULL,
    order_id       VARCHAR(64) NOT NULL,
    document_type  VARCHAR(48),
    document_id    VARCHAR(64),
    delta_cent     BIGINT      NOT NULL,
    base_cent      BIGINT,
    executed_at    TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (application_id, round_no, component, target_type, target_id),
    CONSTRAINT chk_trd_component CHECK (component IN ('route_fee', 'sales_fee', 'gift_cost', 'service_fee')),
    CONSTRAINT chk_trd_target_type CHECK (target_type IN ('payment', 'pool_snapshot', 'settlement_fact', 'ticket')),
    CONSTRAINT chk_trd_delta CHECK (delta_cent <> 0),
    CONSTRAINT chk_trd_base CHECK (((target_type = 'ticket') = (base_cent IS NOT NULL)) AND (base_cent IS NULL OR base_cent > 0))
);
CREATE INDEX IF NOT EXISTS idx_trd_target ON ticket_retro_deltas (target_type, target_id, component);
CREATE INDEX IF NOT EXISTS idx_trd_executed_at ON ticket_retro_deltas (executed_at);
CREATE INDEX IF NOT EXISTS idx_trd_round ON ticket_retro_deltas (application_id, round_no);
CREATE INDEX IF NOT EXISTS idx_trd_order ON ticket_retro_deltas (order_id);
COMMENT ON TABLE ticket_retro_deltas IS '票务固化额的追溯差额（通路费、佣金、预估成本、服务费共用）；每轮只写本轮增量，round_no 1＝执行、2 起＝对方补来再补（E1-R21）';
COMMENT ON COLUMN ticket_retro_deltas.base_cent IS '只 ticket 行有：该票本轮执行时还没落账的非池未退金额，以后落账的事实按比例摊这行差额';

-- ⑩ 结算单追溯行（追-51、追-52、追-61、追-62）
CREATE TABLE IF NOT EXISTS settlement_bill_retro_lines (
    id              VARCHAR(64)  PRIMARY KEY,
    bill_id         VARCHAR(64)  NOT NULL REFERENCES settlement_bills (id),
    application_id  VARCHAR(48)  NOT NULL REFERENCES settlement_config_retro_applications (id),
    line_type       VARCHAR(8)   NOT NULL,
    kind            VARCHAR(24)  NOT NULL,
    merchant_id     VARCHAR(64),
    business_format VARCHAR(24),
    entity_id       VARCHAR(64),
    amount_cent     BIGINT       NOT NULL,
    ar_ap_item_id   VARCHAR(128),
    status          VARCHAR(8)   NOT NULL DEFAULT 'draft',
    CONSTRAINT chk_sbrl_line_type CHECK (line_type IN ('adjust', 'reversal')),
    CONSTRAINT chk_sbrl_kind CHECK (kind IN ('exclusive', 'pooled', 'inter_entity', 'unverified', 'self_collected', 'self_deduction',
        'self_undistributed', 'self_rounding', 'income_rest', 'income_service_fee', 'income_gift', 'cost_channel', 'self_overflow')),
    CONSTRAINT chk_sbrl_amount CHECK (amount_cent <> 0),
    CONSTRAINT chk_sbrl_status CHECK (status IN ('draft', 'posted', 'memo'))
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_sbrl_line ON settlement_bill_retro_lines
    (bill_id, application_id, line_type, kind, COALESCE(merchant_id, ''), COALESCE(business_format, ''), sign(amount_cent));
CREATE INDEX IF NOT EXISTS idx_sbrl_bill ON settlement_bill_retro_lines (bill_id);
COMMENT ON TABLE settlement_bill_retro_lines IS '结算单上单列的追溯行：补一条、退一条、不相抵（追-52），不进单头合计（追-51）';
CREATE TABLE IF NOT EXISTS settlement_bill_retro_line_months (
    line_id         VARCHAR(64) NOT NULL REFERENCES settlement_bill_retro_lines (id) ON DELETE CASCADE,
    original_month  DATE        NOT NULL,
    original_bill_id VARCHAR(64),
    amount_cent     BIGINT      NOT NULL,
    PRIMARY KEY (line_id, original_month)
);
CREATE INDEX IF NOT EXISTS idx_sbrlm_original_bill ON settlement_bill_retro_line_months (original_bill_id);
COMMENT ON TABLE settlement_bill_retro_line_months IS '结算单追溯行的所属原月（追-62）';

-- ⑪ 五张配置表的启用时刻（追-32、追-34）：转正那一刻由触发器记下，停用不清空
ALTER TABLE bar_commission_rate_configs ADD COLUMN IF NOT EXISTS activated_at TIMESTAMPTZ;
ALTER TABLE channel_fee_configs ADD COLUMN IF NOT EXISTS activated_at TIMESTAMPTZ;
ALTER TABLE comprehensive_service_fee_configs ADD COLUMN IF NOT EXISTS activated_at TIMESTAMPTZ;
ALTER TABLE pass_gift_cost_configs ADD COLUMN IF NOT EXISTS activated_at TIMESTAMPTZ;
ALTER TABLE internal_price_catalog ADD COLUMN IF NOT EXISTS activated_at TIMESTAMPTZ;

CREATE OR REPLACE FUNCTION settlement_config_mark_activated() RETURNS trigger AS $$
BEGIN
    NEW.activated_at := NEW.updated_at;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['bar_commission_rate_configs', 'channel_fee_configs', 'comprehensive_service_fee_configs',
                             'pass_gift_cost_configs', 'internal_price_catalog'] LOOP
        EXECUTE format('COMMENT ON COLUMN %I.activated_at IS %L', t, '启用（转正为生效）那一刻；追溯截止到生效起始日期当天时只收它之前的单（追-34）');
        EXECUTE format('DROP TRIGGER IF EXISTS trg_%s_activated_ins ON %I', t, t);
        EXECUTE format('CREATE TRIGGER trg_%s_activated_ins BEFORE INSERT ON %I FOR EACH ROW'
            || ' WHEN (NEW.status = ''active'' AND NEW.is_draft = FALSE AND NEW.activated_at IS NULL)'
            || ' EXECUTE FUNCTION settlement_config_mark_activated()', t, t);
        EXECUTE format('DROP TRIGGER IF EXISTS trg_%s_activated_upd ON %I', t, t);
        EXECUTE format('CREATE TRIGGER trg_%s_activated_upd BEFORE UPDATE ON %I FOR EACH ROW'
            || ' WHEN (NEW.status = ''active'' AND NEW.is_draft = FALSE AND NOT (OLD.status = ''active'' AND OLD.is_draft = FALSE))'
            || ' EXECUTE FUNCTION settlement_config_mark_activated()', t, t);
    END LOOP;
END $$;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON settlement_config_retro_parties TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON settlement_config_retro_events TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON settlement_config_retro_counterparty_settlements TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON settlement_config_retro_days TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON settlement_config_retro_ledger TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON ticket_retro_deltas TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON settlement_bill_retro_lines TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON settlement_bill_retro_line_months TO complex_app';
    END IF;
END $$;
