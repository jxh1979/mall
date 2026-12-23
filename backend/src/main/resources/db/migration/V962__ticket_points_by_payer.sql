-- 文件版本：V0.01
-- 第 884 条 884-R1（BSM:746「票务积分在付款成功时……记录付款人、付款时点、适用规则版本和本次积分数值，并进入待确认」「票务成长值归实际使用的会员」；规矩 83）：
-- 票务奖励一行拆成两类——积分行归付款人、付款时写，还没有核销；成长值行归实际使用的会员、核销时写，直接已确认。use_count＝本行含几次份。
ALTER TABLE ticket_use_rewards
    ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'growth',
    ADD COLUMN paid_at TIMESTAMPTZ,
    ADD COLUMN use_count INTEGER NOT NULL DEFAULT 1 CHECK (use_count > 0),
    ALTER COLUMN verification_id DROP NOT NULL,
    ALTER COLUMN verified_at DROP NOT NULL,
    ALTER COLUMN points_rule_id DROP NOT NULL,
    ALTER COLUMN growth_rule_id DROP NOT NULL,
    ALTER COLUMN wait_rule_id DROP NOT NULL,
    ALTER COLUMN waiting_hours DROP NOT NULL,
    ALTER COLUMN available_at DROP NOT NULL,
    -- 旧行积分与成长值混在一行，不回头校验。
    ADD CONSTRAINT ck_ticket_use_rewards_kind CHECK (
        (kind = 'points' AND growth = 0 AND verification_id IS NULL AND paid_at IS NOT NULL AND points_rule_id IS NOT NULL
            AND wait_rule_id IS NOT NULL AND waiting_hours IS NOT NULL AND available_at IS NOT NULL)
        OR (kind = 'growth' AND points = 0 AND status <> 'pending' AND verification_id IS NOT NULL AND verified_at IS NOT NULL
            AND growth_rule_id IS NOT NULL)) NOT VALID;
ALTER TABLE ticket_use_rewards ALTER COLUMN kind DROP DEFAULT;

DROP INDEX uq_ticket_reward_active_use;
CREATE UNIQUE INDEX uq_ticket_reward_active_use ON ticket_use_rewards(kind, parent_ticket_id, slot_index, use_index)
    WHERE status IN ('pending', 'confirmed');
