-- 文件版本：V0.01
-- 通票安全事件可以驳回、登记人批准前可以撤回（PGM:528「任一节点驳回则整单退回起草人」「尚未批准的申请可由申请人主动撤回，相关待批任务同步撤下并保留记录」）。
-- 记下办理人、时刻与说明；已驳回、已撤回的不占「同一人份只退一次、同一次入场只恢复一次」的名额。研发阶段无存量（UD-07），不回填。
ALTER TABLE ticket_safety_events
    ADD COLUMN closed_by VARCHAR(64),
    ADD COLUMN closed_at TIMESTAMPTZ,
    ADD COLUMN close_reason TEXT,
    DROP CONSTRAINT chk_ticket_safety_events_status,
    ADD CONSTRAINT chk_ticket_safety_events_status CHECK (status IN ('pending', 'approved', 'rejected', 'withdrawn')),
    ADD CONSTRAINT chk_ticket_safety_events_closed CHECK (status NOT IN ('rejected', 'withdrawn') OR (closed_by IS NOT NULL AND closed_at IS NOT NULL)),
    ADD CONSTRAINT chk_ticket_safety_events_reject_reason CHECK (status <> 'rejected' OR close_reason IS NOT NULL);
COMMENT ON COLUMN ticket_safety_events.closed_by IS '驳回人或撤回人';
COMMENT ON COLUMN ticket_safety_events.closed_at IS '驳回或撤回时刻';
COMMENT ON COLUMN ticket_safety_events.close_reason IS '驳回说明（必填）或撤回说明（可空）';

DROP INDEX uq_ticket_safety_events_refund_share;
CREATE UNIQUE INDEX uq_ticket_safety_events_refund_share
    ON ticket_safety_events (parent_ticket_id, slot_index) WHERE outcome = 'refund' AND status NOT IN ('rejected', 'withdrawn');
DROP INDEX uq_ticket_safety_events_restore_entry;
CREATE UNIQUE INDEX uq_ticket_safety_events_restore_entry
    ON ticket_safety_events (entry_verification_id) WHERE outcome = 'restore' AND status NOT IN ('rejected', 'withdrawn');

-- 第 1240 条：单人通票误刷冲正后换天来用掉的，到期归集按差额冲回已入账的未核销份额，连同那一份通路费；这两处因此允许负数，其余金额照旧不许。
ALTER TABLE settlement_transactions
    DROP CONSTRAINT chk_st_amount,
    ADD CONSTRAINT chk_st_amount CHECK (
        (transaction_type = 'verification_reversed'
            AND verified_amount_cent <= 0 AND unverified_amount_cent <= 0 AND allocated_revenue_cent <= 0
            AND discount_amount_cent <= 0 AND gift_cost_cent <= 0)
        OR (transaction_type <> 'verification_reversed'
            AND verified_amount_cent >= 0 AND allocated_revenue_cent >= 0
            AND (unverified_amount_cent >= 0 OR transaction_type = 'unverified_expired')
            AND discount_amount_cent >= 0 AND gift_cost_cent >= 0)
    );
ALTER TABLE ticket_route_fee_parts
    DROP CONSTRAINT chk_trfp_part,
    ADD CONSTRAINT chk_trfp_part CHECK (part_cent <> 0);
COMMENT ON COLUMN ticket_route_fee_parts.part_cent IS '这一份的票款额（到期未核销份额冲回为负）';
