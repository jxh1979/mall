-- 文件版本：V0.01
-- 第 1058 条 1058-R1 上线流程：每个综合体的人工填写与不适用标记、最高权限本人的上线确认。
-- 依据：BSM「上线前必须指定的工作」：「用不到的项目，写明原因后标为不适用」「系统查不到的，由负责人填写结果并附凭证。全部完成后由最高权限本人确认上线；
--   谁填的、谁确认的、什么时间，都要留痕」；规矩 110。名单写在代码里（GoLiveCatalog），不建名单表；没确认上线不拦任何营业功能。

CREATE TABLE go_live_entries (
    project_id              VARCHAR(64) NOT NULL REFERENCES projects(id),
    item_key                VARCHAR(64) NOT NULL,
    result                  TEXT,
    evidence_attachment_ids JSONB       NOT NULL DEFAULT '[]'::jsonb,
    not_applicable_reason   TEXT,
    filled_by               VARCHAR(64) NOT NULL,
    filled_at               TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (project_id, item_key),
    CONSTRAINT chk_go_live_entries_one_state CHECK (result IS NULL OR not_applicable_reason IS NULL),
    CONSTRAINT chk_go_live_entries_evidence CHECK ((result IS NULL) = (evidence_attachment_ids = '[]'::jsonb))
);
COMMENT ON TABLE go_live_entries IS '上线流程填写：一个综合体一项一行，要么是人工填写的结果与凭证，要么是不适用原因；撤回不适用后两样都为空，按没填算';
COMMENT ON COLUMN go_live_entries.project_id IS '综合体编号（projects.id）';
COMMENT ON COLUMN go_live_entries.item_key IS '名单里的项目键（GoLiveCatalog）';
COMMENT ON COLUMN go_live_entries.result IS '人工项的填写结果；自动核对的项目不填';
COMMENT ON COLUMN go_live_entries.evidence_attachment_ids IS '凭证附件编号（evidence_attachments.id）';
COMMENT ON COLUMN go_live_entries.not_applicable_reason IS '标为不适用的原因';
COMMENT ON COLUMN go_live_entries.filled_by IS '填写、标不适用或撤回的人的账号';
COMMENT ON COLUMN go_live_entries.filled_at IS '填写、标不适用或撤回的时间';

CREATE TABLE go_live_confirmations (
    project_id     VARCHAR(64) PRIMARY KEY REFERENCES projects(id),
    confirmed_by   VARCHAR(64) NOT NULL,
    confirmed_at   TIMESTAMPTZ NOT NULL,
    items_snapshot JSONB       NOT NULL
);
COMMENT ON TABLE go_live_confirmations IS '上线确认：一个综合体一条，由最高权限本人确认，不撤销，也不因后来配置变化失效';
COMMENT ON COLUMN go_live_confirmations.project_id IS '综合体编号（projects.id）';
COMMENT ON COLUMN go_live_confirmations.confirmed_by IS '确认人账号';
COMMENT ON COLUMN go_live_confirmations.confirmed_at IS '确认时间';
COMMENT ON COLUMN go_live_confirmations.items_snapshot IS '确认当时整份名单每一项的状态、填写结果与不适用原因';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON go_live_entries TO complex_app';
        EXECUTE 'GRANT SELECT, INSERT ON go_live_confirmations TO complex_app';
        EXECUTE 'REVOKE DELETE ON go_live_entries FROM complex_app';
        EXECUTE 'REVOKE UPDATE, DELETE ON go_live_confirmations FROM complex_app';
    END IF;
END $$;
