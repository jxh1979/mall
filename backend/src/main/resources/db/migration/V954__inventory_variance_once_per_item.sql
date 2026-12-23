-- 文件版本：V0.01
-- 859：账面数是整个库房的合计，同一张盘点单里同一物料只留一条未驳回的差异；按批次登记随之取消。
ALTER TABLE inventory_variance DROP COLUMN batch_no;
CREATE UNIQUE INDEX uq_inventory_variance_stocktake_item
    ON inventory_variance (stocktake_id, item_id) WHERE review_status <> 'rejected';
