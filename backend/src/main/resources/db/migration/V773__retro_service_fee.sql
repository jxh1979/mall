-- 第十八批 DH 段第 395 条 SVC-R1（追-2、追-38、追-111、追-113、追-117、追-119、追-124、追-125）：门票综合服务费追溯。
-- 只加不改，研发阶段无存量、不回填（UD-07）；追溯台账「其中追溯金额」retro_cent 用 V772 已有列，本迁移不再加。

-- ① 逐票追溯记录（第十八批裁决 82「原单锁定版本不改」、追-125 点开看每张票）：原票行一个字不改，每次追溯每张被覆盖的票记一行；
--    影响为 0 的票也记，它是「这张票已归本版本管」的唯一记录（追-38）。取最新一次按 executed_at（全局严格递增，追-2）。
CREATE TABLE single_bar_service_fee_ticket_retros (
    parent_ticket_id  varchar(64)  NOT NULL REFERENCES single_bar_service_fee_tickets(parent_ticket_id),
    application_id    varchar(48)  NOT NULL REFERENCES settlement_config_retro_applications(id),
    month_id          varchar(64)  NOT NULL REFERENCES single_bar_service_fee_months(id),
    config_id         varchar(64)  NOT NULL,
    fee_bps           integer,
    fixed_amount_cent bigint,
    fee_cent          bigint       NOT NULL CHECK (fee_cent >= 0),
    prev_config_id    varchar(64)  NOT NULL,
    prev_fee_cent     bigint       NOT NULL,
    locks_month_cap   boolean      NOT NULL DEFAULT FALSE,
    month_cap_cent    bigint       CHECK (month_cap_cent >= 0),
    executed_at       timestamptz  NOT NULL,
    PRIMARY KEY (parent_ticket_id, application_id)
);
CREATE INDEX idx_sbf_ticket_retros_month ON single_bar_service_fee_ticket_retros(month_id, executed_at);
COMMENT ON TABLE single_bar_service_fee_ticket_retros IS '单店票服务费逐票追溯记录（追-125、追-38；裁决 82 原票行不改）';
COMMENT ON COLUMN single_bar_service_fee_ticket_retros.prev_config_id IS '执行前这张票归哪一版（追-125）';
COMMENT ON COLUMN single_bar_service_fee_ticket_retros.prev_fee_cent IS '执行前这张票的服务费（追-125）';
COMMENT ON COLUMN single_bar_service_fee_ticket_retros.locks_month_cap IS '该计费月第一张票的那一行：月封顶也换成本版本（追-117）';
COMMENT ON COLUMN single_bar_service_fee_ticket_retros.month_cap_cent IS '换成的月封顶，空＝不封顶（追-117）';
COMMENT ON COLUMN single_bar_service_fee_ticket_retros.executed_at IS '抄执行时刻，取最新一次按它排（追-2）';

-- ② 调整表：一行＝一次退款或一次追溯对一个计费月的登记。retro_application_id 空＝退款行；非空＝追溯行，refund_id 存调整编号。
ALTER TABLE single_bar_service_fee_adjustments
    ADD COLUMN retro_application_id varchar(48) REFERENCES settlement_config_retro_applications(id),
    ADD COLUMN supplement_item_id   varchar(128) REFERENCES ar_ap_items(id),
    ADD COLUMN supplement_cent      bigint NOT NULL DEFAULT 0 CHECK (supplement_cent >= 0),
    ADD COLUMN reopened_cent        bigint NOT NULL DEFAULT 0 CHECK (reopened_cent >= 0),
    ADD COLUMN retro_due_item_id    varchar(128) REFERENCES ar_ap_items(id),
    ADD COLUMN retro_due_cent       bigint NOT NULL DEFAULT 0 CHECK (retro_due_cent >= 0),
    ADD COLUMN carried_cent         bigint NOT NULL DEFAULT 0;
ALTER TABLE single_bar_service_fee_adjustments ALTER COLUMN created_at SET DEFAULT clock_timestamp();
CREATE INDEX idx_sbf_adjustments_period ON single_bar_service_fee_adjustments(accounting_period);
COMMENT ON COLUMN single_bar_service_fee_adjustments.retro_application_id IS '空＝退款行；非空＝追溯行（refund_id 存调整编号 sbfr_…）';
COMMENT ON COLUMN single_bar_service_fee_adjustments.supplement_item_id IS '补收或作废重开新挂的那张账单（追-119）';
COMMENT ON COLUMN single_bar_service_fee_adjustments.supplement_cent IS '其中追溯补收额（追-119）';
COMMENT ON COLUMN single_bar_service_fee_adjustments.reopened_cent IS '从作废的原账单搬过来的没付额（追-119）';
COMMENT ON COLUMN single_bar_service_fee_adjustments.retro_due_item_id IS '退票时「追溯冲回」那一行（追-113）';
COMMENT ON COLUMN single_bar_service_fee_adjustments.retro_due_cent IS '追溯冲回额（追-113）';
COMMENT ON COLUMN single_bar_service_fee_adjustments.carried_cent IS '本行在 accounting_period 那个月计入收入、费用的追溯部分，正负都有（追-59、追-124）';

-- ③ 计费月：月账单过账那一刻合在一张里的追溯额，供综合账单「注明其中追溯多少」（追-111）。
ALTER TABLE single_bar_service_fee_months ADD COLUMN posted_retro_cent bigint NOT NULL DEFAULT 0;
COMMENT ON COLUMN single_bar_service_fee_months.posted_retro_cent IS '过账时合在月账单里的追溯额（追-111）';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT ON single_bar_service_fee_ticket_retros TO complex_app';
        EXECUTE 'REVOKE UPDATE, DELETE ON single_bar_service_fee_ticket_retros FROM complex_app';
    END IF;
END $$;
