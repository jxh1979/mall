-- 文件版本：V0.01
-- 第十八批 DH 段第 395 条 E1-RF1、E1-RF2、E1-RF5：支付通路费追溯的逐份记账、到期进池份记账、客人付款时间、追溯激励审批。
-- 研发阶段无存量，不回填（UD-07）；原单各表（ticket_payment_route_fees、pass_pool_snapshots、settlement_transactions）一行不改（裁决 82）。

-- ① 通路费逐份分摊记账（只插不改；追-73、追-76、追-88）
CREATE TABLE IF NOT EXISTS ticket_route_fee_parts (
    target_type  VARCHAR(16) NOT NULL,
    target_id    VARCHAR(64) NOT NULL,
    order_id     VARCHAR(64) NOT NULL,
    part_cent    BIGINT      NOT NULL,
    part_to_cent BIGINT      NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (target_type, target_id),
    CONSTRAINT chk_trfp_target_type CHECK (target_type IN ('pool_snapshot', 'settlement_fact')),
    CONSTRAINT chk_trfp_part CHECK (part_cent > 0)
);
CREATE INDEX IF NOT EXISTS idx_trfp_order ON ticket_route_fee_parts (order_id);
COMMENT ON TABLE ticket_route_fee_parts IS '通路费逐份分摊记账：每份分摊当时记一行（池快照记父票编号、核销与到期记结算事实编号），追溯执行时按同一份重摊写差额（第 395 条 追-73、追-76、追-88）';
COMMENT ON COLUMN ticket_route_fee_parts.part_cent IS '这一份的票款额';
COMMENT ON COLUMN ticket_route_fee_parts.part_to_cent IS '含本份的本单累计分摊票款额';

-- ② 到期进池份的拆法记账（只插不改；通路费、佣金两组共用；追-85、追-86）
CREATE TABLE IF NOT EXISTS ticket_pooled_expiry_shares (
    fact_id            VARCHAR(64) PRIMARY KEY,
    ticket_instance_id VARCHAR(64) NOT NULL,
    slot_index         INTEGER     NOT NULL,
    opened             INTEGER     NOT NULL,
    seq                INTEGER     NOT NULL,
    weight_cent        BIGINT      NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_tpes_ticket ON ticket_pooled_expiry_shares (ticket_instance_id);
COMMENT ON TABLE ticket_pooled_expiry_shares IS '到期进池份的拆法：到期那一刻每人份已开启几次、本人份各行拆分次序与权重，追溯按当初同一套逐份细算（第 395 条 追-86）';
COMMENT ON COLUMN ticket_pooled_expiry_shares.opened IS '到期那一刻该人份已开启的次数，已按 visits 封顶';
COMMENT ON COLUMN ticket_pooled_expiry_shares.seq IS '本人份各行拆分次序，0 起';
COMMENT ON COLUMN ticket_pooled_expiry_shares.weight_cent IS '拆分权重＝该行未核销额';

-- ③ 客人付款时间（追-71；写入与取法见 ticketing.TicketCustomerPaidAt）
ALTER TABLE ticket_orders ADD COLUMN IF NOT EXISTS customer_paid_at TIMESTAMPTZ;
COMMENT ON COLUMN ticket_orders.customer_paid_at IS '客人在第三方平台付款成功的时刻，由渠道回流报文给出；空＝没有给，或不是第三方回流单。只用于判一张单在不在追溯范围（第 395 条 追-71；BSM:805『支付时间是这笔钱支付成功的时刻』），不改 paid_at、不改费率锁定、不改售出月、日结与报表';

-- ④ 追溯激励审批（2026-12-02「给追溯开一种激励审批：申请人填理由、列出多少张要贴多少，有平台审批权限的人批了，这份追溯才能提；贴的钱由娱乐平台公司出」）
CREATE TABLE IF NOT EXISTS pass_retro_incentive_applications (
    id            VARCHAR(64) PRIMARY KEY,
    config_type   VARCHAR(32) NOT NULL,
    config_id     VARCHAR(64) NOT NULL,
    retro_from    DATE        NOT NULL,
    retro_to      DATE        NOT NULL,
    project_ids   TEXT[]      NOT NULL,
    reason        TEXT        NOT NULL,
    ticket_count  INT         NOT NULL,
    subsidy_cent  BIGINT      NOT NULL,
    status        VARCHAR(16) NOT NULL,
    submitted_by  VARCHAR(64) NOT NULL,
    submitted_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_by    VARCHAR(64),
    decided_at    TIMESTAMPTZ,
    decision_note TEXT,
    CONSTRAINT chk_pria_reason CHECK (btrim(reason) <> ''),
    CONSTRAINT chk_pria_subsidy CHECK (subsidy_cent > 0),
    CONSTRAINT chk_pria_status CHECK (status IN ('pending', 'approved', 'rejected'))
);
CREATE INDEX IF NOT EXISTS idx_pria_config_status ON pass_retro_incentive_applications (config_id, status);
COMMENT ON TABLE pass_retro_incentive_applications IS '追溯激励审批：追溯会让已卖的通票第一段超过可分配池时，须先有平台审批过的追溯激励，这份追溯才能提；与追溯申请按费种、版本、起止日、勾选综合体五项全同对上（2026-12-02「给追溯开一种激励审批：申请人填理由、列出多少张要贴多少，有平台审批权限的人批了，这份追溯才能提；贴的钱由娱乐平台公司出」）';
COMMENT ON COLUMN pass_retro_incentive_applications.subsidy_cent IS '娱乐平台公司要多贴的合计';

CREATE TABLE IF NOT EXISTS pass_retro_incentive_tickets (
    application_id     VARCHAR(64) NOT NULL REFERENCES pass_retro_incentive_applications (id),
    ticket_instance_id VARCHAR(64) NOT NULL,
    subsidy_cent       BIGINT      NOT NULL,
    PRIMARY KEY (application_id, ticket_instance_id),
    CONSTRAINT chk_prit_subsidy CHECK (subsidy_cent > 0)
);
COMMENT ON TABLE pass_retro_incentive_tickets IS '追溯激励逐张要贴多少（2026-12-02「列出多少张要贴多少」）';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT ON ticket_route_fee_parts TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON ticket_pooled_expiry_shares TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON pass_retro_incentive_applications TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON pass_retro_incentive_tickets TO complex_app';
    END IF;
END $$;
