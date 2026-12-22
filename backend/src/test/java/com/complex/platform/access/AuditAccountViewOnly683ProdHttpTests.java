package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EK 段第 683 条 683-R1（PGM:682「两类都只能查看、不能修改任何业务数据」）：prod 档，平台管理员网页登录后给已划时段的外审账号临时授「起草/编辑合同条款」
 * 409 AUDIT_ACCOUNT_VIEW_ONLY、不落行；临时授查看码照常成功。夹具随测试事务回滚。
 */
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
class AuditAccountViewOnly683ProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    /** 改前临时授起草码 200：状态断言红。 */
    @Test
    void platformAdminCannotGrantEditPermissionToAnAuditAccount() throws Exception {
        String s = String.valueOf(System.nanoTime());
        String project = "avo_p_" + s;
        String org = "po_avo_" + s;
        String auditor = "usr_avo_auditor_" + s;
        String admin = "usr_avo_admin_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "外审只能查看综合体" + s);
        jdbc.update("INSERT INTO external_partner_orgs (id, project_id, org_name, org_category, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'external_audit', now(), now())", org, project, "外审只能查看会计师事务所" + s);
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at, partner_org_id)"
                + " VALUES (?, ?, 'outsourced_vendor', ?, 'active', now(), ?)", auditor, auditor, project, org);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-01-01', DATE '2026-12-31')", auditor);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        web.staff(admin, "platform_admin", null, null);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_platform_admin')", admin);
        RequestPostProcessor adminRequest = web.staff(admin, "platform_admin", null, null);

        grant(adminRequest, auditor, "contract.draft.manage").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_ACCOUNT_VIEW_ONLY"))
                .andExpect(jsonPath("$.message").value(containsString(auditor)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM temporary_permission_grants WHERE subject_id = ?", Integer.class, auditor)).isZero();

        grant(adminRequest, auditor, "finance.ar_ap.view").andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions grant(RequestPostProcessor who, String target, String code) throws Exception {
        return mockMvc.perform(post("/api/v1/access/temporary-grants").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"avo-" + code + "-" + target + "\",\"target_user_id\":\"" + target + "\",\"permission_codes\":[\"" + code
                        + "\"],\"valid_until\":\"2099-01-01T00:00:00Z\",\"reason\":\"外审进场\"}"));
    }
}
