package com.complex.platform.ticketing;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.gateway.PaymentGatewayRouter;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * ROOT-03-R27（BSM 第 733 行「符合后台规则时系统自动判断可用，不符合规则时不能使用」；第 756 行与 ENUM 第 58 行「再计算会员、新人、学生、团体和渠道等
 * 全部符合条件的价格；多种资格价不叠加，选择最终价格最低的一项。订单保存基础价、动态价、全部命中资格价、最终选中价和规则版本」；第 781 行新人判定；
 * 第 821 行各等级均有「票务会员价购买资格」）：客人自助购票由系统判资格取最低，不得自选价格规则；多人票价按票面人数乘张数判满几人（第 1138 条），渠道价不对客人自助开放。
 * 票价 5000 分；会员价 8 折、新人价 7 折、学生价 5 折、多人票价 4 折、渠道 3 折。客人端请求按真实形状（蛇形键）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class CustomerTicketPricingEligibilityJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.fasterxml.jackson.databind.ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private JdbcTicketingRepository repository;
    @MockitoBean private PaymentGatewayRouter gateway;

    private CustomerTicketPaymentFixture f;

    @BeforeEach
    void seed() {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
    }

    @Test
    void clientSuppliedPriceRuleRejected() throws Exception {
        String student = rule("student", 50);
        f.createOrder(1, Map.of("price_rule_id", student)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_orders WHERE ticket_type_id = ?", Integer.class, f.ticketTypeId))
                .isZero();
    }

    @Test
    void memberPriceAutoSelectedWhenLowest() throws Exception {
        String member = rule("member", 80);
        String orderId = f.createOrderId(1);
        assertThat(order(orderId)).containsEntry("amount_cent", 4000L).containsEntry("price_rule_id", member);
    }

    @Test
    void channelRuleNeverAppliesToCustomer() throws Exception {
        String member = rule("member", 80);
        rule("channel", 30);
        rule("student", 50);
        String orderId = f.createOrderId(2);
        assertThat(order(orderId)).containsEntry("amount_cent", 8000L).containsEntry("price_rule_id", member);
    }

    /**
     * 第 1138 条 1138-R1（BSM:733「符合后台规则时系统自动判断可用」、BSM:778「多人票双人票、团队票；记录可用人数」）：满 4 人 8 折——单人票 4 张命中、3 张不命中，
     * 双人票 2 张（共 4 人）命中、1 张不命中；同时有会员价 7 折时取最低、两条都进命中明细。修前多人票价从不参与：4 张收 20000 分，金额断言即红。
     */
    @Test
    void groupPriceAppliesWhenEnoughPeople() throws Exception {
        String group = groupRule(80, 4);
        assertThat(order(f.createOrderId(4))).containsEntry("amount_cent", 16000L).containsEntry("price_rule_id", group);
        assertThat(order(f.createOrderId(3))).containsEntry("amount_cent", 15000L).containsEntry("price_rule_id", null);

        jdbc.update("UPDATE ticket_type_entitlements SET num_people = 2 WHERE ticket_type_id = ?", f.ticketTypeId);
        assertThat(order(f.createOrderId(2))).containsEntry("amount_cent", 8000L).containsEntry("price_rule_id", group);
        assertThat(order(f.createOrderId(1))).containsEntry("amount_cent", 5000L).containsEntry("price_rule_id", null);

        String member = rule("member", 70);
        String both = f.createOrderId(2);
        assertThat(order(both)).containsEntry("amount_cent", 7000L).containsEntry("price_rule_id", member);
        assertThat(repository.findTicketOrderPriceHits(both)).extracting(h -> h.get("rule_id")).containsExactlyInAnyOrder(group, member);
    }

    /** 1138-R1：双人票满 2 人，买 1 张就命中，票种列表「我的价格」写明多人票。修前显示公开价、没有说明：断言即红。 */
    @Test
    void doubleTicketShowsGroupPriceAsMyPrice() throws Exception {
        groupRule(80, 2);
        jdbc.update("UPDATE ticket_type_entitlements SET num_people = 2 WHERE ticket_type_id = ?", f.ticketTypeId);
        assertMyPrice(4000, "多人票");
    }

    /**
     * 1138-R6（操作员 2026-12-25「买票时写明」；BSM:858「购票时在购票规则中写明」）：要几张票凑人数的多人票价在售时，门票守则的可使用范围写明同场次限制；没有
     * 多人票价、多人票价已存档、双人票自己就够满 2 人的都不写。写明满几人，满 4 人、满 10 人两档都在售时写 4。修前从不写，第二处断言即红。
     */
    @Test
    void usageScopeTellsTheSameSessionRuleOnlyWhenTicketsAreCombined() throws Exception {
        assertUsageScope("综合体通票");
        String group = groupRule(80, 4);
        groupRule(60, 10);
        assertUsageScope("综合体通票；几张票凑满 4 人按多人票价买的，必须同一场次用完：第一张刷进场后，另外几张只能当场用，场次结束没来的作废、不退");
        jdbc.update("UPDATE ticket_price_rules SET archived_at = now() WHERE ticket_type_id = ?", f.ticketTypeId);
        assertUsageScope("综合体通票");
        jdbc.update("UPDATE ticket_price_rules SET archived_at = NULL, eligibility_rule = jsonb_set(eligibility_rule, '{min_people}', '2') WHERE id = ?", group);
        jdbc.update("UPDATE ticket_type_entitlements SET num_people = 2 WHERE ticket_type_id = ?", f.ticketTypeId);
        assertUsageScope("综合体通票");
    }

    private void assertUsageScope(String expected) throws Exception {
        String body = mockMvc.perform(get("/api/v1/customer/ticket-products").header("X-Terminal-Type", "miniapp")
                        .header("X-Customer-Token", f.token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<String> scopes = JsonPath.read(body, "$.data.items[?(@.ticket_type_id == '" + f.ticketTypeId + "')].usage_scope");
        assertThat(scopes).containsExactly(expected);
    }

    /** 第 1138 条 1138-R3（PGM:744「后端接口必须独立校验」）：后台指定新人票价，带没买过票的客人放行，不带客人 409。修前不带客人也 200：状态断言即红。 */
    @Test
    void adminOrderNamingNewCustomerPriceChecksTheCustomer() throws Exception {
        String fresh = rule("new_customer", 70);
        RequestPostProcessor seller = new StaffRequestFixture(jdbc).staff("usr_b211_seller_" + f.suffix, "platform_admin", f.projectId, null,
                "ticket.order.create");
        adminOrder(seller, fresh, Map.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("TICKET_PRICE_RULE_NOT_ELIGIBLE"));
        adminOrder(seller, fresh, Map.of("customer_id", f.customerId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.amount_cent").value(3500));
        jdbc.update("UPDATE ticket_orders SET pay_status = 'paid', paid_at = now() WHERE customer_id = ?", f.customerId);
        adminOrder(seller, fresh, Map.of("customer_id", f.customerId)).andExpect(status().isConflict());
    }

    @Test
    void newCustomerPriceOnlyBeforeAnyPaidTicketOrder() throws Exception {
        rule("member", 80);
        String fresh = rule("new_customer", 70);
        String first = f.createOrderId(1);
        assertThat(order(first)).containsEntry("amount_cent", 3500L).containsEntry("price_rule_id", fresh);
        jdbc.update("UPDATE ticket_orders SET pay_status = 'paid', paid_at = now() WHERE id = ?", first);
        String second = f.createOrderId(1);
        assertThat(order(second)).containsEntry("amount_cent", 4000L);
    }

    @Test
    void pendingNewCustomerOrderCountsAsBoughtUntilCancelled() throws Exception {
        rule("member", 80);
        String fresh = rule("new_customer", 70);
        String first = f.createOrderId(1);
        assertThat(order(first)).containsEntry("price_rule_id", fresh);
        // BSM 第 781 行「同一手机号没买过才算新人」：已按新人价下了一笔待付单，第二笔不能再按新人价成交。
        String second = f.createOrderId(1);
        assertThat(order(second)).containsEntry("amount_cent", 4000L);
        // 第一笔取消了（没买成），仍是新人。
        jdbc.update("UPDATE ticket_orders SET status = 'cancelled' WHERE id IN (?, ?)", first, second);
        assertThat(order(f.createOrderId(1))).containsEntry("price_rule_id", fresh);
    }

    @Test
    void reRegisteredWithinOneYearNotNewCustomer() throws Exception {
        rule("member", 80);
        rule("new_customer", 70);
        deregisteredDaysBeforeRegistration(100);
        assertThat(order(f.createOrderId(1))).containsEntry("amount_cent", 4000L);
    }

    @Test
    void reRegisteredAfterOneYearIsNewCustomerAgain() throws Exception {
        rule("member", 80);
        String fresh = rule("new_customer", 70);
        deregisteredDaysBeforeRegistration(400);
        assertThat(order(f.createOrderId(1))).containsEntry("amount_cent", 3500L).containsEntry("price_rule_id", fresh);
    }

    @Test
    void orderStoresAllHitPrices() throws Exception {
        String member = rule("member", 80);
        String fresh = rule("new_customer", 70);
        rule("group", 40);
        f.createOrderId(1);
        String body = f.listOrders().andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Map<String, Object>> hits = JsonPath.read(body, "$.data.items[0].price_hits");
        assertThat(hits).extracting(h -> h.get("rule_id")).containsExactlyInAnyOrder(member, fresh);
        assertThat(hits).extracting(h -> h.get("unit_price_cent")).containsExactlyInAnyOrder(4000, 3500);
        assertThat(hits).allSatisfy(h -> assertThat(h.get("rule_updated_at")).isNotNull());
    }

    @Test
    void ticketProductsShowMyPriceWhenLoggedIn() throws Exception {
        rule("member", 80);
        rule("new_customer", 70);
        assertMyPrice(3500, "新人价");
    }

    private void assertMyPrice(int priceCent, String priceBasis) throws Exception {
        String body = mockMvc.perform(get("/api/v1/customer/ticket-products").header("X-Terminal-Type", "miniapp")
                        .header("X-Customer-Token", f.token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Integer> prices = JsonPath.read(body, "$.data.items[?(@.ticket_type_id == '" + f.ticketTypeId + "')].my_price_cent");
        List<String> basis = JsonPath.read(body, "$.data.items[?(@.ticket_type_id == '" + f.ticketTypeId + "')].my_price_basis");
        assertThat(prices).containsExactly(priceCent);
        assertThat(basis).containsExactly(priceBasis);
    }

    @Test
    void adminCreatesMemberPriceRuleThroughEntry() throws Exception {
        // 170-R2（契约 TicketPriceRuleRequest.variant_type 补 member）：后台按 TicketingPoliciesPage.createRule 的蛇形键建会员价规则。
        // 第十八批 BP 段 354-R2：有价游乐通票归游乐公司，不挂商户的普通员工不能办理；操作人改为平台管理员。
        RequestPostProcessor manager = new StaffRequestFixture(jdbc).staff("usr_b14_rule_" + f.suffix, "platform_admin", f.projectId, null,
                "ticket.price_variant.manage");
        String id = CustomerTicketPaymentFixture.read(mockMvc.perform(post("/api/v1/ticketing/price-rules").with(manager)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "idempotency_key", "b14-rule-member-" + f.suffix, "ticket_type_id", f.ticketTypeId,
                                "variant_type", "member", "price_mode", "derive_from_calendar_price", "discount_rate", 80))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.variant_type").value("member"))
                .andExpect(jsonPath("$.data.status").value("draft")), "$.data.id");
        // 第十八批 BP 段 300-R1（第十八批裁决 74「改动先存草稿版，审批期间按旧版照卖，批准后自动换新版」）：已上架游乐通票新建会员价只进票种规则草稿版。
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_price_rules WHERE id = ?", Integer.class, id)).isZero();
    }

    private ResultActions adminOrder(RequestPostProcessor seller, String priceRule, Map<String, Object> extra) throws Exception {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("idempotency_key", "b211-order-" + java.util.UUID.randomUUID(),
                "ticket_type_id", f.ticketTypeId, "quantity", 1, "sales_channel", "admin", "price_rule_id", priceRule));
        body.putAll(extra);
        return mockMvc.perform(post("/api/v1/ticketing/orders").with(seller).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private String groupRule(int discount, int minPeople) {
        return rule("group", discount, Map.of("min_people", minPeople, "min_people_lower", 2, "min_people_upper", 20));
    }

    private String rule(String variant, int discount) {
        return rule(variant, discount, Map.of());
    }

    private String rule(String variant, int discount, Map<String, Object> eligibility) {
        String id = "price_rule_b14_" + variant + eligibility.getOrDefault("min_people", "") + "_" + f.suffix;
        Instant now = Instant.now();
        repository.savePriceRule(new TicketPriceRuleRecord(id, f.ticketTypeId, variant, "derive_from_calendar_price",
                null, null, null, BigDecimal.valueOf(discount), null, "CNY", "active", eligibility, now, now));
        return id;
    }

    private void deregisteredDaysBeforeRegistration(int days) {
        jdbc.update("""
                INSERT INTO customer_deregistration_marks (id, phone_hash, registered_at, deregistered_at, purge_after)
                SELECT ?, phone_hash, created_at - INTERVAL '800 days', created_at - make_interval(days => ?), now() + INTERVAL '30 days'
                  FROM customers WHERE id = ?
                """, "cdm_b14_" + f.suffix, days, f.customerId);
    }

    private Map<String, Object> order(String orderId) {
        return jdbc.queryForMap("SELECT amount_cent, price_rule_id FROM ticket_orders WHERE id = ?", orderId);
    }
}
