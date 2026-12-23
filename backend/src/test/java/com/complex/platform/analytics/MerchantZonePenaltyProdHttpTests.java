package com.complex.platform.analytics;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 FB 段第 661 条 661-R1（操作员 2026-12-01 看-33「商户可以看到处罚记录和扣分记录」；BSM:1839「处罚即扣减健康分」；PGM:659「看到的是每一个
 * 项目内他经营的商户」）：商户专区看本店处罚与扣分记录。prod 档：运营与商户账号走真实网页登录，配上下限、登记处罚、读取都经真实接口。夹具随测试事务回滚。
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
class MerchantZonePenaltyProdHttpTests {

    private static final String PATH = "/api/v1/merchant-portal/penalties";
    private static final String VIEW = "merchant.portal.settlement.view";
    private static final String RECORD = "merchant.penalty.record";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String projectA = "prj_mzp_a_" + s;
    private final String projectB = "prj_mzp_b_" + s;
    private final String shop = "m_mzp_a_" + s;
    private final String neighbour = "m_mzp_b_" + s;
    private int seq;

    /** 甲店在两个项目经营，各被罚一次；同项目乙店也被罚一次。甲店只看到自己两条，新的在前，看不到登记人和乙店的。 */
    @Test
    void merchantSeesOwnPenaltiesAcrossProjects() throws Exception {
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        project(projectA, "处罚记录综合体甲" + s);
        project(projectB, "处罚记录综合体乙" + s);
        merchant(shop);
        merchant(neighbour);
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", shop, projectB);
        String recorderA = "usr_mzp_op_a_" + s;
        String recorderB = "usr_mzp_op_b_" + s;
        RequestPostProcessor operatorA = web.staff(recorderA, "staff", projectA, null, RECORD, "merchant.penalty.bounds.manage");
        RequestPostProcessor operatorB = web.staff(recorderB, "staff", projectB, null, RECORD, "merchant.penalty.bounds.manage");
        send(put("/api/v1/merchant-penalty-bounds/" + projectA), operatorA, Map.of("min_penalty_points", 1, "max_penalty_points", 10));
        send(put("/api/v1/merchant-penalty-bounds/" + projectB), operatorB, Map.of("min_penalty_points", 1, "max_penalty_points", 10));
        JsonNode older = penalize(operatorA, projectA, shop, 3, "占用消防通道");
        penalize(operatorA, projectA, neighbour, 5, "擅自停业一天");
        JsonNode newer = penalize(operatorB, projectB, shop, 2, "噪声超标");

        RequestPostProcessor owner = web.staff("usr_mzp_owner_" + s, "staff", projectA, shop, VIEW);
        MvcResult result = mockMvc.perform(get(PATH).with(owner)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(200);
        List<String> rows = new ArrayList<>();
        JsonNode data = json.readTree(body).path("data");
        data.forEach(n -> rows.add(n.path("id").asText() + "|" + n.path("project_id").asText() + "|" + n.path("project_name").asText() + "|"
                + n.path("penalty_points").asInt() + "|" + n.path("reason").asText()));
        assertThat(rows).containsExactly(
                newer.path("id").asText() + "|" + projectB + "|处罚记录综合体乙" + s + "|2|噪声超标",
                older.path("id").asText() + "|" + projectA + "|处罚记录综合体甲" + s + "|3|占用消防通道");
        assertThat(Instant.parse(data.get(0).path("recorded_at").asText())).isEqualTo(jdbc.queryForObject(
                "SELECT recorded_at FROM merchant_penalty_records WHERE id = ?", java.sql.Timestamp.class, newer.path("id").asText()).toInstant());
        assertThat(body).doesNotContain("擅自停业一天", neighbour, recorderA, recorderB);

        mockMvc.perform(get(PATH).with(web.staff("usr_mzp_plat_" + s, "platform_admin", "org", null, VIEW))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("MERCHANT_SCOPE_REQUIRED"));
        RequestPostProcessor clerk = web.staff("usr_mzp_clerk_" + s, "staff", projectA, shop, RECORD);
        mockMvc.perform(get(PATH).with(clerk)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/merchant-penalties").param("project_id", projectA).with(clerk)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
    }

    private void project(String id, String name) {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                id, name);
    }

    private void merchant(String id) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'retail', ?, 'active', now(), now())", id, "处罚记录商户" + (++seq) + s, projectA);
    }

    private JsonNode penalize(RequestPostProcessor who, String project, String merchant, int points, String reason) throws Exception {
        return send(post("/api/v1/merchant-penalties"), who,
                Map.of("project_id", project, "merchant_id", merchant, "penalty_points", points, "reason", reason));
    }

    private JsonNode send(MockHttpServletRequestBuilder call, RequestPostProcessor who, Map<String, Object> fields) throws Exception {
        Map<String, Object> body = new java.util.HashMap<>(fields);
        body.put("idempotency_key", "mzp-" + (++seq) + "-" + s);
        MvcResult result = mockMvc.perform(call.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
