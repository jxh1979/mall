package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.support.AdmissionReviewFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1100 条 1100-R12（BSM:2019「免单、需业务审批的退款、调账按可配置层级主管复核（业务参数，按酒吧可配，须同时配置上下限）」）：酒吧账单调整的复核层级。
 * prod 档、真实网页登录、真实审批链；两家店各有「收银 → 主管 → 老板」两级上级。不开测试事务，造数留库，跑完停用自己建的综合体。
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
class MerchantReviewLevelProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "mrl_prj_" + s;
    private final AtomicInteger seq = new AtomicInteger();
    private WebLoginFixture web;
    private RequestPostProcessor manager;

    private record Shop(String bar, String bill, RequestPostProcessor clerk, String supervisorId, RequestPostProcessor supervisor,
            String ownerId, RequestPostProcessor owner) {}

    @BeforeEach
    void seed() throws Exception {
        project(project);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                project, "复核层级经营主体" + s);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", project, project);
        web = new WebLoginFixture(mockMvc, jdbc);
        manager = web.staff("usr_mrl_mgr_" + s, "staff", project, null, "merchant.profile.view", "merchant.profile.manage");
    }

    @AfterEach
    void retireProjects() {
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE id IN (?, ?)", project, "mrl_other_" + s);
    }

    /** 甲店配上两级、乙店没配：免单和账单退款各做一笔，甲店两级批完才放行，乙店一级；送出后再改层级，已送出的单按原来的走完。 */
    @Test
    void configuredShopNeedsTwoLevelsAndTheOtherKeepsOne() throws Exception {
        Shop a = shop("a");
        Shop b = shop("b");
        JsonNode unset = ok(read(manager, a.bar()));
        assertThat(unset.hasNonNull("level") || unset.hasNonNull("min_level") || unset.hasNonNull("max_level")).as("没配时三个都空").isFalse();
        for (JsonNode saved : List.of(ok(configure(manager, a.bar(), 2, 1, 3)), ok(read(manager, a.bar())))) {
            assertThat(List.of(saved.path("merchant_id").asText(), saved.path("level").asInt(), saved.path("min_level").asInt(),
                    saved.path("max_level").asInt())).isEqualTo(List.of(a.bar(), 2, 1, 3));
        }

        adjustThroughReview(a, adjustment("waiver", 1_000L, null), false);
        adjustThroughReview(b, adjustment("waiver", 1_000L, null), false);
        for (Shop shop : List.of(a, b)) {
            String payment = key("pay");
            ok(send(shop.clerk(), "/api/v1/bar/bills/" + shop.bill() + "/settle", Map.of("idempotency_key", payment, "payment_id", payment,
                    "settlement_amount_cent", 9_000L, "payment_channel", "cash")));
        }
        adjustThroughReview(a, adjustment("refund", 500L, a.bill()), true);
        adjustThroughReview(b, adjustment("refund", 500L, b.bill()), false);
    }

    /** 三档分别是上一级、上两级、最高权限。 */
    @Test
    void levelsMapToOneUpTwoUpAndTopAuthority() throws Exception {
        Shop shop = shop("c");
        for (var expected : Map.of(1, "one_level_up", 2, "two_levels_up", 3, "top_authority").entrySet()) {
            ok(configure(manager, shop.bar(), expected.getKey(), 1, 3));
            String review = blocked(shop, adjustment("waiver", 100L + expected.getKey(), null));
            assertThat(jdbc.queryForObject("SELECT approval_level FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                    .isEqualTo(expected.getValue());
        }
    }

    /** 层级、下限、上限缺一个或越界都 400，库里仍是没配。 */
    @Test
    void levelAndBoundsMustBeCompleteAndWithinOneToThree() throws Exception {
        String bar = bar("d");
        for (Integer[] bad : new Integer[][] {{4, 1, 4}, {0, 0, 3}, {3, 1, 2}, {1, 2, 3}, {2, null, 3}, {2, 1, null}, {null, 1, 3}}) {
            assertThat(configure(manager, bar, bad[0], bad[1], bad[2]).getStatus()).as(Arrays.toString(bad)).isEqualTo(400);
        }
        assertThat(ok(read(manager, bar)).hasNonNull("level")).isFalse();
    }

    /** 商户账号、只有查看权限的不能改；只管别的综合体的看不到也改不了。 */
    @Test
    void onlyPlatformStaffWhoManageThisBarCanSeeAndConfigure() throws Exception {
        String bar = bar("e");
        String elsewhere = "mrl_other_" + s;
        project(elsewhere);
        RequestPostProcessor viewer = web.staff("usr_mrl_view_" + s, "staff", project, null, "merchant.profile.view");
        RequestPostProcessor tenant = web.staff("usr_mrl_ten_" + s, "staff", project, bar, "merchant.profile.view", "merchant.profile.manage");
        RequestPostProcessor outsider = web.staff("usr_mrl_out_" + s, "staff", elsewhere, null, "merchant.profile.view", "merchant.profile.manage");
        for (RequestPostProcessor who : List.of(viewer, tenant, outsider)) {
            assertThat(configure(who, bar, 2, 1, 3).getStatus()).isEqualTo(403);
        }
        assertThat(read(outsider, bar).getStatus()).isEqualTo(403);
        assertThat(ok(read(viewer, bar)).hasNonNull("level")).isFalse();
    }

    // ---------- 过程 ----------

    /** 送审 → 逐级批 → 原样重交。甲店（配了层级的）两级，第一级批完重交仍拦；lowerMidway 时送出后先把层级改成上一级。 */
    private void adjustThroughReview(Shop shop, Map<String, Object> body, boolean lowerMidway) throws Exception {
        String review = blocked(shop, body);
        boolean twoLevels = ok(read(manager, shop.bar())).hasNonNull("level");
        assertThat(jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND line_code = 'main' ORDER BY seq",
                String.class, review)).isEqualTo(twoLevels ? List.of(shop.supervisorId(), shop.ownerId()) : List.of(shop.supervisorId()));
        if (lowerMidway) {
            ok(configure(manager, shop.bar(), 1, 1, 3));
        }
        approve(shop.supervisor(), review);
        if (twoLevels) {
            assertThat(blocked(shop, body)).as("第一级批完仍拦，还是原来那张单").isEqualTo(review);
            approve(shop.owner(), review);
        }
        assertThat(ok(send(shop.clerk(), "/api/v1/bar/bills/" + shop.bill() + "/adjustments", body)).path("amount_cent").asLong())
                .isEqualTo(body.get("amount_cent"));
    }

    /** 提交账单调整，断言被拦下，返回待审的复核单号。 */
    private String blocked(Shop shop, Map<String, Object> body) throws Exception {
        MockHttpServletResponse response = send(shop.clerk(), "/api/v1/bar/bills/" + shop.bill() + "/adjustments", body);
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(409);
        assertThat(json.readTree(text).path("detail_code").asText()).isEqualTo("ADMISSION_BLOCKED");
        return jdbc.queryForObject("SELECT review_id FROM supervisor_review_decisions WHERE object_id = ? AND action_type = 'bar.bill_waiver'"
                + " AND review_status = 'pending_review' ORDER BY initiated_at DESC LIMIT 1", String.class, shop.bill());
    }

    private void approve(RequestPostProcessor who, String review) throws Exception {
        ok(send(who, "/api/v1/platform/supervisor-review/" + review + "/approve",
                Map.of("idempotency_key", key("approve"), "decision", "approved", "comment", "已核对账单")));
    }

    private Map<String, Object> adjustment(String type, long cents, String refundBill) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key(type), "adjustment_type", type, "amount_cent", cents,
                "reason", "服务问题减免", "evidence_attachment_ids", List.of("att_mrl_" + s)));
        if (refundBill != null) {
            body.put("refund_lines", List.of(Map.of("source_bill_id", refundBill, "component_type", "goods", "amount_cent", cents)));
        }
        return body;
    }

    // ---------- 造数 ----------

    /** 一家酒吧、一张 100 元未结账单，收银的上级是主管、主管的上级是老板。 */
    private Shop shop(String tag) throws Exception {
        String bar = bar(tag);
        String clerkId = "usr_mrl_clk_" + tag + s;
        String supervisorId = "usr_mrl_sup_" + tag + s;
        String ownerId = "usr_mrl_own_" + tag + s;
        AdmissionReviewFixture accounts = new AdmissionReviewFixture(jdbc);
        RequestPostProcessor clerk = accounts.webApplicant(web, clerkId, supervisorId, project, bar, "bar.table_session.create", "bar.order.create",
                "bar.bill.split_merge", "finance.payment.register", "bar.bill.adjust", "bar.bill.refund");
        RequestPostProcessor owner = web.staff(ownerId, "staff", project, bar, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", supervisorId, ownerId);
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent) VALUES(?,'staff',?,'bar',100000000)",
                "ral_" + clerkId, clerkId);
        String id = bar + "_1";
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,area_square_meter,status,created_at,updated_at)"
                + " VALUES(?,?,?,'散台区','unit',20,'active',now(),now())", id, project, bar);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'散台','loose_table',4,0,0,'CNY','active',now(),now(),?)",
                id, bar, bar, id, id);
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '干红', 'beverage', 10000, 'CNY', 'default', FALSE, 'active', now(), now())", id, bar, bar);
        ok(send(clerk, "/api/v1/bar/table-sessions", Map.of("idempotency_key", key("open"), "bar_id", bar, "table_id", id, "guest_count", 2)));
        String order = ok(send(clerk, "/api/v1/bar/orders", Map.of("idempotency_key", key("order"), "bar_id", bar, "table_id", id,
                "items", List.of(Map.of("product_id", id, "quantity", 1))))).path("id").asText();
        String bill = ok(send(clerk, "/api/v1/bar/orders/" + order + "/bill", Map.of("idempotency_key", key("bill")))).path("id").asText();
        return new Shop(bar, bill, clerk, supervisorId, web.staff(supervisorId, "staff", project, bar), ownerId, owner);
    }

    private String bar(String tag) {
        String id = "mrl_bar_" + tag + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", id, "复核层级酒吧" + seq.incrementAndGet() + s, project, project, project, project);
        return id;
    }

    private void project(String id) {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                id, "复核层级综合体" + seq.incrementAndGet() + s);
    }

    // ---------- 请求 ----------

    private String key(String tag) {
        return "mrl-" + tag + "-" + seq.incrementAndGet() + "-" + s;
    }

    private MockHttpServletResponse read(RequestPostProcessor who, String bar) throws Exception {
        return mockMvc.perform(get(url(bar)).with(who)).andReturn().getResponse();
    }

    private MockHttpServletResponse configure(RequestPostProcessor who, String bar, Integer level, Integer min, Integer max) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("level"));
        body.put("level", level);
        body.put("min_level", min);
        body.put("max_level", max);
        return write(put(url(bar)), who, body);
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return write(post(path), who, body);
    }

    private MockHttpServletResponse write(MockHttpServletRequestBuilder request, RequestPostProcessor who, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse();
    }

    private static String url(String bar) {
        return "/api/v1/platform/merchants/" + bar + "/adjustment-review-level";
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
