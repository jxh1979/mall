-- 文件版本：V0.01
-- 第 1214 条（ENUM:148「故障当天本人到场、在手机上完成现场登记的持票客人……没有登记的不延期」；BSM:801）：全园故障当天没入园的客人到场自己登记，票即延期。
-- 补偿批次多认「到场登记」一种（系统按故障自动建一条，没有发起岗位）；补偿记录多认「已取消」（解除后才入场的取消资格）。
ALTER TABLE amusement_fault_compensation_batches DROP CONSTRAINT chk_amusement_fault_compensation_batches_event;
ALTER TABLE amusement_fault_compensation_batches ADD CONSTRAINT chk_amusement_fault_compensation_batches_event CHECK (
    (event_type = 'park_wide_fault' AND fault_id IS NOT NULL AND ending_id IS NULL AND session_id IS NULL
        AND initiated_by IS NOT NULL AND initiated_role IS NOT NULL AND initiated_at IS NOT NULL)
 OR (event_type = 'session_early_end' AND fault_id IS NULL AND ending_id IS NOT NULL AND session_id IS NOT NULL)
 OR (event_type = 'safety_restore' AND fault_id IS NULL AND ending_id IS NULL)
 OR (event_type = 'arrival_registration' AND fault_id IS NOT NULL AND ending_id IS NULL AND session_id IS NULL));
-- 同一故障只有一条到场登记批次，两人同时登记撞上时并进同一条。
CREATE UNIQUE INDEX uq_amusement_fault_compensation_batches_arrival
    ON amusement_fault_compensation_batches (fault_id) WHERE event_type = 'arrival_registration';

ALTER TABLE amusement_fault_compensation_items DROP CONSTRAINT chk_amusement_fault_compensation_items_status;
ALTER TABLE amusement_fault_compensation_items ADD CONSTRAINT chk_amusement_fault_compensation_items_status
    CHECK (status IN ('pending', 'issued', 'used', 'cancelled'));
-- 核销、我的票、转赠、退票、到期归集都按「父票＋人份」找延期记录。
CREATE INDEX idx_amusement_fault_compensation_items_extend_slot
    ON amusement_fault_compensation_items (parent_ticket_id, slot_index) WHERE kind = 'extend';
