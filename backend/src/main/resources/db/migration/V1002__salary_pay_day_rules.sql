-- 文件版本：V0.01
-- V1002 / 第 1102 条 1102-R1（BSM:1071「薪资发放日由后台配置（业务参数，按项目可配，须同时配置上下限），不得迟于次月 15 日」；BSM:521 上下限与生效起始日）：
--   付账日规则表加一类「发薪日」（kind=salary），按综合体填，提交加审批沿用本表现有流程。发薪日和它的上下限借用出账日三列；其余两类的约束不变。
ALTER TABLE internal_pay_day_rules DROP CONSTRAINT internal_pay_day_rules_kind_check;
ALTER TABLE internal_pay_day_rules ADD CONSTRAINT internal_pay_day_rules_kind_check
    CHECK (kind IN ('pay_days', 'route', 'salary'));
ALTER TABLE internal_pay_day_rules DROP CONSTRAINT chk_merchant_statement_scope;
ALTER TABLE internal_pay_day_rules ADD CONSTRAINT chk_merchant_statement_scope CHECK (
    CASE WHEN kind = 'salary' THEN
        project_id IS NOT NULL AND btrim(project_id) <> '' AND statement_day IS NOT NULL
        AND min_statement_day IS NOT NULL AND max_statement_day IS NOT NULL
        AND 1 <= min_statement_day AND min_statement_day <= statement_day
        AND statement_day <= max_statement_day AND max_statement_day <= 15
        AND route IS NULL AND pay_slot IS NULL AND day_1 IS NULL AND day_2 IS NULL AND day_3 IS NULL
    WHEN kind = 'route' AND route IN ('merchant_fee', 'turnover_rent') THEN
        project_id IS NOT NULL AND btrim(project_id) <> '' AND statement_day IS NOT NULL AND pay_slot IS NOT NULL
        AND min_statement_day IS NOT NULL AND max_statement_day IS NOT NULL
        AND 1 <= min_statement_day AND min_statement_day <= statement_day
        AND statement_day <= max_statement_day AND max_statement_day <= 28
    ELSE project_id IS NULL AND min_statement_day IS NULL AND max_statement_day IS NULL END
);
COMMENT ON COLUMN internal_pay_day_rules.kind IS '类别：pay_days 三个付账日，route 钱路指派，salary 发薪日';
COMMENT ON COLUMN internal_pay_day_rules.statement_day IS '钱路指派行为次月出账日；发薪日行为次月几日发薪';
COMMENT ON COLUMN internal_pay_day_rules.min_statement_day IS '出账日下限；发薪日行为发薪日下限';
COMMENT ON COLUMN internal_pay_day_rules.max_statement_day IS '出账日上限；发薪日行为发薪日上限，不大于 15';
