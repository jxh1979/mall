-- 文件版本：V0.01
-- V1055（第十八批 GV 段第 1122 条）：现场整单打折。
-- 依据：BSM:1070「最高折扣额度设下限，含代金券与打折券在内一律不得低于该下限（安全阈值，按项目可配，调整须最高权限审批并留痕，出厂默认八折，须同时配置
--   上下限）」「最高折扣额度可按岗位分档配置（业务参数，按项目可配，出厂默认各授权岗位一致为八折，须同时配置上下限）」「现场打折必须选择原因分类：招待、
--   客诉补偿、活动执行、员工亲友、其他（枚举项业务参数，按项目可配）」；BSM:521「所有涉及钱的配置一律版本化」。

-- ① 折扣下限、岗位分档、原因分类，按版本留存。
CREATE TABLE bar_discount_rules (
    id                             VARCHAR(48)  PRIMARY KEY,
    project_id                     VARCHAR(64)  REFERENCES projects(id),
    floor_bps                      INTEGER      NOT NULL,
    min_floor_bps                  INTEGER,
    max_floor_bps                  INTEGER,
    store_manager_bps              INTEGER      NOT NULL,
    owner_bps                      INTEGER      NOT NULL,
    marketing_head_bps             INTEGER      NOT NULL,
    night_duty_manager_bps         INTEGER      NOT NULL,
    entertainment_company_head_bps INTEGER      NOT NULL,
    project_head_or_above_bps      INTEGER      NOT NULL,
    reason_categories              TEXT[]       NOT NULL CHECK (cardinality(reason_categories) > 0),
    effective_from                 DATE,
    status                         VARCHAR(16)  NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'inactive', 'scheduled')),
    is_draft                       BOOLEAN      NOT NULL DEFAULT TRUE,
    updated_by                     VARCHAR(64),
    updated_at                     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_bdr_bounds_pair CHECK ((min_floor_bps IS NULL) = (max_floor_bps IS NULL)),
    CONSTRAINT chk_bdr_effective CHECK (project_id IS NULL OR effective_from IS NOT NULL),
    CONSTRAINT chk_bdr_values CHECK (
        1 <= COALESCE(min_floor_bps, 1) AND COALESCE(min_floor_bps, 1) <= floor_bps
        AND floor_bps <= LEAST(store_manager_bps, owner_bps, marketing_head_bps, night_duty_manager_bps, entertainment_company_head_bps, project_head_or_above_bps)
        AND GREATEST(store_manager_bps, owner_bps, marketing_head_bps, night_duty_manager_bps, entertainment_company_head_bps, project_head_or_above_bps)
            <= COALESCE(max_floor_bps, 10000)
        AND COALESCE(max_floor_bps, 10000) <= 10000)
);
CREATE UNIQUE INDEX uq_bdr_scope ON bar_discount_rules (COALESCE(project_id, '__DEFAULT__'), is_draft) WHERE status = 'active';

COMMENT ON TABLE bar_discount_rules IS '酒吧现场打折规则：一个综合体一份，没配的用出厂那一行；折数一律是最低付几成的万分比，八折记 8000，10000 是不打折';
COMMENT ON COLUMN bar_discount_rules.project_id IS '综合体编号（projects.id）；空是全平台出厂';
COMMENT ON COLUMN bar_discount_rules.floor_bps IS '折扣下限：现场打折连同代金券、打折券，客人至少付到这个比例；只管卡座、包厢与散台';
COMMENT ON COLUMN bar_discount_rules.min_floor_bps IS '下限与各岗位最低折能填的最低值；出厂行为空';
COMMENT ON COLUMN bar_discount_rules.max_floor_bps IS '下限与各岗位最低折能填的最高值；出厂行为空';
COMMENT ON COLUMN bar_discount_rules.store_manager_bps IS '店长最低能打到';
COMMENT ON COLUMN bar_discount_rules.owner_bps IS '主理人最低能打到';
COMMENT ON COLUMN bar_discount_rules.marketing_head_bps IS '营销负责人最低能打到';
COMMENT ON COLUMN bar_discount_rules.night_duty_manager_bps IS '夜班值班经理最低能打到';
COMMENT ON COLUMN bar_discount_rules.entertainment_company_head_bps IS '娱乐平台公司负责人最低能打到';
COMMENT ON COLUMN bar_discount_rules.project_head_or_above_bps IS '项目负责人及更高层级最低能打到';
COMMENT ON COLUMN bar_discount_rules.reason_categories IS '现场打折可选的原因分类';
COMMENT ON COLUMN bar_discount_rules.effective_from IS '生效起始日期；出厂行为空';
COMMENT ON COLUMN bar_discount_rules.status IS 'active 在用（或在审草案）、scheduled 已批准待生效、inactive 已被新版本替换或撤回';
COMMENT ON COLUMN bar_discount_rules.is_draft IS '是否在审草案';
COMMENT ON COLUMN bar_discount_rules.updated_by IS '起草人；批准后为批准人';

INSERT INTO bar_discount_rules (id, floor_bps, store_manager_bps, owner_bps, marketing_head_bps, night_duty_manager_bps, entertainment_company_head_bps,
        project_head_or_above_bps, reason_categories, is_draft)
VALUES ('bdr_default', 8000, 8000, 8000, 8000, 8000, 8000, 8000, ARRAY['招待', '客诉补偿', '活动执行', '员工亲友', '其他'], FALSE);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON bar_discount_rules TO complex_app';
        EXECUTE 'REVOKE DELETE ON bar_discount_rules FROM complex_app';
    END IF;
END $$;

-- ② 账单调整多两类：现场打折、现场打折改回。refunded_at 的约束对非退款类型已要求为空，不重建。
ALTER TABLE bar_bill_adjustments DROP CONSTRAINT chk_bar_bill_adjustment_type;
ALTER TABLE bar_bill_adjustments
    ADD CONSTRAINT chk_bar_bill_adjustment_type CHECK (
        adjustment_type IN (
            'service_fee', 'min_spend_top_up', 'on_account', 'waiver', 'refund',
            'waiver_reversal', 'refund_reversal',
            'min_spend_retained', 'min_spend_retained_applied',
            'on_site_discount', 'on_site_discount_reversal'
        )
    );

-- ③ 合单时各桌带来的优惠各记各的；打过折的账单按钱退，另记退掉的商品打折前是多少（低消进度、留款看打折前）。
ALTER TABLE bar_payroll_collection_links ADD COLUMN discount_cent BIGINT NOT NULL DEFAULT 0 CHECK (discount_cent >= 0);
ALTER TABLE bar_payroll_refund_lines ADD COLUMN goods_cent BIGINT CHECK (goods_cent >= amount_cent);
COMMENT ON COLUMN bar_payroll_collection_links.discount_cent IS '这张收款账单的优惠里，这张原账单名下的那份；合单、拆单、合单后整单打折时记，合计比账单优惠少的部分（结账用的券）按各桌净额分';
COMMENT ON COLUMN bar_payroll_refund_lines.goods_cent IS '退掉的商品打折前的金额；和退款额一样的、服务费和小费为空';

-- ④ 营销负责人、项目负责人及更高层级没有现成的认法，靠持码认；另外四类岗位不用授码。
INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status)
VALUES ('bar.bill.on_site_discount', '当场给予现场打折（营销负责人、项目负责人及更高层级）', 'bar', 'high', TRUE, 'active');

INSERT INTO role_permissions (role_id, permission_code)
VALUES ('role_platform_admin', 'bar.bill.on_site_discount');
