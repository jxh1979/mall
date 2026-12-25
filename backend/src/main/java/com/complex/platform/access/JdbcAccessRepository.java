package com.complex.platform.access;
// 文件版本：V0.28
import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;
import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.common.api.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
class JdbcAccessRepository implements AccessRepository {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    JdbcAccessRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public boolean isEmploymentBusinessBlocked(String userId, Instant checkedAt) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM staff_profiles WHERE user_id=:user_id
                                   AND employment_status IN ('suspended','departed'))
                    OR EXISTS (SELECT 1 FROM staff_employment_status_revisions r
                               JOIN supervisor_review_decisions d ON d.review_id=r.review_id
                              WHERE r.user_id=:user_id AND r.applied_at IS NULL
                                AND r.after_status IN ('suspended','departed')
                                AND d.review_status='approved' AND r.effective_at<=:checked_at)
                """, new MapSqlParameterSource().addValue("user_id", userId)
                .addValue("checked_at", timestampWithTimeZone(checkedAt)), Boolean.class));
    }

    private void requireEmploymentGrantAllowed(String userId) {
        if (isEmploymentBusinessBlocked(userId, Instant.now())) {
            throw ApiException.conflict("STAFF_BUSINESS_ACCESS_STOPPED", "停岗或离职生效后不能新增员工业务授权");
        }
    }

    @Override
    public boolean permissionExists(String permissionCode) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*)
                  FROM permissions
                 WHERE permission_code = :permission_code
                   AND status = 'active'
                """, Map.of("permission_code", permissionCode), Integer.class);
        return count != null && count > 0;
    }

    @Override
    public void lockGrantAuthorizationFacts() {
        // M006-006。ponytail: 审批期间暂停授权定义写入；出现配置写入争用时再改为逐定义版本锁。
        // M001-F10：员工表取自斥的 SHARE ROW EXCLUSIVE——换项目要改员工表、审批落地要锁员工行，两者都持共享锁会互等死锁，
        // 改为授权申请、审批、换项目彼此串行。ponytail: 全局串行，审批吞吐成问题时再按员工拆锁。
        jdbcTemplate.getJdbcTemplate().execute("LOCK TABLE access_users IN SHARE ROW EXCLUSIVE MODE");
        jdbcTemplate.getJdbcTemplate().execute("""
                LOCK TABLE roles, role_permissions, permissions, permission_templates,
                           permission_template_items, position_role_templates, staff_levels IN SHARE MODE
                """);
    }

    @Override
    public void lockAccessUsers(List<String> userIds) {
        if (userIds.isEmpty()) { // 岗位映射可能无人在岗；空 IN () 是语法错误
            return;
        }
        // M001-F10：按编号顺序加行锁，同时套用多名员工的事务之间不互相死锁。
        jdbcTemplate.queryForList("SELECT id FROM access_users WHERE id IN (:ids) ORDER BY id FOR UPDATE",
                Map.of("ids", userIds), String.class);
    }

    @Override
    public List<String> findActiveTemplateApplicationIds(String userId) {
        return jdbcTemplate.queryForList("""
                SELECT id FROM permission_template_applications
                 WHERE target_type = 'user' AND target_id = :user_id AND status = 'active'
                 ORDER BY id
                """, Map.of("user_id", userId), String.class);
    }

    @Override
    public List<String> findUserRoleIds(String userId) {
        return jdbcTemplate.queryForList("SELECT role_id FROM user_roles WHERE user_id = :user_id ORDER BY role_id",
                Map.of("user_id", userId), String.class);
    }

    @Override
    public void lockPermissionTemplatesForEdit() {
        // M002-F20（[10]）：表级 ROW EXCLUSIVE 先于员工行锁——审批落地持模板表 SHARE 后会等员工行（M001-F13），
        // 编辑若先持员工行再等表锁会与之成环。lockTemplateForEdit 随后再取同一表锁（已持有）与模板行锁。
        jdbcTemplate.getJdbcTemplate().execute("LOCK TABLE permission_templates IN ROW EXCLUSIVE MODE");
    }

    @Override
    public void lockTemplateForEdit(String templateId) {
        // M001-F13：表级 ROW EXCLUSIVE 先于行锁——审批落地持模板表 SHARE 后会等员工行，编辑若先持行锁再等表锁，
        // 与「持员工行、等模板行」的套用成三方环。行锁取 NO KEY UPDATE，不挡插套用行时外键取的 KEY SHARE。
        jdbcTemplate.getJdbcTemplate().execute("LOCK TABLE permission_templates IN ROW EXCLUSIVE MODE");
        jdbcTemplate.queryForList("SELECT id FROM permission_templates WHERE id = :id FOR NO KEY UPDATE",
                Map.of("id", templateId), String.class);
    }

    @Override
    public void lockTemplateForApply(String templateId) {
        // M001-F13：FOR SHARE 与编辑的 NO KEY UPDATE 互斥（KEY SHARE 不互斥，拦不住编辑）。
        jdbcTemplate.queryForList("SELECT id FROM permission_templates WHERE id = :id FOR SHARE",
                Map.of("id", templateId), String.class);
    }

    @Override
    public void lockRolesForEdit() {
        // M736 第二步：授权申请的建单、审批、范围变更持 roles 表 SHARE（lockGrantAuthorizationFacts），改勾选与减少落地取 ROW EXCLUSIVE，
        // 两边先到先得——审批比完指纹到落地之间角色不会被改。必须在任何员工行之前取（道理同 lockPermissionTemplatesForEdit）。
        jdbcTemplate.getJdbcTemplate().execute("LOCK TABLE roles IN ROW EXCLUSIVE MODE");
    }

    @Override
    public void lockRoleForEdit(String roleId) {
        // M736 第二步：行锁取 NO KEY UPDATE（同 lockTemplateForEdit），两个人同时改同一角色在这里排队。
        jdbcTemplate.queryForList("SELECT id FROM roles WHERE id = :id FOR NO KEY UPDATE",
                Map.of("id", roleId), String.class);
    }

    @Override
    public void lockRoleForGrant(String roleId) {
        // M736 第二步：FOR SHARE 与改勾选的 NO KEY UPDATE 互斥（外键那种 KEY SHARE 不互斥，拦不住）。
        jdbcTemplate.queryForList("SELECT id FROM roles WHERE id = :id FOR SHARE",
                Map.of("id", roleId), String.class);
    }

    @Override
    public void lockPositionRoleTemplatesForWrite() {
        // M001-F10。ponytail: 把映射 upsert 本就要取的 ROW EXCLUSIVE 提到事务开头，与授权事实锁的 SHARE 先到先得。
        jdbcTemplate.getJdbcTemplate().execute("LOCK TABLE position_role_templates IN ROW EXCLUSIVE MODE");
    }

    @Override
    public List<PermissionTemplateApplication> findPositionApplications(String userId) {
        return jdbcTemplate.query("""
                SELECT id, template_id, target_type, target_id, valid_from, valid_until, single_use, consumed, status,
                       applied_by, applied_at, revoked_by, revoked_at
                  FROM permission_template_applications
                 WHERE id = ANY ((SELECT position_application_ids FROM user_position_assignments WHERE user_id = :user_id)::varchar[])
                 ORDER BY id
                """, Map.of("user_id", userId), (rs, rowNum) -> new PermissionTemplateApplication(
                rs.getString("id"), rs.getString("template_id"), rs.getString("target_type"), rs.getString("target_id"),
                nullableInstant(rs, "valid_from"), nullableInstant(rs, "valid_until"), rs.getBoolean("single_use"),
                rs.getBoolean("consumed"), rs.getString("status"), rs.getString("applied_by"),
                nullableInstant(rs, "applied_at"), rs.getString("revoked_by"), nullableInstant(rs, "revoked_at")));
    }

    // M001-F17（操作员裁决句 2「在用员工立即按收窄后的期限执行」）：套用的实际窗口＝套用当时窗口 ∩ 模板当前窗口（起点取较晚、截止取较早，
    // GREATEST / LEAST 忽略 NULL，两边都为 NULL 才不限），单次＝任一为单次。在用员工查询、有效权限查询与到期作业三处同口径。
    // 返回的是套用行原值，改前改后的实际期限由服务层按同一口径计算后逐人留痕。
    @Override
    public List<PermissionTemplateApplication> findActiveTemplateApplications(String templateId) {
        return jdbcTemplate.query("""
                SELECT pta.id, pta.template_id, pta.target_type, pta.target_id, pta.valid_from, pta.valid_until, pta.single_use,
                       pta.consumed, pta.status, pta.applied_by, pta.applied_at, pta.revoked_by, pta.revoked_at
                  FROM permission_template_applications pta
                  JOIN permission_templates pt ON pt.id = pta.template_id
                 WHERE pta.template_id = :template_id AND pta.status = 'active' AND NOT pta.consumed
                   AND (LEAST(pta.valid_until, pt.valid_to) IS NULL OR LEAST(pta.valid_until, pt.valid_to) > now())
                 ORDER BY pta.id
                """, Map.of("template_id", templateId), (rs, rowNum) -> new PermissionTemplateApplication(
                rs.getString("id"), rs.getString("template_id"), rs.getString("target_type"), rs.getString("target_id"),
                nullableInstant(rs, "valid_from"), nullableInstant(rs, "valid_until"), rs.getBoolean("single_use"),
                rs.getBoolean("consumed"), rs.getString("status"), rs.getString("applied_by"),
                nullableInstant(rs, "applied_at"), rs.getString("revoked_by"), nullableInstant(rs, "revoked_at")));
    }

    // M001-F17：放宽闸看的是「套用还没结束」——未撤销、未消耗、套用行自身截止未过即算；不按模板窗口过滤
    // （只因模板收窄而失效、到期作业还没处理的也算，放宽模板会让它复活）。套用行自身已到期的，放宽模板也救不回来，不算。
    @Override
    public boolean hasUnfinishedTemplateApplications(String templateId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM permission_template_applications
                                WHERE template_id = :template_id AND status = 'active' AND NOT consumed
                                  AND (valid_until IS NULL OR valid_until > now()))
                """, Map.of("template_id", templateId), Boolean.class));
    }

    @Override
    public List<PermissionDefinition> listPermissions() {
        return jdbcTemplate.query("""
                SELECT permission_code, permission_name, domain, risk_level, requires_approval, status
                  FROM permissions
                 WHERE status = 'active'
                 ORDER BY domain, permission_code
                """, this::mapPermission);
    }

    @Override
    public List<PermissionTemplate> listTemplates() {
        return jdbcTemplate.query("""
                SELECT t.id, t.template_code, t.template_name, t.description, t.template_type, t.source_template_id,
                       t.owner_scope_type, t.owner_scope_id, t.usage_mode, t.valid_from, t.valid_to, t.single_use,
                       t.status, t.reason, t.approved_by, t.approved_at, t.created_at, t.updated_at,
                       COALESCE(array_agg(i.permission_code) FILTER (WHERE i.permission_code IS NOT NULL), ARRAY[]::text[]) AS permission_codes
                  FROM permission_templates t
                  LEFT JOIN permission_template_items i ON i.template_id = t.id
                 GROUP BY t.id
                 ORDER BY t.created_at DESC, t.id
                """, this::mapTemplate);
    }

    @Override
    public List<PermissionTemplate> listTemplates(String organizationId) {
        if (organizationId == null) return listTemplates();
        return jdbcTemplate.query("""
                SELECT t.id, t.template_code, t.template_name, t.description, t.template_type, t.source_template_id,
                       t.owner_scope_type, t.owner_scope_id, t.usage_mode, t.valid_from, t.valid_to, t.single_use,
                       t.status, t.reason, t.approved_by, t.approved_at, t.created_at, t.updated_at,
                       COALESCE(array_agg(i.permission_code) FILTER (WHERE i.permission_code IS NOT NULL), ARRAY[]::text[]) AS permission_codes
                  FROM permission_templates t
                  LEFT JOIN permission_template_items i ON i.template_id = t.id
                 WHERE t.owner_scope_id = :organization_id
                 GROUP BY t.id
                 ORDER BY t.created_at DESC, t.id
                """, Map.of("organization_id", organizationId), this::mapTemplate);
    }

    @Override
    public Optional<PermissionTemplate> findTemplateById(String id) {
        List<PermissionTemplate> result = jdbcTemplate.query("""
                SELECT t.id, t.template_code, t.template_name, t.description, t.template_type, t.source_template_id,
                       t.owner_scope_type, t.owner_scope_id, t.usage_mode, t.valid_from, t.valid_to, t.single_use,
                       t.status, t.reason, t.approved_by, t.approved_at, t.created_at, t.updated_at,
                       COALESCE(array_agg(i.permission_code) FILTER (WHERE i.permission_code IS NOT NULL), ARRAY[]::text[]) AS permission_codes
                  FROM permission_templates t
                  LEFT JOIN permission_template_items i ON i.template_id = t.id
                 WHERE t.id = :id
                 GROUP BY t.id
                """, Map.of("id", id), this::mapTemplate);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    @Transactional
    public PermissionTemplate createTemplate(PermissionTemplate template, List<PermissionTemplateItem> items) {
        jdbcTemplate.update("""
                INSERT INTO permission_templates (
                    id, template_code, template_name, description, template_type, source_template_id,
                    owner_scope_type, owner_scope_id, usage_mode, valid_from, valid_to, single_use,
                    status, reason, approved_by, approved_at, created_at, updated_at)
                VALUES (
                    :id, :template_code, :template_name, :description, :template_type, :source_template_id,
                    :owner_scope_type, :owner_scope_id, :usage_mode, :valid_from, :valid_to, :single_use,
                    :status, :reason, :approved_by, :approved_at, :created_at, :updated_at)
                """, templateParameters(template));
        insertTemplateItems(items);
        return template;
    }

    @Override
    @Transactional
    public PermissionTemplate saveTemplate(PermissionTemplate template, List<PermissionTemplateItem> items) {
        int changed = jdbcTemplate.update("""
                UPDATE permission_templates
                   SET template_name = :template_name, description = :description, template_type = :template_type,
                       usage_mode = :usage_mode, valid_from = :valid_from, valid_to = :valid_to,
                       single_use = :single_use, status = :status, reason = :reason,
                       approved_by = :approved_by, approved_at = :approved_at, updated_at = :updated_at
                 WHERE id = :id
                """, templateParameters(template));
        if (changed != 1) throw new IllegalStateException("待修改的权限模板不存在");
        jdbcTemplate.update("DELETE FROM permission_template_items WHERE template_id = :template_id",
                Map.of("template_id", template.id()));
        insertTemplateItems(items);
        return template;
    }

    @Override
    public PermissionTemplate copyTemplate(String sourceTemplateId, PermissionTemplate copy) {
        List<PermissionTemplateItem> copiedItems = findTemplateItems(sourceTemplateId).stream()
                .map(item -> new PermissionTemplateItem(
                        copy.id(),
                        item.permissionCode(),
                        item.effect(),
                        item.dataScope(),
                        item.sensitive()
                ))
                .toList();
        return createTemplate(copy, copiedItems);
    }

    @Override
    public List<PermissionTemplateItem> findTemplateItems(String templateId) {
        return jdbcTemplate.query("""
                SELECT template_id, permission_code, effect, data_scope, sensitive
                  FROM permission_template_items
                 WHERE template_id = :template_id
                 ORDER BY permission_code, effect
                """, Map.of("template_id", templateId), this::mapTemplateItem);
    }

    @Override
    public AccessUser createUser(AccessUser user) {
        jdbcTemplate.update("""
                INSERT INTO access_users (
                    id, username, account_type, organization_id, merchant_id, status, created_at,
                    phone_hash, created_via, consent_reference, evidence_attachment_ids, operator_note
                )
                VALUES (
                    :id, :username, :account_type, :organization_id, :merchant_id, :status, :created_at,
                    :phone_hash, :created_via, :consent_reference, :evidence_attachment_ids, :operator_note
                )
                """, new MapSqlParameterSource()
                .addValue("id", user.id())
                .addValue("username", user.username())
                .addValue("account_type", user.accountType())
                .addValue("organization_id", user.organizationId())
                .addValue("merchant_id", user.merchantId())
                .addValue("status", user.status())
                .addValue("created_at", timestampWithTimeZone(user.createdAt()))
                .addValue("phone_hash", user.phoneHash())
                .addValue("created_via", user.createdVia())
                .addValue("consent_reference", user.consentReference())
                .addValue("evidence_attachment_ids", encodeEvidenceIds(user.evidenceAttachmentIds()))
                .addValue("operator_note", user.operatorNote()));
        return user;
    }

    @Override
    public List<AccessUser> listUsers() {
        return jdbcTemplate.query("""
                SELECT id, username, account_type, organization_id, merchant_id, status, created_at,
                       phone_hash, created_via, consent_reference, evidence_attachment_ids, operator_note
                  FROM access_users
                 ORDER BY username
                """, this::mapUser);
    }

    @Override
    public List<AccessUser> listUsers(String organizationId) {
        if (organizationId == null) return listUsers();
        return jdbcTemplate.query("""
                SELECT id, username, account_type, organization_id, merchant_id, status, created_at,
                       phone_hash, created_via, consent_reference, evidence_attachment_ids, operator_note
                  FROM access_users
                 WHERE organization_id = :organization_id
                 ORDER BY username
                """, Map.of("organization_id", organizationId), this::mapUser);
    }

    @Override
    public List<AccessUser> listUsersByMerchant(String merchantId) {
        // 商户面 scoped 读通道：按 access_users.merchant_id = token scope 过滤（AC-ISO-1，§4）。
        if (merchantId == null) return listUsers();
        return jdbcTemplate.query("""
                SELECT id, username, account_type, organization_id, merchant_id, status, created_at,
                       phone_hash, created_via, consent_reference, evidence_attachment_ids, operator_note
                  FROM access_users
                 WHERE merchant_id = :merchant_id
                 ORDER BY username
                """, Map.of("merchant_id", merchantId), this::mapUser);
    }

    @Override
    public Optional<AccessUser> findUserById(String userId) {
        List<AccessUser> result = jdbcTemplate.query("""
                SELECT id, username, account_type, organization_id, merchant_id, status, created_at,
                       phone_hash, created_via, consent_reference, evidence_attachment_ids, operator_note
                  FROM access_users
                 WHERE id = :id
                """, Map.of("id", userId), this::mapUser);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    // M722-F05：四项与行版本出自同一条语句；行版本取行自带的 xmin，账号行每次被改写都会变。
    @Override
    public Optional<UserIdentity> findUserIdentity(String userId) {
        List<UserIdentity> result = jdbcTemplate.query("""
                SELECT organization_id, merchant_id, account_type, status, xmin::text AS row_version
                  FROM access_users
                 WHERE id = :id
                """, Map.of("id", userId), (resultSet, rowNumber) -> new UserIdentity(
                        resultSet.getString("organization_id"), resultSet.getString("merchant_id"),
                        resultSet.getString("account_type"), resultSet.getString("status"),
                        resultSet.getString("row_version")));
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public List<StaffLevelRecord> listStaffLevels() {
        return jdbcTemplate.query("""
                SELECT id, main_level, sub_level, level_rank, salary_policy_summary, status, created_at
                  FROM staff_levels
                 ORDER BY level_rank
                """, this::mapStaffLevel);
    }

    @Override
    public Optional<StaffLevelRecord> findStaffLevelById(String staffLevelId) {
        List<StaffLevelRecord> result = jdbcTemplate.query("""
                SELECT id, main_level, sub_level, level_rank, salary_policy_summary, status, created_at
                  FROM staff_levels
                 WHERE id = :id
                """, Map.of("id", staffLevelId), this::mapStaffLevel);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public StaffLevelAssignment saveStaffLevelAssignment(StaffLevelAssignment assignment) {
        jdbcTemplate.update("""
                INSERT INTO staff_level_assignments (
                    user_id, staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                    organization_id, merchant_id, assigned_by, assigned_at
                )
                VALUES (
                    :user_id, :staff_level_id, :base_salary_amount_cent, :salary_currency, :salary_detail,
                    :organization_id, :merchant_id, :assigned_by, :assigned_at
                )
                ON CONFLICT (user_id) DO UPDATE SET
                    staff_level_id = EXCLUDED.staff_level_id,
                    base_salary_amount_cent = EXCLUDED.base_salary_amount_cent,
                    salary_currency = EXCLUDED.salary_currency,
                    salary_detail = EXCLUDED.salary_detail,
                    organization_id = EXCLUDED.organization_id,
                    merchant_id = EXCLUDED.merchant_id,
                    assigned_by = EXCLUDED.assigned_by,
                    assigned_at = EXCLUDED.assigned_at
                """, new MapSqlParameterSource()
                .addValue("user_id", assignment.userId())
                .addValue("staff_level_id", assignment.staffLevelId())
                .addValue("base_salary_amount_cent", assignment.baseSalaryAmountCent())
                .addValue("salary_currency", assignment.salaryCurrency())
                .addValue("salary_detail", assignment.salaryDetail())
                .addValue("organization_id", assignment.organizationId())
                .addValue("merchant_id", assignment.merchantId())
                .addValue("assigned_by", assignment.assignedBy())
                .addValue("assigned_at", timestampWithTimeZone(assignment.assignedAt())));
        return assignment;
    }

    @Override
    public Optional<StaffLevelAssignment> findStaffLevelAssignment(String userId) {
        List<StaffLevelAssignment> result = jdbcTemplate.query("""
                SELECT user_id, staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                       organization_id, merchant_id, assigned_by, assigned_at
                  FROM staff_level_assignments
                 WHERE user_id = :user_id
                """, Map.of("user_id", userId), this::mapStaffLevelAssignment);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public List<RoleRecord> listRoles() {
        return attachPermissionCodes(jdbcTemplate.query("""
                SELECT id, role_name, description, data_scope, status, created_at, organization_id, view_all_projects
                  FROM roles
                 ORDER BY role_name
                """, this::mapRoleShallow));
    }

    @Override
    public List<RoleRecord> listRoles(String organizationId) {
        if (organizationId == null) return listRoles();
        return attachPermissionCodes(jdbcTemplate.query("""
                SELECT id, role_name, description, data_scope, status, created_at, organization_id, view_all_projects
                  FROM roles
                 WHERE organization_id IS NULL OR organization_id = :organization_id
                 ORDER BY role_name
                """, Map.of("organization_id", organizationId), this::mapRoleShallow));
    }

    /**
     * 4.4：列表路径不逐角色查权限（消除 1+N）——先取角色，再一次批量取全部 role_permissions 挂回。
     * M736：逐个勾选的可查看项目（role_viewable_projects）同样一次批量挂回。
     */
    private List<RoleRecord> attachPermissionCodes(List<RoleRecord> roles) {
        if (roles.isEmpty()) {
            return roles;
        }
        List<String> ids = roles.stream().map(RoleRecord::id).toList();
        java.util.Map<String, List<String>> byRole = new java.util.LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT role_id, permission_code
                  FROM role_permissions
                 WHERE role_id IN (:ids)
                 ORDER BY role_id, permission_code
                """, new MapSqlParameterSource("ids", ids),
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        byRole.computeIfAbsent(rs.getString("role_id"), k -> new ArrayList<>())
                                .add(rs.getString("permission_code")));
        java.util.Map<String, List<String>> viewableByRole = new java.util.LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT role_id, viewable_id
                  FROM role_viewable_projects
                 WHERE role_id IN (:ids)
                 ORDER BY role_id, viewable_id
                """, new MapSqlParameterSource("ids", ids),
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        viewableByRole.computeIfAbsent(rs.getString("role_id"), k -> new ArrayList<>())
                                .add(rs.getString("viewable_id")));
        return roles.stream().map(r -> new RoleRecord(
                r.id(), r.roleName(), r.description(), r.dataScope(), r.status(), r.createdAt(),
                byRole.getOrDefault(r.id(), List.of()), r.organizationId(),
                r.viewAllProjects(), viewableByRole.getOrDefault(r.id(), List.of()))).toList();
    }

    private RoleRecord mapRoleShallow(ResultSet resultSet, int rowNumber) throws SQLException {
        return new RoleRecord(
                resultSet.getString("id"),
                resultSet.getString("role_name"),
                resultSet.getString("description"),
                resultSet.getString("data_scope"),
                resultSet.getString("status"),
                nullableInstant(resultSet, "created_at"),
                List.of(),
                resultSet.getString("organization_id"),
                resultSet.getBoolean("view_all_projects"),
                List.of());
    }

    @Override
    @Transactional
    public RoleRecord createRole(RoleRecord role) {
        jdbcTemplate.update("""
                INSERT INTO roles (
                    id, role_name, description, data_scope, status, created_at, organization_id, view_all_projects
                )
                VALUES (
                    :id, :role_name, :description, :data_scope, :status, :created_at, :organization_id, :view_all_projects
                )
                """, new MapSqlParameterSource()
                .addValue("id", role.id())
                .addValue("role_name", role.roleName())
                .addValue("description", role.description())
                .addValue("data_scope", role.dataScope())
                .addValue("status", role.status())
                .addValue("created_at", timestampWithTimeZone(role.createdAt()))
                .addValue("organization_id", role.organizationId())
                .addValue("view_all_projects", role.viewAllProjects()));
        jdbcTemplate.update("""
                DELETE FROM role_permissions
                 WHERE role_id = :role_id
                """, Map.of("role_id", role.id()));
        if (role.permissionCodes() != null && !role.permissionCodes().isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    INSERT INTO role_permissions (role_id, permission_code)
                    VALUES (:role_id, :permission_code)
                    ON CONFLICT (role_id, permission_code) DO NOTHING
                    """, role.permissionCodes().stream()
                    .map(permissionCode -> new MapSqlParameterSource()
                            .addValue("role_id", role.id())
                            .addValue("permission_code", permissionCode))
                    .toArray(MapSqlParameterSource[]::new));
        }
        // M736：逐个勾选的可查看项目，一行一条
        if (!role.viewableProjectIds().isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    INSERT INTO role_viewable_projects (role_id, viewable_id)
                    VALUES (:role_id, :viewable_id)
                    ON CONFLICT (role_id, viewable_id) DO NOTHING
                    """, role.viewableProjectIds().stream()
                    .map(viewableId -> new MapSqlParameterSource()
                            .addValue("role_id", role.id())
                            .addValue("viewable_id", viewableId))
                    .toArray(MapSqlParameterSource[]::new));
        }
        return role;
    }

    @Override
    public Optional<RoleRecord> findRoleById(String roleId) {
        List<RoleRecord> result = jdbcTemplate.query("""
                SELECT id, role_name, description, data_scope, status, created_at, organization_id, view_all_projects
                  FROM roles
                 WHERE id = :id
                """, Map.of("id", roleId), this::mapRole);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public java.util.Set<String> findProjectOrganizationIds() {
        // 与候选清单同一集合。ponytail: 每次判定取全集（几十行）；上千行时改按编号查。
        return listRoleProjectOptions().stream().map(RoleProjectOption::id).collect(java.util.stream.Collectors.toSet());
    }

    // M736：项目表与城市项目公司不加状态条件，只有域主管公司取在用的（操作员 2026-10-01 所选选项原文「（只算在用的）」说的是域主管公司）。
    // 顶层平台主体不在其中。三类各自成条，按项目、城市项目公司、域主管公司的次序，同类按名称。
    // 第十八批 EV 段 771-R1（PGM:419、PGM:659）：同登记为 management_company 的对方公司不是域主管公司，不列、不可触及。
    @Override
    public List<RoleProjectOption> listRoleProjectOptions() {
        return jdbcTemplate.query("""
                SELECT id, name, 'project' AS kind, 1 AS kind_order
                  FROM projects
                UNION ALL
                SELECT id, entity_name AS name, entity_role AS kind,
                       CASE entity_role WHEN 'project_company' THEN 2 ELSE 3 END AS kind_order
                  FROM business_entities
                 WHERE entity_role = 'project_company'
                    OR (id IN (:domain_companies) AND status = 'active')
                 ORDER BY kind_order, name, id
                """, Map.of("domain_companies", com.complex.platform.governance.MerchantOperationEntityGate.DOMAIN_COMPANIES), (resultSet, rowNumber) -> new RoleProjectOption(
                resultSet.getString("id"), resultSet.getString("name"), resultSet.getString("kind")));
    }

    // M736 第二步：持有人＝直接分配的（user_roles）并上岗位派生的（user_position_assignments.assigned_role_id）。
    @Override
    public List<String> listRoleHolderIds(String roleId) {
        return jdbcTemplate.queryForList("""
                SELECT user_id FROM user_roles WHERE role_id = :role_id
                UNION
                SELECT user_id FROM user_position_assignments WHERE assigned_role_id = :role_id
                 ORDER BY user_id
                """, Map.of("role_id", roleId), String.class);
    }

    @Override
    public Map<String, Set<String>> findRoleViewableProjectHolds(String userId) {
        Map<String, Set<String>> holds = new java.util.HashMap<>();
        jdbcTemplate.query("""
                SELECT role_id, viewable_id
                  FROM role_viewable_project_holds
                 WHERE user_id = :user_id
                """, new MapSqlParameterSource("user_id", userId),
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        holds.computeIfAbsent(rs.getString("role_id"), k -> new java.util.HashSet<>())
                                .add(rs.getString("viewable_id")));
        return holds;
    }

    @Override
    public Map<String, Set<String>> listRoleViewableProjectHolds(String roleId) {
        Map<String, Set<String>> holds = new java.util.LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT user_id, viewable_id
                  FROM role_viewable_project_holds
                 WHERE role_id = :role_id
                 ORDER BY user_id, viewable_id
                """, new MapSqlParameterSource("role_id", roleId),
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        holds.computeIfAbsent(rs.getString("user_id"), k -> new java.util.LinkedHashSet<>())
                                .add(rs.getString("viewable_id")));
        return holds;
    }

    @Override
    public void addRoleViewableProjectHolds(String userId, String roleId, List<String> viewableIds) {
        if (viewableIds.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO role_viewable_project_holds (user_id, role_id, viewable_id)
                VALUES (:user_id, :role_id, :viewable_id)
                ON CONFLICT (user_id, role_id, viewable_id) DO NOTHING
                """, viewableIds.stream()
                .map(viewableId -> new MapSqlParameterSource()
                        .addValue("user_id", userId)
                        .addValue("role_id", roleId)
                        .addValue("viewable_id", viewableId))
                .toArray(MapSqlParameterSource[]::new));
    }

    @Override
    public int deleteRoleViewableProjectHolds(String userId, String roleId) {
        return jdbcTemplate.update("""
                DELETE FROM role_viewable_project_holds
                 WHERE user_id = :user_id AND role_id = :role_id
                """, Map.of("user_id", userId, "role_id", roleId));
    }

    @Override
    @Transactional
    public void addRoleViewableProjects(String roleId, boolean viewAllProjects, List<String> viewableIds) {
        if (viewAllProjects) {
            jdbcTemplate.update("UPDATE roles SET view_all_projects = TRUE WHERE id = :role_id", Map.of("role_id", roleId));
        }
        if (!viewableIds.isEmpty()) {
            jdbcTemplate.batchUpdate("""
                    INSERT INTO role_viewable_projects (role_id, viewable_id)
                    VALUES (:role_id, :viewable_id)
                    ON CONFLICT (role_id, viewable_id) DO NOTHING
                    """, viewableIds.stream()
                    .map(viewableId -> new MapSqlParameterSource()
                            .addValue("role_id", roleId)
                            .addValue("viewable_id", viewableId))
                    .toArray(MapSqlParameterSource[]::new));
        }
    }

    @Override
    public Set<String> findRoleViewableProjectRemovals(String roleId) {
        return Set.copyOf(jdbcTemplate.queryForList("""
                SELECT viewable_id FROM role_viewable_projects
                 WHERE role_id = :role_id AND removal_review_id IS NOT NULL
                UNION ALL
                SELECT '*' FROM roles
                 WHERE id = :role_id AND view_all_removal_review_id IS NOT NULL
                """, Map.of("role_id", roleId), String.class));
    }

    // M736 第二步（操作员 2026-10-03 所选选项原文「减少也要审批通过后才生效；审批期间持有人仍能看 C。」）：提交减少时只记复核单号，
    // 勾选行与 view_all_projects 都不动。同一条目的减少不重复送审由服务层在锁内先核；481-R6：最高权限本人直接减时盖掉别人留下的待审标记。
    @Override
    @Transactional
    public void markRoleViewableProjectRemoval(String roleId, boolean viewAllProjects, List<String> viewableIds, String reviewId) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("role_id", roleId).addValue("review_id", reviewId).addValue("viewable_ids", viewableIds);
        if (!viewableIds.isEmpty()) { // 空 IN () 是语法错误
            jdbcTemplate.update("""
                    UPDATE role_viewable_projects SET removal_review_id = :review_id
                     WHERE role_id = :role_id AND viewable_id IN (:viewable_ids)
                    """, parameters);
        }
        if (viewAllProjects) {
            jdbcTemplate.update("""
                    UPDATE roles SET view_all_removal_review_id = :review_id
                     WHERE id = :role_id
                    """, parameters);
        }
    }

    // M736 第二步：复核单整单通过时落地减少。按复核单号匹配——标记里记的是提交减少时建的那张单的号。
    @Override
    @Transactional
    public List<String> applyRoleViewableProjectRemoval(String roleId, String reviewId) {
        Map<String, String> parameters = Map.of("role_id", roleId, "review_id", reviewId);
        List<String> removed = new ArrayList<>(jdbcTemplate.queryForList("""
                DELETE FROM role_viewable_projects
                 WHERE role_id = :role_id AND removal_review_id = :review_id
                RETURNING viewable_id
                """, parameters, String.class));
        if (jdbcTemplate.update("""
                UPDATE roles SET view_all_projects = FALSE, view_all_removal_review_id = NULL
                 WHERE id = :role_id AND view_all_removal_review_id = :review_id
                """, parameters) > 0) {
            removed.add("*");
        }
        if (!removed.isEmpty()) { // 空 IN () 是语法错误
            jdbcTemplate.update("DELETE FROM role_viewable_project_holds WHERE role_id = :role_id AND viewable_id IN (:viewable_ids)",
                    new MapSqlParameterSource().addValue("role_id", roleId).addValue("viewable_ids", removed));
        }
        return removed;
    }

    @Override
    @Transactional
    public void clearRoleViewableProjectRemoval(String roleId, String reviewId) {
        Map<String, String> parameters = Map.of("role_id", roleId, "review_id", reviewId);
        jdbcTemplate.update("""
                UPDATE role_viewable_projects SET removal_review_id = NULL
                 WHERE role_id = :role_id AND removal_review_id = :review_id
                """, parameters);
        jdbcTemplate.update("""
                UPDATE roles SET view_all_removal_review_id = NULL
                 WHERE id = :role_id AND view_all_removal_review_id = :review_id
                """, parameters);
    }

    // M736 第二步：两条路（直接分配、岗位派生）都不再持有的角色，待批条目随之删除；以后重新得到角色的人按当时的勾选。
    // 两条路都持有、只去掉一条的不删；派生角色没变的重派生不删。
    private void dropHoldsOfRolesNoLongerHeld(String userId) {
        jdbcTemplate.update("""
                DELETE FROM role_viewable_project_holds h
                 WHERE h.user_id = :user_id
                   AND NOT EXISTS (SELECT 1 FROM user_roles ur WHERE ur.user_id = h.user_id AND ur.role_id = h.role_id)
                   AND NOT EXISTS (SELECT 1 FROM user_position_assignments p WHERE p.user_id = h.user_id AND p.assigned_role_id = h.role_id)
                """, Map.of("user_id", userId));
    }

    @Override
    public RoleAssignmentRecord assignUserRole(String userId, String roleId) {
        requireEmploymentGrantAllowed(userId);
        jdbcTemplate.update("""
                INSERT INTO user_roles (user_id, role_id)
                VALUES (:user_id, :role_id)
                ON CONFLICT (user_id, role_id) DO NOTHING
                """, Map.of("user_id", userId, "role_id", roleId));
        return new RoleAssignmentRecord(userId, roleId);
    }

    @Override
    public void unassignUserRole(String userId, String roleId) {
        jdbcTemplate.update("""
                DELETE FROM user_roles
                 WHERE user_id = :user_id
                   AND role_id = :role_id
                """, Map.of("user_id", userId, "role_id", roleId));
        dropHoldsOfRolesNoLongerHeld(userId);
    }

    @Override
    public List<PositionRoleTemplate> listPositionRoleTemplates(String organizationId) {
        if (organizationId == null) {
            return jdbcTemplate.query("""
                    SELECT id, position_code, staff_level_id, role_id, template_id, organization_id,
                           status, created_by, created_at, updated_at, archived_at, deleted_at, delete_review_id, delete_reason, archived_by, archive_reason
                      FROM position_role_templates
                     ORDER BY position_code, staff_level_id, organization_id NULLS FIRST
                    """, this::mapPositionRoleTemplate);
        }
        return jdbcTemplate.query("""
                SELECT id, position_code, staff_level_id, role_id, template_id, organization_id,
                       status, created_by, created_at, updated_at, archived_at, deleted_at, delete_review_id, delete_reason, archived_by, archive_reason
                  FROM position_role_templates
                 WHERE organization_id IS NULL OR organization_id = :organization_id
                 ORDER BY position_code, staff_level_id, organization_id NULLS FIRST
                """, Map.of("organization_id", organizationId), this::mapPositionRoleTemplate);
    }

    @Override
    public Optional<PositionRoleTemplate> findPositionRoleTemplateById(String id) {
        List<PositionRoleTemplate> result = jdbcTemplate.query("""
                SELECT id, position_code, staff_level_id, role_id, template_id, organization_id,
                       status, created_by, created_at, updated_at, archived_at, deleted_at, delete_review_id, delete_reason, archived_by, archive_reason
                  FROM position_role_templates
                 WHERE id = :id FOR UPDATE
                """, Map.of("id", id), this::mapPositionRoleTemplate);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public Optional<PositionRoleTemplate> findPositionRoleTemplate(
            String organizationId,
            String positionCode,
            String staffLevelId
    ) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("organization_id", organizationId, java.sql.Types.VARCHAR)
                .addValue("position_code", positionCode)
                .addValue("staff_level_id", staffLevelId);
        List<PositionRoleTemplate> result = jdbcTemplate.query("""
                SELECT id, position_code, staff_level_id, role_id, template_id, organization_id,
                       status, created_by, created_at, updated_at, archived_at, deleted_at, delete_review_id, delete_reason, archived_by, archive_reason
                  FROM position_role_templates
                 WHERE status = 'active' AND archived_at IS NULL AND deleted_at IS NULL
                   AND position_code = :position_code
                   AND staff_level_id = :staff_level_id
                   AND (
                        (:organization_id IS NULL AND organization_id IS NULL)
                        OR (:organization_id IS NOT NULL AND (organization_id = :organization_id OR organization_id IS NULL))
                   )
                 ORDER BY CASE WHEN organization_id = :organization_id THEN 0 ELSE 1 END
                 LIMIT 1 FOR SHARE
                """, parameters, this::mapPositionRoleTemplate);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public PositionRoleTemplate savePositionRoleTemplate(PositionRoleTemplate mapping) {
        jdbcTemplate.update("""
                INSERT INTO position_role_templates (
                    id, position_code, staff_level_id, role_id, template_id, organization_id,
                    status, created_by, created_at, updated_at
                )
                VALUES (
                    :id, :position_code, :staff_level_id, :role_id, :template_id, :organization_id,
                    :status, :created_by, :created_at, :updated_at
                )
                ON CONFLICT (id) DO UPDATE SET
                    position_code = EXCLUDED.position_code,
                    staff_level_id = EXCLUDED.staff_level_id,
                    role_id = EXCLUDED.role_id,
                    template_id = EXCLUDED.template_id,
                    organization_id = EXCLUDED.organization_id,
                    status = EXCLUDED.status,
                    updated_at = EXCLUDED.updated_at
                """, new MapSqlParameterSource()
                .addValue("id", mapping.id())
                .addValue("position_code", mapping.positionCode())
                .addValue("staff_level_id", mapping.staffLevelId())
                .addValue("role_id", mapping.roleId())
                .addValue("template_id", mapping.templateId())
                .addValue("organization_id", mapping.organizationId())
                .addValue("status", mapping.status())
                .addValue("created_by", mapping.createdBy())
                .addValue("created_at", timestampWithTimeZone(mapping.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(mapping.updatedAt())));
        return mapping;
    }

    @Override
    public void deletePositionRoleTemplate(String id) {
        throw new IllegalStateException("岗位模板须经过存档及删除审批，禁止物理删除");
    }

    @Override
    public long countPositionTemplateUsage(String id) {
        return jdbcTemplate.queryForObject("""
                SELECT count(*) FROM user_position_assignments assignment
                 WHERE assigned_position_template_id = :id
                    OR (assigned_position_template_id IS NULL AND EXISTS (
                        SELECT 1 FROM position_role_templates mapping
                         WHERE mapping.id = :id AND mapping.position_code = assignment.position_code
                           AND mapping.staff_level_id = assignment.staff_level_id
                           AND (mapping.organization_id IS NULL
                                OR mapping.organization_id = assignment.organization_id)))
                """, Map.of("id", id), Long.class);
    }

    @Override
    public void savePositionTemplateLifecycle(PositionRoleTemplate mapping, String actorId) {
        int changed = jdbcTemplate.update("""
                UPDATE position_role_templates
                   SET status = 'inactive', archived_at = :archived_at, deleted_at = :deleted_at,
                       delete_review_id = :review_id, delete_reason = :reason, updated_at = :updated_at,
                       archived_by = CASE WHEN CAST(:archived_at AS timestamptz) IS NULL THEN NULL ELSE COALESCE(archived_by, :actor) END,
                       archive_reason = CASE WHEN CAST(:archived_at AS timestamptz) IS NULL THEN NULL ELSE COALESCE(archive_reason, :archive_reason) END,
                       deleted_by = CASE WHEN CAST(:deleted_at AS timestamptz) IS NULL THEN NULL ELSE :actor END
                 WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", mapping.id())
                .addValue("archived_at", timestampWithTimeZone(mapping.archivedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("deleted_at", timestampWithTimeZone(mapping.deletedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("review_id", mapping.deleteReviewId()).addValue("reason", mapping.deleteReason())
                .addValue("archive_reason", mapping.archiveReason())
                .addValue("actor", actorId).addValue("updated_at", timestampWithTimeZone(mapping.updatedAt())));
        if (changed != 1) throw new IllegalStateException("岗位模板不存在");
    }

    @Override
    public UserPositionAssignment saveUserPositionAssignment(UserPositionAssignment assignment) {
        jdbcTemplate.update("""
                INSERT INTO user_position_assignments (
                    user_id, position_code, staff_level_id, organization_id, merchant_id, assigned_by, assigned_at
                )
                VALUES (
                    :user_id, :position_code, :staff_level_id, :organization_id, :merchant_id, :assigned_by, :assigned_at
                )
                ON CONFLICT (user_id) DO UPDATE SET
                    position_code = EXCLUDED.position_code,
                    staff_level_id = EXCLUDED.staff_level_id,
                    organization_id = EXCLUDED.organization_id,
                    merchant_id = EXCLUDED.merchant_id,
                    assigned_by = EXCLUDED.assigned_by,
                    assigned_at = EXCLUDED.assigned_at
                """, new MapSqlParameterSource()
                .addValue("user_id", assignment.userId())
                .addValue("position_code", assignment.positionCode())
                .addValue("staff_level_id", assignment.staffLevelId())
                .addValue("organization_id", assignment.organizationId())
                .addValue("merchant_id", assignment.merchantId())
                .addValue("assigned_by", assignment.assignedBy())
                .addValue("assigned_at", timestampWithTimeZone(assignment.assignedAt())));
        return assignment;
    }

    @Override
    public Optional<UserPositionAssignment> findUserPositionAssignment(String userId) {
        List<UserPositionAssignment> result = jdbcTemplate.query("""
                SELECT user_id, position_code, staff_level_id, organization_id, merchant_id, assigned_by, assigned_at
                  FROM user_position_assignments
                 WHERE user_id = :user_id
                """, Map.of("user_id", userId), this::mapUserPositionAssignment);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public List<PermissionTemplateApplication> applyTemplate(
            String templateId,
            List<String> targetUserIds,
            Instant validFrom,
            Instant validUntil,
            boolean singleUse,
            String appliedBy
    ) {
        targetUserIds.forEach(this::requireEmploymentGrantAllowed);
        Instant appliedAt = Instant.now();
        List<PermissionTemplateApplication> applications = targetUserIds.stream()
                .map(userId -> new PermissionTemplateApplication(
                        "pta_" + UUID.randomUUID().toString().replace("-", ""),
                        templateId,
                        "user",
                        userId,
                        validFrom,
                        validUntil,
                        singleUse,
                        false,
                        "active",
                        appliedBy,
                        appliedAt,
                        null,
                        null
                ))
                .toList();
        jdbcTemplate.batchUpdate("""
                INSERT INTO permission_template_applications (
                    id, template_id, target_type, target_id, valid_from, valid_until, single_use,
                    consumed, status, applied_by, applied_at, revoked_by, revoked_at
                )
                VALUES (
                    :id, :template_id, :target_type, :target_id, :valid_from, :valid_until, :single_use,
                    :consumed, :status, :applied_by, :applied_at, :revoked_by, :revoked_at
                )
                """, applications.stream()
                .map(this::applicationParameters)
                .toArray(MapSqlParameterSource[]::new));
        return applications;
    }

    @Override
    public TemporaryGrant createTemporaryGrant(TemporaryGrant temporaryGrant) {
        requireEmploymentGrantAllowed(temporaryGrant.targetUserId());
        List<String> permissionCodes = temporaryGrant.permissionCodes() == null
                ? List.of()
                : temporaryGrant.permissionCodes();
        String grantGroupId = temporaryGrant.id();
        for (int index = 0; index < permissionCodes.size(); index++) {
            String id = index == 0 ? temporaryGrant.id() : UUID.randomUUID().toString();
            jdbcTemplate.update("""
                    INSERT INTO temporary_permission_grants (
                        id, grant_group_id, subject_type, subject_id, permission_code, reason, granted_at, expires_at,
                        granted_by, status, valid_from, single_use, consumed
                    )
                    VALUES (
                        :id, :grant_group_id, 'user', :subject_id, :permission_code, :reason, :granted_at, :expires_at,
                        :granted_by, :status, :valid_from, :single_use, :consumed
                    )
                    """, new MapSqlParameterSource()
                    .addValue("id", UUID.fromString(id))
                    .addValue("grant_group_id", grantGroupId)
                    .addValue("subject_id", temporaryGrant.targetUserId())
                    .addValue("permission_code", permissionCodes.get(index))
                    .addValue("reason", temporaryGrant.reason())
                    .addValue("granted_at", timestampWithTimeZone(temporaryGrant.grantedAt()))
                    .addValue("expires_at", timestampWithTimeZone(temporaryGrant.validUntil()))
                    .addValue("granted_by", temporaryGrant.grantedBy())
                    .addValue("status", temporaryGrant.status())
                    .addValue("valid_from", timestampWithTimeZone(temporaryGrant.validFrom()))
                    .addValue("single_use", temporaryGrant.singleUse())
                    .addValue("consumed", temporaryGrant.consumed()));
        }
        return temporaryGrant;
    }

    @Override
    public TemporaryGrant revokeTemporaryGrant(String id, String revokedBy, Instant revokedAt) {
        TemporaryGrant existing = findTemporaryGrant(id)
                .orElseThrow(() -> com.complex.platform.common.api.ApiException.notFound(
                        "TEMPORARY_GRANT_NOT_FOUND",
                        "临时授权不存在或已被删除"));
        jdbcTemplate.update("""
                UPDATE temporary_permission_grants
                   SET status = 'revoked',
                       revoked_by = :revoked_by,
                       revoked_at = :revoked_at
                 WHERE grant_group_id = :grant_group_id
                   AND status = 'active'
                """, new MapSqlParameterSource()
                .addValue("grant_group_id", existing.id())
                .addValue("revoked_by", revokedBy)
                .addValue("revoked_at", timestampWithTimeZone(revokedAt)));
        return new TemporaryGrant(
                existing.id(),
                existing.targetUserId(),
                existing.permissionCodes(),
                existing.validFrom(),
                existing.validUntil(),
                existing.singleUse(),
                existing.consumed(),
                "revoked",
                existing.reason(),
                existing.grantedBy(),
                existing.grantedAt(),
                revokedBy,
                revokedAt
        );
    }

    @Override
    public AccessGrantRequestRecord saveGrantRequest(AccessGrantRequestRecord request) {
        if (!"pending".equals(request.status())) {
            int changed = jdbcTemplate.update("""
                    UPDATE access_grant_requests
                       SET status = :status, decided_by = :decided_by, decided_at = :decided_at, updated_at = :updated_at
                     WHERE id = :id AND status = 'pending'
                    """, grantRequestParameters(request));
            if (changed != 1) throw new IllegalStateException("授权申请已处理或不存在");
            return request;
        }
        jdbcTemplate.update("""
                INSERT INTO access_grant_requests (
                    id, request_type, target_user_id, target_role_id, template_id, position_code,
                    staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                    permission_codes, valid_from, expires_at, single_use, status, review_id,
                    reason, requested_by, decided_by, decided_at, project_id, merchant_id,
                    created_at, updated_at
                )
                VALUES (
                    :id, :request_type, :target_user_id, :target_role_id, :template_id, :position_code,
                    :staff_level_id, :base_salary_amount_cent, :salary_currency, :salary_detail,
                    :permission_codes, :valid_from, :expires_at, :single_use, :status, :review_id,
                    :reason, :requested_by, :decided_by, :decided_at, :project_id, :merchant_id,
                    :created_at, :updated_at
                )
                """, grantRequestParameters(request));
        return request;
    }

    @Override
    public Optional<AccessGrantRequestRecord> findGrantRequestById(String id) {
        List<AccessGrantRequestRecord> result = jdbcTemplate.query("""
                SELECT id, request_type, target_user_id, target_role_id, template_id, position_code,
                       staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                       permission_codes, valid_from, expires_at, single_use, status, review_id,
                       reason, requested_by, decided_by, decided_at, project_id, merchant_id,
                       created_at, updated_at
                  FROM access_grant_requests
                 WHERE id = :id
                   FOR UPDATE
                """, Map.of("id", id), this::mapGrantRequest);
        return result.isEmpty() ? Optional.empty() : Optional.of(result.get(0));
    }

    @Override
    public void saveGrantFingerprint(String id, String fingerprint) {
        int changed = jdbcTemplate.update("""
                UPDATE access_grant_requests SET authorization_fingerprint = :fingerprint
                 WHERE id = :id AND authorization_fingerprint IS NULL AND status = 'pending'
                """, Map.of("id", id, "fingerprint", fingerprint));
        if (changed != 1) {
            throw new IllegalStateException("授权申请快照未能保存");
        }
    }

    @Override
    public Optional<String> findGrantFingerprint(String id) {
        List<String> values = jdbcTemplate.query("SELECT authorization_fingerprint FROM access_grant_requests WHERE id = :id",
                Map.of("id", id), (rs, row) -> rs.getString(1));
        return values.isEmpty() ? Optional.empty() : Optional.ofNullable(values.get(0));
    }

    @Override
    public com.complex.platform.common.api.PageResponse<AccessGrantRequestRecord> pageGrantRequests(
            Instant cutoff, String organizationId, String merchantId, int page, int size) {
        var parameters = new MapSqlParameterSource()
                .addValue("cutoff", timestampWithTimeZone(cutoff))
                .addValue("organization_id", organizationId, java.sql.Types.VARCHAR)
                .addValue("merchant_id", merchantId, java.sql.Types.VARCHAR)
                .addValue("size", size).addValue("offset", ((long) page - 1) * size);
        String from = """
                 FROM access_grant_requests request
                 LEFT JOIN access_users target ON target.id = request.target_user_id
                WHERE request.created_at >= :cutoff
                  AND (:organization_id IS NULL OR
                       (target.organization_id = :organization_id
                        AND (request.project_id IS NULL OR request.project_id = :organization_id)))
                  AND (:merchant_id IS NULL OR request.merchant_id = :merchant_id)
                """ + com.complex.platform.access.AuditDataWindow.andInstant("request.created_at"); // 612-R6：外审在「近 N 天」内再按建立时刻截，行与总数同用
        long total = jdbcTemplate.queryForObject("SELECT count(*) " + from, parameters, Long.class);
        List<AccessGrantRequestRecord> items = jdbcTemplate.query("SELECT request.* " + from
                + " ORDER BY request.created_at DESC, request.id LIMIT :size OFFSET :offset", parameters, this::mapGrantRequest);
        return new com.complex.platform.common.api.PageResponse<>(items, page, size, total);
    }

    @Override
    public Optional<String> findGrantPolicy() {
        return jdbcTemplate.query("""
                SELECT parameters::text FROM supervisor_review_policies
                 WHERE policy_code = 'access_grant' AND enabled = true
                """, (rs, row) -> rs.getString(1)).stream().findFirst();
    }

    @Override
    public void saveGrantPolicy(String policyJson) {
        int changed = jdbcTemplate.update("""
                UPDATE supervisor_review_policies SET parameters = parameters || CAST(:parameters AS jsonb), updated_at = now()
                 WHERE policy_code = 'access_grant' AND enabled = true
                """, Map.of("parameters", policyJson));
        if (changed != 1) throw new IllegalStateException("授权政策未配置");
    }

    // M002-F20/F22：岗位高危挂起对账每次派生都要查，按员工定向查询，不再读整张申请表。
    @Override
    public List<AccessGrantRequestRecord> listPendingGrantRequests(String targetUserId, String requestType) {
        return jdbcTemplate.query("""
                SELECT id, request_type, target_user_id, target_role_id, template_id, position_code,
                       staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                       permission_codes, valid_from, expires_at, single_use, status, review_id,
                       reason, requested_by, decided_by, decided_at, project_id, merchant_id,
                       created_at, updated_at
                  FROM access_grant_requests
                 WHERE target_user_id = :target_user_id AND request_type = :request_type AND status = 'pending'
                 ORDER BY created_at, id
                """, Map.of("target_user_id", targetUserId, "request_type", requestType), this::mapGrantRequest);
    }

    @Override
    public List<AccessGrantRequestRecord> listGrantRequestsForTarget(String targetUserId) {
        return jdbcTemplate.query("""
                SELECT id, request_type, target_user_id, target_role_id, template_id, position_code,
                       staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                       permission_codes, valid_from, expires_at, single_use, status, review_id,
                       reason, requested_by, decided_by, decided_at, project_id, merchant_id,
                       created_at, updated_at
                  FROM access_grant_requests
                 WHERE target_user_id = :target_user_id
                 ORDER BY created_at, id
                """, Map.of("target_user_id", targetUserId), this::mapGrantRequest);
    }

    // M002-F22：在岗名单按岗位行定向查询，不再列全部员工逐个查岗。
    @Override
    public List<String> listUserIdsAssignedToPosition(String positionCode, String staffLevelId) {
        return jdbcTemplate.queryForList("""
                SELECT user_id FROM user_position_assignments
                 WHERE position_code = :position_code AND staff_level_id = :staff_level_id
                 ORDER BY user_id
                """, Map.of("position_code", positionCode, "staff_level_id", staffLevelId), String.class);
    }

    // M002-F22：实际挂在这张映射上的员工，只按映射 id 取人；映射列为空的存量行不兜底、不回填（仓库 AGENTS.md 第 8 条）。
    @Override
    public List<String> listUserIdsOnPositionTemplate(PositionRoleTemplate mapping) {
        return jdbcTemplate.queryForList("""
                SELECT user_id FROM user_position_assignments WHERE assigned_position_template_id = :mapping_id ORDER BY user_id
                """, Map.of("mapping_id", mapping.id()), String.class);
    }

    @Override
    public Optional<String> findAssignedPositionRoleId(String userId) {
        return jdbcTemplate.queryForList("SELECT assigned_role_id FROM user_position_assignments WHERE user_id = :user_id",
                Map.of("user_id", userId), String.class).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    public Optional<String> findAssignedPositionTemplateId(String userId) {
        return jdbcTemplate.queryForList("SELECT assigned_position_template_id FROM user_position_assignments WHERE user_id = :user_id",
                Map.of("user_id", userId), String.class).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    public List<AccessGrantRequestRecord> listGrantRequests(Instant createdAtFrom) {
        if (createdAtFrom == null) {
            return jdbcTemplate.query("""
                    SELECT id, request_type, target_user_id, target_role_id, template_id, position_code,
                           staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                           permission_codes, valid_from, expires_at, single_use, status, review_id,
                           reason, requested_by, decided_by, decided_at, project_id, merchant_id,
                           created_at, updated_at
                      FROM access_grant_requests
                     ORDER BY created_at DESC, id
                    """, this::mapGrantRequest);
        }
        return jdbcTemplate.query("""
                SELECT id, request_type, target_user_id, target_role_id, template_id, position_code,
                       staff_level_id, base_salary_amount_cent, salary_currency, salary_detail,
                       permission_codes, valid_from, expires_at, single_use, status, review_id,
                       reason, requested_by, decided_by, decided_at, project_id, merchant_id,
                       created_at, updated_at
                  FROM access_grant_requests
                 WHERE created_at >= :created_at_from
                 ORDER BY created_at DESC, id
                """, new MapSqlParameterSource()
                .addValue("created_at_from", timestampWithTimeZone(createdAtFrom)), this::mapGrantRequest);
    }

    @Override
    @Transactional
    public int revokeTemplateApplications(String userId, List<String> applicationIds, String revokedBy, Instant revokedAt) {
        if (applicationIds.isEmpty()) {
            return 0;
        }
        return jdbcTemplate.update("""
                UPDATE permission_template_applications
                   SET status = 'revoked', revoked_by = :actor_id, revoked_at = :changed_at
                 WHERE target_id = :user_id AND status = 'active'
                   AND id = ANY (CAST(:application_ids AS varchar[]))
                """, new MapSqlParameterSource()
                .addValue("user_id", userId).addValue("actor_id", revokedBy).addValue("changed_at", timestampWithTimeZone(revokedAt))
                .addValue("application_ids", applicationIds.toArray(String[]::new), java.sql.Types.ARRAY));
    }

    @Override
    @Transactional
    public void replacePositionGrants(String userId, String roleId, String mappingId, List<String> applicationIds,
                                      String actorId, Instant changedAt) {
        if (roleId != null || !applicationIds.isEmpty()) requireEmploymentGrantAllowed(userId);
        var parameters = new MapSqlParameterSource()
                .addValue("user_id", userId).addValue("role_id", roleId).addValue("mapping_id", mappingId)
                .addValue("application_ids", applicationIds.toArray(String[]::new), java.sql.Types.ARRAY)
                .addValue("actor_id", actorId).addValue("changed_at", timestampWithTimeZone(changedAt));
        jdbcTemplate.update("""
                UPDATE permission_template_applications
                   SET status = 'revoked', revoked_by = :actor_id, revoked_at = :changed_at
                 WHERE target_id = :user_id AND status = 'active'
                   AND id = ANY ((SELECT position_application_ids FROM user_position_assignments
                                   WHERE user_id = :user_id)::varchar[])
                   AND id <> ALL (:application_ids) -- M002-F32：保留下来的原岗位派生套用（同岗重定、映射原样重存）不撤销
                """, parameters);
        int changed = jdbcTemplate.update("""
                UPDATE user_position_assignments
                   SET assigned_role_id = :role_id, assigned_position_template_id = :mapping_id, position_application_ids = :application_ids
                 WHERE user_id = :user_id
                """, parameters);
        if (changed != 1) {
            throw new IllegalStateException("岗位派生授权未能保存");
        }
        dropHoldsOfRolesNoLongerHeld(userId);
    }

    @Override
    @Transactional
    public List<PermissionEffect> findPermissionEffects(String userId, Instant checkedAt) {
        expireLapsedEffects(userId, checkedAt);
        MapSqlParameterSource unexpired = new MapSqlParameterSource("user_id", userId).addValue("checked_at", timestampWithTimeZone(checkedAt));
        List<PermissionEffect> effects = new ArrayList<>();
        effects.addAll(jdbcTemplate.query("""
                SELECT ur.user_id, rp.permission_code, 'grant' AS effect, 'ROLE' AS source,
                       r.id AS source_id, NULL::timestamptz AS valid_from, NULL::timestamptz AS valid_until,
                       FALSE AS single_use, FALSE AS consumed
                  FROM user_roles ur
                  JOIN roles r ON r.id = ur.role_id AND r.status = 'active'
                  JOIN role_permissions rp ON rp.role_id = r.id
                 WHERE ur.user_id = :user_id
                """, Map.of("user_id", userId), this::mapPermissionEffect));
        effects.addAll(jdbcTemplate.query("""
                SELECT position.user_id, permission.permission_code, 'grant' AS effect, 'ROLE' AS source,
                       role.id AS source_id, NULL::timestamptz AS valid_from, NULL::timestamptz AS valid_until,
                       FALSE AS single_use, FALSE AS consumed
                  FROM user_position_assignments position
                  JOIN roles role ON role.id = position.assigned_role_id AND role.status = 'active'
                  JOIN role_permissions permission ON permission.role_id = role.id
                 WHERE position.user_id = :user_id
                """, Map.of("user_id", userId), this::mapPermissionEffect));
        effects.addAll(jdbcTemplate.query("""
                SELECT pta.target_id AS user_id, pti.permission_code, pti.effect, 'TEMPLATE_APPLICATION' AS source,
                       pta.id AS source_id, GREATEST(pta.valid_from, pt.valid_from) AS valid_from,
                       LEAST(pta.valid_until, pt.valid_to) AS valid_until,
                       (pta.single_use OR pt.single_use) AS single_use, pta.consumed AS consumed
                  FROM permission_template_applications pta
                  JOIN permission_templates pt ON pt.id = pta.template_id AND pt.status = 'active'
                  JOIN permission_template_items pti ON pti.template_id = pt.id
                 WHERE pta.target_type = 'user'
                   AND pta.target_id = :user_id
                   AND pta.status = 'active'
                   AND COALESCE(LEAST(pta.valid_until, pt.valid_to), 'infinity') > :checked_at
                """, unexpired, this::mapPermissionEffect));
        effects.addAll(jdbcTemplate.query("""
                SELECT subject_id AS user_id, permission_code, 'grant' AS effect, 'TEMPORARY_GRANT' AS source,
                       grant_group_id::text AS source_id, valid_from, expires_at AS valid_until,
                       single_use, consumed
                  FROM temporary_permission_grants
                 WHERE subject_type = 'user'
                   AND subject_id = :user_id
                   AND status = 'active'
                   AND expires_at > :checked_at
                """, unexpired, this::mapPermissionEffect));
        effects.addAll(jdbcTemplate.query("""
                SELECT user_id, permission_code, effect,
                       CASE origin WHEN 'position_hold' THEN 'POSITION_HOLD' ELSE 'USER_OVERRIDE' END AS source,
                       user_id || ':' || permission_code || ':' || effect || ':' || origin AS source_id,
                       NULL::timestamptz AS valid_from, NULL::timestamptz AS valid_until,
                       FALSE AS single_use, FALSE AS consumed
                  FROM user_permission_overrides
                 WHERE user_id = :user_id
                """, Map.of("user_id", userId), this::mapPermissionEffect));
        return effects;
    }

    // M006-G-06（PGM-1.10.1「到期、单次消耗、失效全部留痕」）：读取有效权限前，把本人已到期仍标 active 的
    // 临时授权 / 模板应用置为 expired 并各写一条用量日志；UPDATE 只命中 active 行，重复读取不再写，幂等。
    // ponytail: 读时顺带清理、只扫本人行；模板套用的按时全量到期由 PermissionExpiryJob 复用 expireTemplateApplications（M001-F03）。
    // 1325-R1：只读事务里写不了库，留给下一次可写的判断清理；到期的由 findPermissionEffects 的查询条件自己排除。
    private void expireLapsedEffects(String userId, Instant checkedAt) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            return;
        }
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("user_id", userId)
                .addValue("checked_at", timestampWithTimeZone(checkedAt));
        for (Map<String, Object> grant : jdbcTemplate.queryForList("""
                UPDATE temporary_permission_grants
                   SET status = 'expired'
                 WHERE subject_type = 'user'
                   AND subject_id = :user_id
                   AND status = 'active'
                   AND expires_at IS NOT NULL
                   AND expires_at <= :checked_at
             RETURNING id::text AS source_id, permission_code
                """, parameters)) {
            logExpiry(null, userId, (String) grant.get("permission_code"),
                    "expired:temporary_grant:" + grant.get("source_id"), checkedAt);
        }
        expireTemplateApplications(userId, null, checkedAt);
    }

    @Override
    @Transactional
    public int expireLapsedTemplateApplications(Instant checkedAt) {
        return expireTemplateApplications(null, null, checkedAt);
    }

    @Override
    @Transactional
    public int expireLapsedTemplateApplications(String templateId, Instant checkedAt) {
        return expireTemplateApplications(null, templateId, checkedAt);
    }

    // userId 与 templateId 都为 null 时处理全部员工（M001-F03 到期作业）；templateId 非空时只处理该模板（M001-F17 修改入口）。
    // UPDATE 只命中 active 行，重复运行不再写，幂等。过滤按需拼固定片段（不用「参数 IS NULL OR」），读取有效权限这条热路径仍走 target_id 条件。
    // M001-F17：实际截止取套用行与模板中较早的一个（LEAST 忽略 NULL），与有效权限查询同口径。
    private int expireTemplateApplications(String userId, String templateId, Instant checkedAt) {
        String targetFilter = (userId == null ? "" : "AND application.target_id = :user_id")
                + (templateId == null ? "" : " AND application.template_id = :template_id");
        List<Map<String, Object>> expired = jdbcTemplate.queryForList("""
                UPDATE permission_template_applications AS application
                   SET status = 'expired'
                  FROM permission_templates AS template
                 WHERE application.template_id = template.id
                   AND application.target_type = 'user'
                   %s
                   AND application.status = 'active'
                   AND LEAST(application.valid_until, template.valid_to) <= :checked_at
             RETURNING application.id AS source_id, application.target_id AS user_id
                """.formatted(targetFilter), new MapSqlParameterSource()
                .addValue("user_id", userId)
                .addValue("template_id", templateId)
                .addValue("checked_at", timestampWithTimeZone(checkedAt)));
        for (Map<String, Object> application : expired) {
            logExpiry((String) application.get("source_id"), (String) application.get("user_id"), null, "expired", checkedAt);
        }
        return expired.size();
    }

    @Override
    @Transactional
    public void updateUserScope(String userId, String organizationId, String merchantId, String actorId, Instant changedAt) {
        var parameters = new MapSqlParameterSource()
                .addValue("user_id", userId).addValue("organization_id", organizationId).addValue("merchant_id", merchantId)
                .addValue("changed_at", timestampWithTimeZone(changedAt));
        int changed = jdbcTemplate.update("""
                UPDATE access_users SET organization_id = :organization_id, merchant_id = :merchant_id WHERE id = :user_id
                """, parameters);
        if (changed != 1) {
            throw new IllegalStateException("账号归属未能保存");
        }
        // 员工档案同步：project_id = 综合体/组织归属，merchant_id = 所属商户（未关联档案的账号无行可更新）。
        jdbcTemplate.update("""
                UPDATE staff_profiles
                   SET project_id = COALESCE(:organization_id, project_id), merchant_id = :merchant_id, updated_at = :changed_at
                 WHERE user_id = :user_id
                """, parameters);
    }

    @Override
    @Transactional
    public void saveUserPermissionOverrides(String userId, List<String> permissionCodes, Effect effect, String reason, String createdBy) {
        if (effect == Effect.GRANT) requireEmploymentGrantAllowed(userId);
        upsertOverrides(userId, permissionCodes, effect, "explicit", reason, createdBy);
    }

    @Override
    @Transactional
    public void saveHighRiskHolds(String userId, List<String> permissionCodes, String reason, String createdBy) {
        upsertOverrides(userId, permissionCodes, Effect.DENY, "position_hold", reason, createdBy);
    }

    // M002-F02：挂起行与员工显式行按 origin 分行，冲突键随主键带上 origin，同码显式拒绝不再改写挂起行。
    private void upsertOverrides(String userId, List<String> permissionCodes, Effect effect, String origin, String reason, String createdBy) {
        for (String permissionCode : permissionCodes) {
            jdbcTemplate.update("""
                    INSERT INTO user_permission_overrides (user_id, permission_code, effect, origin, reason, created_at, created_by)
                    VALUES (:user_id, :permission_code, :effect, :origin, :reason, now(), :created_by)
                    ON CONFLICT (user_id, permission_code, effect, origin)
                    DO UPDATE SET reason = EXCLUDED.reason, created_at = EXCLUDED.created_at, created_by = EXCLUDED.created_by
                    """, new MapSqlParameterSource()
                    .addValue("user_id", userId)
                    .addValue("permission_code", permissionCode)
                    .addValue("effect", effect.name().toLowerCase(java.util.Locale.ROOT))
                    .addValue("origin", origin)
                    .addValue("reason", reason)
                    .addValue("created_by", createdBy));
        }
    }

    @Override
    @Transactional
    public int deleteUserPermissionOverrides(String userId, List<String> permissionCodes, Effect effect) {
        return jdbcTemplate.update("""
                DELETE FROM user_permission_overrides
                 WHERE user_id = :user_id
                   AND effect = :effect
                   AND permission_code IN (:permission_codes)
                """, new MapSqlParameterSource()
                .addValue("user_id", userId)
                .addValue("effect", effect.name().toLowerCase(java.util.Locale.ROOT))
                .addValue("permission_codes", permissionCodes));
    }

    @Override
    @Transactional
    public int deleteHighRiskHolds(String userId, List<String> permissionCodes) {
        return deleteOverridesByOrigin(userId, permissionCodes, Effect.DENY, "position_hold");
    }

    @Override
    @Transactional
    public int deleteExplicitDenies(String userId, List<String> permissionCodes) {
        return deleteOverridesByOrigin(userId, permissionCodes, Effect.DENY, "explicit");
    }

    @Override
    public List<ExplicitDenyRow> findExplicitDenies(String userId, List<String> permissionCodes) {
        return jdbcTemplate.query("""
                SELECT permission_code, reason, created_by, created_at
                  FROM user_permission_overrides
                 WHERE user_id = :user_id AND effect = 'deny' AND origin = 'explicit'
                   AND permission_code IN (:permission_codes)
                 ORDER BY permission_code
                """, new MapSqlParameterSource().addValue("user_id", userId).addValue("permission_codes", permissionCodes),
                (rs, row) -> new ExplicitDenyRow(rs.getString("permission_code"), rs.getString("reason"),
                        rs.getString("created_by"), nullableInstant(rs, "created_at")));
    }

    private int deleteOverridesByOrigin(String userId, List<String> permissionCodes, Effect effect, String origin) {
        return jdbcTemplate.update("""
                DELETE FROM user_permission_overrides
                 WHERE user_id = :user_id
                   AND effect = :effect
                   AND origin = :origin
                   AND permission_code IN (:permission_codes)
                """, new MapSqlParameterSource()
                .addValue("user_id", userId)
                .addValue("effect", effect.name().toLowerCase(java.util.Locale.ROOT))
                .addValue("origin", origin)
                .addValue("permission_codes", permissionCodes));
    }

    private void logExpiry(String applicationId, String userId, String permissionCode, String reason, Instant occurredAt) {
        jdbcTemplate.update("""
                INSERT INTO permission_template_usage_logs (
                    id, application_id, user_id, permission_code, result, reason, occurred_at
                )
                VALUES (:id, :application_id, :user_id, :permission_code, 'expired', :reason, :occurred_at)
                """, new MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("application_id", applicationId)
                .addValue("user_id", userId)
                .addValue("permission_code", permissionCode)
                .addValue("reason", reason)
                .addValue("occurred_at", timestampWithTimeZone(occurredAt)));
    }

    @Override
    @Transactional
    public boolean markSingleUsePermissionConsumed(
            String sourceId,
            String permissionCode,
            String userId,
            Instant consumedAt
    ) {
        return markSingleUsePermissionConsumed(sourceId, permissionCode, userId, consumedAt, null, null);
    }

    // XM-M002-J（V437）：消耗日志同时记下用掉它的那次请求（幂等键、请求摘要）；不在控制器请求里时两列为空。
    @Override
    @Transactional
    public boolean markSingleUsePermissionConsumed(
            String sourceId,
            String permissionCode,
            String userId,
            Instant consumedAt,
            String idempotencyKey,
            String requestDigest
    ) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("source_id", sourceId)
                .addValue("permission_code", permissionCode)
                .addValue("user_id", userId)
                .addValue("consumed_at", timestampWithTimeZone(consumedAt))
                .addValue("usage_log_id", UUID.randomUUID())
                .addValue("idempotency_key", idempotencyKey)
                .addValue("request_digest", requestDigest);
        // AND consumed = FALSE is the atomic guard against TOCTOU races.
        // If another concurrent request already consumed this grant, UPDATE returns 0 rows.
        int templateRows = jdbcTemplate.update("""
                UPDATE permission_template_applications AS application
                   SET consumed = TRUE,
                       consumed_at = :consumed_at
                  FROM permission_templates AS template
                 WHERE application.id = :source_id
                   AND application.template_id = template.id
                   AND application.target_id = :user_id
                   AND (application.single_use OR template.single_use)
                   AND application.status = 'active'
                   AND application.consumed = FALSE
                """, parameters);
        List<String> consumedGrantCodes = templateRows == 0 ? jdbcTemplate.queryForList("""
                UPDATE temporary_permission_grants
                   SET consumed = TRUE,
                       consumed_at = :consumed_at
                 WHERE grant_group_id = :source_id
                   AND subject_id = :user_id
                   AND status = 'active'
                   AND single_use = TRUE
                   AND consumed = FALSE
                RETURNING permission_code
                """, parameters, String.class) : List.of();
        boolean consumed = templateRows > 0 || !consumedGrantCodes.isEmpty();
        if (consumed) {
            parameters.addValue("application_id", templateRows > 0 ? sourceId : null)
                    .addValue("reason", templateRows > 0 ? "single_use"
                            : "single_use:temporary_grant:" + sourceId);
            // XM-D029-004（PGM-041「单次消耗全部留痕」）：整组消耗时，本次被标成已消耗的每个权限码各写一条使用日志。
            List<String> loggedCodes = templateRows > 0 ? List.of(permissionCode) : consumedGrantCodes;
            for (String loggedCode : loggedCodes) {
                jdbcTemplate.update("""
                        INSERT INTO permission_template_usage_logs (
                            id, application_id, user_id, permission_code, result, reason, occurred_at,
                            idempotency_key, request_digest
                        )
                        VALUES (
                            :usage_log_id, :application_id, :user_id, :permission_code, 'consumed', :reason, :consumed_at,
                            :idempotency_key, :request_digest
                        )
                        """, new MapSqlParameterSource(parameters.getValues())
                        .addValue("usage_log_id", UUID.randomUUID())
                        .addValue("permission_code", loggedCode));
            }
        }
        return consumed;
    }

    // XM-M002-J：模板套用记在 application_id，临时授权组号记在 reason 的 single_use:temporary_grant: 之后（见上方消耗写入）。
    @Override
    public List<String> singleUseSourcesConsumedBy(String userId, String idempotencyKey, String requestDigest) {
        return jdbcTemplate.queryForList("""
                SELECT DISTINCT COALESCE(application_id, substring(reason FROM '^single_use:temporary_grant:(.+)$')) AS source_id
                  FROM permission_template_usage_logs
                 WHERE user_id = :user_id
                   AND idempotency_key = :idempotency_key
                   AND request_digest = :request_digest
                   AND result = 'consumed'
                """, new MapSqlParameterSource()
                .addValue("user_id", userId)
                .addValue("idempotency_key", idempotencyKey)
                .addValue("request_digest", requestDigest), String.class);
    }

    // M723-F08：把 markSingleUsePermissionConsumed 做的事反过来——来源改回未消耗、消耗时间清空（按来源类型分别处理，与消耗时一致）。
    // 消耗日志只追加（V140 触发器禁止 UPDATE / DELETE，第 656 行「单次消耗……全部留痕」），不删本次的「consumed」行，
    // 而是对本次撤回的每个码各追加一条 result='released' 的留痕（同来源、同操作人、同请求信息）。两处读取口径不同：
    // singleUseSourceConsumedByRequest 读取时两种行相抵（撤回过的不算本请求用掉）；singleUseSourcesConsumedBy 只认 consumed 行、
    // 不相抵——已撤回的失败请求在来源被别的请求用掉之后重发，仍按重放返回第一次的失败结果，不消耗、不执行。
    @Override
    @Transactional
    public void releaseSingleUsePermissionConsumption(
            String sourceId,
            String permissionCode,
            String userId,
            String idempotencyKey,
            String requestDigest
    ) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("source_id", sourceId)
                .addValue("user_id", userId)
                .addValue("idempotency_key", idempotencyKey)
                .addValue("request_digest", requestDigest)
                .addValue("released_at", timestampWithTimeZone(Instant.now()));
        int templateRows = jdbcTemplate.update("""
                UPDATE permission_template_applications
                   SET consumed = FALSE,
                       consumed_at = NULL
                 WHERE id = :source_id
                   AND target_id = :user_id
                   AND consumed = TRUE
                """, parameters);
        List<String> releasedGrantCodes = templateRows == 0 ? jdbcTemplate.queryForList("""
                UPDATE temporary_permission_grants
                   SET consumed = FALSE,
                       consumed_at = NULL
                 WHERE grant_group_id = :source_id
                   AND subject_id = :user_id
                   AND consumed = TRUE
                RETURNING permission_code
                """, parameters, String.class) : List.of();
        if (templateRows == 0 && releasedGrantCodes.isEmpty()) {
            return;
        }
        parameters.addValue("application_id", templateRows > 0 ? sourceId : null)
                .addValue("reason", templateRows > 0 ? "single_use" : "single_use:temporary_grant:" + sourceId);
        for (String releasedCode : templateRows > 0 ? List.of(permissionCode) : releasedGrantCodes) {
            jdbcTemplate.update("""
                    INSERT INTO permission_template_usage_logs (
                        id, application_id, user_id, permission_code, result, reason, occurred_at,
                        idempotency_key, request_digest
                    )
                    VALUES (
                        :usage_log_id, :application_id, :user_id, :permission_code, 'released', :reason, :released_at,
                        :idempotency_key, :request_digest
                    )
                    """, new MapSqlParameterSource(parameters.getValues())
                    .addValue("usage_log_id", UUID.randomUUID())
                    .addValue("permission_code", releasedCode));
        }
    }

    // M723-F10：该来源的这个码是否正是这名操作人以这个幂等键、这个请求摘要用掉的——consumed 行多于 released 行才算（撤回过的不算）。
    @Override
    public boolean singleUseSourceConsumedByRequest(
            String sourceId,
            String permissionCode,
            String userId,
            String idempotencyKey,
            String requestDigest
    ) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT count(*) FILTER (WHERE result = 'consumed') > count(*) FILTER (WHERE result = 'released')
                  FROM permission_template_usage_logs
                 WHERE user_id = :user_id
                   AND permission_code = :permission_code
                   AND idempotency_key = :idempotency_key
                   AND request_digest = :request_digest
                   AND (application_id = :source_id OR reason = 'single_use:temporary_grant:' || :source_id)
                """, new MapSqlParameterSource()
                .addValue("source_id", sourceId)
                .addValue("permission_code", permissionCode)
                .addValue("user_id", userId)
                .addValue("idempotency_key", idempotencyKey)
                .addValue("request_digest", requestDigest), Boolean.class));
    }

    // XM-M002-J：每个不在事务里的写请求进控制器前都要问一次，只查两张来源表的「有效、单次、未消耗」行，不走 findPermissionEffects 的整套读取与到期清理。
    @Override
    public boolean hasUnconsumedSingleUseGrant(String userId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                           SELECT 1
                             FROM temporary_permission_grants
                            WHERE subject_type = 'user'
                              AND subject_id = :user_id
                              AND status = 'active'
                              AND single_use = TRUE
                              AND consumed = FALSE
                       )
                    OR EXISTS (
                           SELECT 1
                             FROM permission_template_applications AS application
                             JOIN permission_templates AS template ON template.id = application.template_id
                            WHERE application.target_type = 'user'
                              AND application.target_id = :user_id
                              AND application.status = 'active'
                              AND application.consumed = FALSE
                              AND (application.single_use OR template.single_use)
                       )
                """, new MapSqlParameterSource("user_id", userId), Boolean.class));
    }

    private void insertTemplateItems(List<PermissionTemplateItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO permission_template_items (
                    template_id, permission_code, effect, data_scope, sensitive
                )
                VALUES (
                    :template_id, :permission_code, :effect, :data_scope, :sensitive
                )
                """, items.stream()
                .map(item -> new MapSqlParameterSource()
                        .addValue("template_id", item.templateId())
                        .addValue("permission_code", item.permissionCode())
                        .addValue("effect", effectCode(item.effect()))
                        .addValue("data_scope", item.dataScope())
                        .addValue("sensitive", item.sensitive()))
                .toArray(MapSqlParameterSource[]::new));
    }

    private MapSqlParameterSource templateParameters(PermissionTemplate template) {
        return new MapSqlParameterSource()
                .addValue("id", template.id())
                .addValue("template_code", template.templateCode())
                .addValue("template_name", template.templateName())
                .addValue("description", template.description())
                .addValue("template_type", template.templateType())
                .addValue("source_template_id", template.sourceTemplateId())
                .addValue("owner_scope_type", template.ownerScopeType())
                .addValue("owner_scope_id", template.ownerScopeId())
                .addValue("usage_mode", template.usageMode())
                .addValue("valid_from", timestampWithTimeZone(template.validFrom()))
                .addValue("valid_to", timestampWithTimeZone(template.validUntil()))
                .addValue("single_use", template.singleUse())
                .addValue("status", template.status())
                .addValue("reason", template.reason())
                .addValue("approved_by", template.approvedBy())
                .addValue("approved_at", timestampWithTimeZone(template.approvedAt()))
                .addValue("created_at", timestampWithTimeZone(template.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(template.updatedAt()));
    }

    private MapSqlParameterSource applicationParameters(PermissionTemplateApplication application) {
        return new MapSqlParameterSource()
                .addValue("id", application.id())
                .addValue("template_id", application.templateId())
                .addValue("target_type", application.targetType())
                .addValue("target_id", application.targetId())
                .addValue("valid_from", timestampWithTimeZone(application.validFrom()))
                .addValue("valid_until", timestampWithTimeZone(application.validUntil()))
                .addValue("single_use", application.singleUse())
                .addValue("consumed", application.consumed())
                .addValue("status", application.status())
                .addValue("applied_by", application.appliedBy())
                .addValue("applied_at", timestampWithTimeZone(application.appliedAt()))
                .addValue("revoked_by", application.revokedBy())
                .addValue("revoked_at", timestampWithTimeZone(application.revokedAt()));
    }

    private MapSqlParameterSource grantRequestParameters(AccessGrantRequestRecord request) {
        return new MapSqlParameterSource()
                .addValue("id", request.id())
                .addValue("request_type", request.requestType())
                .addValue("target_user_id", request.targetUserId())
                .addValue("target_role_id", request.targetRoleId())
                .addValue("template_id", request.templateId())
                .addValue("position_code", request.positionCode())
                .addValue("staff_level_id", request.staffLevelId())
                .addValue("base_salary_amount_cent", request.baseSalaryAmountCent())
                .addValue("salary_currency", request.salaryCurrency())
                .addValue("salary_detail", request.salaryDetail())
                .addValue("permission_codes", encodeEvidenceIds(request.permissionCodes()))
                .addValue("valid_from", timestampWithTimeZone(request.validFrom()))
                .addValue("expires_at", timestampWithTimeZone(request.expiresAt()))
                .addValue("single_use", request.singleUse())
                .addValue("status", request.status())
                .addValue("review_id", request.reviewId())
                .addValue("reason", request.reason())
                .addValue("requested_by", request.requestedBy())
                .addValue("decided_by", request.decidedBy())
                .addValue("decided_at", timestampWithTimeZone(request.decidedAt()))
                .addValue("project_id", request.projectId())
                .addValue("merchant_id", request.merchantId())
                .addValue("created_at", timestampWithTimeZone(request.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(request.updatedAt()));
    }

    private PermissionDefinition mapPermission(ResultSet resultSet, int rowNumber) throws SQLException {
        return new PermissionDefinition(
                resultSet.getString("permission_code"),
                resultSet.getString("permission_name"),
                resultSet.getString("domain"),
                resultSet.getString("risk_level"),
                resultSet.getBoolean("requires_approval"),
                resultSet.getString("status")
        );
    }

    private PermissionTemplateItem mapTemplateItem(ResultSet resultSet, int rowNumber) throws SQLException {
        return new PermissionTemplateItem(
                resultSet.getString("template_id"),
                resultSet.getString("permission_code"),
                effect(resultSet.getString("effect")),
                resultSet.getString("data_scope"),
                resultSet.getBoolean("sensitive")
        );
    }

    private PermissionTemplate mapTemplate(ResultSet resultSet, int rowNumber) throws SQLException {
        return new PermissionTemplate(
                resultSet.getString("id"),
                resultSet.getString("template_code"),
                resultSet.getString("template_name"),
                resultSet.getString("description"),
                resultSet.getString("template_type"),
                resultSet.getString("source_template_id"),
                resultSet.getString("owner_scope_type"),
                resultSet.getString("owner_scope_id"),
                resultSet.getString("usage_mode"),
                nullableInstant(resultSet, "valid_from"),
                nullableInstant(resultSet, "valid_to"),
                resultSet.getBoolean("single_use"),
                resultSet.getString("status"),
                resultSet.getString("reason"),
                resultSet.getString("approved_by"),
                nullableInstant(resultSet, "approved_at"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at"),
                readPermissionCodes(resultSet)
        );
    }

    private static List<String> readPermissionCodes(ResultSet resultSet) throws SQLException {
        java.sql.Array array = resultSet.getArray("permission_codes");
        if (array == null) {
            return List.of();
        }
        String[] codes = (String[]) array.getArray();
        return codes == null ? List.of() : java.util.Arrays.asList(codes);
    }

    private AccessUser mapUser(ResultSet resultSet, int rowNumber) throws SQLException {
        return new AccessUser(
                resultSet.getString("id"),
                resultSet.getString("username"),
                resultSet.getString("account_type"),
                resultSet.getString("organization_id"),
                resultSet.getString("merchant_id"),
                resultSet.getString("status"),
                nullableInstant(resultSet, "created_at"),
                resultSet.getString("phone_hash"),
                resultSet.getString("created_via"),
                resultSet.getString("consent_reference"),
                decodeEvidenceIds(resultSet.getString("evidence_attachment_ids")),
                resultSet.getString("operator_note")
        );
    }

    private String encodeEvidenceIds(List<String> evidenceAttachmentIds) {
        if (evidenceAttachmentIds == null || evidenceAttachmentIds.isEmpty()) {
            return null;
        }
        return String.join(",", evidenceAttachmentIds.stream()
                .filter(value -> value != null && !value.isBlank())
                .toList());
    }

    private List<String> decodeEvidenceIds(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String item : value.split(",")) {
            if (!item.isBlank()) {
                result.add(item);
            }
        }
        return result;
    }

    private StaffLevelRecord mapStaffLevel(ResultSet resultSet, int rowNumber) throws SQLException {
        return new StaffLevelRecord(
                resultSet.getString("id"),
                resultSet.getString("main_level"),
                resultSet.getString("sub_level"),
                resultSet.getInt("level_rank"),
                resultSet.getString("salary_policy_summary"),
                resultSet.getString("status"),
                nullableInstant(resultSet, "created_at")
        );
    }

    private StaffLevelAssignment mapStaffLevelAssignment(ResultSet resultSet, int rowNumber) throws SQLException {
        long salary = resultSet.getLong("base_salary_amount_cent");
        Long baseSalary = resultSet.wasNull() ? null : salary;
        return new StaffLevelAssignment(
                resultSet.getString("user_id"),
                resultSet.getString("staff_level_id"),
                baseSalary,
                resultSet.getString("salary_currency"),
                resultSet.getString("salary_detail"),
                resultSet.getString("organization_id"),
                resultSet.getString("merchant_id"),
                resultSet.getString("assigned_by"),
                nullableInstant(resultSet, "assigned_at")
        );
    }

    private PositionRoleTemplate mapPositionRoleTemplate(ResultSet resultSet, int rowNumber) throws SQLException {
        return new PositionRoleTemplate(
                resultSet.getString("id"),
                resultSet.getString("position_code"),
                resultSet.getString("staff_level_id"),
                resultSet.getString("role_id"),
                resultSet.getString("template_id"),
                resultSet.getString("organization_id"),
                resultSet.getString("status"),
                resultSet.getString("created_by"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at"),
                nullableInstant(resultSet, "archived_at"), nullableInstant(resultSet, "deleted_at"),
                resultSet.getString("delete_review_id"), resultSet.getString("delete_reason"),
                resultSet.getString("archived_by"), resultSet.getString("archive_reason")
        );
    }

    private UserPositionAssignment mapUserPositionAssignment(ResultSet resultSet, int rowNumber) throws SQLException {
        return new UserPositionAssignment(
                resultSet.getString("user_id"),
                resultSet.getString("position_code"),
                resultSet.getString("staff_level_id"),
                resultSet.getString("organization_id"),
                resultSet.getString("merchant_id"),
                resultSet.getString("assigned_by"),
                nullableInstant(resultSet, "assigned_at")
        );
    }

    private AccessGrantRequestRecord mapGrantRequest(ResultSet resultSet, int rowNumber) throws SQLException {
        long salary = resultSet.getLong("base_salary_amount_cent");
        Long baseSalary = resultSet.wasNull() ? null : salary;
        return new AccessGrantRequestRecord(
                resultSet.getString("id"),
                resultSet.getString("request_type"),
                resultSet.getString("target_user_id"),
                resultSet.getString("target_role_id"),
                resultSet.getString("template_id"),
                resultSet.getString("position_code"),
                resultSet.getString("staff_level_id"),
                baseSalary,
                resultSet.getString("salary_currency"),
                resultSet.getString("salary_detail"),
                decodeEvidenceIds(resultSet.getString("permission_codes")),
                nullableInstant(resultSet, "valid_from"),
                nullableInstant(resultSet, "expires_at"),
                resultSet.getBoolean("single_use"),
                resultSet.getString("status"),
                resultSet.getString("review_id"),
                resultSet.getString("reason"),
                resultSet.getString("requested_by"),
                resultSet.getString("decided_by"),
                nullableInstant(resultSet, "decided_at"),
                resultSet.getString("project_id"),
                resultSet.getString("merchant_id"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at")
        );
    }

    private RoleRecord mapRole(ResultSet resultSet, int rowNumber) throws SQLException {
        String roleId = resultSet.getString("id");
        return new RoleRecord(
                roleId,
                resultSet.getString("role_name"),
                resultSet.getString("description"),
                resultSet.getString("data_scope"),
                resultSet.getString("status"),
                nullableInstant(resultSet, "created_at"),
                findRolePermissionCodes(roleId),
                resultSet.getString("organization_id"),
                resultSet.getBoolean("view_all_projects"),
                findRoleViewableProjectIds(roleId)
        );
    }

    private PermissionEffect mapPermissionEffect(ResultSet resultSet, int rowNumber) throws SQLException {
        return new PermissionEffect(
                resultSet.getString("user_id"),
                resultSet.getString("permission_code"),
                effect(resultSet.getString("effect")),
                Source.valueOf(resultSet.getString("source")),
                resultSet.getString("source_id"),
                nullableInstant(resultSet, "valid_from"),
                nullableInstant(resultSet, "valid_until"),
                resultSet.getBoolean("single_use"),
                resultSet.getBoolean("consumed")
        );
    }

    @Override
    public Optional<TemporaryGrant> findTemporaryGrantById(String id) {
        return findTemporaryGrant(id);
    }

    private Optional<TemporaryGrant> findTemporaryGrant(String id) {
        List<TemporaryGrantRow> rows = jdbcTemplate.query("""
                WITH requested_group AS (
                    SELECT grant_group_id
                      FROM temporary_permission_grants
                     WHERE id = :id
                    UNION
                    SELECT :grant_group_id
                     WHERE EXISTS (
                         SELECT 1
                           FROM temporary_permission_grants
                          WHERE grant_group_id = :grant_group_id
                     )
                )
                SELECT id::text AS id, grant_group_id, subject_id, permission_code, reason, granted_at,
                       expires_at, granted_by, status, valid_from, single_use, consumed, revoked_by, revoked_at
                  FROM temporary_permission_grants
                 WHERE grant_group_id = (
                     SELECT grant_group_id
                       FROM requested_group
                      LIMIT 1
                 )
                 ORDER BY permission_code, id
                """, new MapSqlParameterSource()
                .addValue("id", UUID.fromString(id))
                .addValue("grant_group_id", id), this::mapTemporaryGrantRow);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        TemporaryGrantRow first = rows.get(0);
        String status = rows.stream().anyMatch(row -> "active".equals(row.status()))
                ? "active"
                : first.status();
        return Optional.of(new TemporaryGrant(
                first.grantGroupId(),
                first.subjectId(),
                rows.stream()
                        .map(TemporaryGrantRow::permissionCode)
                        .distinct()
                        .toList(),
                first.validFrom(),
                first.expiresAt(),
                first.singleUse(),
                rows.stream().allMatch(TemporaryGrantRow::consumed),
                status,
                first.reason(),
                first.grantedBy(),
                first.grantedAt(),
                first.revokedBy(),
                first.revokedAt()
        ));
    }

    private TemporaryGrantRow mapTemporaryGrantRow(ResultSet resultSet, int rowNumber) throws SQLException {
        return new TemporaryGrantRow(
                resultSet.getString("id"),
                resultSet.getString("grant_group_id"),
                resultSet.getString("subject_id"),
                resultSet.getString("permission_code"),
                resultSet.getString("reason"),
                nullableInstant(resultSet, "granted_at"),
                nullableInstant(resultSet, "expires_at"),
                resultSet.getString("granted_by"),
                resultSet.getString("status"),
                nullableInstant(resultSet, "valid_from"),
                resultSet.getBoolean("single_use"),
                resultSet.getBoolean("consumed"),
                resultSet.getString("revoked_by"),
                nullableInstant(resultSet, "revoked_at")
        );
    }

    private record TemporaryGrantRow(
            String id,
            String grantGroupId,
            String subjectId,
            String permissionCode,
            String reason,
            Instant grantedAt,
            Instant expiresAt,
            String grantedBy,
            String status,
            Instant validFrom,
            boolean singleUse,
            boolean consumed,
            String revokedBy,
            Instant revokedAt
    ) {
    }

    private List<String> findRolePermissionCodes(String roleId) {
        return jdbcTemplate.query("""
                SELECT permission_code
                  FROM role_permissions
                 WHERE role_id = :role_id
                 ORDER BY permission_code
                """, Map.of("role_id", roleId), (resultSet, rowNumber) -> resultSet.getString("permission_code"));
    }

    private List<String> findRoleViewableProjectIds(String roleId) {
        return jdbcTemplate.query("""
                SELECT viewable_id
                  FROM role_viewable_projects
                 WHERE role_id = :role_id
                 ORDER BY viewable_id
                """, Map.of("role_id", roleId), (resultSet, rowNumber) -> resultSet.getString("viewable_id"));
    }

    private AccessRepository.Effect effect(String effect) {
        return AccessRepository.Effect.valueOf(effect.toUpperCase(java.util.Locale.ROOT));
    }

    private String effectCode(AccessRepository.Effect effect) {
        return effect.name().toLowerCase(java.util.Locale.ROOT);
    }


}
