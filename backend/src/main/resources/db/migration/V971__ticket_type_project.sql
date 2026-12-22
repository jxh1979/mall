-- 文件版本：V0.01
-- 第十八批 EN 段第 581 条 581-R1（PGM:413「所有基础对象都要带“综合体项目归属”。」；PGM:659「所有业务数据默认按项目隔离」）：
--   票种记下所属综合体。建票时选定，或首次发布时按提供方共同经营的综合体（恰好一个）自动记下，定下后不可变（同 bar_id）。
--   可空：通票草稿发布前可为空；已有票种不回填，为空的照旧按酒吧与提供方推导。

ALTER TABLE ticket_types ADD COLUMN project_id VARCHAR(64) NULL REFERENCES projects(id);

CREATE INDEX idx_ticket_types_project_id ON ticket_types(project_id);

COMMENT ON COLUMN ticket_types.project_id IS '所属综合体：建票时选定或首次发布时自动记下，之后不可变；为空按酒吧与权益提供方经营的综合体推导';
