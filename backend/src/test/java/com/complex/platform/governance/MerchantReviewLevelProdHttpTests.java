package com.complex.platform.governance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.auth.SessionIssuer;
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

    /** 最高权限登录写进库的账号行不清，后面直接拼最高权限会话的用例会被判成账号归属已变更。 */
    @AfterEach
    void cleanUp() {
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE id IN (?, ?)", project, "mrl_other_" + s);
        jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID);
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

    // ── 第 1137 条（BSM:806「退款仍按金额和风险执行授权与复核，申请人不得审批自己的申请」；BSM:2019）：主管批过的退款按批的办，不再判收银本人额度。
    //    下面各店都是一张 500 元、现金付清的账单，收银本人退款额度 100 元。 ──

    /** 退 200 元：主管看得到金额和理由，批完原样重交就办成；批准只用一次，同一提交编号重发拿第一次的结果。 */
    @Test
    void theApprovedRefundGoesThroughOverTheClerksOwnLimit() throws Exception {
        Shop shop = paidShop("f");
        Map<String, Object> body = adjustment("refund", 20_000L, shop.bill());
        String review = blocked(shop, body);
        assertThat(shownReason(shop, review)).isEqualTo("退款 200.00 元，理由：服务问题减免");
        approve(shop.supervisor(), review);

        JsonNode refund = ok(send(shop.clerk(), adjustments(shop.bill()), body));
        assertThat(refund.path("amount_cent").asLong()).isEqualTo(20_000L);
        assertThat(payable(shop.bill())).as("账单应付").isEqualTo(30_000L);
        assertThat(refundDue(shop.bar())).as("退款应付").isEqualTo(20_000L);

        assertThat(ok(send(shop.clerk(), adjustments(shop.bill()), body)).path("id").asText()).as("同一提交编号").isEqualTo(refund.path("id").asText());
        blocked(shop, resubmitted(body));
        assertThat(payable(shop.bill())).as("换编号再交要重新批").isEqualTo(30_000L);
    }

    /** 批了 200 元却交 300 元：另送一张单，账单不动；原来那 200 元仍能办。 */
    @Test
    void theApprovalDoesNotCoverALargerAmount() throws Exception {
        Shop shop = paidShop("g");
        Map<String, Object> body = adjustment("refund", 20_000L, shop.bill());
        String approved = blocked(shop, body);
        approve(shop.supervisor(), approved);

        String larger = blocked(shop, adjustment("refund", 30_000L, shop.bill()));
        assertThat(larger).isNotEqualTo(approved);
        assertThat(shownReason(shop, larger)).isEqualTo("退款 300.00 元，理由：服务问题减免");
        assertThat(payable(shop.bill())).isEqualTo(50_000L);
        ok(send(shop.clerk(), adjustments(shop.bill()), body));
        assertThat(payable(shop.bill())).isEqualTo(30_000L);
    }

    /** 批的是甲单，不能拿去退乙单；别的收银不能用这张批准；收银不能批自己的单；别家店的收银碰不到这张账单。 */
    @Test
    void theApprovalIsBoundToTheBillAndTheClerkWhoAsked() throws Exception {
        Shop shop = paidShop("h");
        Map<String, Object> body = adjustment("refund", 20_000L, shop.bill());
        String review = blocked(shop, body);
        assertThat(send(shop.clerk(), "/api/v1/platform/supervisor-review/" + review + "/approve",
                Map.of("idempotency_key", key("approve"), "decision", "approved", "comment", "自己批")).getStatus()).as("自己批自己").isEqualTo(403);
        approve(shop.supervisor(), review);

        String other = paidBill(shop, 5);
        rejected(send(shop.clerk(), adjustments(other), adjustment("refund", 20_000L, other)), 409, "ADMISSION_BLOCKED");
        assertThat(payable(other)).as("乙单").isEqualTo(50_000L);
        RequestPostProcessor colleague = web.staff("usr_mrl_col_" + s, "staff", project, shop.bar(), "bar.bill.adjust", "bar.bill.refund");
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", "usr_mrl_col_" + s, shop.supervisorId());
        rejected(send(colleague, adjustments(shop.bill()), body), 409, "ADMISSION_BLOCKED");
        rejected(send(paidShop("i").clerk(), adjustments(shop.bill()), body), 403, "CROSS_MERCHANT_FORBIDDEN");
        assertThat(payable(shop.bill())).as("甲单").isEqualTo(50_000L);
    }

    /** 这家店配了两级：第一级批完仍拦，第二级批完才办成，同样不看收银本人额度。 */
    @Test
    void bothLevelsMustApproveBeforeTheRefundGoesThrough() throws Exception {
        Shop shop = paidShop("j");
        ok(configure(manager, shop.bar(), 2, 1, 3));
        adjustThroughReview(shop, adjustment("refund", 20_000L, shop.bill()), false);
        assertThat(payable(shop.bill())).isEqualTo(30_000L);
    }

    /** 规矩 3「他不需要任何人批准，可以直接操作」：最高权限没配退款额度，退 200 元一次办成，不建复核单，退款应付挂在这家店。 */
    @Test
    void theMasterRefundsWithoutReviewOrLimit() throws Exception {
        Shop shop = paidShop("k");
        assertThat(ok(send(web.master(), adjustments(shop.bill()), adjustment("refund", 20_000L, shop.bill()))).path("amount_cent").asLong())
                .isEqualTo(20_000L);
        assertThat(payable(shop.bill())).isEqualTo(30_000L);
        assertThat(refundDue(shop.bar())).isEqualTo(20_000L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id = ?", Integer.class, shop.bill())).isZero();
    }

    /** 免单、服务费、挂账送审同样写明；反结账没有这种说明，照旧为空。 */
    @Test
    void theReviewerSeesWhatOtherBillAdjustmentsAskFor() throws Exception {
        Shop shop = shop("l");
        assertThat(shownReason(shop, blocked(shop, adjustment("waiver", 1_000L, null)))).isEqualTo("免单 10.00 元，理由：服务问题减免");
        assertThat(shownReason(shop, blocked(shop, adjustment("service_fee", 1_050L, null)))).isEqualTo("服务费 10.50 元，理由：服务问题减免");
        assertThat(shownReason(shop, blocked(shop, adjustment("on_account", 0L, null)))).isEqualTo("挂账，理由：服务问题减免");
        pay(shop, shop.bill(), 10_000L);
        rejected(send(shop.clerk(), "/api/v1/bar/bills/" + shop.bill() + "/reopen", Map.of("idempotency_key", key("reopen"), "reason", "多记一瓶")),
                409, "ADMISSION_BLOCKED");
        assertThat(jdbc.queryForList("SELECT reason FROM supervisor_review_decisions WHERE object_id = ? AND action_type = 'bar.bill_reopen'",
                String.class, shop.bill())).containsExactly((String) null);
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

    /** 换个提交编号再交同样的内容。 */
    private Map<String, Object> resubmitted(Map<String, Object> body) {
        Map<String, Object> again = new LinkedHashMap<>(body);
        again.put("idempotency_key", key("again"));
        return again;
    }

    /** 主管在审批链页读到的原因，与老板待复核清单里的是同一句。 */
    private String shownReason(Shop shop, String review) throws Exception {
        String shown = ok(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(shop.supervisor())).andReturn().getResponse())
                .path("reason").asText(null);
        for (JsonNode row : ok(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").param("page_size", "200").with(shop.owner()))
                .andReturn().getResponse()).path("items")) {
            if (review.equals(row.path("decision").path("review_id").asText())) {
                assertThat(row.path("decision").path("reason").asText(null)).as("待复核清单").isEqualTo(shown);
                return shown;
            }
        }
        throw new AssertionError("待复核清单里没有这张单");
    }

    // ---------- 造数 ----------

    /** 一张 500 元、现金付清的账单；收银本人退款额度 100 元。 */
    private Shop paidShop(String tag) throws Exception {
        Shop shop = shop(tag);
        jdbc.update("UPDATE refund_authority_limits SET limit_amount_cent = 10000 WHERE id = ?", "ral_usr_mrl_clk_" + tag + s);
        return new Shop(shop.bar(), paidBill(shop, 5), shop.clerk(), shop.supervisorId(), shop.supervisor(), shop.ownerId(), shop.owner());
    }

    private String paidBill(Shop shop, int bottles) throws Exception {
        String bill = bill(shop.bar(), shop.clerk(), bottles);
        pay(shop, bill, bottles * 10_000L);
        return bill;
    }

    private void pay(Shop shop, String bill, long cents) throws Exception {
        String payment = key("pay");
        ok(send(shop.clerk(), "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", payment, "payment_id", payment,
                "settlement_amount_cent", cents, "payment_channel", "cash")));
    }

    /** 在这家店唯一的台位上点几瓶（每瓶 100 元）并生成账单。 */
    private String bill(String bar, RequestPostProcessor clerk, int bottles) throws Exception {
        String id = bar + "_1";
        String order = ok(send(clerk, "/api/v1/bar/orders", Map.of("idempotency_key", key("order"), "bar_id", bar, "table_id", id,
                "items", List.of(Map.of("product_id", id, "quantity", bottles))))).path("id").asText();
        return ok(send(clerk, "/api/v1/bar/orders/" + order + "/bill", Map.of("idempotency_key", key("bill")))).path("id").asText();
    }

    private long payable(String bill) {
        return jdbc.queryForObject("SELECT payable_amount_cent FROM bar_bills WHERE id = ?", Long.class, bill);
    }

    private long refundDue(String bar) {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM ar_ap_items WHERE merchant_id = ? AND direction = 'payable'"
                + " AND source_type = 'refund'", Long.class, bar);
    }

    /** 一家酒吧、一张 100 元未结账单，收银的上级是主管、主管的上级是老板。 */
    private Shop shop(String tag) throws Exception {
        String bar = bar(tag);
        String clerkId = "usr_mrl_clk_" + tag + s;
        String supervisorId = "usr_mrl_sup_" + tag + s;
        String ownerId = "usr_mrl_own_" + tag + s;
        AdmissionReviewFixture accounts = new AdmissionReviewFixture(jdbc);
        RequestPostProcessor clerk = accounts.webApplicant(web, clerkId, supervisorId, project, bar, "bar.table_session.create", "bar.order.create",
                "bar.bill.split_merge", "finance.payment.register", "bar.bill.adjust", "bar.bill.refund", "bar.bill.reopen");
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
        return new Shop(bar, bill(bar, clerk, 1), clerk, supervisorId, web.staff(supervisorId, "staff", project, bar), ownerId, owner);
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

    private static String adjustments(String bill) {
        return "/api/v1/bar/bills/" + bill + "/adjustments";
    }

    private void rejected(MockHttpServletResponse response, int status, String detailCode) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("detail_code").asText()).as(text).isEqualTo(detailCode);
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
