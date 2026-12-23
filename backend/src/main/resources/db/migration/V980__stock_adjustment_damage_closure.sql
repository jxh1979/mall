-- 文件版本：V0.01
-- V980：报损单按毫升报已开瓶余量、登记人、照片视频分栏、批次扣减明细、废弃前财务确认、主管更正（第 570、572、794 条）。
-- 依据：BSM:1197、ENUM:164「实物废弃环节两种情形均须留存现场视频与照片，并经该酒吧对应的财务业务伙伴确认后方可废弃」。
-- 不回填：旧单的登记人与照片视频分栏为空。

ALTER TABLE inventory_stock_adjustments
    ADD COLUMN volume_ml INTEGER,
    ADD COLUMN created_by VARCHAR(64),
    ADD COLUMN photo_attachment_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN video_attachment_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN consumed_batches JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN evidence_added_by JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN disposal_confirmed_by VARCHAR(64),
    ADD COLUMN disposal_confirmed_at TIMESTAMPTZ,
    ADD COLUMN disposal_confirm_note TEXT,
    ADD COLUMN corrected_by VARCHAR(64),
    ADD COLUMN corrected_at TIMESTAMPTZ,
    ADD COLUMN correction_reason TEXT,
    ADD COLUMN corrects_adjustment_id VARCHAR(64) REFERENCES inventory_stock_adjustments(id);

-- 按瓶报的瓶数大于 0、不带毫升；报已开瓶余量的瓶数为 0、必须带毫升（不写 IS NOT NULL 时空值会被放行）。
ALTER TABLE inventory_stock_adjustments DROP CONSTRAINT chk_inventory_stock_adjustments_quantity;
ALTER TABLE inventory_stock_adjustments ADD CONSTRAINT chk_inventory_stock_adjustments_quantity
    CHECK ((quantity > 0 AND volume_ml IS NULL) OR (quantity = 0 AND volume_ml IS NOT NULL AND volume_ml > 0));

COMMENT ON COLUMN inventory_stock_adjustments.volume_ml IS '报损毫升：只扣该库位已开瓶余量；按瓶报损为空';
COMMENT ON COLUMN inventory_stock_adjustments.created_by IS '登记人账号';
COMMENT ON COLUMN inventory_stock_adjustments.photo_attachment_ids IS '现场照片附件编号';
COMMENT ON COLUMN inventory_stock_adjustments.video_attachment_ids IS '现场视频附件编号';
COMMENT ON COLUMN inventory_stock_adjustments.consumed_batches IS '即时扣减时逐个批次扣了多少：[{"batch_id","quantity"}]，更正冲回时按此加回';
COMMENT ON COLUMN inventory_stock_adjustments.evidence_added_by IS '补传过照片视频的账号；更正出来的单另带原单的登记人与补传人；都不能再以财务身份确认';
COMMENT ON COLUMN inventory_stock_adjustments.disposal_confirmed_by IS '废弃前财务确认人账号';
COMMENT ON COLUMN inventory_stock_adjustments.disposal_confirmed_at IS '废弃前财务确认时刻';
COMMENT ON COLUMN inventory_stock_adjustments.disposal_confirm_note IS '废弃前财务确认说明（选填）';
COMMENT ON COLUMN inventory_stock_adjustments.corrected_by IS '更正人账号';
COMMENT ON COLUMN inventory_stock_adjustments.corrected_at IS '更正时刻';
COMMENT ON COLUMN inventory_stock_adjustments.correction_reason IS '更正理由';
COMMENT ON COLUMN inventory_stock_adjustments.corrects_adjustment_id IS '本单所更正的原报损单';
