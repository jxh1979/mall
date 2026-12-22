package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 884 条 884-R2～R4（BSM:746「票务积分在付款成功时，按该时点已提前公布且已审批生效的票种或票务产品固定积分数值计算……记录付款人、付款时点、适用规则版本和本次积分
 * 数值，并进入待确认」「票务成长值归实际使用的会员」「尚在待确认的取消确认……也不改扣其他人的积分」；BSM:804「仅退还涉事客人对应的人均分摊额，同票其他客人照常使用」；
 * 规矩 83「积分是按付款人的」）：付款出票即把全部人份、次份的积分一次记给付款会员，核销只给实际使用的会员记成长值，冲正与退款各冲各的人；付款时还没注册的客人
 * 注册归集时按原付款时点补记。
 *
 * <p>prod 档：售票员、验票员、退票审批人走真实网页登录（WebLoginFixture），下单 → 登记现金收款 → 确认收款 → 出票、客人出码与转赠、核销、退票（发起 → 换人批准 → 确认拨付）、
 * 安全例外（登记 → 最高权限批准 → 确认拨付）、第三方回流、注册都是真实 HTTP、蛇形键。规则夹具按 2014 年固定日期直插，出票前把付款时点挪到 2014-05-10 12:00；
 * 短信验证码核验、会员条款正文与付款确认审批不属本段，前两者用替身、后者用夹具。夹具随测试事务回滚。</p>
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
class TicketPayerPointsProdHttpTests {

    private static final String ORDERS = "/api/v1/ticketing/orders";
    private static final String REFUNDS = "/api/v1/ticketing/refunds";
    /** 付款时点（北京 2014-05-10 12:00）；积分规则 100 分版 05-01 起、200 分版 05-20 起。 */
    private static final Instant PAID = Instant.parse("2014-05-10T04:00:00Z");
    private static final Instant RULE_OLD = Instant.parse("2014-05-01T00:00:00Z");
    private static final Instant RULE_NEW = Instant.parse("2014-05-20T00:00:00Z");
    private static final int WAIT_HOURS = 24;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private TicketRewardService rewards;
    @MockitoBean private CustomerOtpVerifier otp;
    @MockitoSpyBean private CustomerTerms terms;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "tpp_prj_" + s;
    private final String entity = "tpp_be_" + s;
    private final String payer = "tpp_payer_" + s;
    private final String user = "tpp_user_" + s;
    private final String device = "tpp_dev_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor seller;
    private RequestPostProcessor approver;
    private RequestPostProcessor gate;
    private String nationalRule;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '付款积分综合体', 'active', now(), now())",
                project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, '付款积分售票公司', 'project_company', 'active', now(), now())", entity);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', now(), now())", device, device, device);
        nationalRule = rule("national", null, null, new TicketRewardConfig.Values(null, null, null, WAIT_HOURS, 1, 720, BigDecimal.ONE,
                new BigDecimal("0.001"), new BigDecimal("100"), entity, null, null, null, List.of()), RULE_OLD);
        member(payer, phone(1));
        member(user, phone(2));
        web = new WebLoginFixture(mockMvc, jdbc);
        seller = web.staff("usr_tpp_s_" + s, "staff", project, null, "ticket.order.create", "ticket.order.read", "finance.payment_intent.create",
                "finance.payment.register", "ticket.ticket.issue", "ticket.refund.request");
        approver = web.staff("usr_tpp_a_" + s, "staff", project, null, "ticket.refund.approve");
        gate = web.staff("usr_tpp_g_" + s, "platform_admin", project, null, "verification.execute", "ticket.credential.view", "ticket.verify.reverse");
    }

    /**
     * R2①：两人份、每人两次的票，会员甲付款出票——还没有任何核销，甲名下就有两行待确认积分，每行＝固定值 100×2 次、付款时点、那时的规则、满 24 小时可用；
     * 客人端「我的门票奖励」看得到类别、付款时点与次份数。改前付款不记积分：行数断言红。
     */
    @Test
    void payerGetsEveryShareAsPendingPointsAtPayment() throws Exception {
        String type = ticketType("ticket", 2, 2);
        String rule = pointsRules(type);

        String order = sell(type, 1, Map.of("customer_id", payer));

        assertThat(rows(order)).as("付款即按人份记积分，每行含两次").containsExactly(
                "points|" + payer + "|1|200|0|pending", "points|" + payer + "|2|200|0|pending");
        assertThat(jdbc.queryForList("SELECT concat_ws('|', to_jsonb(r) ->> 'use_count', points_rule_id, wait_rule_id, verification_id IS NULL,"
                + " growth_rule_id IS NULL, available_at = CAST(? AS timestamptz)) FROM ticket_use_rewards r WHERE order_id = ?", String.class,
                Timestamp.from(PAID.plusSeconds(WAIT_HOURS * 3600L)), order))
                .containsOnly("2|" + rule + "|" + nationalRule + "|t|t|t");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_verifications v JOIN issued_entitlements e ON e.id = v.entitlement_id WHERE e.order_id = ?",
                Integer.class, order)).isZero();
        assertThat(jdbc.queryForList("SELECT points_delta || '|' || status FROM customer_points_ledger WHERE customer_id = ?", String.class, payer))
                .containsExactly("200|pending", "200|pending");
        JsonNode mine = data(mockMvc.perform(asCustomer(get("/api/v1/customer/ticket-rewards"), payer)).andReturn()).path("rewards");
        assertThat(mine).hasSize(2);
        assertThat(mine.get(0).path("kind").asText()).isEqualTo("points");
        assertThat(mine.get(0).path("use_count").asInt()).isEqualTo(2);
        assertThat(Instant.parse(mine.get(0).path("paid_at").asText())).isEqualTo(PAID);
        assertThat(mine.get(0).path("verified_at").isNull()).isTrue();
    }

    /**
     * R2②：美团客人 2014-05-10 付款、现在才回流（购票手机号是会员甲），积分规则 05-20 换了新版——按客人付款那一刻的旧版记 100 分，付款时点也是那一刻。
     * 改前没有积分行：断言红。
     */
    @Test
    void thirdPartyOrderTakesRuleAtCustomerPaidTime() throws Exception {
        String type = ticketType("ticket", 1, 1);
        String rule = pointsRules(type);
        jdbc.update("UPDATE terminal_capability_switches SET enabled = TRUE WHERE capability_code = 'integration.ticket_channel.sync'");
        RequestPostProcessor integrator = web.staff("usr_tpp_i_" + s, "platform_admin", project, null, "integration.channel_store_map.manage",
                "integration.order_sync.manage", "ticket.order.create", "finance.payment_intent.create", "finance.payment.register", "ticket.ticket.issue");
        String bar = "tpp_bar_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "付款积分酒吧" + s, project);
        jdbc.update("UPDATE entitlement_templates SET merchant_id = ? WHERE id IN (SELECT entitlement_template_id FROM ticket_type_entitlements"
                + " WHERE ticket_type_id = ?)", bar, type);
        String provider = "tpp-mt-" + s;
        String product = "tpp-prd-" + s;
        data(postJson(integrator, "/api/v1/integration/channel-store-maps", Map.of("idempotency_key", "tpp-store-" + s, "provider_code", provider,
                "channel", "meituan", "external_store_id", "tpp-store-" + s, "merchant_id", bar)));
        data(postJson(integrator, "/api/v1/integration/channel-ticket-type-maps", Map.of("idempotency_key", "tpp-map-" + s, "provider_code", provider,
                "channel", "meituan", "external_product_id", product, "ticket_type_id", type)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "tpp-sync-" + s);
        body.put("provider_code", provider);
        body.put("business_type", "ticket");
        body.put("sync_type", "order");
        body.put("external_business_id", "tpp-order-" + s);
        body.put("status", "received");
        body.put("amount_cent", 10000);
        body.put("currency", "CNY");
        body.put("channel", "meituan");
        body.put("external_channel_order_id", "tpp-ord-" + s);
        body.put("provider_payload", Map.of("external_store_id", "tpp-store-" + s, "external_product_id", product, "quantity", 1,
                "buyer_phone", phone(1), "paid_at", "2014-05-10T12:00:00+08:00"));
        JsonNode sync = data(postJson(integrator, "/api/v1/integration/order-syncs", body));
        assertThat(sync.path("status").asText()).as(sync.toString()).isEqualTo("synced");
        String order = sync.path("provider_payload").path("local_ticket_order_id").asText();

        assertThat(rows(order)).containsExactly("points|" + payer + "|1|100|0|pending");
        assertThat(pointsRow(order)).as("取客人付款时刻那一版规则").isEqualTo(rule + "|" + PAID);
    }

    /** R2③：票面只有餐饮券，没有入场类权益也没有游乐：照常付款出票，记 1 份积分，订单不被取消。改前没有积分行：断言红。 */
    @Test
    void ticketWithOnlyMealVoucherCountsOneShare() throws Exception {
        String type = ticketType("dining_voucher", 1, 3);
        pointsRules(type);

        String order = sell(type, 1, Map.of("customer_id", payer));

        assertThat(rows(order)).containsExactly("points|" + payer + "|1|100|0|pending");
        assertThat(jdbc.queryForObject("SELECT pay_status || '|' || issue_status || '|' || status FROM ticket_orders WHERE id = ?", String.class, order))
                .isEqualTo("paid|issued|created");
    }

    /**
     * R3①：甲付款买两人票，2 号人份转给会员乙，乙进场核销：乙只有成长值、没有积分，甲的两行积分不变。改前核销把积分记在乙名下：断言红。
     */
    @Test
    void transferredShareGivesUserGrowthAndLeavesPointsWithPayer() throws Exception {
        String type = ticketType("ticket", 2, 1);
        pointsRules(type);
        String order = sell(type, 1, Map.of("customer_id", payer));
        String ticket = tickets(order).getFirst();

        transfer(ticket, 2);
        admit(ticket, 2, user);

        assertThat(rows(order)).containsExactly("growth|" + user + "|2|0|7|confirmed",
                "points|" + payer + "|1|100|0|pending", "points|" + payer + "|2|100|0|pending");
        assertThat(growth(user)).isEqualTo(7);
        assertThat(growth(payer)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_points_ledger WHERE customer_id = ?", Integer.class, user)).isZero();
    }

    /**
     * R3②（BSM:804）：甲买的两人通票，2 号人份转给乙、甲乙都进过场；乙那一人份获安全例外退款——甲 2 号人份的积分冲回、乙的成长值冲回，甲的成长值与 1 号人份积分不动。
     * 改前甲 2 号人份没有积分行可冲：断言红。
     */
    @Test
    void safetyExceptionReversesPayerPointsAndUserGrowthOfThatShareOnly() throws Exception {
        String type = ticketType("ticket", 2, 1);
        pointsRules(type);
        String order = sell(type, 1, Map.of("customer_id", payer));
        String ticket = tickets(order).getFirst();
        transfer(ticket, 2);
        admit(ticket, 1, payer);
        admit(ticket, 2, user);

        JsonNode event = data(postJson(seller, "/api/v1/ticketing/safety-events", Map.of("idempotency_key", "tpp-safe-" + s, "ticket_instance_id", ticket,
                "slot_index", 2, "reason", "客人情绪不稳定", "situation", "入场后身体不适离场", "responsible_entity_id", entity)));
        String refund = data(postJson(web.master(), "/api/v1/ticketing/safety-events/" + event.path("id").asText() + "/approve",
                Map.of("idempotency_key", "tpp-safe-ok-" + s, "reason", "核实后批准"))).path("refund_id").asText();
        payout(refund);

        assertThat(rows(order)).containsExactly("growth|" + payer + "|1|0|7|confirmed", "growth|" + user + "|2|0|7|reversed",
                "points|" + payer + "|1|100|0|pending", "points|" + payer + "|2|100|0|cancelled");
        assertThat(growth(user)).isZero();
        assertThat(growth(payer)).isEqualTo(7);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_points_ledger WHERE customer_id = ?", Integer.class, user)).isZero();
    }

    /**
     * R3③：甲一单买两张票，退没用的第二张：退款在审时满了等待期，第一张转可用、第二张不转；退款成功后只冲第二张。改前没有积分行：断言红。
     */
    @Test
    void refundOfOneTicketNeitherReleasesNorTouchesTheOther() throws Exception {
        String type = ticketType("ticket", 1, 1);
        pointsRules(type);
        String order = sell(type, 2, Map.of("customer_id", payer));
        List<String> tickets = tickets(order);
        assertThat(rows(order)).containsExactly("points|" + payer + "|1|100|0|pending", "points|" + payer + "|1|100|0|pending");

        JsonNode refund = requestRefund(tickets.get(1));
        Instant due = PAID.plusSeconds(WAIT_HOURS * 3600L);
        for (String ticket : tickets) {
            rewards.release(rewardOf(ticket), due);
        }
        assertThat(rewardStatus(tickets.get(0))).as("没退的那张照常转可用").isEqualTo("confirmed");
        assertThat(rewardStatus(tickets.get(1))).as("退款在审的不转").isEqualTo("pending");
        assertThat(customers.findPointsByCustomerId(payer).orElseThrow().balance()).isEqualTo(100);

        data(postJson(approver, REFUNDS + "/" + refund.path("id").asText() + "/approve",
                Map.of("idempotency_key", "tpp-rfok-" + s, "reason", "票种允许退款，核对后批准")));
        payout(refund.path("id").asText());
        assertThat(rewardStatus(tickets.get(0))).isEqualTo("confirmed");
        assertThat(rewardStatus(tickets.get(1))).isEqualTo("cancelled");
        assertThat(customers.findPointsByCustomerId(payer).orElseThrow().balance()).isEqualTo(100);
    }

    /**
     * R4①（BSM:986 一体机买票的客人在官方 App 或小程序查看门票）：没注册的手机号在一体机买票付款出票，先没有积分行；该手机号注册后按原付款时点、那一版规则补一行。
     * 改前注册只归集订单：断言红。
     */
    @Test
    void unregisteredKioskBuyerGetsPointsWhenRegistering() throws Exception {
        String type = ticketType("ticket", 1, 1);
        String rule = pointsRules(type);
        String order = kioskOrder(type, phone(3));
        assertThat(rows(order)).as("付款时还没有会员").isEmpty();

        String member = register(phone(3));

        assertThat(rows(order)).containsExactly("points|" + member + "|1|100|0|pending");
        assertThat(pointsRow(order)).as("付款时点与规则都取原付款那一刻").isEqualTo(rule + "|" + PAID);
        assertThat(jdbc.queryForObject("SELECT level_period_start FROM customer_points_accounts WHERE customer_id = ?", Timestamp.class, member).toInstant())
                .as("积分账户按注册补记那一刻开，等级周期不倒签到付款那天").isAfter(PAID.plusSeconds(86400));
    }

    /** R4②（守护）：同上但注册前已整张退款成功：注册后没有积分行。 */
    @Test
    void fullyRefundedOrderGetsNoPointsWhenRegistering() throws Exception {
        String type = ticketType("ticket", 1, 1);
        pointsRules(type);
        String order = kioskOrder(type, phone(3));
        String refund = requestRefund(tickets(order).getFirst()).path("id").asText();
        data(postJson(approver, REFUNDS + "/" + refund + "/approve", Map.of("idempotency_key", "tpp-rfok-" + s, "reason", "票种允许退款，核对后批准")));
        payout(refund);

        register(phone(3));

        assertThat(rows(order)).isEmpty();
    }

    /** R4③：注册前已核销过一次的票，注册后积分照补，成长值不补（当时没有实际使用会员）。改前没有积分行：断言红。 */
    @Test
    void ticketUsedBeforeRegisteringStillGetsPointsButNoGrowth() throws Exception {
        String type = ticketType("ticket", 1, 1);
        pointsRules(type);
        String order = kioskOrder(type, phone(3));
        String entitlement = jdbc.queryForObject("SELECT id FROM issued_entitlements WHERE order_id = ?", String.class, order);
        verify(data(mockMvc.perform(get("/api/v1/ticketing/tickets/" + entitlement + "/credential").with(gate)).andReturn())
                .path("credential_token").asText());

        String member = register(phone(3));

        assertThat(rows(order)).containsExactly("points|" + member + "|1|100|0|pending");
        assertThat(growth(member)).isZero();
    }

    // ───────── 夹具 ─────────

    /** 不挂单一酒吧、已发布、允许退款的票，每张 100.00 元，只含一项权益（people 人、每人 times 次），有已批准的销售合同。 */
    private String ticketType(String entitlementType, int people, int times) {
        String type = "tpp_tt_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,
                    stock_required, status, validity_days, refundable, created_at, updated_at)
                VALUES (?, ?, 'flat', 10000, 10000, 10000, FALSE, 'published', 7, TRUE, now(), now())""", type, "付款积分测试票" + seq + s);
        String template = "tpp_et_" + seq + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, entitlement_kind,"
                + " consumption_window, created_at, updated_at) VALUES (?, ?, ?, ?, 10000, 'active', 'virtual', 'per_use', now(), now())",
                template, "付款积分测试权益" + seq + s, entitlementType, times);
        jdbc.update("INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,"
                + " value_amount_cent, component_price_cent, created_at, updated_at) VALUES (?, ?, ?, 1, ?, ?, 10000, 10000, now(), now())",
                "tpp_b_" + seq + "_" + s, type, template, times, people);
        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, type, project, null);
        return type;
    }

    /** 该票种：积分 100 分（05-01 起）、换 200 分（05-20 起），成长值 7。返回 100 分那一版的编号。 */
    private String pointsRules(String type) throws Exception {
        String old = rule("points", type, project, fixed(100L), RULE_OLD);
        rule("points", type, project, fixed(200L), RULE_NEW);
        rule("growth", type, project, fixed(7L), RULE_OLD);
        return old;
    }

    private static TicketRewardConfig.Values fixed(long value) {
        return new TicketRewardConfig.Values(value, 0L, 100000L, null, null, null, null, null, null, null, null, null, null, List.of());
    }

    private String rule(String kind, String type, String projectId, TicketRewardConfig.Values values, Instant effective) throws Exception {
        String id = "tpp_rc_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("INSERT INTO ticket_reward_config_versions (id, kind, ticket_type_id, project_id, version, payload, effective_at, published_at, status,"
                + " created_by, created_at, approved_at) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, 'approved', 'test-reviewer', ?, ?)", id, kind, type,
                projectId, "V" + (System.nanoTime() % 1_000_000) + ".01", json.writeValueAsString(values), Timestamp.from(effective),
                Timestamp.from(effective.minusSeconds(60)), Timestamp.from(effective.minusSeconds(120)), Timestamp.from(effective.minusSeconds(90)));
        return id;
    }

    private String phone(int n) {
        return "13" + n + String.format("%08d", Math.floorMod(s.hashCode(), 100_000_000));
    }

    private void member(String id, String phone) {
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(id, phone, "***", "active", null, now, now, now));
        customers.saveSession(new CustomerSessionRecord("sess_" + id, id, "tok_" + id, "miniapp", now, now.plusSeconds(3600), "active"));
    }

    /** 售票员按后台网页请求体下单、登记现金收款、确认收款，把付款时点挪到 PAID 后出票；返回订单号。 */
    private String sell(String type, int quantity, Map<String, Object> buyer) throws Exception {
        String key = "tpp-sell-" + (++seq) + "-" + s;
        Map<String, Object> body = new LinkedHashMap<>(buyer);
        body.putAll(Map.of("idempotency_key", key, "ticket_type_id", type, "quantity", quantity, "sales_channel", "admin"));
        return payAndIssue(key, data(postJson(seller, ORDERS, body)));
    }

    /** 一体机售票：客人手机号当场核验（核验用替身），收款后出票，付款时点挪到 PAID。 */
    private String kioskOrder(String type, String phone) throws Exception {
        String kiosk = "tpp_kiosk_" + s;
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, kiosk_mode, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'ticketing', 'bound', now(), now())", kiosk, kiosk, kiosk);
        jdbc.update("INSERT INTO terminal_capability_switches (id, terminal_type, capability_code, scope_type, scope_id, enabled, reason, created_at,"
                + " updated_at) VALUES (?, 'kiosk', 'ticketing', 'device', ?, TRUE, '开启本机售票', now(), now())", "tcs_" + kiosk, kiosk);
        RequestPostProcessor atKiosk = request -> {
            MockHttpServletRequest actual = seller.postProcessRequest(request);
            actual.removeHeader("X-Terminal-Type");
            actual.addHeader("X-Terminal-Type", "kiosk");
            actual.addHeader("X-Device-Id", kiosk);
            return actual;
        };
        String key = "tpp-kiosk-" + s;
        String order = payAndIssue(key, data(postJson(atKiosk, ORDERS, Map.of("idempotency_key", key, "ticket_type_id", type, "quantity", 1,
                "sales_channel", "kiosk", "buyer_phone", phone, "sms_code", "123456", "operator_note", "客人到店补票"))));
        assertThat(jdbc.queryForObject("SELECT customer_id FROM ticket_orders WHERE id = ?", String.class, order)).as("手机号还不是会员").isNull();
        return order;
    }

    private String payAndIssue(String key, JsonNode order) throws Exception {
        String id = order.path("id").asText();
        String intent = data(postJson(seller, ORDERS + "/" + id + "/pay-intents", Map.of("idempotency_key", key + "-intent", "business_order_type",
                "ticket_order", "business_order_id", id, "amount_cent", order.path("amount_cent").asLong(), "currency", "CNY", "channel", "cash")))
                .path("id").asText();
        data(postJson(seller, ORDERS + "/" + id + "/confirm-payment", Map.of("idempotency_key", key + "-confirm", "payment_intent_id", intent)));
        jdbc.update("UPDATE ticket_orders SET paid_at = ? WHERE id = ?", Timestamp.from(PAID), id);
        data(postJson(seller, ORDERS + "/" + id + "/issue", Map.of("idempotency_key", key + "-issue", "reason", "客人在前台购票")));
        assertThat(jdbc.queryForObject("SELECT paid_at FROM ticket_orders WHERE id = ?", Timestamp.class, id).toInstant()).isEqualTo(PAID);
        return id;
    }

    /** 客人注册（验证码核验用替身，条款正文按已发布算——外部资料未到时 prod 档拒绝注册），返回会员编号。 */
    private String register(String phone) throws Exception {
        doReturn(terms.current()).when(terms).requirePublished();
        JsonNode published = data(mockMvc.perform(get("/api/v1/customer/terms").header("X-Terminal-Type", "miniapp")).andReturn());
        data(mockMvc.perform(post("/api/v1/customer/auth/register").header("X-Terminal-Type", "miniapp").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("phone", phone, "sms_code", "123456", "birth_date", "1995-03-01", "member_terms_version",
                        published.path("member_terms").path("version").asText(), "privacy_terms_version", published.path("privacy_policy").path("version").asText()))))
                .andReturn());
        return customers.findCustomerByPhone(phone).orElseThrow().id();
    }

    /** 付款人把该人份送给会员乙，乙领取。 */
    private void transfer(String ticket, int slot) throws Exception {
        JsonNode sent = data(mockMvc.perform(customerPost("/api/v1/customer/ticket-transfers", payer,
                Map.of("idempotency_key", "tpp-tr-" + s, "parent_ticket_id", ticket, "slot_index", slot, "channel", "link"))).andReturn());
        data(mockMvc.perform(customerPost("/api/v1/customer/ticket-transfers/" + sent.path("id").asText() + "/claim", user,
                Map.of("idempotency_key", "tpp-tc-" + s, "claim_code", sent.path("claim_code").asText()))).andReturn());
    }

    /** 持有人在客人端出示动态码，验票员扫码核销该人份。 */
    private void admit(String ticket, int slot, String holder) throws Exception {
        String entitlement = jdbc.queryForObject("SELECT id FROM issued_entitlements WHERE parent_ticket_id = ? AND slot_index = ?", String.class, ticket, slot);
        verify(data(mockMvc.perform(asCustomer(get("/api/v1/customer/tickets/" + entitlement + "/qr"), holder)).andReturn())
                .path("credential_token").asText());
    }

    private void verify(String code) throws Exception {
        JsonNode result = data(postJson(gate, "/api/v1/ticketing/verifications", Map.of("idempotency_key", "tpp-ver-" + (++seq) + "-" + s,
                "credential_type", "qr", "credential_payload", code, "device_id", device, "point_id", "tpp_gate_" + s,
                "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate"))));
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("success");
    }

    private JsonNode requestRefund(String ticket) throws Exception {
        String order = jdbc.queryForObject("SELECT order_id FROM ticket_instances WHERE id = ?", String.class, ticket);
        return data(postJson(seller, REFUNDS, Map.of("idempotency_key", "tpp-rf" + (++seq) + "-" + s, "target_id", order, "ticket_instance_ids", List.of(ticket),
                "reason", "客人使用前申请退票", "reason_code", "ticket_type_rule", "responsible_entity_id", entity)));
    }

    /** 付款确认已通过（夹具），审批人确认已原路退回 → 退款成功。 */
    private void payout(String refund) throws Exception {
        PaymentConfirmationFixture.approved(jdbc, "ticket_refund", refund,
                jdbc.queryForObject("SELECT refund_amount_cent FROM ticket_refunds WHERE id = ?", Long.class, refund), "ticket_refund");
        data(postJson(approver, REFUNDS + "/" + refund + "/confirm-payout", Map.of("idempotency_key", "tpp-pay-" + s, "reason", "已原路退回客人")));
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_refunds WHERE id = ?", String.class, refund)).isEqualTo("success");
    }

    private List<String> tickets(String order) {
        return jdbc.queryForList("SELECT id FROM ticket_instances WHERE order_id = ? ORDER BY seq_in_order", String.class, order);
    }

    /** 该单的奖励行：类别|会员|人份|积分|成长值|状态。 */
    private List<String> rows(String order) {
        return jdbc.queryForList("""
                SELECT concat_ws('|', COALESCE(to_jsonb(r) ->> 'kind', '不分类别'), r.customer_id, r.slot_index, r.points, r.growth, r.status)
                  FROM ticket_use_rewards r JOIN ticket_instances t ON t.id = r.parent_ticket_id
                 WHERE r.order_id = ? ORDER BY to_jsonb(r) ->> 'kind', t.seq_in_order, r.slot_index
                """, String.class, order);
    }

    /** 该单唯一一行积分的规则编号|付款时点。 */
    private String pointsRow(String order) {
        Map<String, Object> row = jdbc.queryForMap("SELECT points_rule_id, CAST(to_jsonb(r) ->> 'paid_at' AS timestamptz) AS paid FROM ticket_use_rewards r"
                + " WHERE order_id = ? AND points > 0", order);
        return row.get("points_rule_id") + "|" + ((Timestamp) row.get("paid")).toInstant();
    }

    private String rewardOf(String ticket) {
        return jdbc.queryForObject("SELECT id FROM ticket_use_rewards WHERE parent_ticket_id = ? AND points > 0", String.class, ticket);
    }

    private String rewardStatus(String ticket) {
        return jdbc.queryForObject("SELECT status FROM ticket_use_rewards WHERE id = ?", String.class, rewardOf(ticket));
    }

    private long growth(String customer) {
        return customers.findPointsByCustomerId(customer).map(CustomerPointsAccountRecord::keepThresholdProgress).orElse(0L);
    }

    private MockHttpServletRequestBuilder asCustomer(MockHttpServletRequestBuilder request, String customer) {
        return request.header("X-Terminal-Type", "miniapp").header("X-Customer-Token", "tok_" + customer);
    }

    private MockHttpServletRequestBuilder customerPost(String path, String customer, Map<String, Object> body) throws Exception {
        return asCustomer(post(path), customer).header("Idempotency-Key", body.get("idempotency_key")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body));
    }

    private MvcResult postJson(RequestPostProcessor actor, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(actor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    private JsonNode data(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI() + "：" + body).isEqualTo(200);
        return json.readTree(body).path("data");
    }
}
