package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1258 条（PGM:659「所有业务数据默认按项目隔离，普通岗位没有跨项目查看权」；ENUM:235 同口径）：不挂商户的收款员现场确认门票收款，只办得了自己够得着的综合体的单。
 *
 * <p>prod 档：员工与最高权限真实网页登录，下单、建付款单、确认收款都走 HTTP；夹具随测试事务回滚。</p>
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
class TicketOnSitePaymentScopeProdHttpTests {

    private static final String ORDERS = "/api/v1/ticketing/orders";
    private static final String[] CODES = {"ticket.order.create", "finance.payment_intent.create", "finance.payment.register"};

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;

    private final String s = String.valueOf(System.nanoTime());
    private CustomerTicketPaymentFixture here;
    private WebLoginFixture web;
    private RequestPostProcessor cashier;
    private RequestPostProcessor elsewhere;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        here = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        CustomerTicketPaymentFixture other = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        web = new WebLoginFixture(mockMvc, jdbc);
        cashier = web.staff("usr_osp_here_" + s, "staff", here.projectId, null, CODES);
        elsewhere = web.staff("usr_osp_else_" + s, "staff", other.projectId, null, CODES);
    }

    /** ①② 只管别的综合体的收款员 403，订单仍待付款、没有收款流水；本综合体的照常确认。改前别的综合体的也收得了：断言红。 */
    @Test
    void cashierOfAnotherComplexCannotConfirm() throws Exception {
        String[] order = order();

        assertThat(confirm(elsewhere, order, "else")).isEqualTo("403|CROSS_PROJECT_FORBIDDEN");
        assertThat(paid(order)).isEqualTo("unpaid|0");

        assertThat(confirm(cashier, order, "here")).isEqualTo("200");
        assertThat(paid(order)).isEqualTo("paid|1");
    }

    /** ③ 最高权限本人不受综合体限制；订单查不到照旧 404。 */
    @Test
    void masterConfirmsAnywhereAndAMissingOrderIsStillNotFound() throws Exception {
        String[] order = order();
        assertThat(confirm(web.master(), order, "master")).isEqualTo("200");
        assertThat(paid(order)).isEqualTo("paid|1");
        assertThat(confirm(cashier, new String[] {"ticket_order_missing_" + s, order[1]}, "none")).isEqualTo("404|TICKET_ORDER_NOT_FOUND");
    }

    /** ④ 本综合体收款员确认过的单，别的综合体的人拿同一个请求编号重发仍 403。改前走到幂等那一步、回 409：断言红。 */
    @Test
    void replayedRequestFromAnotherComplexIsRefusedToo() throws Exception {
        String[] order = order();
        assertThat(confirm(cashier, order, "same")).isEqualTo("200");
        assertThat(confirm(elsewhere, order, "same")).isEqualTo("403|CROSS_PROJECT_FORBIDDEN");
    }

    /** 本综合体收款员下一张 50.00 元的单并建好现金付款单；返回订单编号与付款单编号。 */
    private String[] order() throws Exception {
        String order = body(send(cashier, ORDERS, Map.of("idempotency_key", key(), "ticket_type_id", here.ticketTypeId, "quantity", 1,
                "sales_channel", "admin"))).path("data").path("id").asText();
        String intent = body(send(cashier, ORDERS + "/" + order + "/pay-intents", Map.of("idempotency_key", key(), "business_order_type", "ticket_order",
                "business_order_id", order, "amount_cent", 5000, "currency", "CNY", "channel", "cash"))).path("data").path("id").asText();
        assertThat(paid(new String[] {order, intent})).as("前置：待付款").isEqualTo("unpaid|0");
        return new String[] {order, intent};
    }

    /** 成功是 200，被拒是 HTTP 状态|错误码。 */
    private String confirm(RequestPostProcessor who, String[] order, String key) throws Exception {
        MvcResult result = send(who, ORDERS + "/" + order[0] + "/confirm-payment", Map.of("idempotency_key", "osp-" + key + "-" + s,
                "payment_intent_id", order[1]));
        int status = result.getResponse().getStatus();
        return status == 200 ? "200" : status + "|" + body(result).path("detail_code").asText();
    }

    /** 订单付款状态|已收款的付款单张数。 */
    private String paid(String[] order) {
        return jdbc.queryForObject("SELECT o.pay_status || '|' || (SELECT count(*) FROM ticket_payment_intents i WHERE i.id = ? AND i.status = 'succeeded')"
                + " FROM ticket_orders o WHERE o.id = ?", String.class, order[1], order[0]);
    }

    private String key() {
        return "osp-" + (++seq) + "-" + s;
    }

    private MvcResult send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
