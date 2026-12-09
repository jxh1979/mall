package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DK 段第 604 条 604-R1（PGM:682「外部审计/监管只能查看划定的范围与时间段」；第十八批裁决 77「开外审权限必须划定数据起止日期」；
 * 2026-12-01 判-3「全部加时段」）：员工单独授予（直接与申请）、装配角色（直接与申请）、定岗映射角色，以及把账号绑进外部审计类机构（控制席判定改动 3），
 * 与套模板、临时授权同口径先判数据时段：目标带外审标记（外部审计类机构成员、外部审计角色）或授出的是外部审计角色时，没划时段 409
 * AUDIT_DATA_WINDOW_REQUIRED；最高权限同样先划。审批落地不再判。真库＋真实接口＋真实角色授权链，夹具随测试事务回滚。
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

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "adwg_p1_" + s;
    private final String auditOrg = "po_adwg_audit_" + s;
    private final String facilityOrg = "po_adwg_fac_" + s;
    private final String auditMember = "usr_adwg_member_" + s;
    private final String plainStaff = "usr_adwg_staff_" + s;
    private final String facilityVendor = "usr_adwg_facility_" + s;
    private final String admin = "usr_adwg_admin_" + s;
    private final String boss = "usr_adwg_boss_" + s;
    private final String high = "adwg.audit_test.high_" + s;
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
    void approvedUserPermissionGrantLandsWithoutCheckingTheWindowAgain() throws Exception {
        window(auditMember);
        String requestId = JsonPath.read(grantRequest("user_permission_grant", auditMember, null, high)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
        RequestPostProcessor bossRequest = staffs.staff(boss, "staff", p1, null);
        mockMvc.perform(post("/api/v1/access/grant-requests/" + requestId + "/review").with(bossRequest)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adwg-" + UUID.randomUUID() + "\",\"operator_note\":\"外审授予路径\","
                                + "\"evidence_attachment_ids\":[],\"decision\":\"approve\",\"comment\":\"同意\"}"))
                .andExpect(status().isOk())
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

    // ---------- helpers ----------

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
