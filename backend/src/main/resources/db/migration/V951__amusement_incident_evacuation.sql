-- 文件版本：V0.01
-- V951：第十八批 EF 段第 475 条 475-R1、475-R2。依据：BSM:1264「发生需要组织退场的设备或项目故障时，须留存故障与阻断时刻、当时场内人数、应急处置经过、
-- 全部人员实际退出时刻、检修结论与恢复审批；场次或营业日结束的系统自动清零不替代人员实际退出记录。」；BSM:1265「在玩人数不允许人工调整」。研发期无存量（UD-07），不回填。
ALTER TABLE amusement_incidents
    ADD COLUMN evacuation_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN onsite_people_count INTEGER,
    ADD CONSTRAINT chk_amusement_incidents_onsite_people CHECK (onsite_people_count >= 0),
    ADD CONSTRAINT chk_amusement_incidents_evacuation_fault CHECK (NOT evacuation_required OR incident_type = 'fault');
ALTER TABLE amusement_incident_actions ADD COLUMN evacuated_at TIMESTAMPTZ;
COMMENT ON COLUMN amusement_incidents.evacuation_required IS '需要组织退场：登记设备故障的人在现场选，处理时可改正；只有设备故障（含登记为整个项目）能为真';
COMMENT ON COLUMN amusement_incidents.onsite_people_count IS '当时场内人数：登记设备故障时系统按发生时刻从入场与出场记录算出，之后不改；其余事件为空';
COMMENT ON COLUMN amusement_incident_actions.evacuated_at IS '本次处理登记的全部人员实际退出时刻，本次处理说明即应急处置经过；一单以最近一次登记的为准';
