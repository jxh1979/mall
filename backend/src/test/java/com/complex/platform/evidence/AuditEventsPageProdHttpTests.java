package com.complex.platform.evidence;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;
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
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EQ 段第 541、542、544 条：操作留痕查询（GET /api/v1/audit/operation-events）按页返回并带总数（PGM:682「内部稽核可查看本综合体全部数据」；
 * 规矩 35 不另加起止时间筛选）；每行带操作人员工档案姓名（规矩 40「姓名（账号）」，没有档案的照写编号）与业务对象名字（已-15「改成店名、人名、单号、百分比」，
 * 原编号括在后面；客人只写编号，PGM:686）。prod 档、真实网页登录，夹具随测试事务回滚；项目范围、商户卡、外审时段见
 * AuditOperationEventsScopeJdbcIntegrationTests、AuditDataWindowEvidenceTicketingJdbcIntegrationTests。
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
class AuditEventsPageProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher piiCipher;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_aep_" + s;
    private final String bar = "mch_aep_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor reader;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '留痕翻页综合体', 'active', now(), now())",
                project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '留痕翻页酒吧', 'bar', ?, 'active', now(), now())", bar, project);
        web = new WebLoginFixture(mockMvc, jdbc);
        reader = web.staff("usr_aep_r_" + s, "platform_admin", null, null, "audit.operation_log.view");
    }

    /** 541-R1：205 条、每页 20 条，第 11 页是最早的 5 条，总数 205，按发生时间倒序、与第 10 页不重。改前红：返回数组，没有 total、page。 */
    @Test
    void operationEventsComeInPagesWithTotalNewestFirst() throws Exception {
        String actor = "usr_aep_a_" + s;
        jdbc.update("""
                INSERT INTO audit_events (id, occurred_at, event_name, event_result, actor_type, actor_id, business_type, business_id)
                SELECT gen_random_uuid(), TIMESTAMPTZ '2026-03-01 08:00:00+08' + g * interval '1 minute', 'ticket_refund.approved', 'success', 'staff', ?,
                       'ticket_order', 'aep_' || g
                  FROM generate_series(1, 205) AS g""", actor);

        JsonNode last = events("?actor_id=" + actor + "&page=11&size=20");
        assertThat(last.path("total").asInt()).isEqualTo(205);
        assertThat(last.path("page").asInt()).isEqualTo(11);
        assertThat(last.path("page_size").asInt()).isEqualTo(20);
        assertThat(businessIds(last)).containsExactlyElementsOf(down(5, 1));
        assertThat(businessIds(events("?actor_id=" + actor + "&page=10&size=20"))).containsExactlyElementsOf(down(25, 6));

        // 默认第 1 页、每页 20 条；每页最多 200 条。
        JsonNode first = events("?actor_id=" + actor);
        assertThat(businessIds(first)).containsExactlyElementsOf(down(205, 186));
        assertThat(businessIds(events("?actor_id=" + actor + "&size=1000"))).containsExactlyElementsOf(down(205, 6));
    }

    /** 542-R1：员工账号带档案姓名（库里是密文，返回明文）；客人与系统作业没有档案，姓名为空。改前红：没有 actor_name。 */
    @Test
    void operationEventsCarryStaffNameOfTheActor() throws Exception {
        String staff = "usr_aep_n_" + s;
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'approved', 'active', now(), now())", "sp_aep_" + s, project, staff, piiCipher.encrypt("赵六"));
        String object = "aep_actor_" + s;
        event("staff", staff, "ticket_order", object, 1);
        event("customer", "cus_aep_" + s, "ticket_order", object, 2);
        event("system", null, "ticket_order", object, 3);

        JsonNode rows = events("?business_id=" + object).path("items");
        assertThat(rows).hasSize(3);
        assertThat(rows.get(2).path("actor_id").asText()).isEqualTo(staff);
        assertThat(rows.get(2).path("actor_name").asText()).isEqualTo("赵六");
        assertThat(rows.get(1).path("actor_name").isTextual()).isFalse();
        assertThat(rows.get(0).path("actor_name").isTextual()).isFalse();
    }

    /**
     * 544-R1：真实改商户档案、建商品、转正一条提成费率、看一项全局配置之后，各自的留痕带业务对象名字：店名、商品名、比例加生效日（都括着原编号）、全局。
     * 客人对象不带名字。改前红：没有 business_name。
     */
    @Test
    void operationEventsCarryReadableBusinessObject() throws Exception {
        RequestPostProcessor writer = web.staff("usr_aep_w_" + s, "staff", project, null,
                "merchant.profile.view", "merchant.profile.manage", "settlement.config.manage", "staff.payroll.manage");
        RequestPostProcessor reviewer = web.staff("usr_aep_v_" + s, "staff", project, null, "settlement.config.manage");
        RequestPostProcessor keeper = web.staff("usr_aep_k_" + s, "staff", project, bar, "bar.product.manage");
        send(writer, put("/api/v1/platform/merchants/" + bar), Map.of("idempotency_key", "aep-m-" + s, "merchant_name", "留痕改名酒吧",
                "merchant_type", "bar", "contact_name", "王", "contact_phone", "13800000000"));
        String product = send(keeper, post("/api/v1/bar/products"), Map.of("idempotency_key", "aep-p-" + s, "bar_id", bar,
                "product_name", "留痕柠檬茶", "category", "beer", "price_cent", 5000, "status", "active", "stock_deduction_required", false))
                .path("id").asText();
        jdbc.update("INSERT INTO bar_commission_notice_periods (id, merchant_id, project_id, notice_days, min_days, max_days, effective_from, updated_by)"
                + " VALUES (?, ?, ?, 1, 1, 5, DATE '2020-01-01', 'fixture')", "bcnp_aep_" + s, bar, project);
        send(writer, post("/api/v1/settlement/config/commission-rate"), Map.of("idempotency_key", "aep-c-" + s, "project_id", project,
                "merchant_id", bar, "role_type", "sales", "rate_bp", 1500, "min_rate_bp", 0, "max_rate_bp", 10000, "effective_from", "2099-03-01"));
        String rate = jdbc.queryForObject("SELECT id FROM bar_commission_rate_configs WHERE updated_by = ? AND is_draft", String.class, "usr_aep_w_" + s);
        send(reviewer, post("/api/v1/settlement/config/commission_rate/" + rate + "/activate"), Map.of());
        mockMvc.perform(get("/api/v1/staff/settings/payroll-penalty-cap").with(writer)).andExpect(status().isOk());
        event("customer", "cus_aep_" + s, "customer", "cus_aep_" + s, 1);

        assertThat(businessName("&business_id=" + bar + "&business_type=merchant")).isEqualTo("留痕改名酒吧（" + bar + "）");
        assertThat(businessName("&business_id=" + product)).isEqualTo("留痕柠檬茶（" + product + "）");
        assertThat(businessName("&business_id=" + rate)).isEqualTo("15%，2099 年 3 月 1 日起生效（" + rate + "）");
        assertThat(businessName("&actor_id=usr_aep_w_" + s + "&business_id=global")).isEqualTo("全局");
        assertThat(businessName("&business_id=cus_aep_" + s)).isNull();
    }

    private String businessName(String filter) throws Exception {
        JsonNode row = events("?size=1" + filter).at("/items/0");
        assertThat(row.path("business_id").isTextual()).as(filter).isTrue();
        return row.path("business_name").textValue();
    }

    private void event(String actorType, String actorId, String businessType, String businessId, int minute) {
        jdbc.update("INSERT INTO audit_events (id, occurred_at, event_name, event_result, actor_type, actor_id, business_type, business_id)"
                + " VALUES (gen_random_uuid(), TIMESTAMPTZ '2026-03-01 08:00:00+08' + ? * interval '1 minute', 'ticket_refund.approved', 'success', ?, ?, ?, ?)",
                minute, actorType, actorId, businessType, businessId);
    }

    private JsonNode events(String query) throws Exception {
        return data(get("/api/v1/audit/operation-events" + query).with(reader));
    }

    private JsonNode send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return data(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
    }

    private JsonNode data(MockHttpServletRequestBuilder request) throws Exception {
        var response = mockMvc.perform(request).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }

    private static List<String> businessIds(JsonNode page) {
        return StreamSupport.stream(page.path("items").spliterator(), false).map(row -> row.path("business_id").asText()).toList();
    }

    /** aep_from、aep_(from-1) … aep_to。 */
    private static List<String> down(int from, int to) {
        return IntStream.rangeClosed(to, from).mapToObj(n -> "aep_" + (from + to - n)).toList();
    }
}
