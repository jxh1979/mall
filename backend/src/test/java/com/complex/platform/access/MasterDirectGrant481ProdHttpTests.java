package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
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
 * 第十八批 EK 段第 481 条 481-R1（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）：prod 档，最高权限用密钥签名网页登录后给员工定岗，
 * 岗位模板里的须审批权限当场生效、不挂起、不建复核单。夹具随测试事务回滚。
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
class MasterDirectGrant481ProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    /** 改前挂起待审：有效权限断言红。 */
    @Test
    void masterPositionAssignmentGrantsApprovalCodeAtOnce() throws Exception {
        String s = String.valueOf(System.nanoTime());
        String project = "mdp_p_" + s;
        String code = "mdp.refund.approve_" + s;
        String staff = "usr_mdp_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "密钥登录直授综合体" + s);
        jdbc.update("INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status)"
                + " VALUES (?, '密钥登录直授须审批权限', 'ops', 'high', TRUE, 'active')", code);
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'staff', ?, 'active', now())",
                staff, staff, project);
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) VALUES (?, ?, '密钥登录直授回归', 'project', 'active', now())",
                "role_mdp_" + s, "密钥登录直授角色" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'finance.ar_ap.view')", "role_mdp_" + s);
        jdbc.update("INSERT INTO permission_templates(id,template_name,template_code,updated_at) VALUES(?,?,?,now())",
                "tpl_mdp_" + s, "密钥登录直授模板" + s, "tpl_mdp_" + s);
        jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive)"
                + " VALUES (?, ?, 'grant', 'project', FALSE)", "tpl_mdp_" + s, code);
        jdbc.update("INSERT INTO position_role_templates (id, position_code, staff_level_id, role_id, template_id, organization_id,"
                + " status, created_by, created_at, updated_at) VALUES (?, ?, 'lvl_m1_lower', ?, ?, NULL, 'active', 'seed', now(), now())",
                "prt_mdp_" + s, "mdp_post_" + s, "role_mdp_" + s, "tpl_mdp_" + s);
        RequestPostProcessor master = new WebLoginFixture(mockMvc, jdbc).master();

        mockMvc.perform(put("/api/v1/access/users/" + staff + "/position").with(master).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"mdp-" + s + "\",\"position_code\":\"mdp_post_" + s + "\",\"staff_level_id\":\"lvl_m1_lower\"}"))
                .andExpect(status().isOk());

        List<String> grants = JsonPath.read(mockMvc.perform(get("/api/v1/access/users/" + staff + "/effective-permissions").with(master))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.grants");
        assertThat(grants).contains(code, "finance.ar_ap.view");
        assertThat(jdbc.queryForList("SELECT status || '|' || coalesce(review_id, '无单号') FROM access_grant_requests WHERE target_user_id = ?",
                String.class, staff)).containsExactly("applied|无单号");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_permission_overrides WHERE user_id = ?", Integer.class, staff)).isZero();
    }
}
