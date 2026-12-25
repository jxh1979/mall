-- 文件版本：V0.01
-- 第 1121 条（ENUM:202「两者与渠道对账单不符的由渠道限期说明（限期为业务参数，按渠道可配，出厂默认 1 个工作日，须同时配置上下限）；渠道逾期未说明的，按本表「差异处理状态」条的终局出口处理」）。
-- 研发阶段无存量，不回填。

-- ① 停留时限的阶段多十个渠道（值为「channel:渠道码」），同一张表按项目、按渠道配说明期限
ALTER TABLE finance_reconciliation_stage_limits
    DROP CONSTRAINT chk_frsl_stage;
ALTER TABLE finance_reconciliation_stage_limits
    ADD CONSTRAINT chk_frsl_stage CHECK (stage IN ('pending_identification', 'pending_handling',
        'channel:wechat', 'channel:alipay', 'channel:unionpay', 'channel:aggregate_pay', 'channel:pos',
        'channel:meituan', 'channel:dianping', 'channel:douyin', 'channel:koubei', 'channel:eleme'));

-- ② 差异上记请哪个渠道说明、什么时候请、什么时候到期、有没有提醒过、渠道怎么说
ALTER TABLE finance_reconciliation_differences
    ADD COLUMN explanation_channel VARCHAR(32),
    ADD COLUMN explanation_requested_at TIMESTAMPTZ,
    ADD COLUMN explanation_due_at TIMESTAMPTZ,
    ADD COLUMN explanation_reminded_at TIMESTAMPTZ,
    ADD COLUMN channel_explanation VARCHAR(1000);
ALTER TABLE finance_reconciliation_differences
    ADD CONSTRAINT chk_frd_explanation CHECK (num_nonnulls(explanation_channel, explanation_requested_at, explanation_due_at) = 3
        OR num_nonnulls(explanation_channel, explanation_requested_at, explanation_due_at, explanation_reminded_at, channel_explanation) = 0);
COMMENT ON COLUMN finance_reconciliation_differences.explanation_channel IS '请哪个渠道说明，没请过为空';
COMMENT ON COLUMN finance_reconciliation_differences.explanation_due_at IS '请说明时按当时期限算好的到期时刻，之后改期限不影响';
COMMENT ON COLUMN finance_reconciliation_differences.explanation_reminded_at IS '逾期没说明提醒过负责人的时刻，只提醒一次';
COMMENT ON COLUMN finance_reconciliation_differences.channel_explanation IS '财务登记的渠道说明内容，渠道没说明为空';
