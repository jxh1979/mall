-- 第十八批 DH 段第 395 条 E1P-R1（改-3、追-153、追-172、追-175、追-176、追-177、追-180、追-194、追-17）：内部结算价追溯。
-- 只加不改，研发阶段无存量、不回填（追-194）；申请与追溯项的配置编号列宽已在 V772 扩到 80，本迁移不再改。

-- ① 积分兑换券发券锁价（改-3、追-153、追-170）：三列空＝不锁（营销赠发，或不按内部结算价结）。
ALTER TABLE voucher_instances
    ADD COLUMN settlement_price_cent       bigint CHECK (settlement_price_cent > 0),
    ADD COLUMN settlement_catalog_entry_id varchar(80),
    ADD COLUMN settlement_issue_date       date;
ALTER TABLE voucher_instances
    ADD CONSTRAINT chk_vi_price_lock CHECK ((settlement_price_cent IS NULL) = (settlement_issue_date IS NULL));
CREATE INDEX idx_vi_settlement_issue ON voucher_instances (definition_id, settlement_issue_date)
    WHERE settlement_issue_date IS NOT NULL;
COMMENT ON COLUMN voucher_instances.settlement_price_cent IS '发券时锁定的内部结算价（分）；空＝不锁（改-3、追-153）';
COMMENT ON COLUMN voucher_instances.settlement_catalog_entry_id IS '发券时所用价目行（internal_price_catalog.id，不建外键，同 V730 写法）（追-153）';
COMMENT ON COLUMN voucher_instances.settlement_issue_date IS '发券那一刻按结算商户营业日归的日子（追-170）';

-- ② 核销记录只增不改（V301 触发器禁 UPDATE），两列都在 INSERT 时写（追-175）。
ALTER TABLE voucher_redemption_records
    ADD COLUMN business_date   date,
    ADD COLUMN payer_entity_id varchar(64);
COMMENT ON COLUMN voucher_redemption_records.business_date IS '核销那一刻按结算商户营业日归的日子；空＝不按内部结算价结（追-175）';
COMMENT ON COLUMN voucher_redemption_records.payer_entity_id IS '出这笔钱的公司：积分兑换券＝当时生效的全国积分参数里的积分发行费收款主体（全国积分结算中心）；营销赠券为空（追-175）';

-- ③ 价目每份件数（追-172）。
ALTER TABLE internal_price_catalog
    ADD COLUMN pack_quantity integer NOT NULL DEFAULT 1 CHECK (pack_quantity > 0);
COMMENT ON COLUMN internal_price_catalog.pack_quantity IS '这个价对应一份、一份几件，如 6 罐装填 6；券一张领几件就必须引用几件装的价目（追-172）';

-- ⑤ 追溯差额的成本归属：一条合并台账行里可能有两家公司各担一部分（追-176）。
CREATE TABLE internal_price_retro_costs (
    ar_ap_item_id    varchar(128) NOT NULL REFERENCES ar_ap_items(id),
    bearer_entity_id varchar(64)  NOT NULL,
    cost_cent        bigint       NOT NULL CHECK (cost_cent <> 0),
    PRIMARY KEY (ar_ap_item_id, bearer_entity_id)
);
CREATE INDEX idx_internal_price_retro_costs_bearer ON internal_price_retro_costs (bearer_entity_id);
COMMENT ON TABLE internal_price_retro_costs IS '内部结算价追溯差额由哪家公司承担（追-176）';
COMMENT ON COLUMN internal_price_retro_costs.cost_cent IS '这条台账差额里由该公司承担的数，正＝多付、负＝少付（追-176）';

-- ⑥ 逐笔冲回：一笔只冲一次，重放不双冲（追-177）。
CREATE TABLE internal_price_retro_reversals (
    application_id varchar(48)  NOT NULL REFERENCES settlement_config_retro_applications(id),
    document_type  varchar(48)  NOT NULL,
    document_id    varchar(64)  NOT NULL,
    impact_cent    bigint       NOT NULL CHECK (impact_cent <> 0),
    ar_ap_item_id  varchar(128) REFERENCES ar_ap_items(id),
    reason         varchar(24)  NOT NULL CHECK (reason IN ('verification_reversed', 'ticket_refunded')),
    created_at     timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (application_id, document_type, document_id)
);
COMMENT ON TABLE internal_price_retro_reversals IS '内部结算价追溯差额逐笔冲回（追-177）';
COMMENT ON COLUMN internal_price_retro_reversals.impact_cent IS '被冲的那一笔差额，正＝当初补、负＝当初退（追-177）';
COMMENT ON COLUMN internal_price_retro_reversals.ar_ap_item_id IS '冲回挂的那条台账行；按它的会计月给预扣实付表取数（追-177）';

-- ⑦ 抽成快照来源种类放得下 voucher_settlement（追-180）。
ALTER TABLE turnover_rent_sale_snapshots ALTER COLUMN source_kind TYPE varchar(32);
COMMENT ON COLUMN turnover_rent_sale_snapshots.source_kind IS '来源种类；voucher_settlement＝通票、券结算款的一笔付款（source_id＝付款编号）（追-180）';

-- ⑧ 按价目行找送酒核销（追-17）。
CREATE INDEX idx_ticket_verifications_settlement_catalog ON ticket_verifications (settlement_catalog_entry_id)
    WHERE settlement_catalog_entry_id IS NOT NULL;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT ON internal_price_retro_costs TO complex_app';
        EXECUTE 'REVOKE UPDATE, DELETE ON internal_price_retro_costs FROM complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON internal_price_retro_reversals TO complex_app';
        EXECUTE 'REVOKE UPDATE, DELETE ON internal_price_retro_reversals FROM complex_app';
    END IF;
END $$;
