-- 文件版本：V0.01
-- V831：第十八批 CV 段第 444 条（第十八批裁决 97⑮：2026-12-04 操作员答复 15 J444-26，更正为「主管可以修改登记的设备」；裁决 97⑩：设备故障另可选「整个项目」）。
-- 游乐事故处置记录加 device_changed（主管修改设备故障的登记设备）与前后设备码，空＝整个项目。研发期无存量（UD-07），不回填。
-- 第十八批裁决 97⑭（答复 14 J444-34「主管批准恢复营业」）：处置记录再加 reopen_approved（事故暂停后主管批准恢复营业，事故单状态不变）；
-- 批准恢复营业挂准入闸 amusement.reopen / amusement_incident，触碰越界空间先卡住、上两级复核（BSM:1301，同 V099 检修确认、事故关闭）。
ALTER TABLE amusement_incident_actions ADD COLUMN from_device_id VARCHAR(64), ADD COLUMN to_device_id VARCHAR(64);
COMMENT ON COLUMN amusement_incident_actions.from_device_id IS 'device_changed 的改前登记设备码，空＝整个项目';
COMMENT ON COLUMN amusement_incident_actions.to_device_id IS 'device_changed 的改后登记设备码，空＝整个项目';

ALTER TABLE amusement_incident_actions DROP CONSTRAINT IF EXISTS chk_amusement_incident_actions_type;
ALTER TABLE amusement_incident_actions ADD CONSTRAINT chk_amusement_incident_actions_type
    CHECK (action_type IN ('created', 'commented', 'status_changed', 'closed', 'device_changed', 'reopen_approved'));

INSERT INTO supervisor_review_policies
    (policy_code, action_type, object_type, trigger_mode, outcome, approval_level, required_level, enabled)
VALUES
    ('amusement_incident_reopen_over_space', 'amusement.reopen', 'amusement_incident', 'over_space', 'block', 'two_levels_up', 3, true)
ON CONFLICT (policy_code) DO NOTHING;
