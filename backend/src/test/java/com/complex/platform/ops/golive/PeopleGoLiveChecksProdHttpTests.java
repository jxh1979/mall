package com.complex.platform.ops.golive;

// 文件版本：V0.05

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.ops.golive.PermissionHolders.Holding;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 1058 条 1058-R2（BSM:1970「系统查得到的，由系统核对是否已配好」）：人员与权限一类的自动核对，没配时写出缺谁缺哪家，配好后变完成。 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class PeopleGoLiveChecksProdHttpTests {

    private static final String APPROVE = "governance.supervisor_review.approve";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PiiCipher pii;
    @Autowired private PeopleGoLiveChecks checks;
    @Autowired private PermissionHolders holders;
    @Autowired private AuthorizationService auth;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b200_pp_" + s;
    private final String other = "b200_po_" + s;
    private int seq;

    @BeforeEach
    void seed() {
        // 别的用例留在库里的账号和能看全部项目的角色也管得到本综合体，先在本事务里停掉，只看这里造的人
        jdbc.update("UPDATE access_users SET status = 'inactive'");
        jdbc.update("UPDATE roles SET view_all_projects = FALSE WHERE view_all_projects");
        for (String id : List.of(project, other)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    id, "人员核对综合体" + s);
        }
    }

    @Test
    void companyLinksNeedOneCityCompanyAndTheCompaniesOfActiveShops() {
        String platform = jdbc.queryForObject("SELECT entity_name FROM business_entities WHERE id = 'be_ent_platform'", String.class);
        shop("bar", "甲酒吧", null);
        shop("other", "乙展位", null);
        jdbc.update("UPDATE merchants SET status = 'inactive' WHERE id = ?", shop("amusement", "已停业乐园", null));

        assertThat(missing("company_links")).hasSize(3).contains("还没有关联在用的城市项目公司", "「" + platform + "」还没有作为在用公司关联本综合体")
                .anySatisfy(line -> assertThat(line).contains("「乙展位", "指定主管公司"));

        String city = company("甲城项目公司", "project_company");
        link(city);
        link("be_ent_platform");
        jdbc.update("UPDATE merchants SET supervising_company_id = ? WHERE project_id = ? AND merchant_type = 'other'", city, project);
        assertThat(missing("company_links")).isEmpty();

        link(company("乙城项目公司", "project_company"));
        assertThat(missing("company_links")).containsExactly("关联了 2 家在用的城市项目公司，只能有一家");
    }

    @Test
    void everyEmployeeNeedsAPositionThatDoesMoreThanSelfService() {
        assertThat(missing("positions_accounts")).containsExactly("还没有给本综合体的员工开账号");

        String none = staff("张没岗", "staff", project);
        String self = staff("李自助", "staff", project);
        position(self, "role_staff_self");
        String hired = staff("王有岗", "staff", project);
        position(hired, role(Map.of()));
        staff("外包老赵", "outsourced_vendor", project);
        jdbc.update("UPDATE staff_profiles SET employment_status = 'departed' WHERE user_id = ?", staff("孙离职", "staff", project));
        staff("别处老周", "staff", other);
        assertThat(missing("positions_accounts")).containsExactly("这些员工没有在用岗位：「张没岗」", "这些员工只有员工自助权限：「李自助」");

        position(none, role(Map.of()));
        grantRole(self, role(Map.of()));
        assertThat(missing("positions_accounts")).isEmpty();
    }

    /** 与业务报错一致：没有直接上级时提交审批报 409 DIRECT_SUPERIOR_REQUIRED，填了上级能提交、本项也变完成。 */
    @Test
    void directSuperiorsMatchWhatSubmittingAnApprovalRequires() throws Exception {
        String clerk = "b200_clk_" + s;
        RequestPostProcessor login = new WebLoginFixture(mvc, jdbc).staff(clerk, "staff", project, null, "governance.supervisor_review.manage");
        profile(clerk, "钱提交");
        assertThat(missing("direct_superiors")).containsExactly("这些员工还没有直接上级：「钱提交」");
        MockHttpServletResponse refused = submitForApproval(login);
        assertThat(refused.getStatus()).isEqualTo(409);
        assertThat(json.readTree(refused.getContentAsByteArray()).path("detail_code").asText()).isEqualTo("DIRECT_SUPERIOR_REQUIRED");

        String boss = staff("周经理", "staff", other);
        superior(clerk, boss);
        assertThat(missing("direct_superiors")).isEmpty();
        assertThat(submitForApproval(login).getStatus()).isEqualTo(200);

        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", boss);
        assertThat(missing("direct_superiors")).containsExactly("这些员工的直接上级已经停用或离职，要换人：「钱提交」");
        jdbc.update("INSERT INTO access_users(id,username,account_type,status,created_at) VALUES(?,?,?,'active',now())"
                + " ON CONFLICT(id) DO UPDATE SET status = 'active'", SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE);
        superior(clerk, SessionIssuer.MASTER_USER_ID);
        assertThat(missing("direct_superiors")).isEmpty();
    }

    @Test
    void platformAdminsAlsoNeedASuperior() {
        String admin = "b200_adm_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,status,created_at) VALUES(?,?,'platform_admin','active',now())", admin, admin);
        assertThat(missing("direct_superiors")).containsExactly("这些员工还没有直接上级：1 个没登记姓名的账号");
    }

    @Test
    void approvalPermissionsNeedAHolderWithinReachAndSuperiorsWhoCanApprove() {
        List<String> codes = Stream.concat(PeopleGoLiveChecks.OPENING.stream(), PeopleGoLiveChecks.MONTH_END.stream()).toList();
        assertThat(codes).doesNotHaveDuplicates().allSatisfy(code -> assertThat(jdbc.queryForList(
                "SELECT permission_name FROM permissions WHERE permission_code = ? AND status = 'active'", String.class, code))
                .as("在用的权限码，有中文名：" + code).singleElement().asString().containsPattern("[\\u4e00-\\u9fa5]"));
        String clerk = staff("吴店员", "staff", project);
        String boss = staff("郑主管", "staff", project);
        superior(clerk, boss);

        List<String> missing = missing("approval_permissions");
        assertThat(missing).hasSize(3);
        assertThat(missing.get(0)).startsWith("这些直接上级还没有经岗位得到").contains("「郑主管」").doesNotContain("「吴店员」");
        assertThat(missing.get(1)).startsWith("开业要用的").contains("「" + nameOf("settlement.config.manage") + "」")
                .doesNotContain(nameOf("bar.payroll.approve"), nameOf("amusement.session.end"));
        assertThat(missing.get(2)).startsWith("月底要用的").contains("「" + nameOf("finance.period_close.execute") + "」");

        // 单独授予：办理类算，只认岗位的审批类不算
        codes.forEach(code -> override(boss, code, "grant", "explicit"));
        missing = missing("approval_permissions");
        assertThat(missing).hasSize(3);
        assertThat(missing.get(1)).contains(nameOf("inventory.quarantine.approve")).doesNotContain(nameOf("parking.config.manage"));
        assertThat(missing.get(2)).contains(nameOf("energy.reading.approve")).doesNotContain(nameOf("finance.period_close.execute"));

        // 有全国那一份的设置，办理时要全国范围授权（1135-R7）：岗位只管本综合体的，持有了也办不了
        String job = role(Map.of(), codes.toArray(String[]::new));
        position(boss, job);
        assertThat(missing("approval_permissions")).containsExactly("开业要用的这些权限，除最高权限本人外还没有人能办：" + Stream.of("settlement.config.manage",
                "refund.authority.manage", "customer.loyalty.manage", "analytics.operating_params.manage", "terminal.switch.manage", "mdm.policy.manage",
                "ticket.reward.config.manage").map(code -> "「" + nameOf(code) + "」").collect(Collectors.joining("、")), "月底要用的这些权限，除最高权限本人外还没有人能办：「"
                + nameOf("finance.four_flow_config.manage") + "」、「" + nameOf("ticket.points.billing.manage") + "」");
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", job);
        assertThat(missing("approval_permissions")).isEmpty();
        shop("bar", "丙酒吧", null);
        assertThat(missing("approval_permissions")).as("岗位里已含酒吧的权限").isEmpty();
        jdbc.update("UPDATE roles SET view_all_projects = FALSE WHERE id = ?", job);

        // 换成别的综合体的人：按综合体办的够不着，配综合体和公司资料的那两种也是（1135-R7）；按公司核的审批、学生证审核不看综合体
        jdbc.update("UPDATE access_users SET organization_id = ? WHERE id = ?", other, boss);
        missing = missing("approval_permissions");
        assertThat(missing).hasSize(2);
        assertThat(missing.get(0)).contains(nameOf("parking.config.manage"), nameOf("bar.payroll.approve"), nameOf("governance.project.manage"),
                nameOf("entity.binding.manage")).doesNotContain(nameOf("ticket.reward.national.approve"), nameOf("ticket.student_cert.review"));
    }

    @Test
    void fiveApprovalLinesNeedAStartingApprover() {
        jdbc.update("UPDATE approval_lines SET entry_user_id = NULL, status = 'active'");
        assertThat(missing("approval_lines")).hasSize(5).contains("「税务审核线」没填起点人").noneMatch(line -> line.contains("人力"));

        String approver = staff("冯会审", "staff", project);
        jdbc.update("UPDATE approval_lines SET entry_user_id = ?", approver);
        override(approver, APPROVE, "grant", "explicit");
        assertThat(missing("approval_lines")).hasSize(5).contains("「税务审核线」的起点人账号已停用，或没有经岗位得到审批权限");

        position(approver, role(Map.of(), APPROVE));
        assertThat(missing("approval_lines")).isEmpty();
        jdbc.update("UPDATE approval_lines SET status = 'inactive' WHERE line_code = 'legal_review'");
        assertThat(missing("approval_lines")).containsExactly("「法务审核线」已停用");
    }

    @Test
    void everyDepartmentNeedsAnHrOwnerAndEveryEmployeeALine() {
        jdbc.update("UPDATE approval_lines SET hr_final_approver_id = NULL, status = 'active'");
        String clerk = staff("陈员工", "staff", project);
        String hr = staff("褚人事", "staff", project);
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id, line_code) VALUES(?, NULL, 'hr_review')", hr);
        assertThat(missing("hr_owners")).contains("「财务审核线」没填部门人力负责人", "这些员工没填所属审批线：「陈员工」");

        jdbc.update("UPDATE approval_lines SET hr_final_approver_id = ?", hr);
        assertThat(missing("hr_owners")).contains("「财务审核线」的部门人力负责人账号已停用、没有经岗位得到人力审批权限，或管不到本综合体");
        position(hr, role(Map.of(), "staff.hr.review"));
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id, line_code) VALUES(?, NULL, 'finance_review')", clerk);
        assertThat(missing("hr_owners")).isEmpty();
    }

    /**
     * 1215-R2（BSM:791「完全自营的，由娱乐平台公司指定的自营门店负责人改动」；PGM:528「在商户档案中明确指定老板账号」）：自营、租赁、代运营的酒吧没有主理人时，
     * 老板账号没填、已停用、不挂本店的逐家列出；其余合作方式由「分红方案」一项查。
     */
    @Test
    void barsWithoutDividendPlansNeedAnOwnerAccount() {
        String bar = shop("bar", "甲酒吧", null);
        String line = "「甲酒吧" + s + "」";
        for (String form : List.of("self_operated", "lease", "managed_operation")) {
            jdbc.update("UPDATE merchants SET cooperation_form = ? WHERE id = ?", form, bar);
            assertThat(missing("bar_owner_accounts")).as(form).containsExactly(line + "还没有指定老板账号");
        }
        for (String form : java.util.Arrays.asList("joint_operation", null)) {
            jdbc.update("UPDATE merchants SET cooperation_form = ? WHERE id = ?", form, bar);
            assertThat(missing("bar_owner_accounts")).as("由分红方案那一项查：" + form).isEmpty();
        }

        jdbc.update("UPDATE merchants SET cooperation_form = 'self_operated' WHERE id = ?", bar);
        String manager = staff("魏负责", "staff", project);
        jdbc.update("UPDATE merchants SET owner_user_id = ? WHERE id = ?", manager, bar);
        String unusable = line + "的老板账号已停用或离职，或者不挂在本店";
        assertThat(missing("bar_owner_accounts")).as("不挂本店").containsExactly(unusable);
        jdbc.update("UPDATE access_users SET merchant_id = ? WHERE id = ?", bar, manager);
        assertThat(missing("bar_owner_accounts")).isEmpty();
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", manager);
        assertThat(missing("bar_owner_accounts")).as("已停用").containsExactly(unusable);

        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,effective_from,status) VALUES(?,?,?,DATE '2000-01-01','active')",
                "b200_dp_" + s, bar, staff("蒋主理", "staff", project));
        assertThat(missing("bar_owner_accounts")).as("已有主理人").isEmpty();
    }

    @Test
    void masterHolderProfileMustBeRegistered() {
        String reminder = "更新钥匙的提醒天数和上下限还没填";
        String adminLimit = "平台管理员人数上限和上下限还没填";
        jdbc.update("DELETE FROM master_key_profile");
        jdbc.update("DELETE FROM staff_policy_settings WHERE policy_key = 'platform_admin_limit'");
        assertThat(missing("master_key_profile")).containsExactly("最高权限本人还没有登记预留手机号和预留人脸", reminder, adminLimit);
        jdbc.update("INSERT INTO master_key_profile(id, holder_phone, holder_face, holder_registered_at) VALUES(1, ?, ?, now())",
                pii.encrypt("预留手机号占位"), pii.encrypt("预留人脸占位"));
        // 1091-R5（PGM:868「由最高权限本人设置，不设出厂默认，启用提醒前必须填写，须同时配置上下限」）
        assertThat(missing("master_key_profile")).containsExactly(reminder, adminLimit);
        jdbc.update("UPDATE master_key_profile SET remind_days = 180, remind_min_days = 90, remind_max_days = 365");
        // 1103-R5（规矩 112；BSM:588 平台管理员「人数上限由后台配置（业务参数，全平台统一可配，须同时配置上下限）」）
        assertThat(missing("master_key_profile")).containsExactly(adminLimit);
        jdbc.update("INSERT INTO staff_policy_settings(policy_key, scope_id, numeric_value, min_value, max_value) VALUES('platform_admin_limit', 'global', 3, 1, 5)");
        assertThat(missing("master_key_profile")).isEmpty();
    }

    /** 一条查询的结果与 AuthorizationService 逐种情形一致：能不能用、是不是经角色、够不够得着本综合体。 */
    @Test
    void holdersMatchTheAuthorizationService() {
        String high = "bar.bill.refund";
        String daily = jdbc.queryForObject("SELECT permission_code FROM permissions WHERE status = 'active' AND NOT requires_approval"
                + " AND risk_level = 'low' ORDER BY permission_code LIMIT 1", String.class);
        String[] both = {high, daily};
        Map<String, String> people = new LinkedHashMap<>();
        people.put("什么都没有", staff("一", "staff", project));
        String direct = staff("二", "staff", project);
        grantRole(direct, role(Map.of(), both));
        people.put("直接角色", direct);
        String byPosition = staff("三", "staff", project);
        position(byPosition, role(Map.of(), both));
        people.put("岗位角色", byPosition);
        String heldBack = staff("四", "staff", project);
        position(heldBack, role(Map.of(), both));
        override(heldBack, high, "deny", "position_hold");
        people.put("岗位高危挂起", heldBack);
        String heldButDirect = staff("五", "staff", project);
        String shared = role(Map.of(), both);
        position(heldButDirect, shared);
        grantRole(heldButDirect, shared);
        override(heldButDirect, high, "deny", "position_hold");
        people.put("挂起但另有直接角色", heldButDirect);
        String denied = staff("六", "staff", project);
        grantRole(denied, role(Map.of(), both));
        override(denied, high, "deny", "explicit");
        people.put("单独拒绝", denied);
        String disabledRole = staff("七", "staff", project);
        String off = role(Map.of(), both);
        jdbc.update("UPDATE roles SET status = 'inactive' WHERE id = ?", off);
        grantRole(disabledRole, off);
        people.put("角色已停用", disabledRole);
        String granted = staff("八", "staff", project);
        override(granted, high, "grant", "explicit");
        people.put("单独授予", granted);
        String temporary = staff("九", "staff", project);
        temporary(temporary, high, Instant.now().plusSeconds(3600));
        people.put("临时授权", temporary);
        String expired = staff("十", "staff", project);
        temporary(expired, high, Instant.now().minusSeconds(3600));
        people.put("临时授权已到期", expired);
        String templated = staff("十一", "staff", project);
        template(templated, "grant", both);
        people.put("模板授予", templated);
        String templateDenied = staff("十二", "staff", project);
        grantRole(templateDenied, role(Map.of(), both));
        template(templateDenied, "deny", high);
        people.put("模板拒绝", templateDenied);
        String byPositionTemplate = staff("二十三", "staff", project);
        position(byPositionTemplate, role(Map.of()));
        template(byPositionTemplate, "grant", both);
        jdbc.update("UPDATE user_position_assignments SET position_application_ids = ARRAY(SELECT id FROM permission_template_applications WHERE target_id = ?)"
                + " WHERE user_id = ?", byPositionTemplate, byPositionTemplate);
        override(byPositionTemplate, high, "deny", "position_hold");
        people.put("随岗位套用的模板被挂起", byPositionTemplate);
        String suspended = staff("十三", "staff", project);
        grantRole(suspended, role(Map.of(), both));
        jdbc.update("UPDATE staff_profiles SET employment_status = 'suspended' WHERE user_id = ?", suspended);
        people.put("停岗", suspended);
        String leaving = staff("二十二", "staff", project);
        grantRole(leaving, role(Map.of(), both));
        jdbc.update("INSERT INTO supervisor_review_decisions(review_id,policy_code,action_type,object_type,object_id,blocked,review_status,required_level,"
                + "evaluated_at,initiated_by) VALUES(?,'fixture','fixture','fixture',?,false,'approved',1,now(),'b200')", "b200_rev_" + s, leaving);
        jdbc.update("INSERT INTO staff_employment_status_revisions(review_id,profile_id,user_id,before_status,after_status,reason,initiated_by,effective_at)"
                + " VALUES(?,?,?,'employed','departed','已批准离职','b200',now() - interval '1 hour')", "b200_rev_" + s, "stf_" + leaving, leaving);
        people.put("离职已批准还没落到档案", leaving);
        String elsewhere = staff("十四", "staff", other);
        grantRole(elsewhere, role(Map.of(), both));
        people.put("别的综合体", elsewhere);
        String everywhere = staff("十五", "staff", other);
        grantRole(everywhere, role(Map.of("*", "")), both);
        people.put("能看全部项目", everywhere);
        String ticked = staff("十六", "staff", other);
        grantRole(ticked, role(Map.of(project, "")), both);
        people.put("勾了本综合体", ticked);
        String tickedOther = staff("十七", "staff", project);
        grantRole(tickedOther, role(Map.of(other, "")), both);
        people.put("只勾了别的综合体", tickedOther);
        String pending = staff("十八", "staff", other);
        String cross = role(Map.of(project, ""), both);
        grantRole(pending, cross);
        hold(pending, cross, project);
        people.put("勾选待重新审批", pending);
        String kept = staff("十九", "staff", project);
        grantRole(kept, cross);
        hold(kept, cross, project);
        hold(kept, cross, "-");
        people.put("待重新审批但保留本人项目", kept);
        String shopClerk = staff("二十", "merchant", other);
        jdbc.update("UPDATE access_users SET merchant_id = ? WHERE id = ?", shop("bar", "丁酒吧", null), shopClerk);
        grantRole(shopClerk, role(Map.of("*", "")), both);
        people.put("商户账号不能跨项目", shopClerk);
        String admin = staff("二十一", "platform_admin", null);
        grantRole(admin, "role_platform_admin");
        people.put("平台管理员只自动得日常权限", admin);

        List<Holding> found = holders.of(project, List.of(both));
        List<Holding> nationwide = holders.of("*", List.of(both));
        List<String> expected = new ArrayList<>();
        List<String> actual = new ArrayList<>();
        people.forEach((label, id) -> {
            AccessActor actor = jdbc.queryForObject("SELECT * FROM access_users WHERE id = ?", (rs, n) -> new AccessActor(rs.getString("id"),
                    rs.getString("username"), rs.getString("account_type"), rs.getString("organization_id"), rs.getString("merchant_id"),
                    rs.getString("status")), id);
            for (String code : both) {
                boolean usable = auth.hasEffectivePermission(actor, code);
                expected.add(label + "·" + (code.equals(high) ? "高危" : "日常") + "：能用=" + usable + " 经角色=" + auth.holdsPermissionViaRole(id, code)
                        + " 够得着=" + (usable && covers(actor, code)));
                Holding one = found.stream().filter(h -> id.equals(h.userId()) && code.equals(h.permissionCode())).findFirst().orElse(null);
                actual.add(label + "·" + (code.equals(high) ? "高危" : "日常") + "：能用=" + (one != null) + " 经角色=" + (one != null && one.viaRole())
                        + " 够得着=" + (one != null && one.reaches()));
                assertThat(nationwide.stream().anyMatch(h -> h.reaches() && id.equals(h.userId()) && code.equals(h.permissionCode())))
                        .as(label + "·" + code + "：全国范围").isEqualTo(usable && coversEverywhere(actor, code));
            }
        });
        assertThat(actual).containsExactlyElementsOf(expected);
        assertThat(expected).contains("离职已批准还没落到档案·日常：能用=false 经角色=false 够得着=false", "随岗位套用的模板被挂起·高危：能用=false 经角色=false 够得着=false",
                "随岗位套用的模板被挂起·日常：能用=true 经角色=false 够得着=true");
        assertThat(expected).as("各种情形都真的分出了两边").anyMatch(line -> line.contains("能用=true 经角色=false 够得着=true"))
                .anyMatch(line -> line.contains("能用=true 经角色=true 够得着=false")).anyMatch(line -> line.contains("能用=false"));
    }

    private boolean covers(AccessActor actor, String code) {
        try {
            return auth.projectReach(actor, code).covers(project);
        } catch (ApiException outOfScope) {
            return false;
        }
    }

    private boolean coversEverywhere(AccessActor actor, String code) {
        try {
            return auth.allowsPlatformScope(actor, code);
        } catch (ApiException outOfScope) {
            return false;
        }
    }

    private List<String> missing(String key) {
        List<String> missing = new ArrayList<>();
        assertThatCode(() -> missing.addAll(checks.byKey().get(key).apply(project))).as(key).doesNotThrowAnyException();
        return missing;
    }

    private MockHttpServletResponse submitForApproval(RequestPostProcessor login) throws Exception {
        String key = "b200-review-" + (++seq) + "-" + s;
        return mvc.perform(post("/api/v1/platform/supervisor-review/evaluate").with(login).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key, "object_type", "业务单", "object_id", key,
                        "action_type", "bar.table_session.transfer_over_limit", "violation_summary", "需要提交审批", "parallel_lines", List.of()))
                        .getBytes(StandardCharsets.UTF_8))).andReturn().getResponse();
    }

    private String nameOf(String code) {
        return jdbc.queryForObject("SELECT permission_name FROM permissions WHERE permission_code = ?", String.class, code);
    }

    private String shop(String type, String name, String supervising) {
        String id = "b200_m" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,supervising_company_id,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,'active',now(),now())", id, name + s, type, project, supervising);
        return id;
    }

    private String company(String name, String role) {
        String id = "b200_c" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,?,'active',now(),now())",
                id, name + s, role);
        return id;
    }

    private void link(String company) {
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
    }

    private String staff(String name, String accountType, String organization) {
        String id = "b200_u" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,?,?,'active',now())",
                id, id, accountType, organization);
        profile(id, name);
        return id;
    }

    private void profile(String user, String name) {
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,employment_status) VALUES(?,?,?,?,'approved','active','employed')",
                "stf_" + user, project, user, pii.encrypt(name));
    }

    /** viewable 的键：项目编号，或 * 表示能看全部项目。 */
    private String role(Map<String, String> viewable, String... codes) {
        String id = "b200_r" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO roles(id,role_name,data_scope,status,view_all_projects,created_at) VALUES(?,?,'project','active',?,now())",
                id, "上线核对角色" + seq + s, viewable.containsKey("*"));
        viewable.keySet().stream().filter(key -> !"*".equals(key))
                .forEach(key -> jdbc.update("INSERT INTO role_viewable_projects(role_id,viewable_id) VALUES(?,?)", id, key));
        for (String code : codes) {
            jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?,?)", id, code);
        }
        return id;
    }

    private void grantRole(String user, String role, String... codes) {
        for (String code : codes) {
            jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?,?)", role, code);
        }
        jdbc.update("INSERT INTO user_roles(user_id,role_id) VALUES(?,?)", user, role);
    }

    private void position(String user, String role) {
        jdbc.update("INSERT INTO user_position_assignments(user_id,position_code,staff_level_id,assigned_role_id)"
                + " VALUES(?,'上线核对岗位',(SELECT min(id) FROM staff_levels),?)", user, role);
    }

    private void superior(String user, String superior) {
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?) ON CONFLICT(user_id) DO UPDATE SET superior_id = EXCLUDED.superior_id",
                user, superior);
    }

    private void override(String user, String code, String effect, String origin) {
        jdbc.update("INSERT INTO user_permission_overrides(user_id,permission_code,effect,origin) VALUES(?,?,?,?)", user, code, effect, origin);
    }

    private void hold(String user, String role, String viewable) {
        jdbc.update("INSERT INTO role_viewable_project_holds(user_id,role_id,viewable_id) VALUES(?,?,?)", user, role, viewable);
    }

    private void temporary(String user, String code, Instant until) {
        Timestamp from = Timestamp.from(Instant.now().minusSeconds(7200));
        jdbc.update("INSERT INTO temporary_permission_grants(id,grant_group_id,subject_type,subject_id,permission_code,reason,granted_at,valid_from,expires_at,status)"
                + " VALUES(gen_random_uuid(),gen_random_uuid(),'user',?,?,'上线核对',?,?,?,'active')", user, code, from, from, Timestamp.from(until));
    }

    private void template(String user, String effect, String... codes) {
        String id = "b200_t" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO permission_templates(id,template_code,template_name,status,created_at,updated_at) VALUES(?,?,?,'active',now(),now())",
                id, id, "上线核对模板" + seq + s);
        for (String code : codes) {
            jdbc.update("INSERT INTO permission_template_items(template_id,permission_code,effect) VALUES(?,?,?)", id, code, effect);
        }
        jdbc.update("INSERT INTO permission_template_applications(id,template_id,target_type,target_id,status,applied_at) VALUES(?,?,'user',?,'active',now())",
                "a" + id, id, user);
    }
}
