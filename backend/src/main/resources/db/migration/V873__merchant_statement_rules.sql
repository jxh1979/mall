-- 文件版本：V0.01
-- 第 633、634 条：商户费用与营业额抽成分别按项目审批，已有全平台规则沿用原作用域。
ALTER TABLE internal_pay_day_rules
    ADD COLUMN project_id VARCHAR(64),
    ADD COLUMN min_statement_day INTEGER,
    ADD COLUMN max_statement_day INTEGER,
    ADD CONSTRAINT chk_merchant_statement_scope CHECK (
        CASE WHEN kind = 'route' AND route IN ('merchant_fee', 'turnover_rent') THEN
            project_id IS NOT NULL AND btrim(project_id) <> '' AND statement_day IS NOT NULL AND pay_slot IS NOT NULL
            AND min_statement_day IS NOT NULL AND max_statement_day IS NOT NULL
            AND 1 <= min_statement_day AND min_statement_day <= statement_day
            AND statement_day <= max_statement_day AND max_statement_day <= 28
        ELSE project_id IS NULL AND min_statement_day IS NULL AND max_statement_day IS NULL END
    );
