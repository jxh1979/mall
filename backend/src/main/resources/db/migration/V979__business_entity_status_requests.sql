-- 文件版本：V0.01
-- 第 775 条 775-R2 公司（经营主体）改状态申请。
-- ENUM 第 238 行「商户/运营主体状态：待准入、正常、暂停、终止、归档、黑名单」「暂停与列入黑名单由运营部门决定」；规矩 101：暂停、列入黑名单只要运营部门同意，
-- 其余目标状态由提交人的直接上级批准；规矩 3 最高权限本人提交即生效；规矩 48 没批的能撤回。
-- 批准（或最高权限本人提交）才改 business_entities.status；本表只记申请与结论。

CREATE TABLE IF NOT EXISTS business_entity_status_requests (
    id VARCHAR(64) PRIMARY KEY,
    business_entity_id VARCHAR(64) NOT NULL REFERENCES business_entities(id),
    from_status VARCHAR(32) NOT NULL,
    to_status VARCHAR(32) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'pending_approval',
    review_id VARCHAR(64),
    requested_by VARCHAR(64) NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_by VARCHAR(64),
    decided_at TIMESTAMPTZ,
    CONSTRAINT chk_business_entity_status_requests_to_status
        CHECK (to_status IN ('pending_admission', 'active', 'suspended', 'terminated', 'blacklisted')),
    CONSTRAINT chk_business_entity_status_requests_status CHECK (status IN ('pending_approval', 'approved', 'rejected', 'withdrawn')),
    CONSTRAINT chk_business_entity_status_requests_reason CHECK (btrim(reason) <> '')
);
-- 同一家公司同时只能有一张待审批的申请。
CREATE UNIQUE INDEX IF NOT EXISTS uq_business_entity_status_requests_pending
    ON business_entity_status_requests (business_entity_id)
 WHERE status = 'pending_approval';
CREATE INDEX IF NOT EXISTS idx_business_entity_status_requests_review ON business_entity_status_requests (review_id);

COMMENT ON TABLE business_entity_status_requests IS '公司（经营主体）改状态申请（第 775 条；规矩 101 暂停与列入黑名单只要运营部门同意，其余由提交人直接上级批准，最高权限本人提交即生效）；生效时改 business_entities.status';
COMMENT ON COLUMN business_entity_status_requests.business_entity_id IS '要改状态的公司（business_entities.id）';
COMMENT ON COLUMN business_entity_status_requests.from_status IS '申请时公司的状态';
COMMENT ON COLUMN business_entity_status_requests.to_status IS '申请改成的状态：待准入、正常、暂停、终止、黑名单';
COMMENT ON COLUMN business_entity_status_requests.reason IS '申请理由（必填）';
COMMENT ON COLUMN business_entity_status_requests.status IS '申请状态：待审批、已批准、已驳回、已撤回';
COMMENT ON COLUMN business_entity_status_requests.review_id IS '统一审批复核单编号（动作类型 governance.business_entity.suspend 或 governance.business_entity.status_change）；最高权限本人提交即生效的为空';
COMMENT ON COLUMN business_entity_status_requests.requested_by IS '申请人账号编号';
COMMENT ON COLUMN business_entity_status_requests.decided_by IS '作出最终结论的审批人；最高权限本人提交即生效的为本人，撤回的为空';

-- 运营审核线（与 V494 业务审核线同形：出厂最低起点 1，起点人由平台管理员按实际组织填写）。
INSERT INTO approval_lines (line_code, line_name, min_start_rank, entry_user_id, status)
VALUES ('operation_review', '运营审核线', 1, NULL, 'active')
ON CONFLICT (line_code) DO NOTHING;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON business_entity_status_requests TO complex_app';
    END IF;
END $$;
