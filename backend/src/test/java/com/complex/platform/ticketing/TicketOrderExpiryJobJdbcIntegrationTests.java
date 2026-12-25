package com.complex.platform.ticketing;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TreeMap;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1101 条（ENUM:40「已关闭（超过支付时限系统自动关闭，无人工干预）」）：关单作业按后台时限关单并放回库存，正好满时限不关。
 * 固定时钟、订单放在 2020 年，不碰库里别的订单。第 1145 条的用例走 prod 档真实 HTTP（客人会话、员工网页登录）。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class TicketOrderExpiryJobJdbcIntegrationTests {

    private static final Instant NOW = Instant.parse("2020-03-01T04:00:00Z");

    @Autowired private TicketingService service;
    @Autowired private TicketPaymentLimitService limits;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private final String s = String.valueOf(System.nanoTime());
    private final String typeId = "tt_exp_" + s;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, stock_required, stock_quantity, sold_quantity,"
                + " created_at, updated_at) VALUES (?, '支付时限测试票', 'fixed', 'published', TRUE, 10, 3, now(), now())", typeId);
    }

    @Test
    void factoryLimitClosesOnlyOrdersPastFiveMinutesAndReturnsStock() {
        String within = orderPlacedSecondsAgo(4 * 60 + 59);
        String exact = orderPlacedSecondsAgo(5 * 60);
        String over = orderPlacedSecondsAgo(5 * 60 + 1);

        closeOverdue();

        assertThat(status(over)).isEqualTo("cancelled");
        assertThat(status(exact)).isEqualTo("created");
        assertThat(status(within)).isEqualTo("created");
        assertThat(sold()).isEqualTo(2);
    }

    /** 每轮读库里的最新时限，已经下的单也按最新的算。 */
    @Test
    void changedLimitAppliesToOrdersAlreadyPlaced() {
        String six = orderPlacedSecondsAgo(6 * 60);
        String eleven = orderPlacedSecondsAgo(11 * 60);
        jdbc.update("UPDATE ticket_qr_refresh_config SET payment_limit_minutes = 10 WHERE id = 'default'");

        closeOverdue();

        assertThat(status(eleven)).isEqualTo("cancelled");
        assertThat(status(six)).isEqualTo("created");
    }

    /**
     * 1145-R1：两单各 100.00 元都是 cancelled，员工撤的没有关闭原因、超时关的是 timeout，客人订单列表与员工查订单都读得到；
     * 超时关掉的单又补到账，仍是 timeout，那 100.00 元照旧转原路待退。客人再付款、员工再出票的提示和页面上的状态同一个说法。
     */
    @Test
    void customerAndStaffTellTimeoutCloseFromManualCancel() throws Exception {
        CustomerTicketPaymentFixture f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        RequestPostProcessor staff = new WebLoginFixture(mockMvc, jdbc).staff("usr_exp_" + s, "platform_admin", f.projectId, null,
                "ticket.order.create", "ticket.order.read", "ticket.ticket.issue", "finance.payment_intent.create", "finance.payment.register");
        String withdrawn = f.createOrderId(2);
        String overdue = f.createOrderId(2);
        String intent = data(staffPost(staff, overdue, "/pay-intents", Map.of("idempotency_key", "exp-intent-" + s, "business_order_type",
                "ticket_order", "business_order_id", overdue, "amount_cent", 10000, "currency", "CNY", "channel", "cash"))).path("id").asText();
        data(staffPost(staff, withdrawn, "/cancel", Map.of("idempotency_key", "exp-cancel-" + s, "reason", "客人不买了")));
        jdbc.update("UPDATE ticket_orders SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minusSeconds(5 * 60 + 1)), overdue);

        closeOverdue();

        Map<String, String> expected = Map.of(withdrawn, "cancelled|null|10000", overdue, "cancelled|timeout|10000");
        assertThat(states(f.listOrders())).as("客人订单列表").isEqualTo(expected);
        assertThat(states(mockMvc.perform(get("/api/v1/ticketing/orders").param("buyer_phone", f.phone).with(staff))))
                .as("员工按手机号查订单").isEqualTo(expected);
        assertThat(refusal(f.startOnlinePayment(overdue, "wechat"))).isEqualTo("ORDER_CANCELLED|订单超过支付时限，已关闭，请重新下单");
        assertThat(refusal(f.payWithStoredValue(overdue, null))).isEqualTo("ORDER_CANCELLED|订单超过支付时限，已关闭，请重新下单");
        assertThat(refusal(f.startOnlinePayment(withdrawn, "wechat"))).isEqualTo("ORDER_CANCELLED|票务订单已取消");
        assertThat(refusal(f.payWithStoredValue(withdrawn, null))).isEqualTo("ORDER_CANCELLED|订单已取消");
        assertThat(refusal(staffPost(staff, overdue, "/issue", Map.of("idempotency_key", "exp-issue-" + s, "reason", "客人来取票"))))
                .isEqualTo("ORDER_CANCELLED|已取消或已关闭的订单不能出票，已收款须按退款记录处理");

        JsonNode late = data(staffPost(staff, overdue, "/confirm-payment", Map.of("idempotency_key", "exp-late-" + s, "payment_intent_id", intent)));
        assertThat(late.path("status").asText() + "|" + late.path("close_reason").asText()).as("迟到到账的回包").isEqualTo("cancelled|timeout");
        assertThat(states(f.listOrders())).as("到账后再读").isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT status || '|' || refund_amount_cent FROM finance_refunds"
                + " WHERE source_type = 'ticket_payment_rejection' AND target_id = ?", String.class, intent)).isEqualTo("requested|10000");
    }

    /**
     * 第 1237 条（BSM:859「确因出票失败的款项自动原路退回」；BSM:801「核实已收款的，按原支付路径办理退款并持续跟踪实际结果」）：超时关掉的单各 50.00 元，
     * 不挂商户的收款员按订单综合体登记原路待退，最高权限照办；只管别的综合体的、别店的 403，不留退款；同一笔再点仍只有一条。
     */
    @Test
    void lateConfirmationRegistersRefundWithinTheOrdersProject() throws Exception {
        CustomerTicketPaymentFixture f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        CustomerTicketPaymentFixture other = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        String[] codes = {"ticket.order.create", "finance.payment_intent.create", "finance.payment.register"};
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        RequestPostProcessor cashier = web.staff("usr_expc_" + s, "staff", f.projectId, null, codes);
        RequestPostProcessor elsewhere = web.staff("usr_expe_" + s, "staff", other.projectId, null, codes);
        RequestPostProcessor shop = web.staff("usr_expm_" + s, "staff", f.projectId, f.merchantId, codes);
        RequestPostProcessor otherShop = web.staff("usr_expn_" + s, "staff", other.projectId, other.merchantId, codes);
        String[] onDesk = overdueCashOrder(cashier, f, "desk");
        String[] forOutsider = overdueCashOrder(cashier, f, "outsider");
        String[] forMaster = overdueCashOrder(cashier, f, "master");
        String[] inShop = overdueCashOrder(shop, f, "shop");
        closeOverdue();

        assertThat(late(elsewhere, forOutsider, "else")).as("只管别的综合体").isEqualTo("403|0");
        assertThat(late(cashier, onDesk, "first")).as("不挂商户的收款员").isEqualTo("200|1");
        assertThat(late(cashier, onDesk, "again")).as("同一笔再点").isEqualTo("200|1");
        assertThat(late(web.master(), forMaster, "master")).as("最高权限").isEqualTo("200|1");
        assertThat(late(otherShop, inShop, "other")).as("别店收银员").isEqualTo("403|0");
        assertThat(late(shop, onDesk, "notmine")).as("本店收银员办不挂商户的单").isEqualTo("403|1");
        assertThat(late(shop, inShop, "mine")).as("本店收银员").isEqualTo("200|1");

        assertThat(status(onDesk[0])).isEqualTo("cancelled");
        assertThat(jdbc.queryForObject("SELECT status || '|' || refund_direction || '|' || refund_channel || '|' || refund_amount_cent || '|' || project_id"
                + " || '|' || requested_by FROM finance_refunds WHERE source_type = 'ticket_payment_rejection' AND target_id = ?", String.class, onDesk[1]))
                .isEqualTo("requested|original|cash|5000|" + f.projectId + "|usr_expc_" + s);
    }

    /** 员工下一张 50.00 元的单、建好现金付款单，再把下单时刻挪到时限之前；返回订单编号与付款单编号。 */
    private String[] overdueCashOrder(RequestPostProcessor staff, CustomerTicketPaymentFixture f, String key) throws Exception {
        String order = data(mockMvc.perform(post("/api/v1/ticketing/orders").with(staff).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", "exp-order-" + key + s, "ticket_type_id", f.ticketTypeId,
                        "quantity", 1, "sales_channel", "admin"))))).path("id").asText();
        String intent = data(staffPost(staff, order, "/pay-intents", Map.of("idempotency_key", "exp-pay-" + key + s, "business_order_type",
                "ticket_order", "business_order_id", order, "amount_cent", 5000, "currency", "CNY", "channel", "cash"))).path("id").asText();
        jdbc.update("UPDATE ticket_orders SET created_at = ? WHERE id = ?", Timestamp.from(NOW.minusSeconds(5 * 60 + 1)), order);
        return new String[] {order, intent};
    }

    /** 再确认收款；返回 HTTP 状态|这笔付款的退款条数。 */
    private String late(RequestPostProcessor staff, String[] order, String key) throws Exception {
        int status = staffPost(staff, order[0], "/confirm-payment", Map.of("idempotency_key", "exp-late-" + key + s,
                "payment_intent_id", order[1])).andReturn().getResponse().getStatus();
        return status + "|" + jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE target_id = ?", Integer.class, order[1]);
    }

    private ResultActions staffPost(RequestPostProcessor staff, String orderId, String action, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/ticketing/orders/" + orderId + action).with(staff).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    /** 409 的错误码|提示。 */
    private String refusal(ResultActions result) throws Exception {
        String body = result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.andReturn().getResponse().getStatus()).as(body).isEqualTo(409);
        return json.readTree(body).path("detail_code").asText() + "|" + json.readTree(body).path("message").asText();
    }

    /** 订单编号 → 状态|关闭原因|金额（分）；关闭原因为空读作 null。 */
    private Map<String, String> states(ResultActions list) throws Exception {
        Map<String, String> states = new TreeMap<>();
        data(list).path("items").forEach(order -> states.put(order.path("id").asText(), order.path("status").asText() + "|"
                + order.path("close_reason").asText() + "|" + order.path("amount_cent").asLong()));
        return states;
    }

    private JsonNode data(ResultActions result) throws Exception {
        String body = result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.andReturn().getResponse().getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }

    private void closeOverdue() {
        new TicketOrderExpiryJob(service, limits, Clock.fixed(NOW, ZoneOffset.UTC), true).closeOverdueUnpaidOrders();
    }

    private String orderPlacedSecondsAgo(int seconds) {
        String id = "ord_exp_" + s + "_" + seconds;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, 1, 'web', 5000, 'unpaid', 'not_issued', 'created', ?, now())",
                id, "NO" + s + seconds, typeId, Timestamp.from(NOW.minusSeconds(seconds)));
        return id;
    }

    private String status(String orderId) {
        return jdbc.queryForObject("SELECT status FROM ticket_orders WHERE id = ?", String.class, orderId);
    }

    private int sold() {
        return jdbc.queryForObject("SELECT sold_quantity FROM ticket_types WHERE id = ?", Integer.class, typeId);
    }
}
