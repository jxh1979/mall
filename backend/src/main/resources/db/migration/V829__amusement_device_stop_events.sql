-- 文件版本：V0.01
-- V829：第十八批 CV 段第 443 条 443-R1。依据：决策台账「关键设备停运事件与辅助设备停用事件必须分别记录设备、原因、时间、处置和恢复审批」；
-- BSM:1272「记录巡检、暂停、关闭、故障、超容和游客争议。」；BSM:1271「……停用的设备完成合格巡检后才放行。」；决策台账「……检修完成且经主管确认通过后
-- 才能恢复核销和运行」。游乐设备停运（关键安全设备）与停用（辅助设备）事件落库，只记分级已生效的设备，从没合格巡检过的设备不记（第十八批裁决 97⑤）；另记整项目停止起止（第十八批裁决 97⑥）；由游乐巡检到期作业逐轮补记、置恢复。
-- 研发阶段无存量（UD-07）。
CREATE TABLE IF NOT EXISTS amusement_device_stop_events (
    id VARCHAR(64) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL REFERENCES amusement_projects (id) ON DELETE CASCADE,
    device_id VARCHAR(64) NOT NULL REFERENCES amusement_devices (id) ON DELETE CASCADE,
    device_code VARCHAR(128) NOT NULL,
    stop_kind VARCHAR(16) NOT NULL,
    reasons JSONB NOT NULL,
    stopped_at TIMESTAMPTZ NOT NULL,
    project_stopped BOOLEAN NOT NULL,
    project_stop_started_at TIMESTAMPTZ,
    project_stop_ended_at TIMESTAMPTZ,
    judgement_id VARCHAR(64),
    recorded_at TIMESTAMPTZ NOT NULL,
    recovered_at TIMESTAMPTZ,
    recovery_inspection_id VARCHAR(64),
    recovery_approved_by VARCHAR(128),
    CONSTRAINT chk_amusement_device_stop_events_kind CHECK (stop_kind IN ('critical', 'auxiliary')),
    CONSTRAINT chk_amusement_device_stop_events_reasons CHECK (jsonb_typeof(reasons) = 'array' AND jsonb_array_length(reasons) > 0)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_amusement_device_stop_events_open ON amusement_device_stop_events (device_id) WHERE recovered_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_amusement_device_stop_events_project ON amusement_device_stop_events (project_id, stopped_at DESC);
COMMENT ON TABLE amusement_device_stop_events IS '游乐设备停运与停用事件：critical 关键设备停运、auxiliary 辅助设备停用；一台设备同时只有一条未恢复事件；从没合格巡检过的设备不记（第十八批裁决 97⑤）；另记整项目停止起止（97⑥）';
COMMENT ON COLUMN amusement_device_stop_events.reasons IS '停用原因：expired 巡检超期、inspection_failed 巡检不合格、fault 设备故障（同一事件内取并集）';
COMMENT ON COLUMN amusement_device_stop_events.stopped_at IS '停用起点（业务时刻：超期到期时刻、不合格巡检建立时刻、故障登记时刻（阻断时间）中最早者）';
COMMENT ON COLUMN amusement_device_stop_events.project_stopped IS '最后一次处置：真＝整个项目停止新增核销并停止运行（关键设备依赖或另有关键设备停用；辅助设备停用后没有判定「可继续运行」），假＝只停该台';
COMMENT ON COLUMN amusement_device_stop_events.project_stop_started_at IS '整项目停止运行起点（只记第一次）：辅助设备、依赖的关键设备取停用起点；不依赖的关键设备取另一台关键设备也停用的时刻；从没整项目停过为空';
COMMENT ON COLUMN amusement_device_stop_events.project_stop_ended_at IS '整项目停止运行解除（只记最后一次）：辅助设备取由停止改为可继续运行的那条判定时刻（重复判可继续运行不改），不依赖的关键设备取另一台关键设备恢复时刻，恢复时仍整项目停的取恢复时刻；起点非空而解除为空＝仍整项目停止';
COMMENT ON COLUMN amusement_device_stop_events.judgement_id IS '辅助设备停用起点之后最新一条「能否继续运行」判定';
COMMENT ON COLUMN amusement_device_stop_events.recovered_at IS '恢复时刻（放行条件最后满足的时刻）；为空表示仍停用';
COMMENT ON COLUMN amusement_device_stop_events.recovery_inspection_id IS '恢复所依的合格巡检（含故障的取放行所认的那条：故障之后填写并经确认的检修，其填写之后的合格巡检；其余取停用起点之后最早生效的一条（批准恢复的取批准时刻，否则提交时刻）；原因含巡检不合格的取该设备码批准恢复营业时刻不早于停用起点、批准最晚的那张设备级巡检）';
COMMENT ON COLUMN amusement_device_stop_events.recovery_approved_by IS '恢复审批人：故障停用取检修确认人，巡检不合格取批准恢复营业人，不需批准的为空';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON amusement_device_stop_events TO complex_app';
    END IF;
END $$;
