-- 文件版本：V0.01
-- V853（第十八批 CY 段第 454 条 454-R1／454-R2）：一次性存档条数上限（按综合体配置）与批量存档申请。
-- 依据：BSM:569「逐条存档属日常操作，不用审批；但一次性存档超过后台配置条数的，或整店、整类存档的，须经审批后执行（业务参数，按综合体可配，
--   须同时配置上下限）。」；BSM:521「还必须写明取值的上限与下限，超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线。」；
--   决策台账 DEC-R3B-2026-08-04-35「批量存档要审批：逐条存档仍不用审批，一次性超过配置条数或整店整类存档须审批」。
-- 条数上限不插出厂行（HTML 未给数值，同 DEC-R7-18「无出厂默认」）：未配置的综合体一次多于 1 条即须审批（BatchArchiveLimitService.configuredLimit 为空时按 1 条）。
-- 批量存档申请：单条、最高权限本人与不超上限的当场执行（status=executed）；超上限、整店、整类走统一审批（data.batch_archive），
-- 批准后由申请人执行（BatchArchiveService）。申请人可撤回待审批的申请（status=withdrawn），统一审批里的复核单一并撤掉（第十八批裁决 104 ③）。
-- summary 为申请内容摘要（分类、条数、所选对象名称与店名、上限、整店整类、理由；走审批的即复核单摘要，J454-23）。

CREATE TABLE archive_batch_limit_settings (
    project_id VARCHAR(64) PRIMARY KEY,
    limit_count INTEGER NOT NULL,
    limit_min INTEGER NOT NULL,
    limit_max INTEGER NOT NULL,
    updated_by VARCHAR(64),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_archive_batch_limit_bounds CHECK (limit_min >= 1 AND limit_min <= limit_count AND limit_count <= limit_max)
);

CREATE TABLE archive_batch_requests (
    id VARCHAR(64) PRIMARY KEY,
    project_id VARCHAR(64),
    kind VARCHAR(32) NOT NULL,
    item_ids JSONB NOT NULL,
    item_count INTEGER NOT NULL,
    limit_count INTEGER,
    whole_store_id VARCHAR(64),
    whole_kind BOOLEAN NOT NULL DEFAULT false,
    summary TEXT NOT NULL,
    reason TEXT NOT NULL,
    requested_by VARCHAR(64) NOT NULL,
    review_id VARCHAR(64) UNIQUE,
    status VARCHAR(24) NOT NULL,
    decided_at TIMESTAMPTZ,
    executed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_archive_batch_requests_status CHECK (status IN ('executed', 'pending_approval', 'approved', 'rejected', 'withdrawn'))
);
CREATE INDEX idx_archive_batch_requests_requester ON archive_batch_requests (requested_by, created_at DESC);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON archive_batch_limit_settings TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT, UPDATE, DELETE ON archive_batch_requests TO complex_app';
    END IF;
END $$;
