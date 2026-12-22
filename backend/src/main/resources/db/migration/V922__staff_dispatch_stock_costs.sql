-- 第十八批 EY 段第 785 条 785-R3：从店内库存领出的服装、物料登记给了哪名派驻人员。
-- 依据：BSM「派驻人员的成本与报酬」专用服装、专用物料须逐人分别记录；BSM「商户领用或出库时就按这个平均单价计成本」——成本已随出库计入该店净利润，
--       这里只登记领给了谁、按出库成本计到人，不改流水、不进费用台账。登记错了可作废重登（作废留三列，不删行）。
CREATE TABLE staff_dispatch_stock_costs (
    id VARCHAR(64) PRIMARY KEY,
    movement_id VARCHAR(64) NOT NULL REFERENCES inventory_stock_movements (id),
    dispatch_record_id VARCHAR(64) NOT NULL REFERENCES staff_dispatch_records (id),
    merchant_id VARCHAR(64) NOT NULL,
    cost_kind VARCHAR(16) NOT NULL,
    quantity INTEGER NOT NULL,
    amount_cent BIGINT,                        -- 按出库成本分摊到本次登记的金额；流水没有进价时为空
    period VARCHAR(7) NOT NULL,                -- 出库时刻所属该店营业日的月份
    created_by VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    voided_by VARCHAR(64),
    voided_at TIMESTAMPTZ,
    void_reason VARCHAR(500),
    CONSTRAINT chk_sdsc_cost_kind CHECK (cost_kind IN ('uniform', 'supplies', 'other')),
    CONSTRAINT chk_sdsc_quantity CHECK (quantity > 0),
    CONSTRAINT chk_sdsc_amount CHECK (amount_cent >= 0),
    CONSTRAINT chk_sdsc_void CHECK ((voided_by IS NULL) = (voided_at IS NULL) AND (voided_at IS NULL) = (void_reason IS NULL))
);
CREATE INDEX idx_sdsc_movement ON staff_dispatch_stock_costs (movement_id);
CREATE INDEX idx_sdsc_merchant_period ON staff_dispatch_stock_costs (merchant_id, period);
COMMENT ON TABLE staff_dispatch_stock_costs IS '店内库存领给派驻人员的登记：普通出库的多少件给了谁、按出库成本计多少钱';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON staff_dispatch_stock_costs TO complex_app';
    END IF;
END $$;
