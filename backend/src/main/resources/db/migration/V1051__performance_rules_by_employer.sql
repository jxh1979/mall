-- 文件版本：V0.01
-- 第 1141 条 1141-R1（BSM:1490、ENUM:283「业务参数，按经营主体可配，酒吧商户作为独立经营主体同样适用」）：绩效规则一家公司或一家酒吧一份，
-- 整份写进原扣分分值表的版本，不再挂在每个人的薪资方案上，也不分综合体。
-- 同一生效日可以再批一份更正、取最后批准的，原唯一索引不重建。研发阶段无存量（UD-07），不回填、不转换。
DROP INDEX uq_staff_performance_rule_effective;
ALTER TABLE staff_performance_rule_versions DROP COLUMN project_id, ADD COLUMN rules JSONB NOT NULL DEFAULT '{}';
ALTER TABLE staff_performance_rule_versions ALTER COLUMN rules DROP DEFAULT;
ALTER TABLE staff_payroll_scheme_versions DROP COLUMN performance_rules;

UPDATE permissions SET permission_name = '批准经营主体绩效规则' WHERE permission_code = 'staff.performance.rule.approve';
