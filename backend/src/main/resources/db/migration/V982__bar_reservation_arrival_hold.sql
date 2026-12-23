-- 文件版本：V0.01
-- V982（第十八批 EI 段第 740 条 740-R1）：订台到店时刻、台位释放原因与酒吧到店顺延时长。
-- 依据：BSM:1063「客人已到店但所选商品未达该台位最低消费、未能开台的，台位预留保持至最晚到店时间届满后顺延后台配置时长（业务参数，按酒吧可配，
--   出厂默认 1 小时，须同时配置上下限）……系统保留其到店记录，并单独记录「到店未达最低消费」原因」；V267「酒吧门店就是商户本身」。
-- 只加列，不回填；两张表已有 complex_app 授权。

ALTER TABLE bar_reservations ADD COLUMN IF NOT EXISTS arrived_at TIMESTAMPTZ;
ALTER TABLE bar_reservations ADD COLUMN IF NOT EXISTS hold_release_reason VARCHAR(64);
ALTER TABLE bar_reservations DROP CONSTRAINT IF EXISTS chk_bar_reservations_hold_release_reason;
ALTER TABLE bar_reservations ADD CONSTRAINT chk_bar_reservations_hold_release_reason
    CHECK (hold_release_reason IS NULL OR hold_release_reason = 'arrived_min_spend_not_met');
COMMENT ON COLUMN bar_reservations.arrived_at IS '客人到店时刻（员工登记到店，或订台人、被邀请的朋友凭动态入场码进场；晚于最晚到店时间的不记）';
COMMENT ON COLUMN bar_reservations.hold_release_reason IS '超时释放台位的单独原因：arrived_min_spend_not_met＝到店未达最低消费；未到店的为空';

-- 到店顺延时长：值与上下限同配（写法同 V521 待清台提醒时限）。未配置＝三列皆空，按出厂 60 分钟。
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS arrived_hold_extension_minutes INTEGER;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS arrived_hold_extension_min_minutes INTEGER;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS arrived_hold_extension_max_minutes INTEGER;
ALTER TABLE merchants DROP CONSTRAINT IF EXISTS chk_merchants_arrived_hold_extension_minutes;
ALTER TABLE merchants ADD CONSTRAINT chk_merchants_arrived_hold_extension_minutes CHECK (
    (arrived_hold_extension_minutes IS NULL AND arrived_hold_extension_min_minutes IS NULL AND arrived_hold_extension_max_minutes IS NULL)
    OR (arrived_hold_extension_minutes IS NOT NULL AND arrived_hold_extension_min_minutes IS NOT NULL AND arrived_hold_extension_max_minutes IS NOT NULL
        AND arrived_hold_extension_min_minutes >= 0
        AND arrived_hold_extension_min_minutes <= arrived_hold_extension_minutes
        AND arrived_hold_extension_minutes <= arrived_hold_extension_max_minutes)
);
COMMENT ON COLUMN merchants.arrived_hold_extension_minutes IS '酒吧客人已到店、未达最低消费没能开台时，台位在最晚到店时间后再保留的分钟数（未配置＝空，按出厂 60；与上下限同配）';
COMMENT ON COLUMN merchants.arrived_hold_extension_min_minutes IS '到店顺延时长已配置下限（分钟，与值、上限同配）';
COMMENT ON COLUMN merchants.arrived_hold_extension_max_minutes IS '到店顺延时长已配置上限（分钟，与值、下限同配）';
