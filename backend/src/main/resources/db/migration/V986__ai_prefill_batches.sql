-- 文件版本：V0.01
-- 第 888 条 888-R2 AI 预处理批次。
-- BSM 第 1634 行「由本地 AI 先做一遍预处理、给出建议值和理由……建议值与现有值并排显示，由人工逐条确认或修改，全部确认后才能提交」；
-- PGM 第 899 行「谁发起、谁审批、结果是什么，都要能查到」：建议值、确认值、提交结果逐条留在 rows 里，不删除。
-- 只存建议与确认进度，业务数据照旧由各事项原录入接口写。发起人不加外键：最高权限本人的账号不在 access_users。

CREATE TABLE IF NOT EXISTS ai_prefill_batches (
    id VARCHAR(64) PRIMARY KEY,
    scene VARCHAR(64) NOT NULL,
    target_key VARCHAR(128) NOT NULL,
    owner_user_id VARCHAR(64) NOT NULL,
    merchant_id VARCHAR(64),
    provider_entity_id VARCHAR(64),
    status VARCHAR(32) NOT NULL DEFAULT 'reviewing',
    rows JSONB NOT NULL,
    model VARCHAR(200),
    call_size INTEGER NOT NULL,
    single_failures INTEGER NOT NULL DEFAULT 0,
    confirmed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_ai_prefill_batches_status CHECK (status IN ('reviewing', 'submitting', 'done', 'abandoned')),
    CONSTRAINT chk_ai_prefill_batches_call_size CHECK (call_size > 0)
);
-- 同一人、同一场景、同一对象最多一个没做完的批次，关掉再开接着做。
CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_prefill_batches_open
    ON ai_prefill_batches (owner_user_id, scene, target_key)
 WHERE status IN ('reviewing', 'submitting');

COMMENT ON TABLE ai_prefill_batches IS 'AI 预处理批次（第 888 条；BSM 第 1634 行）：本机 AI 逐条给的建议、人工逐条确认的结果与提交进度；只给发起人本人，审计按操作留痕范围查看';
COMMENT ON COLUMN ai_prefill_batches.scene IS '场景：内部结算价 internal_price';
COMMENT ON COLUMN ai_prefill_batches.target_key IS '对象键：merchant:商户编号 或 entity:经营主体编号';
COMMENT ON COLUMN ai_prefill_batches.owner_user_id IS '发起人账号编号，也是逐条确认的人';
COMMENT ON COLUMN ai_prefill_batches.merchant_id IS '所属商户（对象是商户时）';
COMMENT ON COLUMN ai_prefill_batches.provider_entity_id IS '提供主体（对象是经营主体时）';
COMMENT ON COLUMN ai_prefill_batches.status IS '状态：复核中、提交中、已完成、已放弃';
COMMENT ON COLUMN ai_prefill_batches.rows IS '逐条内容：字段的现有值、建议值、确认值，理由，取建议状态，人工决定与时刻，提交结果编号';
COMMENT ON COLUMN ai_prefill_batches.model IS '给出建议的本机模型名';
COMMENT ON COLUMN ai_prefill_batches.call_size IS '一次送模型几条，超时或答非所问时减半';
COMMENT ON COLUMN ai_prefill_batches.single_failures IS '只剩一条仍取不到建议的连续次数，到 3 次就停';
COMMENT ON COLUMN ai_prefill_batches.confirmed_at IS '全部确认、转提交中的时刻';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON ai_prefill_batches TO complex_app';
        EXECUTE 'REVOKE DELETE ON ai_prefill_batches FROM complex_app';
    END IF;
END $$;
