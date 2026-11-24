-- 文件版本：V0.01
-- 第十八批 DA 段第 435 条：游乐项目建后改正所属游乐商户的申请。
-- 第十八批裁决 99②「能改，须审批」：只有游乐公司一侧能办，填理由，经提交人的直接上级批准后生效（最高权限本人直接生效）；
-- 只管改了以后新发生的核销和结算，之前的不动；原引用的内部结算价清掉，要按新商户重新引用。
-- 批准（或最高权限本人提交）才改 amusement_projects.merchant_id 并清空 catalog_item_code；本表只记申请与结论。

CREATE TABLE IF NOT EXISTS amusement_project_merchant_change_requests (
    id VARCHAR(64) PRIMARY KEY,
    amusement_project_id VARCHAR(64) NOT NULL REFERENCES amusement_projects(id),
    project_id VARCHAR(64),
    from_merchant_id VARCHAR(64),
    to_merchant_id VARCHAR(64) NOT NULL REFERENCES merchants(id),
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'pending_approval',
    requested_by VARCHAR(64) NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    review_id VARCHAR(64),
    decided_by VARCHAR(64),
    decided_at TIMESTAMPTZ,
    CONSTRAINT chk_amusement_project_merchant_change_requests_status CHECK (status IN ('pending_approval', 'approved', 'rejected')),
    CONSTRAINT chk_amusement_project_merchant_change_requests_reason CHECK (btrim(reason) <> '')
);
-- 同一游乐项目同时只能有一张待审批的申请。
CREATE UNIQUE INDEX IF NOT EXISTS uq_amusement_project_merchant_change_requests_pending
    ON amusement_project_merchant_change_requests (amusement_project_id)
 WHERE status = 'pending_approval';
CREATE INDEX IF NOT EXISTS idx_amusement_project_merchant_change_requests_review
    ON amusement_project_merchant_change_requests (review_id);

COMMENT ON TABLE amusement_project_merchant_change_requests IS '游乐项目改正所属游乐商户申请（第十八批裁决 99②，须直接上级批准才生效，最高权限本人提交即生效）；生效时改 amusement_projects.merchant_id 并清空 catalog_item_code';
COMMENT ON COLUMN amusement_project_merchant_change_requests.amusement_project_id IS '要改正所属商户的游乐项目（amusement_projects.id）';
COMMENT ON COLUMN amusement_project_merchant_change_requests.project_id IS '申请时游乐项目所在综合体项目（projects.id），供复核单按对象项目判读取范围';
COMMENT ON COLUMN amusement_project_merchant_change_requests.from_merchant_id IS '申请时项目的所属游乐商户';
COMMENT ON COLUMN amusement_project_merchant_change_requests.to_merchant_id IS '改正后的所属游乐商户（须为游乐业态商户）';
COMMENT ON COLUMN amusement_project_merchant_change_requests.review_id IS '统一审批复核单编号（动作类型 amusement.project.merchant_change）；最高权限本人提交即生效的为空';
COMMENT ON COLUMN amusement_project_merchant_change_requests.decided_by IS '作出最终结论的审批人；最高权限本人提交即生效的为本人';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON amusement_project_merchant_change_requests TO complex_app';
    END IF;
END $$;
