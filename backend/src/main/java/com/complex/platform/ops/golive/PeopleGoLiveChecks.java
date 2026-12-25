package com.complex.platform.ops.golive;

// 文件版本：V0.05

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.governance.MerchantOwnerAccounts;
import com.complex.platform.ops.golive.PermissionHolders.Holding;
import com.complex.platform.ticketing.TicketDomainCompanyPort;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 上线流程自动核对：人员与权限（第 1058 条 1058-R2）。 */
@Component
class PeopleGoLiveChecks implements GoLiveChecks {

    /** V354 播的六家公司出厂占位名。 */
    private static final Set<String> FACTORY_COMPANY_NAMES = Set.of("平台公司", "长沙项目公司", "娱乐平台公司", "中央餐饮公司", "游乐公司", "传媒公司");

    private static final String APPROVE = "governance.supervisor_review.approve";
    private static final String HR_REVIEW = "staff.hr.review";

    /** 开业就要用、出厂除最高权限本人外没人能办的权限。 */
    static final List<String> OPENING = List.of(APPROVE, "governance.project.manage", "entity.binding.manage", "settlement.config.manage",
            "settlement.internal_price.submit", "refund.authority.manage", "customer.loyalty.manage", "customer.blacklist.request",
            "customer.blacklist.approve", "analytics.operating_params.manage", "platform.sensitive_operation_range.manage", "parking.config.manage",
            "terminal.switch.manage", "terminal.device.bind", "terminal.device.lifecycle", "terminal.work_phone.swap", "mdm.policy.manage",
            "amusement.business_day.manage", "amusement.session.end", "bar.deposit_rule.manage", "bar.payroll.view", "bar.payroll.manage",
            "bar.payroll.approve", "ticket.product.publish.approve", "ticket.product.refundable.approve", "ticket.student_cert.review",
            "ticket.reward.config.manage", "ticket.reward.national.approve", "ticket.reward.rule.approve", "ticket.reward.sales_contract.approve",
            "inventory.quarantine.approve", "finance.payment.register", "finance.refund.create", "finance.ar_ap.manage");

    /** 月底前要用的。 */
    static final List<String> MONTH_END = List.of("finance.period_close.execute", "finance.four_flow_config.manage", "finance.daily_close.lock",
            "finance.daily_close.manage", "finance.payroll.view", "finance.payroll.payment.register", "finance.payroll.export",
            "finance.points_recovery.waive", "ticket.points.billing.manage", "settlement.invoice.export", "energy.reading.approve",
            "staff.performance.rule.approve", "dealer.delivery_resolution.approve", "security.watermark.trace");

    /** 审批人须属对应域主管公司或顶层平台公司的审批，提交时按公司核，不看能不能查看本综合体。 */
    private static final Set<String> COMPANY_APPROVALS = Set.of("ticket.product.publish.approve", "ticket.reward.national.approve",
            "ticket.reward.rule.approve", "ticket.reward.sales_contract.approve");

    /** 业务上不按综合体核人的：上面那几种审批，和办理时只看权限的学生证审核。 */
    private static final Set<String> NOT_BY_PROJECT = Stream.concat(COMPANY_APPROVALS.stream(), Stream.of("ticket.student_cert.review"))
            .collect(Collectors.toUnmodifiableSet());

    /** 有全国那一份、办那一份要全国范围授权的（AuthorizationService.allowsPlatformScope）：岗位只管本综合体的，持有了也办不了。 */
    private static final Set<String> NATIONWIDE = Set.of("settlement.config.manage", "refund.authority.manage", "customer.loyalty.manage",
            "analytics.operating_params.manage", "terminal.switch.manage", "mdm.policy.manage", "ticket.reward.config.manage",
            "ticket.points.billing.manage", "finance.four_flow_config.manage");

    /** 只认经岗位（角色）持有的审批权限，单独授予和临时授权不算，同 SupervisorReviewService 的 specific_role 与 EnergyService。 */
    private static final Set<String> ROLE_ONLY = Stream.concat(COMPANY_APPROVALS.stream(), Stream.of(APPROVE, "ticket.product.refundable.approve",
            "inventory.quarantine.approve", "bar.payroll.approve", "energy.reading.approve", "staff.performance.rule.approve",
            "dealer.delivery_resolution.approve")).collect(Collectors.toUnmodifiableSet());

    private static final List<String> APPROVAL_LINES = List.of("finance_review", "tax_review", "legal_review", "business_review", "operation_review");

    private static final String EMPLOYED = "u.status = 'active' AND NOT EXISTS (SELECT 1 FROM staff_profiles s WHERE s.user_id = u.id"
            + " AND s.employment_status IN ('suspended', 'departed'))";

    private static final String ROLES_HELD = "(SELECT user_id, role_id FROM user_roles"
            + " UNION SELECT user_id, assigned_role_id FROM user_position_assignments) h JOIN roles r ON r.id = h.role_id AND r.status = 'active'";

    private final JdbcTemplate jdbc;
    private final TicketDomainCompanyPort domains;
    private final MerchantOwnerAccounts owners;
    private final AuditDisplayNames displayNames;
    private final PermissionHolders holders;

    PeopleGoLiveChecks(JdbcTemplate jdbc, TicketDomainCompanyPort domains, MerchantOwnerAccounts owners, AuditDisplayNames displayNames,
            PermissionHolders holders) {
        this.jdbc = jdbc;
        this.domains = domains;
        this.owners = owners;
        this.displayNames = displayNames;
        this.holders = holders;
    }

    @Override
    public Map<String, Function<String, List<String>>> byKey() {
        return Map.of("company_profiles", this::companyProfiles,
                "company_links", this::companyLinks,
                "positions_accounts", this::positionsAccounts,
                "direct_superiors", this::directSuperiors,
                "approval_permissions", this::approvalPermissions,
                "bar_owner_accounts", this::barOwnerAccounts,
                "approval_lines", this::approvalLines,
                "hr_owners", this::hrOwners,
                "master_key_profile", this::masterKeyProfile);
    }

    /** 已关联本综合体的在用公司：不是出厂占位名，统一社会信用代码、法定代表人、收款账户都填了。综合体没有出厂占位行，建了就有正式名称。 */
    private List<String> companyProfiles(String projectId) {
        List<String[]> companies = jdbc.query("""
                SELECT e.entity_name, concat_ws('、', CASE WHEN COALESCE(btrim(e.unified_social_credit_code), '') = '' THEN '统一社会信用代码' END,
                           CASE WHEN COALESCE(btrim(e.legal_representative), '') = '' THEN '法定代表人' END,
                           CASE WHEN COALESCE(btrim(e.bank_account_ref), '') = '' THEN '收款账户' END) AS blank
                  FROM business_entity_projects p JOIN business_entities e ON e.id = p.business_entity_id
                 WHERE p.project_id = ? AND e.status = 'active' ORDER BY e.entity_name
                """, (rs, n) -> new String[] {rs.getString("entity_name"), rs.getString("blank")}, projectId);
        if (companies.isEmpty()) {
            return List.of("还没有公司关联本综合体");
        }
        List<String> missing = new ArrayList<>();
        for (String[] company : companies) {
            if (FACTORY_COMPANY_NAMES.contains(company[0])) {
                missing.add("「" + company[0] + "」还是出厂占位名，要改成营业执照上的名称");
            }
            if (!company[1].isEmpty()) {
                missing.add("「" + company[0] + "」没填" + company[1]);
            }
        }
        return missing;
    }

    /** 在用的城市项目公司恰好一家；有在营商户的业态，对应域主管公司都已关联。同一业态归同一家公司，各取一家商户解析（「其他」按各自指定的主管公司）。 */
    private List<String> companyLinks(String projectId) {
        Map<String, String> linked = new HashMap<>();
        jdbc.query("SELECT e.id, e.entity_role FROM business_entity_projects p JOIN business_entities e ON e.id = p.business_entity_id"
                + " WHERE p.project_id = ? AND e.status = 'active'", rs -> {
                    linked.put(rs.getString("id"), rs.getString("entity_role"));
                }, projectId);
        Set<String> missing = new LinkedHashSet<>();
        long city = linked.values().stream().filter("project_company"::equals).count();
        if (city != 1) {
            missing.add(city == 0 ? "还没有关联在用的城市项目公司" : "关联了 " + city + " 家在用的城市项目公司，只能有一家");
        }
        List<String[]> shops = jdbc.query("SELECT DISTINCT ON (m.merchant_type, CASE WHEN m.merchant_type = 'other' THEN COALESCE(m.supervising_company_id, m.id) END)"
                + " m.id, m.merchant_name FROM merchants m WHERE " + SalesGoLiveChecks.IN_BUSINESS + " ORDER BY m.merchant_type,"
                + " CASE WHEN m.merchant_type = 'other' THEN COALESCE(m.supervising_company_id, m.id) END, m.id",
                (rs, n) -> new String[] {rs.getString("id"), rs.getString("merchant_name")}, projectId, projectId);
        for (String[] shop : shops) {
            try {
                String company = domains.domainCompanyOfMerchant(shop[0], projectId);
                if (!linked.containsKey(company)) {
                    missing.add("「" + domains.companyName(company) + "」还没有作为在用公司关联本综合体");
                }
            } catch (ApiException undecided) {
                switch (undecided.code()) {
                    case "CITY_PROJECT_COMPANY_MISSING" -> { } // 上面已写
                    case "MERCHANT_SUPERVISING_COMPANY_MISSING" -> missing.add(undecided.getMessage());
                    default -> missing.add("定不出商户「" + shop[1] + "」归哪家公司负责，要先配好这个业态的收入归属");
                }
            }
        }
        return List.copyOf(missing);
    }

    private List<String> positionsAccounts(String projectId) {
        List<String> staff = staff(projectId, false);
        if (staff.isEmpty()) {
            return List.of("还没有给本综合体的员工开账号");
        }
        Set<String> positioned = new HashSet<>(jdbc.queryForList("SELECT p.user_id FROM user_position_assignments p"
                + " JOIN roles r ON r.id = p.assigned_role_id AND r.status = 'active'", String.class));
        Set<String> working = new HashSet<>(jdbc.queryForList("SELECT h.user_id FROM " + ROLES_HELD + " WHERE r.id <> 'role_staff_self'", String.class));
        List<String> missing = new ArrayList<>();
        addPeople(missing, "这些员工没有在用岗位：", staff.stream().filter(id -> !positioned.contains(id)).toList());
        addPeople(missing, "这些员工只有员工自助权限：", staff.stream().filter(id -> positioned.contains(id) && !working.contains(id)).toList());
        return missing;
    }

    private List<String> directSuperiors(String projectId) {
        List<String> staff = staff(projectId, true);
        Map<String, String> superiors = superiors();
        Set<String> inUse = new HashSet<>(jdbc.queryForList("SELECT DISTINCT u.id FROM org_hierarchy h JOIN access_users u ON u.id = h.superior_id WHERE "
                + EMPLOYED, String.class));
        List<String> missing = new ArrayList<>();
        addPeople(missing, "这些员工还没有直接上级：", staff.stream().filter(id -> !superiors.containsKey(id)).toList());
        addPeople(missing, "这些员工的直接上级已经停用或离职，要换人：",
                staff.stream().filter(id -> superiors.containsKey(id) && !inUse.contains(superiors.get(id))).toList());
        return missing;
    }

    private List<String> approvalPermissions(String projectId) {
        Set<String> formats = new HashSet<>(jdbc.queryForList("SELECT DISTINCT m.merchant_type FROM merchants m WHERE " + SalesGoLiveChecks.IN_BUSINESS,
                String.class, projectId, projectId));
        List<Holding> holdings = new ArrayList<>(holders.of(projectId,
                Stream.concat(OPENING.stream(), MONTH_END.stream()).filter(code -> !NATIONWIDE.contains(code)).toList()));
        // 综合体写 * 时，只有平台管理员和勾了「可以查看全部项目」的岗位算够得着
        holdings.addAll(holders.of("*", NATIONWIDE));
        Map<String, String> superiors = superiors();
        List<String> missing = new ArrayList<>();
        addPeople(missing, "这些直接上级还没有经岗位得到「" + holders.permissionNames(List.of(APPROVE)).get(APPROVE) + "」权限，批不了单子：",
                staff(projectId, true).stream().map(superiors::get).filter(id -> id != null && !SessionIssuer.MASTER_USER_ID.equals(id))
                        .filter(id -> holdings.stream().noneMatch(h -> h.viaRole() && APPROVE.equals(h.permissionCode()) && id.equals(h.userId())))
                        .distinct().toList());
        addUnheld(missing, "开业要用的这些权限，除最高权限本人外还没有人能办：", OPENING, formats, holdings);
        addUnheld(missing, "月底要用的这些权限，除最高权限本人外还没有人能办：", MONTH_END, formats, holdings);
        return missing;
    }

    private void addUnheld(List<String> missing, String sentence, List<String> codes, Set<String> formats, List<Holding> holdings) {
        List<String> unheld = codes.stream()
                .filter(code -> !code.startsWith("bar.") || formats.contains("bar"))
                .filter(code -> !"amusement.session.end".equals(code) || formats.contains("amusement"))
                .filter(code -> holdings.stream().noneMatch(h -> code.equals(h.permissionCode()) && (h.viaRole() || !ROLE_ONLY.contains(code))
                        && (h.reaches() || NOT_BY_PROJECT.contains(code)))).toList();
        if (!unheld.isEmpty()) {
            Map<String, String> names = holders.permissionNames(unheld);
            missing.add(sentence + unheld.stream().map(code -> "「" + names.get(code) + "」").collect(Collectors.joining("、")));
        }
    }

    /** 1215-R2（BSM:791、PGM:528）：没有主理人分红的三种酒吧，票价由档案里的老板账号改；其余合作方式由 SettlementGoLiveChecks 的分红方案一项查。 */
    private List<String> barOwnerAccounts(String projectId) {
        Instant now = Instant.now();
        return jdbc.query("SELECT m.id, m.merchant_name, m.owner_user_id FROM merchants m LEFT JOIN access_users u ON u.id = m.owner_user_id"
                + " AND u.merchant_id = m.id AND " + EMPLOYED + " WHERE " + SiteGoLiveChecks.OPEN_BAR
                + " AND m.cooperation_form IN ('self_operated', 'lease', 'managed_operation') AND u.id IS NULL ORDER BY m.merchant_name",
                (rs, n) -> new String[] {rs.getString("id"), "「" + rs.getString("merchant_name") + "」" + (rs.getString("owner_user_id") == null
                        ? "还没有指定老板账号" : "的老板账号已停用或离职，或者不挂在本店")}, projectId, projectId).stream()
                .filter(bar -> owners.principal(bar[0], now).isEmpty()).map(bar -> bar[1]).toList();
    }

    /** 同 EntityTaxService.submitReview：起点人在用，且经岗位持有审批权限。 */
    private List<String> approvalLines(String projectId) {
        Set<String> approvers = viaRole(projectId, APPROVE, false);
        List<String> missing = new ArrayList<>();
        for (LineOwners line : lines()) {
            if (APPROVAL_LINES.contains(line.code()) && (!line.active() || line.entry() == null || !approvers.contains(line.entry()))) {
                missing.add("「" + line.name() + "」" + (!line.active() ? "已停用" : line.entry() == null ? "没填起点人"
                        : "的起点人账号已停用，或没有经岗位得到审批权限"));
            }
        }
        return missing;
    }

    private List<String> hrOwners(String projectId) {
        Set<String> reviewers = viaRole(projectId, HR_REVIEW, true);
        List<String> missing = new ArrayList<>();
        for (LineOwners line : lines()) {
            if (line.active() && !reviewers.contains(line.hr())) {
                missing.add("「" + line.name() + "」" + (line.hr() == null ? "没填部门人力负责人"
                        : "的部门人力负责人账号已停用、没有经岗位得到人力审批权限，或管不到本综合体"));
            }
        }
        Set<String> assigned = new HashSet<>(jdbc.queryForList("SELECT h.user_id FROM org_hierarchy h JOIN approval_lines l ON l.line_code = h.line_code"
                + " WHERE l.status = 'active'", String.class));
        addPeople(missing, "这些员工没填所属审批线：", staff(projectId, false).stream().filter(id -> !assigned.contains(id)).toList());
        return missing;
    }

    private List<String> masterKeyProfile(String projectId) {
        List<String> missing = new ArrayList<>();
        if (jdbc.queryForObject("SELECT count(*) FROM master_key_profile WHERE holder_phone IS NOT NULL AND holder_face IS NOT NULL", Integer.class) == 0) {
            missing.add("最高权限本人还没有登记预留手机号和预留人脸");
        }
        if (jdbc.queryForObject("SELECT count(*) FROM master_key_profile WHERE remind_days IS NOT NULL", Integer.class) == 0) {
            missing.add("更新钥匙的提醒天数和上下限还没填");
        }
        if (jdbc.queryForObject("SELECT count(*) FROM staff_policy_settings WHERE policy_key = 'platform_admin_limit'", Integer.class) == 0) {
            missing.add("平台管理员人数上限和上下限还没填");
        }
        return missing;
    }

    private record LineOwners(String code, String name, boolean active, String entry, String hr) {
    }

    private List<LineOwners> lines() {
        return jdbc.query("SELECT line_code, line_name, status, entry_user_id, hr_final_approver_id FROM approval_lines ORDER BY line_name",
                (rs, n) -> new LineOwners(rs.getString("line_code"), rs.getString("line_name"), "active".equals(rs.getString("status")),
                        rs.getString("entry_user_id"), rs.getString("hr_final_approver_id")));
    }

    private Set<String> viaRole(String projectId, String code, boolean withinReach) {
        return holders.of(projectId, List.of(code)).stream().filter(h -> h.viaRole() && (h.reaches() || !withinReach)).map(Holding::userId)
                .collect(Collectors.toSet());
    }

    /** 范围含本综合体的在用员工：账号机构是本综合体或已关联它的公司，或所持角色能看本综合体。商户老板、外部账号与最高权限不设上级、不定岗，都不算。 */
    private List<String> staff(String projectId, boolean withPlatformAdmins) {
        List<String> ids = jdbc.queryForList("SELECT u.id FROM access_users u WHERE " + EMPLOYED + " AND CASE WHEN u.account_type = 'platform_admin' THEN ?"
                + " ELSE u.organization_id = ? OR EXISTS (SELECT 1 FROM business_entity_projects p WHERE p.business_entity_id = u.organization_id AND p.project_id = ?)"
                + " OR EXISTS (SELECT 1 FROM " + ROLES_HELD + " WHERE h.user_id = u.id AND (r.view_all_projects"
                + " OR EXISTS (SELECT 1 FROM role_viewable_projects v WHERE v.role_id = r.id AND v.viewable_id = ?))) END ORDER BY u.id",
                String.class, withPlatformAdmins, projectId, projectId, projectId);
        ids.removeAll(owners.withoutSuperiors(ids));
        return ids;
    }

    /** 账号 → 直接上级。 */
    private Map<String, String> superiors() {
        Map<String, String> superiors = new HashMap<>();
        jdbc.query("SELECT user_id, superior_id FROM org_hierarchy WHERE superior_id IS NOT NULL", rs -> {
            superiors.put(rs.getString("user_id"), rs.getString("superior_id"));
        });
        return superiors;
    }

    private void addPeople(List<String> missing, String sentence, Collection<String> ids) {
        if (!ids.isEmpty()) {
            missing.add(sentence + GoLiveChecks.people(displayNames, ids));
        }
    }
}
