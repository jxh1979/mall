-- 文件版本：V0.01
-- V1059（第十八批 HA 段第 568 条 568-R3）：存酒续存的复核人、存酒赔付的审批人与经办人、登记人分离的约束，以及赔付两道不得同一人的约束，放行最高权限本人。
-- 依据：BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；规矩 3、14。
-- V513 的 chk_saved_bottle_renewals_reviewer、V514 的 chk_saved_bottle_remedies_sod 在库里强制，最高权限本人复核、批准会被拦成 500；
--   各加一项「审批人是最高权限账号（usr_master_authority，同 V764 写法）」，其余账号的限制不变。
ALTER TABLE saved_bottle_renewals DROP CONSTRAINT chk_saved_bottle_renewals_reviewer;
ALTER TABLE saved_bottle_renewals ADD CONSTRAINT chk_saved_bottle_renewals_reviewer
    CHECK (reviewed_by IS NULL OR reviewed_by <> operator_id OR reviewed_by = 'usr_master_authority');
ALTER TABLE saved_bottle_remedies DROP CONSTRAINT chk_saved_bottle_remedies_sod;
ALTER TABLE saved_bottle_remedies ADD CONSTRAINT chk_saved_bottle_remedies_sod CHECK (
    (supervisor_approved_by IS NULL OR supervisor_approved_by <> created_by OR supervisor_approved_by = 'usr_master_authority')
    AND (finance_approved_by IS NULL OR finance_approved_by <> created_by OR finance_approved_by = 'usr_master_authority')
    AND (supervisor_approved_by IS NULL OR finance_approved_by IS NULL OR supervisor_approved_by <> finance_approved_by
        OR supervisor_approved_by = 'usr_master_authority'));
