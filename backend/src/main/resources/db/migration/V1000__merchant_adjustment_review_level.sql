-- 文件版本：V0.01
-- V1000（第 1100 条 1100-R12）：酒吧账单调整的复核层级按酒吧可配，连同上下限。
-- 依据：BSM:2019「免单、需业务审批的退款、调账按可配置层级主管复核（业务参数，按酒吧可配，须同时配置上下限）」。
-- 只加列，不回填；没配＝三列皆空，照现在的上一级送审。

ALTER TABLE merchants ADD COLUMN adjustment_review_level INTEGER, ADD COLUMN adjustment_review_min_level INTEGER,
    ADD COLUMN adjustment_review_max_level INTEGER;
ALTER TABLE merchants ADD CONSTRAINT chk_merchants_adjustment_review_level CHECK (
    num_nulls(adjustment_review_level, adjustment_review_min_level, adjustment_review_max_level) = 3
    OR (num_nulls(adjustment_review_level, adjustment_review_min_level, adjustment_review_max_level) = 0
        AND 1 <= adjustment_review_min_level AND adjustment_review_level BETWEEN adjustment_review_min_level AND adjustment_review_max_level
        AND adjustment_review_max_level <= 3));
COMMENT ON COLUMN merchants.adjustment_review_level IS '酒吧账单调整（免单、账单退款、挂账、补记服务费）的复核层级：1 上一级、2 上两级、3 最高权限；空＝没配，按上一级';
COMMENT ON COLUMN merchants.adjustment_review_min_level IS '账单调整复核层级下限，1～3，与层级、上限同配';
COMMENT ON COLUMN merchants.adjustment_review_max_level IS '账单调整复核层级上限，1～3，与层级、下限同配';
