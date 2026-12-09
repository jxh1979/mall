-- 文件版本：V0.01
-- V856：第十八批 DJ 段准入闸与审批单生命周期（第 557、597 条）。研发阶段无存量（UD-07），不回填。

-- ① 第 557 条（rules-decided 第 2 条「所有的审批当然是遵从这个审批版本对应的那个时间的呀」；第十三批裁决第 5 条「运营编辑后走审批，批准才对客人展示」）：
--    首页内容每次提交发布都记一行版本（同综合体、同提交人、同内容一行，再交只更新提交时间）。审批人按复核单号（发起人＋被拦下那次提交的内容摘要）
--    看到该单被拦下时那一版；同综合体之后另交过不同内容的，旧单写明「之后已另交新稿」。待审稿槽位（customer_home_content_drafts）不动。
CREATE TABLE IF NOT EXISTS customer_home_content_draft_versions (
    project_id VARCHAR(64) NOT NULL REFERENCES projects(id),
    submitted_by VARCHAR(128) NOT NULL,
    content_digest VARCHAR(64) NOT NULL,
    intro TEXT NOT NULL,
    announcement TEXT NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (project_id, submitted_by, content_digest)
);

COMMENT ON TABLE customer_home_content_draft_versions IS '客人端首页内容每次提交发布的版本（第 557 条：每张复核单显示该单被拦下时那一版）';
COMMENT ON COLUMN customer_home_content_draft_versions.project_id IS '综合体项目（projects.id）';
COMMENT ON COLUMN customer_home_content_draft_versions.submitted_by IS '提交人账号';
COMMENT ON COLUMN customer_home_content_draft_versions.content_digest IS '这次提交的请求内容摘要（与准入闸记在复核单上的 blocked_content_digest 同算法，不含提交编号）';
COMMENT ON COLUMN customer_home_content_draft_versions.intro IS '提交的综合体介绍（去首尾空白，同待审稿）';
COMMENT ON COLUMN customer_home_content_draft_versions.announcement IS '提交的活动公告（去首尾空白，未填为空串，同待审稿）';
COMMENT ON COLUMN customer_home_content_draft_versions.submitted_at IS '该版最后一次提交的时间';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON customer_home_content_draft_versions TO complex_app';
    END IF;
END $$;

-- ② 第 597 条（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉……统一审批里的同类申请照此办」；
--    规矩 3 最高权限可以做所有操作）：游乐项目改所属商户申请、商户加经营项目申请没批前可撤回，状态加 withdrawn（已撤回）。
ALTER TABLE amusement_project_merchant_change_requests DROP CONSTRAINT IF EXISTS chk_amusement_project_merchant_change_requests_status;
ALTER TABLE amusement_project_merchant_change_requests ADD CONSTRAINT chk_amusement_project_merchant_change_requests_status
    CHECK (status IN ('pending_approval', 'approved', 'rejected', 'withdrawn'));
COMMENT ON COLUMN amusement_project_merchant_change_requests.status IS 'pending_approval 待审批、approved 已批准（已生效）、rejected 已驳回、withdrawn 已撤回（没批前由申请人本人或最高权限撤回）';

ALTER TABLE merchant_project_requests DROP CONSTRAINT IF EXISTS chk_merchant_project_requests_status;
ALTER TABLE merchant_project_requests ADD CONSTRAINT chk_merchant_project_requests_status
    CHECK (status IN ('pending_approval', 'approved', 'rejected', 'withdrawn'));
COMMENT ON COLUMN merchant_project_requests.status IS 'pending_approval 待审批、approved 已批准（已生效）、rejected 已驳回、withdrawn 已撤回（没批前由申请人本人或最高权限撤回）';
