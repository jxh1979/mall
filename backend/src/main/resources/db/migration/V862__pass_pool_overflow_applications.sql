-- 文件版本：V0.01
-- 第十八批 DP 段第 512 条 512-R1（规矩 62，2026-12-10 JDP-12「照追溯开审批」：「方案生效后改配置会让通票第一段超池：照追溯激励开审批——
-- 改佣金、支付通路费、门票综合服务费、预估成本、内部结算价、票价、上架票种、恢复在售、改权益组成会超池时可提申请，填理由、列出哪些票每份超多少，
-- 有平台审批权限的人批了才生效，超出部分由娱乐平台公司贴；批准的超出额记下来，之后的改动不得再超过它；最高权限本人改的直接生效。」）：
-- 超池审批申请头表与逐票超出行。批准额挂在「方案版本×票种×综合体」上、不设期限。研发阶段无存量，不回填（UD-07）。

CREATE TABLE IF NOT EXISTS pass_pool_overflow_applications (
    id              VARCHAR(64) PRIMARY KEY,
    change_type     VARCHAR(40) NOT NULL,
    change_id       VARCHAR(64) NOT NULL,
    change_summary  TEXT        NOT NULL,
    initiated_by    VARCHAR(64) NOT NULL,
    reason          TEXT        NOT NULL,
    status          VARCHAR(16) NOT NULL,
    max_excess_cent BIGINT      NOT NULL,
    submitted_by    VARCHAR(64) NOT NULL,
    submitted_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_by      VARCHAR(64),
    decided_at      TIMESTAMPTZ,
    decision_note   TEXT,
    CONSTRAINT chk_ppoa_change_type CHECK (change_type IN ('channel_fee', 'comprehensive_service_fee', 'pass_gift_cost',
        'pass_gift_cost_archive', 'internal_price_item', 'ticket_rule_version', 'ticket_type_unarchive', 'ticket_price_rule_unarchive')),
    CONSTRAINT chk_ppoa_reason CHECK (btrim(reason) <> ''),
    CONSTRAINT chk_ppoa_status CHECK (status IN ('pending', 'approved', 'rejected', 'withdrawn')),
    CONSTRAINT chk_ppoa_excess CHECK (max_excess_cent > 0)
);
CREATE INDEX IF NOT EXISTS idx_ppoa_change ON pass_pool_overflow_applications (change_type, change_id);
COMMENT ON TABLE pass_pool_overflow_applications IS '超池审批申请：方案生效后的配置、票价、上架、恢复在售、权益组成改动会让通票第一段超过最不利一张票的可分配池时，须经平台审批才生效；最高权限本人改动直接生效并自动记一份已批准申请（第 512 条，规矩 62）';
COMMENT ON COLUMN pass_pool_overflow_applications.change_type IS '改动类型：渠道费、门票综合服务费、赠送权益预估成本、下线赠送权益预估成本、内部结算价、票种规则版本、票种恢复在售、价格规则恢复在售';
COMMENT ON COLUMN pass_pool_overflow_applications.change_id IS '改动编号：配置草案或生效行、内部结算价目录草案、票种规则版本、票种或价格规则';
COMMENT ON COLUMN pass_pool_overflow_applications.change_summary IS '申请时这笔改动的内容摘要，落申请时写入，之后不随现数据变';
COMMENT ON COLUMN pass_pool_overflow_applications.initiated_by IS '改动发起人：草案起草人、规则版本提交人；下线与恢复在售即申请人本人';
COMMENT ON COLUMN pass_pool_overflow_applications.max_excess_cent IS '各行每份超出额的最大值';

CREATE TABLE IF NOT EXISTS pass_pool_overflow_lines (
    application_id     VARCHAR(64) NOT NULL REFERENCES pass_pool_overflow_applications (id),
    scheme_version_id  VARCHAR(64) NOT NULL REFERENCES ticket_distribution_scheme_versions (id),
    ticket_type_id     VARCHAR(64) NOT NULL,
    project_id         VARCHAR(64) NOT NULL,
    from_date          DATE        NOT NULL,
    lowest_price_cent  BIGINT      NOT NULL,
    pool_cent          BIGINT      NOT NULL,
    first_segment_cent BIGINT      NOT NULL,
    excess_cent        BIGINT      NOT NULL,
    PRIMARY KEY (application_id, scheme_version_id, ticket_type_id, project_id),
    CONSTRAINT chk_ppol_excess CHECK (excess_cent > 0)
);
CREATE INDEX IF NOT EXISTS idx_ppol_version_type_project ON pass_pool_overflow_lines (scheme_version_id, ticket_type_id, project_id);
COMMENT ON TABLE pass_pool_overflow_lines IS '超池审批逐票超出：哪一版方案下哪张票在哪个综合体自哪天起每份超出多少，全由系统试算；已批准的取最大值作该版该票该综合体的批准额，不设期限（第 512 条，规矩 62「批准的超出额记下来，之后的改动不得再超过它」）';
COMMENT ON COLUMN pass_pool_overflow_lines.from_date IS '自哪个营业日起超池';
COMMENT ON COLUMN pass_pool_overflow_lines.pool_cent IS '最不利一张票按份均分后最小的一份可分配池';
COMMENT ON COLUMN pass_pool_overflow_lines.first_segment_cent IS '该版第一段对这张票的应分合计（每份）';
COMMENT ON COLUMN pass_pool_overflow_lines.excess_cent IS '每份超出额＝第一段应分合计−池';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON pass_pool_overflow_applications TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON pass_pool_overflow_lines TO complex_app';
    END IF;
END $$;
