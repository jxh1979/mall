package com.complex.platform.access;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DK 段第 604 条 604-R1（PGM:682「外部审计/监管只能查看划定的范围与时间段」；第十八批裁决 77「开外审权限必须划定数据起止日期」；
 * 2026-12-01 判-3「全部加时段」）：员工单独授予（直接与申请）、装配角色（直接与申请）、定岗映射角色，以及把账号绑进外部审计类机构（控制席判定改动 3），
 * 与套模板、临时授权同口径先判数据时段：目标带外审标记（外部审计类机构成员、外部审计角色）或授出的是外部审计角色时，没划时段 409
 * AUDIT_DATA_WINDOW_REQUIRED；最高权限同样先划。审批落地时再判一次。真库＋真实接口＋真实角色授权链，夹具随测试事务回滚。
 *
 * <p>第十八批 EK 段第 683 条 683-R1、683-R2（PGM:682「两类都只能查看、不能修改任何业务数据」；PGM:683 审计人员经审批可导出；PGM:681 外部机构自行开停用下属）：
 * 外审账号只能新得查看、读取、导出类权限，其余 409 AUDIT_ACCOUNT_VIEW_ONLY，最高权限同判；本来就有的不重判；外包账号带着修改类权限变成外审前须先收回。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AuditDataWindowGrantPathsJdbcIntegrationTests {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private static final String DAILY = "finance.ar_ap.view";
    private static final String EDIT = "contract.draft.manage";
    private static final String EDIT_TOO = "contract.change.manage";
    private static final String FACILITY_WORK = "facility.work_order.process_assigned";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "adwg_p1_" + s;
    private final String auditOrg = "po_adwg_audit_" + s;
    private final String facilityOrg = "po_adwg_fac_" + s;
    private final String auditMember = "usr_adwg_member_" + s;
    private final String plainStaff = "usr_adwg_staff_" + s;
    private final String facilityVendor = "usr_adwg_facility_" + s;
    private final String admin = "usr_adwg_admin_" + s;
    private final String boss = "usr_adwg_boss_" + s;
    private final String high = "adwg.audit_test_" + s + ".view"; // 查看类：否则先撞 683-R1 的「外审只能查看」
    private final String r1 = "role_adwg_daily_" + s;
    private final String r2 = "role_adwg_high_" + s;
    private StaffRequestFixture staffs;
    private RequestPostProcessor adminRequest;

    @BeforeEach
    void setUp() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','外审授予路径综合体','active',now(),now())",
                p1);
        jdbc.update("INSERT INTO external_partner_orgs (id, project_id, org_name, org_category, created_at, updated_at)"
                + " VALUES (?, ?, '外审授予路径审计机构', 'external_audit', now(), now())", auditOrg, p1);
        jdbc.update("INSERT INTO external_partner_orgs (id, project_id, org_name, org_category, created_at, updated_at)"
                + " VALUES (?, ?, '外审授予路径设施机构', 'facility_maintenance', now(), now())", facilityOrg, p1);
        jdbc.update("INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status)"
                + " VALUES (?, '外审授予路径测试高危权限', 'ops', 'high', TRUE, 'active')", high);
        staffs = new StaffRequestFixture(jdbc);
        staffs.staff(auditMember, "outsourced_vendor", p1, null);
        jdbc.update("UPDATE access_users SET partner_org_id = ? WHERE id = ?", auditOrg, auditMember);
        staffs.staff(facilityVendor, "outsourced_vendor", p1, null);
        jdbc.update("UPDATE access_users SET partner_org_id = ? WHERE id = ?", facilityOrg, facilityVendor);
        staffs.staff(plainStaff, "staff", p1, null);
        adminRequest = staffs.staff(admin, "platform_admin", null, null, high); // 自己持有须审批码才过「不得授出自己没有的权限」
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_platform_admin')", admin);
        staffs.staff(boss, "staff", p1, null, "access.grant_request.review", "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id, line_code, updated_by) VALUES (?, ?, 'main', ?)", admin, boss, admin);
        role(r1, "外审授予路径日常角色", DAILY);
        role(r2, "外审授予路径须审批角色", high);
    }

    @Test
    void directUserPermissionGrantToAMarkedAccountNeedsWindowFirstEvenForMaster() throws Exception {
        overrideGrant(master(), auditMember, DAILY)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"))
                .andExpect(jsonPath("$.message").value(containsString(auditMember)));
        overrideGrant(adminRequest, auditMember, DAILY)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        assertThat(count("SELECT count(*) FROM user_permission_overrides WHERE user_id = ?", auditMember)).isZero();
        window(auditMember);
        overrideGrant(master(), auditMember, DAILY).andExpect(status().isOk());
        overrideGrant(adminRequest, auditMember, "finance.reconciliation.view").andExpect(status().isOk());
    }

    @Test
    void userPermissionGrantRequestForAMarkedAccountNeedsWindowFirst() throws Exception {
        grantRequest("user_permission_grant", auditMember, null, high)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        assertThat(count("SELECT count(*) FROM access_grant_requests WHERE target_user_id = ?", auditMember)).isZero();
        window(auditMember);
        grantRequest("user_permission_grant", auditMember, null, high)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending"));
    }

    @Test
    void directRoleAssignmentNeedsWindowForTheExternalAuditRoleOrForAMarkedTarget() throws Exception {
        roleAssignment(master(), plainStaff, "role_auditor_external")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        roleAssignment(adminRequest, plainStaff, "role_auditor_external")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        assertThat(count("SELECT count(*) FROM user_roles WHERE user_id = ? AND role_id = 'role_auditor_external'", plainStaff)).isZero();
        setWindow(plainStaff).andExpect(status().isOk());
        roleAssignment(master(), plainStaff, "role_auditor_external").andExpect(status().isOk());

        roleAssignment(adminRequest, auditMember, r1)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        window(auditMember);
        roleAssignment(adminRequest, auditMember, r1).andExpect(status().isOk());
    }

    @Test
    void userRoleGrantRequestNeedsWindowBeforeTheApprovalNotRequiredCheck() throws Exception {
        grantRequest("user_role", plainStaff, "role_auditor_external", null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        window(plainStaff);
        grantRequest("user_role", plainStaff, "role_auditor_external", null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("GRANT_APPROVAL_NOT_REQUIRED"));

        grantRequest("user_role", auditMember, r2, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        window(auditMember);
        grantRequest("user_role", auditMember, r2, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending"));
    }

    @Test
    void windowGateComesBeforeTheApprovalGateOnDirectRoleAssignment() throws Exception {
        roleAssignment(adminRequest, auditMember, r2)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        window(auditMember);
        roleAssignment(adminRequest, auditMember, r2)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("GRANT_REQUIRES_APPROVAL"));
    }

    @Test
    void windowGateComesBeforeTheApprovalGateOnDirectUserPermissionGrant() throws Exception {
        // setUserPermissionOverrides：时段闸在只临时持有与须审批闸之前；adminRequest 显式持有 high，前面各闸都过得去
        overrideGrant(adminRequest, auditMember, high)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        window(auditMember);
        overrideGrant(adminRequest, auditMember, high)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("GRANT_REQUIRES_APPROVAL"));
    }

    @Test
    void positionWhoseMappedRoleIsTheExternalAuditRoleNeedsWindowFirst() throws Exception {
        String template = "tpl_adwg_plain_" + s;
        jdbc.update("INSERT INTO permission_templates(id,template_name,template_code,updated_at) VALUES(?,?,?,now())",
                template, "外审授予路径普通模板" + s, template);
        String code = "adwg_pos_" + s;
        jdbc.update("INSERT INTO position_role_templates (id, position_code, staff_level_id, role_id, template_id, organization_id,"
                + " status, created_by, created_at, updated_at) VALUES (?, ?, 'lvl_m1_lower', 'role_auditor_external', ?, NULL, 'active', 'seed',"
                + " now(), now())", "prt_adwg_" + s, code, template);
        position(plainStaff, code)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        assertThat(count("SELECT count(*) FROM user_position_assignments WHERE user_id = ?", plainStaff)).isZero();
        window(plainStaff);
        position(plainStaff, code).andExpect(status().isOk());
    }

    @Test
    void unmarkedStaffAndFacilityVendorNeedNoWindow() throws Exception {
        overrideGrant(master(), plainStaff, DAILY).andExpect(status().isOk());
        roleAssignment(adminRequest, plainStaff, r1).andExpect(status().isOk());
        overrideGrant(master(), facilityVendor, DAILY).andExpect(status().isOk());
        roleAssignment(adminRequest, facilityVendor, r1).andExpect(status().isOk());
    }

    @Test
    void approvedViewPermissionStillLandsForAnAuditorWithAWindow() throws Exception {
        window(auditMember);
        String requestId = JsonPath.read(grantRequest("user_permission_grant", auditMember, null, high)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
        review(requestId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("applied"));
        assertThat(count("SELECT count(*) FROM user_permission_overrides WHERE user_id = ? AND permission_code = '" + high + "'", auditMember))
                .isEqualTo(1L);
    }

    @Test
    void bindingIntoAnExternalAuditOrgNeedsWindowFirstWhileOtherOrgsDoNot() throws Exception {
        // 18DK 控制席判定改动 3（第十八批裁决 77；与外部审计角色加闸同理）：绑进外部审计类机构先判时段，最高权限也判；其他类别机构照旧
        String vendor = "usr_adwg_bind_" + s;
        staffs.staff(vendor, "outsourced_vendor", p1, null);
        bind(adminRequest, auditOrg, vendor)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"))
                .andExpect(jsonPath("$.message").value(containsString(vendor)));
        bind(master(), auditOrg, vendor)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT partner_org_id FROM access_users WHERE id = ?", String.class, vendor)).isNull();
        bind(adminRequest, facilityOrg, vendor).andExpect(status().isOk());
        window(vendor);
        bind(adminRequest, auditOrg, vendor).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT partner_org_id FROM access_users WHERE id = ?", String.class, vendor)).isEqualTo(auditOrg);
    }

    // ---------- 683-R1、683-R2 外审账号只能查看 ----------

    /**
     * 已划时段的外审账号：套模板、装角色、单独授予、临时授权四条直接入口（最高权限本人，同判），加用户角色、单独授予、临时权限、用户职位四类申请，
     * 含「起草/编辑合同条款」的都 409，消息点出账号与权限中文名，不落行。改前直接入口 200：第一处状态断言红。
     */
    @Test
    void markedAccountCannotReceiveEditPermissionsThroughAnyEntry() throws Exception {
        window(auditMember);
        String editRole = "role_adwg_edit_" + s;
        role(editRole, "外审授予路径起草角色", EDIT);
        String template = template("edit", DAILY, EDIT);
        String post = mapping("edit", "lvl_m1_lower", r1, template);

        viewOnly(applyTemplate(master(), template, auditMember), auditMember, EDIT);
        viewOnly(roleAssignment(master(), auditMember, editRole), auditMember, EDIT);
        viewOnly(overrideGrant(master(), auditMember, EDIT), auditMember, EDIT);
        viewOnly(send(master(), post("/api/v1/access/temporary-grants"), "\"target_user_id\":\"" + auditMember + "\",\"permission_codes\":[\"" + EDIT
                + "\"],\"valid_until\":\"2099-01-01T00:00:00Z\",\"reason\":\"外审进场\""), auditMember, EDIT);
        viewOnly(grantRequest("user_role", auditMember, editRole, null), auditMember, EDIT);
        viewOnly(grantRequest("user_permission_grant", auditMember, null, EDIT), auditMember, EDIT);
        String request = "\"target_user_id\":\"" + auditMember + "\",\"reason\":\"外审进场\",\"request_type\":";
        viewOnly(send(adminRequest, post("/api/v1/access/grant-requests"), request + "\"temporary_permission\",\"permission_codes\":[\"" + EDIT
                + "\"],\"expires_at\":\"2099-01-01T00:00:00Z\""), auditMember, EDIT);
        viewOnly(send(adminRequest, post("/api/v1/access/grant-requests"), request + "\"user_position\",\"position_code\":\"" + post
                + "\",\"staff_level_id\":\"lvl_m1_lower\""), auditMember, EDIT);

        assertThat(count("SELECT count(*) FROM permission_template_applications WHERE target_id = ?", auditMember)).isZero();
        assertThat(count("SELECT count(*) FROM user_roles WHERE role_id = '" + editRole + "' AND user_id = ?", auditMember)).isZero();
        assertThat(count("SELECT count(*) FROM user_permission_overrides WHERE user_id = ?", auditMember)).isZero();
        assertThat(count("SELECT count(*) FROM temporary_permission_grants WHERE subject_id = ?", auditMember)).isZero();
        assertThat(count("SELECT count(*) FROM access_grant_requests WHERE target_user_id = ?", auditMember)).isZero();
    }

    /**
     * 待审期间账号才变成外审（J683-06）：外包账号的修改类权限申请还在待审，这时划好时段、绑进外部审计机构，主管再批准 409，不落行、申请仍待审。
     * 改前批准 200：批准那处状态断言红。
     */
    @ParameterizedTest
    @ValueSource(strings = {"temporary_permission", "user_role", "user_permission_grant", "user_position"})
    void approvalIsRejudgedWhenTheAccountBecameAnAuditorWhilePending(String type) throws Exception {
        String code = "bar.combo.manage";
        String vendor = "usr_adwg_pending_" + s;
        staffs.staff(vendor, "outsourced_vendor", p1, null);
        String fields = switch (type) {
            case "user_role" -> {
                role("role_adwg_combo_" + s, "外审授予路径套餐角色", code);
                yield "\"role_id\":\"role_adwg_combo_" + s + "\"";
            }
            case "user_position" -> "\"position_code\":\"" + mapping("combo", "lvl_m1_lower", r1, template("combo", code))
                    + "\",\"staff_level_id\":\"lvl_m1_lower\"";
            default -> "\"permission_codes\":[\"" + code + "\"],\"expires_at\":\"2099-01-01T00:00:00Z\"";
        };
        String request = JsonPath.read(send(adminRequest, post("/api/v1/access/grant-requests"), "\"request_type\":\"" + type
                + "\",\"target_user_id\":\"" + vendor + "\",\"reason\":\"外包进场\"," + fields).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending")).andReturn().getResponse().getContentAsString(), "$.data.id");
        setWindow(vendor).andExpect(status().isOk());
        bind(adminRequest, auditOrg, vendor).andExpect(status().isOk());

        viewOnly(isolated(() -> review(request)), vendor, code);

        assertThat(jdbc.queryForObject("SELECT status FROM access_grant_requests WHERE id = ?", String.class, request)).isEqualTo("pending");
        assertThat(count("SELECT (SELECT count(*) FROM temporary_permission_grants WHERE subject_id = u.id)"
                + " + (SELECT count(*) FROM user_roles WHERE user_id = u.id AND role_id <> 'role_' || u.id)" // 夹具自带的空角色不算
                + " + (SELECT count(*) FROM user_permission_overrides WHERE user_id = u.id) + (SELECT count(*) FROM user_position_assignments WHERE user_id = u.id)"
                + " FROM access_users u WHERE u.id = ?", vendor)).isZero();
    }

    /** 对照：外审账号照常能得查看码、导出码与「管理本机构下属账号」；带外包机构管理员角色的外包账号照常绑进外审机构；非外审账号授起草码不受影响。改前改后都绿。 */
    @Test
    void viewExportAndSubordinateManagementStayGrantableToAuditors() throws Exception {
        window(auditMember);
        overrideGrant(master(), auditMember, DAILY).andExpect(status().isOk());
        overrideGrant(master(), auditMember, "audit.operation_log.export").andExpect(status().isOk());
        roleAssignment(master(), auditMember, "role_outsourced_vendor_admin").andExpect(status().isOk());

        String vendorAdmin = "usr_adwg_vendor_admin_" + s;
        staffs.staff(vendorAdmin, "outsourced_vendor", p1, null);
        window(vendorAdmin);
        roleAssignment(master(), vendorAdmin, "role_outsourced_vendor_admin").andExpect(status().isOk());
        bind(master(), auditOrg, vendorAdmin).andExpect(status().isOk());

        overrideGrant(master(), plainStaff, EDIT).andExpect(status().isOk());
    }

    /** 员工从外部审计岗换到含起草码的普通岗：换岗后不再是外审，不拦（J683-08）；另外还单独装着外部审计角色的，照拦。改前后一半 200：第二处状态断言红。 */
    @Test
    void movingOffTheAuditPostIsNotBlockedUnlessAnAuditRoleRemains() throws Exception {
        String post = mapping("ordinary", "lvl_m1_lower", r1, template("ordinary", EDIT));
        window(plainStaff);
        position(plainStaff, "auditor_external").andExpect(status().isOk());
        position(plainStaff, post).andExpect(status().isOk());

        String other = "usr_adwg_other_" + s;
        staffs.staff(other, "staff", p1, null);
        window(other);
        position(other, "auditor_external").andExpect(status().isOk());
        roleAssignment(master(), other, "role_auditor_external").andExpect(status().isOk());
        viewOnly(position(other, post), other, EDIT);
    }

    /**
     * 一岗两人，甲另装外部审计角色（本职原有的起草码不动，J683-07）：原样重存映射、同岗重定、改职级到权限相同的映射都成功；给岗位模板加一个修改码、
     * 或把映射换到含新修改码的模板，整笔 409 并点出甲，另一人权限不变。改前加码 200：第一处 viewOnly 断言红。
     */
    @Test
    void stationedStaffWithAnExtraAuditRoleOnlyBlocksNewEditPermissions() throws Exception {
        String other = "usr_adwg_mate_" + s;
        staffs.staff(other, "staff", p1, null);
        String template = template("shared", EDIT);
        String post = mapping("shared", "lvl_m1_lower", r1, template);
        jdbc.update("INSERT INTO position_role_templates (id, position_code, staff_level_id, role_id, template_id, organization_id,"
                + " status, created_by, created_at, updated_at) VALUES (?, ?, 'lvl_m1_upper', ?, ?, NULL, 'active', 'seed', now(), now())",
                "prt_adwg_shared_upper_" + s, post, r1, template);
        position(plainStaff, post).andExpect(status().isOk());
        position(other, post).andExpect(status().isOk());
        window(plainStaff);
        roleAssignment(master(), plainStaff, "role_auditor_external").andExpect(status().isOk());

        saveMapping(adminRequest, "shared", post, template).andExpect(status().isOk());
        position(plainStaff, post).andExpect(status().isOk());

        viewOnly(isolated(() -> editTemplate(template, EDIT, EDIT_TOO)), plainStaff, EDIT_TOO);
        String wider = template("wider", EDIT, EDIT_TOO);
        viewOnly(isolated(() -> saveMapping(adminRequest, "shared", post, wider)), plainStaff, EDIT_TOO);
        assertThat(items(template)).containsExactly(EDIT);

        send(master(), put("/api/v1/access/users/" + plainStaff + "/staff-level"),
                "\"user_id\":\"" + plainStaff + "\",\"staff_level_id\":\"lvl_m1_upper\"").andExpect(status().isOk());
    }

    /**
     * 外包账号先有「处理指派给我的工单」、后变外审（J683-06）：装外部审计角色、套外部审计模板、绑外部审计机构三条路都 409 要求先收回；绑别的类别机构不判；
     * 收回后三条路都成功。改前三条路都 200：第一处 viewOnly 断言红。
     */
    @Test
    void vendorHoldingEditPermissionsMustGiveThemUpBeforeBecomingAnAuditor() throws Exception {
        String vendor = "usr_adwg_turning_" + s;
        staffs.staff(vendor, "outsourced_vendor", p1, null);
        window(vendor);
        overrideGrant(master(), vendor, FACILITY_WORK).andExpect(status().isOk());

        viewOnly(roleAssignment(master(), vendor, "role_auditor_external"), vendor, FACILITY_WORK)
                .andExpect(jsonPath("$.message").value(containsString("请先收回")));
        viewOnly(applyTemplate(master(), "tpl_auditor_external", vendor), vendor, FACILITY_WORK);
        viewOnly(bind(adminRequest, auditOrg, vendor), vendor, FACILITY_WORK);
        assertThat(jdbc.queryForObject("SELECT partner_org_id FROM access_users WHERE id = ?", String.class, vendor)).isNull();
        bind(adminRequest, facilityOrg, vendor).andExpect(status().isOk());

        send(master(), post("/api/v1/access/users/" + vendor + "/permission-overrides/remove"),
                "\"effect\":\"grant\",\"permission_codes\":[\"" + FACILITY_WORK + "\"],\"reason\":\"转为外审\"").andExpect(status().isOk());
        bind(adminRequest, auditOrg, vendor).andExpect(status().isOk());
        roleAssignment(master(), vendor, "role_auditor_external").andExpect(status().isOk());
        applyTemplate(master(), "tpl_auditor_external", vendor).andExpect(status().isOk());
    }

    /** 683-R2：在用员工里有外审账号的模板，加修改码整笔 409、模板不变、只点出外审那一个；加查看码成功；他本来就有的修改码可以加。改前 200：第一处断言红。 */
    @Test
    void addingEditPermissionToATemplateHeldByAnAuditorIsRejected() throws Exception {
        String template = template("held", DAILY);
        window(auditMember);
        applyTemplate(master(), template, auditMember).andExpect(status().isOk());
        applyTemplate(master(), template, plainStaff).andExpect(status().isOk());

        viewOnly(editTemplate(template, DAILY, EDIT), auditMember, EDIT).andExpect(jsonPath("$.message").value(not(containsString(plainStaff))));
        assertThat(items(template)).containsExactly(DAILY);
        editTemplate(template, DAILY, "finance.reconciliation.view").andExpect(status().isOk());

        jdbc.update("INSERT INTO user_permission_overrides (user_id, permission_code, effect, created_by, created_at) VALUES (?, ?, 'grant', ?, now())",
                auditMember, EDIT, admin);
        editTemplate(template, DAILY, "finance.reconciliation.view", EDIT).andExpect(status().isOk());
    }

    /** 683-R2：外审机构账号改所属范围到含起草码的岗位 409；岗位只有查看码而没划时段的 409 要先划；原归属都不变。改前 200：第一处断言红。 */
    @Test
    void scopeChangeOfAnAuditMemberIsJudgedLikeAPositionAssignment() throws Exception {
        String p2 = "adwg_p2_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                p2, "外审授予路径乙综合体" + s);
        String editPost = mapping("scope_edit", "lvl_m1_lower", r1, template("scope_edit", EDIT));
        String viewPost = mapping("scope_view", "lvl_m1_lower", r1, template("scope_view", DAILY));

        viewOnly(isolated(() -> scope(auditMember, p2, editPost)), auditMember, EDIT);
        isolated(() -> scope(auditMember, p2, viewPost)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT organization_id FROM access_users WHERE id = ?", String.class, auditMember)).isEqualTo(p1);
        window(auditMember);
        scope(auditMember, p2, viewPost).andExpect(status().isOk());
    }

    /**
     * 第十八批 EK 段第 684 条 684-R1（rules-decided 第 36 条）：划定返回与时段清单都带 external_audit，供页面预先认出外审账号；账号当前带外审标记为真，
     * 解绑外部审计机构后为假。改前没有该字段：第一处字段断言红。
     */
    @Test
    void dataWindowRowsTellWhetherTheAccountIsAnAuditorNow() throws Exception {
        setWindow(auditMember).andExpect(status().isOk()).andExpect(jsonPath("$.data.external_audit").value(true));
        setWindow(plainStaff).andExpect(status().isOk()).andExpect(jsonPath("$.data.external_audit").value(false));
        listedAsAuditor(auditMember, true);
        listedAsAuditor(plainStaff, false);
        send(adminRequest, post("/api/v1/partner/orgs/" + auditOrg + "/unbind-user"), "\"user_id\":\"" + auditMember + "\"").andExpect(status().isOk());
        listedAsAuditor(auditMember, false);
    }

    // ---------- helpers ----------

    /** 直接上级批准。 */
    private ResultActions review(String requestId) throws Exception {
        return send(staffs.staff(boss, "staff", p1, null), post("/api/v1/access/grant-requests/" + requestId + "/review"),
                "\"operator_note\":\"外审授予路径\",\"evidence_attachment_ids\":[],\"decision\":\"approve\",\"comment\":\"同意\"");
    }

    private void listedAsAuditor(String userId, boolean expected) throws Exception {
        mockMvc.perform(get("/api/v1/access/audit-data-windows").with(master())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.user_id=='" + userId + "')].external_audit").value(expected));
    }

    private ResultActions viewOnly(ResultActions result, String username, String code) throws Exception {
        String name = jdbc.queryForObject("SELECT permission_name FROM permissions WHERE permission_code = ?", String.class, code);
        return result.andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_ACCOUNT_VIEW_ONLY"))
                .andExpect(jsonPath("$.message").value(containsString("外审账号只能查看")))
                .andExpect(jsonPath("$.message").value(containsString(username + "（" + name + "）")));
    }

    private String template(String name, String... codes) {
        String id = "tpl_adwg_" + name + "_" + s;
        jdbc.update("INSERT INTO permission_templates(id,template_name,template_code,updated_at) VALUES(?,?,?,now())",
                id, "外审授予路径模板" + System.nanoTime(), id);
        for (String code : codes) {
            jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive)"
                    + " VALUES (?, ?, 'grant', 'project', FALSE)", id, code);
        }
        return id;
    }

    private List<String> items(String template) {
        return jdbc.queryForList("SELECT permission_code FROM permission_template_items WHERE template_id = ? ORDER BY permission_code", String.class, template);
    }

    /** 岗位映射，返回岗位编码。 */
    private String mapping(String name, String level, String role, String template) {
        String post = "adwg_" + name + "_" + s;
        jdbc.update("INSERT INTO position_role_templates (id, position_code, staff_level_id, role_id, template_id, organization_id,"
                + " status, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, NULL, 'active', 'seed', now(), now())",
                "prt_adwg_" + name + "_" + s, post, level, role, template);
        return post;
    }

    private ResultActions saveMapping(RequestPostProcessor who, String name, String post, String template) throws Exception {
        return send(who, put("/api/v1/access/position-role-templates/prt_adwg_" + name + "_" + s), "\"position_code\":\"" + post
                + "\",\"staff_level_id\":\"lvl_m1_lower\",\"role_id\":\"" + r1 + "\",\"template_id\":\"" + template + "\"");
    }

    private ResultActions applyTemplate(RequestPostProcessor who, String template, String userId) throws Exception {
        return send(who, post("/api/v1/access/permission-templates/" + template + "/apply"), "\"target_user_ids\":[\"" + userId + "\"]");
    }

    private ResultActions editTemplate(String template, String... codes) throws Exception {
        return send(master(), put("/api/v1/access/permission-templates/" + template), "\"template_name\":\"外审授予路径模板改\",\"template_type\":\"base\","
                + "\"permission_codes\":[\"" + String.join("\",\"", codes) + "\"]");
    }

    private ResultActions scope(String userId, String project, String post) throws Exception {
        return send(adminRequest, put("/api/v1/access/users/" + userId + "/scope"), "\"organization_id\":\"" + project + "\",\"position_code\":\"" + post
                + "\",\"staff_level_id\":\"lvl_m1_lower\",\"reason\":\"外审换项目\"");
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, String fields) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\"," + fields + "}"));
    }

    /** 写到一半才被拒的请求放进保存点，结束即回滚到请求前（同生产整笔回滚）。 */
    private ResultActions isolated(Request call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                ResultActions result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }

    private void role(String id, String name, String code) {
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '外审授予路径回归', 'project', 'active', now())", id, name + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", id, code);
    }

    private long count(String sql, String userId) {
        return jdbc.queryForObject(sql, Long.class, userId);
    }

    private void window(String userId) {
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-01-01', DATE '2026-12-31')", userId);
    }

    private ResultActions setWindow(String userId) throws Exception {
        return mockMvc.perform(put("/api/v1/access/users/" + userId + "/audit-data-window").with(master())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\",\"data_from\":\"2026-01-01\",\"data_to\":\"2026-12-31\"}"));
    }

    private ResultActions overrideGrant(RequestPostProcessor who, String userId, String code) throws Exception {
        return mockMvc.perform(post("/api/v1/access/users/" + userId + "/permission-overrides").with(who)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\",\"effect\":\"grant\",\"permission_codes\":[\"" + code + "\"],"
                        + "\"reason\":\"外审进场\"}"));
    }

    private ResultActions grantRequest(String type, String userId, String roleId, String code) throws Exception {
        return mockMvc.perform(post("/api/v1/access/grant-requests").with(adminRequest)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\",\"request_type\":\"" + type + "\",\"target_user_id\":\""
                        + userId + "\"" + (roleId == null ? "" : ",\"role_id\":\"" + roleId + "\"")
                        + (code == null ? "" : ",\"permission_codes\":[\"" + code + "\"]") + ",\"reason\":\"外审进场\"}"));
    }

    private ResultActions roleAssignment(RequestPostProcessor who, String userId, String roleId) throws Exception {
        return mockMvc.perform(post("/api/v1/access/role-assignments").with(who)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\",\"user_id\":\"" + userId + "\",\"role_id\":\"" + roleId + "\"}"));
    }

    private ResultActions position(String userId, String code) throws Exception {
        return mockMvc.perform(put("/api/v1/access/users/" + userId + "/position").with(master())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\",\"position_code\":\"" + code + "\","
                        + "\"staff_level_id\":\"lvl_m1_lower\"}"));
    }

    private ResultActions bind(RequestPostProcessor who, String orgId, String userId) throws Exception {
        return mockMvc.perform(post("/api/v1/partner/orgs/" + orgId + "/bind-user").with(who)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\",\"user_id\":\"" + userId + "\"}"));
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
