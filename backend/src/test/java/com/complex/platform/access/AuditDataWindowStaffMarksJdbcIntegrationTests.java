package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DK 段第 613 条 613-R1（PGM:682「外部审计/监管只能查看划定的范围与时间段」；2026-12-01 判-3 选②「划了哪些就给哪些，逐项放开、全部加时段」）：
 * 员工账号挂外部审计角色（直接装配或岗位派生）、外部审计模板（含直接复制件）期间，按其划定的数据时段受限；摘掉即恢复。
 * 读口取已按核销业务时刻截时段的通票结算流水；时段一律 jdbc 直写（2026-03-01～2026-03-31），四笔贴边。每例只让一支外审标记能命中。
 * 真库＋真实接口＋真实角色授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AuditDataWindowStaffMarksJdbcIntegrationTests {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private static final String[] PERMISSIONS = {"finance.settlement.view"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "adwsm_p1_" + s;
    private final String m1 = "adwsm_m1_" + s;
    private final String staff = "usr_adwsm_staff_" + s;
    private StaffRequestFixture staffs;
    private RequestPostProcessor staffRequest;
    private String inside1;
    private String inside2;

    @BeforeEach
    void setUp() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','员工挂外审综合体','active',now(),now())",
                p1);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) "
                + "VALUES (?, '员工挂外审商户', 'amusement', ?, 'active', now(), now())", m1, p1);
        staffs = new StaffRequestFixture(jdbc);
        staffRequest = staffs.staff(staff, "staff", p1, null, PERMISSIONS);
        transaction("before", "2026-02-28T23:59:59+08:00");
        inside1 = transaction("first", "2026-03-01T00:00:00+08:00");
        inside2 = transaction("last", "2026-03-31T23:59:59+08:00");
        transaction("after", "2026-04-01T00:00:00+08:00");
    }

    @Test
    void staffWithWindowIsLimitedWhileAssignedTheExternalAuditRoleAndFreedAfterRemoval() throws Exception {
        window(staff);
        roleAssignment("/api/v1/access/role-assignments", staff, "role_auditor_external");
        assertInsideOnly(staffRequest);
        roleAssignment("/api/v1/access/role-assignments/unassign", staff, "role_auditor_external");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_data_windows WHERE user_id = ?", Long.class, staff)).isEqualTo(1L);
        assertAll(staffRequest);
    }

    @Test
    void staffWithWindowIsLimitedAfterApplyingADirectCopyOfTheExternalAuditTemplate() throws Exception {
        window(staff);
        String copy = "tpl_adwsm_copy_" + s;
        jdbc.update("INSERT INTO permission_templates (id, template_name, template_code, template_type, source_template_id, owner_scope_type,"
                + " usage_mode, single_use, status, created_at, updated_at) VALUES (?, ?, ?, 'base', 'tpl_auditor_external', 'platform',"
                + " 'merge', FALSE, 'active', now(), now())", copy, "外审模板复制件" + s, copy);
        jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive)"
                + " VALUES (?, 'finance.ar_ap.view', 'grant', 'project', FALSE)", copy);
        mockMvc.perform(post("/api/v1/access/permission-templates/" + copy + "/apply").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adwsm-" + UUID.randomUUID() + "\",\"target_user_ids\":[\"" + staff + "\"]}"))
                .andExpect(status().isOk());
        assertInsideOnly(staffRequest);
        // 摘掉即恢复：套用撤销（停岗、冻结、换岗）后、模板停用后都不再算外审标记（与有效权限同口径：套用与模板都启用中才算）
        String application = "UPDATE permission_template_applications SET status = ? WHERE target_type = 'user' AND target_id = ? AND template_id = ?";
        jdbc.update(application, "revoked", staff, copy);
        assertAll(staffRequest);
        jdbc.update(application, "active", staff, copy);
        assertInsideOnly(staffRequest);
        jdbc.update("UPDATE permission_templates SET status = 'inactive' WHERE id = ?", copy);
        assertAll(staffRequest);
    }

    @Test
    void positionWhoseMappedRoleIsTheExternalAuditRoleLimitsTheStaff() throws Exception {
        // 只让岗位角色一支命中：映射模板是普通模板，外部审计角色不进 user_roles
        window(staff);
        position("role_auditor_external", plainTemplate());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_roles WHERE user_id = ? AND role_id = 'role_auditor_external'", Long.class,
                staff)).isZero();
        assertInsideOnly(staffRequest);
    }

    @Test
    void positionWhoseMappedTemplateIsTheExternalAuditTemplateLimitsTheStaff() throws Exception {
        // 只让模板一支命中：映射角色是普通角色，外部审计模板经岗位派生写成套用行
        window(staff);
        String role = "role_adwsm_plain_" + s;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '员工挂外审回归', 'project', 'active', now())", role, "员工挂外审普通角色" + s);
        position(role, "tpl_auditor_external");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM permission_template_applications WHERE target_type = 'user' AND target_id = ?"
                + " AND template_id = 'tpl_auditor_external' AND status = 'active'", Long.class, staff)).isEqualTo(1L);
        assertInsideOnly(staffRequest);
    }

    @Test
    void windowWithoutAnyExternalAuditMarkDoesNotLimitStaffAndOtherAccountTypesAreNeverLimited() throws Exception {
        window(staff);
        assertAll(staffRequest);
        String admin = "usr_adwsm_admin_" + s;
        RequestPostProcessor adminRequest = staffs.staff(admin, "platform_admin", null, null, PERMISSIONS);
        window(admin);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", admin);
        assertAll(adminRequest);
        assertAll(master());
    }

    @Test
    void externalAuditOrgVendorWithWindowIsLimitedAndPlainVendorWithoutWindowIsNot() throws Exception {
        String org = "po_adwsm_" + s;
        jdbc.update("INSERT INTO external_partner_orgs (id, project_id, org_name, org_category, created_at, updated_at)"
                + " VALUES (?, ?, '员工挂外审审计机构', 'external_audit', now(), now())", org, p1);
        String member = "usr_adwsm_member_" + s;
        RequestPostProcessor memberRequest = staffs.staff(member, "outsourced_vendor", p1, null, PERMISSIONS);
        jdbc.update("UPDATE access_users SET partner_org_id = ? WHERE id = ?", org, member);
        window(member);
        assertInsideOnly(memberRequest);
        assertAll(staffs.staff("usr_adwsm_plain_" + s, "outsourced_vendor", p1, null, PERMISSIONS));
    }

    // ---------- helpers ----------

    private void assertInsideOnly(RequestPostProcessor who) throws Exception {
        String body = read(who);
        List<String> ids = JsonPath.read(body, "$.data.items[*].id");
        assertThat(ids).containsExactlyInAnyOrder(inside1, inside2);
        assertThat(((Number) JsonPath.read(body, "$.data.total")).longValue()).isEqualTo(2L);
    }

    private void assertAll(RequestPostProcessor who) throws Exception {
        assertThat(((Number) JsonPath.read(read(who), "$.data.total")).longValue()).isEqualTo(4L);
    }

    private String read(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/transactions?projectId=" + p1).with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private void window(String userId) {
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-03-01', DATE '2026-03-31')", userId);
    }

    private void roleAssignment(String path, String userId, String roleId) throws Exception {
        mockMvc.perform(post(path).with(master()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adwsm-" + UUID.randomUUID() + "\",\"user_id\":\"" + userId + "\",\"role_id\":\""
                                + roleId + "\"}"))
                .andExpect(status().isOk());
    }

    private String plainTemplate() {
        String template = "tpl_adwsm_plain_" + s;
        jdbc.update("INSERT INTO permission_templates(id,template_name,template_code,updated_at) VALUES(?,?,?,now())",
                template, "员工挂外审普通模板" + s, template);
        return template;
    }

    /** 测试内建一张岗位映射（全组织通用、lvl_m1_lower），最高权限给员工定这个岗。 */
    private void position(String roleId, String templateId) throws Exception {
        String code = "adwsm_pos_" + s;
        jdbc.update("INSERT INTO position_role_templates (id, position_code, staff_level_id, role_id, template_id, organization_id,"
                + " status, created_by, created_at, updated_at) VALUES (?, ?, 'lvl_m1_lower', ?, ?, NULL, 'active', 'seed', now(), now())",
                "prt_adwsm_" + s, code, roleId, templateId);
        mockMvc.perform(put("/api/v1/access/users/" + staff + "/position").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adwsm-" + UUID.randomUUID() + "\",\"position_code\":\"" + code + "\","
                                + "\"staff_level_id\":\"lvl_m1_lower\"}"))
                .andExpect(status().isOk());
    }

    /** p1 的通票核销结算流水；发生时间看核销业务时刻 business_at。 */
    private String transaction(String tag, String businessAt) {
        String id = "st_adwsm_" + tag + "_" + s;
        jdbc.update("""
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                    total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type, merchant_id,
                    project_id, settlement_status, entitlement_valid_to, business_at, created_at, updated_at)
                VALUES (?, ?, 'verification_settled', ?, 'ticket', 1, 1, 1, 100, 100, 0, 'merchant', ?, ?, 'draft', now(),
                        CAST(? AS timestamptz), now(), now())
                """, id, id, id, m1, p1, businessAt);
        return id;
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
