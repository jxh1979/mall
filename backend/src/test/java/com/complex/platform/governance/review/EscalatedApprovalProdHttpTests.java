package com.complex.platform.governance.review;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 GU 段 1182-R3（PGM:529「催办不成功，代批」）：生产档真实网页登录、真库真提交——门票退款超时后，上一级看清单、写明催办方式代批；最高权限直接办。
 * 审批人、员工档案用完清掉，综合体停用；账号与办完的退款单留库（中文名、纯数字后缀）。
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
class EscalatedApprovalProdHttpTests {

    private static final String BASE = "/api/v1/platform/escalated-approvals";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SingleStepApprovalTodoJob job;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_eap_" + s;
    private final String clerk = "usr_eap_c_" + s;
    private final String manager = "usr_eap_m_" + s;
    private final String boss = "usr_eap_b_" + s;
    private RequestPostProcessor bossLogin;
    private WebLoginFixture web;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())", project,
                "超时待批回归综合体" + s);
        web = new WebLoginFixture(mockMvc, jdbc);
        web.staff(clerk, "staff", project, null);
        web.staff(manager, "staff", project, null, "ticket.refund.approve");
        bossLogin = web.staff(boss, "staff", project, null);
        for (String user : List.of(clerk, manager, boss)) {
            jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, employment_status, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())", "stf_" + user, project, user, "超时待批员工" + s);
        }
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", manager, boss);
        // 平台受理的订单（没有商户），退款申请早已过 1 个工作日
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '超时待批回归票', 'fixed', 'active', now(), now())", "tt_eap_" + s);
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " project_id, created_at, updated_at) VALUES (?, ?, ?, 2, 'counter', 2000, 'paid', 'issued', 'created', ?, now(), now())",
                "ord_eap_" + s, "ord_eap_" + s, "tt_eap_" + s, project);
        for (String refund : List.of("rf1_eap_" + s, "rf2_eap_" + s)) {
            jdbc.update("INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at,"
                    + " updated_at) VALUES (?, ?, 1000, '客人行程有变', 'original', 'requested', ?, TIMESTAMPTZ '2025-07-01 12:00:00+08',"
                    + " now())", refund, "ord_eap_" + s, clerk);
        }
        job.run(Instant.now());
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM org_hierarchy WHERE user_id = ?", manager);
        jdbc.update("DELETE FROM employee_notices WHERE staff_profile_id IN (SELECT id FROM staff_profiles WHERE project_id = ?)", project);
        jdbc.update("DELETE FROM staff_profiles WHERE project_id = ?", project);
        jdbc.update("UPDATE projects SET status = 'inactive' WHERE id = ?", project);
        // 最高权限登录写进库的账号行不清，后面直接拼最高权限会话的用例会被判成账号归属已变更
        jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID);
    }

    @Test
    void superiorTakesOverAnOverdueTicketRefund() throws Exception {
        JsonNode row = row(bossLogin, "rf1_eap_" + s);
        assertThat(row.path("action_type").asText()).isEqualTo("ticketing.refund_approve");
        assertThat(row.path("original_approvers").findValuesAsText("user_id")).containsExactly(manager);
        assertThat(row.path("urge_required").asBoolean()).isTrue();
        assertThat(row.path("page_label").asText()).isEqualTo("出票与核销追踪");
        String path = BASE + "/" + row.path("id").asText() + "/decision";

        assertThat(call(bossLogin, "/api/v1/ticketing/refunds/rf1_eap_" + s + "/approve", Map.of("idempotency_key", "eap0-" + s, "reason", "直接批"))).startsWith("403");
        assertThat(call(bossLogin, path, Map.of("idempotency_key", "eap1-" + s, "decision", "approve", "reason", "已核对"))).isEqualTo("400 URGE_METHOD_REQUIRED");
        Map<String, Object> body = Map.of("idempotency_key", "eap2-" + s, "decision", "approve", "reason", "已核对", "urged_user_ids", List.of(manager),
                "urge_method", "内部通讯系统");
        assertThat(call(bossLogin, path, body)).isEqualTo("200 " + boss);
        assertThat(jdbc.queryForMap("SELECT status, approved_by FROM ticket_refunds WHERE id = ?", "rf1_eap_" + s)).containsEntry("status", "approved")
                .containsEntry("approved_by", boss);
        assertThat(call(bossLogin, path, body)).as("同一请求编号重发").isEqualTo("200 " + boss);
        assertThat(row(bossLogin, "rf1_eap_" + s)).isNull();
    }

    /** 最高权限看得到全部已超时的，自己办不用填催办。 */
    @Test
    void masterDecidesWithoutUrging() throws Exception {
        RequestPostProcessor master = web.master();
        JsonNode row = row(master, "rf2_eap_" + s);
        assertThat(row.path("urge_required").asBoolean()).isFalse();
        assertThat(call(master, BASE + "/" + row.path("id").asText() + "/decision",
                Map.of("idempotency_key", "eap3-" + s, "decision", "reject", "reason", "不符合退款条件"))).startsWith("200 ");
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_refunds WHERE id = ?", String.class, "rf2_eap_" + s)).isEqualTo("rejected");
    }

    private JsonNode row(RequestPostProcessor user, String objectId) throws Exception {
        JsonNode body = exchange(get(BASE).with(user), 200);
        return StreamSupport.stream(body.path("data").path("items").spliterator(), false).filter(row -> objectId.equals(row.path("object_id").asText()))
                .findFirst().orElse(null);
    }

    private String call(RequestPostProcessor user, String path, Map<String, Object> body) throws Exception {
        JsonNode node = exchange(post(path).with(user).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)), null);
        return node.path("http").asInt() + " " + (node.path("http").asInt() == 200 ? node.path("data").path("decided_by").asText()
                : node.path("detail_code").asText());
    }

    private JsonNode exchange(MockHttpServletRequestBuilder request, Integer expected) throws Exception {
        var response = mockMvc.perform(request).andReturn().getResponse();
        var body = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(response.getContentAsByteArray());
        if (expected != null) {
            assertThat(response.getStatus()).isEqualTo(expected);
        }
        return body.put("http", response.getStatus());
    }
}
