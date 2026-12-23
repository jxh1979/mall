-- 文件版本：V0.01
-- V983（第十八批 EI 段第 742 条 742-R1）：订台最终没开台时，已凭入场码进场的成员（订台人与被邀请的朋友）转异常复核。
-- 依据：BSM:1037「已入场的被邀请人保留入场记录并转异常复核，系统不自动向其补收票款，也不撤销其与本次订台无关的其他入场资格」；
--   ENUM:221「必须由主管在系统内选择“更正后恢复”或“作废并冲正”两种方式之一处置，填写原因并留痕」。
-- 只加列，不回填；入场状态与入场时间不动。处置沿用酒吧账单异常的权限，权限中文名补上这一项。

ALTER TABLE bar_reservation_invitation_members ADD COLUMN IF NOT EXISTS review_status VARCHAR(32);
ALTER TABLE bar_reservation_invitation_members ADD COLUMN IF NOT EXISTS review_cause VARCHAR(32);
ALTER TABLE bar_reservation_invitation_members ADD COLUMN IF NOT EXISTS review_reason TEXT;
ALTER TABLE bar_reservation_invitation_members ADD COLUMN IF NOT EXISTS reviewed_by VARCHAR(64);
ALTER TABLE bar_reservation_invitation_members ADD COLUMN IF NOT EXISTS reviewed_at TIMESTAMPTZ;
ALTER TABLE bar_reservation_invitation_members DROP CONSTRAINT IF EXISTS chk_bar_invitation_member_review_status;
ALTER TABLE bar_reservation_invitation_members ADD CONSTRAINT chk_bar_invitation_member_review_status
    CHECK (review_status IS NULL OR review_status IN ('pending', 'restored', 'voided_reversed'));
ALTER TABLE bar_reservation_invitation_members DROP CONSTRAINT IF EXISTS chk_bar_invitation_member_review_cause;
ALTER TABLE bar_reservation_invitation_members ADD CONSTRAINT chk_bar_invitation_member_review_cause
    CHECK (review_cause IS NULL OR review_cause IN ('cancelled', 'timeout_released', 'arrived_min_spend_not_met'));
COMMENT ON COLUMN bar_reservation_invitation_members.review_status IS '已入场未开台复核：pending＝待复核，restored＝更正后恢复，voided_reversed＝作废并冲正；空＝不需要复核';
COMMENT ON COLUMN bar_reservation_invitation_members.review_cause IS '订台没开台的原因：cancelled＝订台取消，timeout_released＝超时释放，arrived_min_spend_not_met＝到店未达最低消费';
COMMENT ON COLUMN bar_reservation_invitation_members.review_reason IS '主管处置时填写的原因';
COMMENT ON COLUMN bar_reservation_invitation_members.reviewed_by IS '处置人账号';
COMMENT ON COLUMN bar_reservation_invitation_members.reviewed_at IS '处置时间';

UPDATE permissions SET permission_name = '处置酒吧账单异常与已入场未开台复核（更正后恢复或作废并冲正）' WHERE permission_code = 'bar.bill.anomaly.resolve';
