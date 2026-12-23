package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 FG 段第 831 条：定岗人没有直接上级时，岗位模板自动附带的那张高危释放单不拦定岗——普通权限照常生效，须审批的保持挂起待审，补齐上级后重生成审批链；
 * 人工发起的授权申请照旧拦（PGM:528）。prod 档真实网页登录，真库、测试事务回滚。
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
class PositionReleaseWithoutSuperiorProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_prs_" + s;
    private final String personnel = "usr_prs_hr_" + s;
    private final String boss = "usr_prs_boss_" + s;
    private final String clerk = "usr_prs_clerk_" + s;
    private final String plain = "b183.position_plain_" + s;
    private final String risky = "b183.position_risky_" + s;
    private final Map<String, RequestPostProcessor> sessions = new HashMap<>();
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "岗位释放单综合体" + s);
        jdbc.update("INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status)"
                + " VALUES (?, '岗位普通权限', 'ops', 'low', FALSE, 'active'), (?, '岗位高危权限', 'ops', 'high', TRUE, 'active')", plain, risky);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        sessions.put(personnel, web.staff(personnel, "staff", project, null, "access.role.assign", "access.user.view", "access.grant_request.apply",
                "governance.supervisor_review.view", "governance.supervisor_review.manage", plain, risky));
        sessions.put(boss, web.staff(boss, "staff", project, null, "governance.supervisor_review.view"));
        sessions.put(clerk, web.staff(clerk, "staff", project, null, "access.user.view"));
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) VALUES (?, ?, '岗位释放单', 'project', 'active', now())",
                "role_prs_" + s, "岗位释放单角色" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?), (?, ?)", "role_prs_" + s, plain, "role_prs_" + s, risky);
        jdbc.update("INSERT INTO permission_templates (id, template_code, template_name, template_type, owner_scope_type, usage_mode, single_use, status, reason,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'base', 'platform', 'merge', FALSE, 'active', '岗位释放单', now(), now())",
                "tpl_prs_" + s, "tpl_prs_" + s, "岗位释放单模板" + s);
        jdbc.update("INSERT INTO position_role_templates (id, position_code, staff_level_id, role_id, template_id, organization_id, status, created_by, created_at,"
                + " updated_at) VALUES (?, ?, 'lvl_m1_lower', ?, ?, ?, 'active', ?, now(), now())", "prt_prs_" + s, "pos_prs_" + s, "role_prs_" + s,
                "tpl_prs_" + s, project, personnel);
    }

    @Test
    void positionTakesEffectWhileItsHighRiskReleaseWaitsForASuperior() throws Exception {
        send(personnel, put("/api/v1/access/users/" + clerk + "/position"), Map.of("idempotency_key", key("pos"), "position_code", "pos_prs_" + s,
                "staff_level_id", "lvl_m1_lower")).andExpect(status().isOk());
        assertThat(grants()).contains(plain).doesNotContain(risky);
        String review = jdbc.queryForObject("SELECT review_id FROM access_grant_requests WHERE target_user_id = ? AND request_type = 'position_high_risk_release'"
                + " AND status = 'pending'", String.class, clerk);
        assertThat(nodes(review)).isEmpty();

        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", personnel, boss);
        send(personnel, post("/api/v1/platform/supervisor-review/" + review + "/chain/regenerate"), Map.of()).andExpect(status().isOk());
        assertThat(nodes(review)).containsExactly(boss);
    }

    @Test
    void grantRequestFiledByHandIsStillRefusedWithoutASuperior() throws Exception {
        isolated(() -> send(personnel, post("/api/v1/access/grant-requests"), Map.of("idempotency_key", key("req"), "request_type", "user_permission_grant",
                "target_user_id", clerk, "permission_codes", List.of(risky), "reason", "单独授予")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DIRECT_SUPERIOR_REQUIRED"));
    }

    private List<String> grants() throws Exception {
        var body = send(personnel, get("/api/v1/access/users/" + clerk + "/effective-permissions"), null).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        return json.readTree(body).at("/data/grants").valueStream().map(com.fasterxml.jackson.databind.JsonNode::asText).toList();
    }

    private List<String> nodes(String review) {
        return jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? ORDER BY seq", String.class, review);
    }

    private ResultActions send(String who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform((body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .with(sessions.get(who)));
    }

    private String key(String tag) {
        return "prs-" + tag + "-" + s + "-" + (++seq);
    }

    /** 预期被拒的请求放在保存点里发：被拒即回滚到请求前（同生产整笔回滚），测试事务不被标只回滚。 */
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
}
