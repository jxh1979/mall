package com.complex.platform.finance;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.gateway.PaymentGatewayResult;
import com.complex.platform.finance.gateway.PaymentGatewayRouter;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.ticketing.TicketingService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * ROOT-03-R18（BSM 第 859 行「客人付款成功后必须出票……支付渠道会校验出票状态」；BSM 第 1553 行「各渠道（微信、支付宝等）的支付与退款结果、
 * 流水号、入账口径和对账明细」）：客人付完款不回前台、客户端被杀或断网，服务端结算作业也向渠道查单并入账出票；渠道未启用整轮跳过；
 * 超时取消作业取消前先查单，已付的出票不取消。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class CustomerOnlinePaymentSettlementJobJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.fasterxml.jackson.databind.ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private CustomerOnlinePaymentSettlementJob job;
    @Autowired private TicketingService ticketingService;
    @MockitoBean private PaymentGatewayRouter gateway;

    private CustomerTicketPaymentFixture f;

    @BeforeEach
    void seed() {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        f.stubGateway(gateway);
    }

    @Test
    void clientNeverConfirmsJobStillIssuesTickets() throws Exception {
        String orderId = f.createOrderId(1);
        String intentId = paidButNeverConfirmed(orderId);
        job.settlePending();
        assertThat(f.order(orderId)).containsEntry("pay_status", "paid").containsEntry("issue_status", "issued");
        assertThat(f.entitlements(orderId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM finance_payment_intents WHERE id = ?", String.class, intentId))
                .isEqualTo("succeeded");
    }

    @Test
    void jobSkipsWhenGatewayDisabled() throws Exception {
        String orderId = f.createOrderId(1);
        String intentId = paidButNeverConfirmed(orderId);
        when(gateway.isGatewayEnabled()).thenReturn(false);
        job.settlePending();
        assertThat(f.order(orderId)).containsEntry("pay_status", "unpaid");
        assertThat(jdbc.queryForObject("SELECT status FROM finance_payment_intents WHERE id = ?", String.class, intentId))
                .isEqualTo("created");
    }

    @Test
    void expiryJobSettlesPaidIntentInsteadOfCancelling() throws Exception {
        String orderId = f.createOrderId(1);
        paidButNeverConfirmed(orderId);
        ticketingService.cancelExpiredUnpaidTicketOrders(Instant.now().plusSeconds(60));
        assertThat(f.order(orderId)).containsEntry("status", "created").containsEntry("pay_status", "paid")
                .containsEntry("issue_status", "issued");
    }

    /** 第 1101 条：到支付时限时渠道查单出错（超时、网络断），分不清付没付，这一轮不关单；渠道恢复后查到已付，照常出票。 */
    @Test
    void expiryLeavesOrderOpenWhenGatewayQueryFails() throws Exception {
        String orderId = f.createOrderId(1);
        paidButNeverConfirmed(orderId);
        doThrow(new IllegalStateException("查单超时")).when(gateway).queryStatus(anyString());
        ticketingService.cancelExpiredUnpaidTicketOrders(Instant.now().plusSeconds(60));
        assertThat(f.order(orderId)).containsEntry("status", "created").containsEntry("pay_status", "unpaid");

        reset(gateway);
        f.stubGateway(gateway);
        ticketingService.cancelExpiredUnpaidTicketOrders(Instant.now().plusSeconds(60));
        assertThat(f.order(orderId)).containsEntry("status", "created").containsEntry("pay_status", "paid")
                .containsEntry("issue_status", "issued");
    }

    /** 第 1101 条：到支付时限已关单、之后才在渠道付成的，结算作业查到后登记原路退，不出票。 */
    @Test
    void paidAfterOrderClosedIsRefundedNotIssued() throws Exception {
        String orderId = f.createOrderId(1);
        String intentId = CustomerTicketPaymentFixture.read(f.startOnlinePayment(orderId, "wechat").andExpect(status().isOk()),
                "$.data.payment_intent_id");
        jdbc.update("UPDATE finance_payment_intents SET created_at = created_at - INTERVAL '5 minutes' WHERE id = ?", intentId);
        ticketingService.cancelExpiredUnpaidTicketOrders(Instant.now().plusSeconds(60));
        assertThat(f.order(orderId)).containsEntry("status", "cancelled");
        f.markPaid(intentId);
        job.settlePending();
        assertThat(jdbc.queryForMap("SELECT status, refund_amount_cent, refund_direction FROM finance_refunds"
                + " WHERE source_type = 'ticket_payment_rejection' AND target_id = ?", intentId))
                .containsEntry("status", "requested").containsEntry("refund_amount_cent", 5000L).containsEntry("refund_direction", "original");
        assertThat(f.entitlements(orderId)).isZero();
    }

    /** 第十八批第 868 条：渠道单的失效时刻必须早于作业的 24 小时查单范围，免得失效前一刻付成的没人查。 */
    @Test
    void channelOrderExpiresWithinSettlementWindow() throws Exception {
        String intentId = paidButNeverConfirmed(f.createOrderId(1));
        assertThat(f.initiatedFor(intentId).expiresAt()).isNotNull()
                .isBefore(Instant.now().plus(Duration.ofHours(24)).minusSeconds(60));
    }

    /** 第十八批第 868 条：作业只查 24 小时内创建的付款单。 */
    @Test
    void jobIgnoresIntentsOlderThanOneDay() throws Exception {
        String orderId = f.createOrderId(1);
        String intentId = paidButNeverConfirmed(orderId);
        jdbc.update("UPDATE finance_payment_intents SET created_at = now() - INTERVAL '25 hours' WHERE id = ?", intentId);
        job.settlePending();
        assertThat(jdbc.queryForObject("SELECT status FROM finance_payment_intents WHERE id = ?", String.class, intentId))
                .isEqualTo("created");
        jdbc.update("UPDATE finance_payment_intents SET created_at = now() - INTERVAL '23 hours' WHERE id = ?", intentId);
        job.settlePending();
        assertThat(f.order(orderId)).containsEntry("pay_status", "paid").containsEntry("issue_status", "issued");
    }

    /**
     * 第十八批第 868 条：超时取消逐单各开事务——第一单退储值失败只回滚自己；查第三单的渠道时第二单已提交（库存行已放锁）。
     * 不在测试事务里跑才看得到逐单提交；订单与付款单时间放到 2020 年，不碰库里别的订单，留下的付款单也不会被别的用例查到。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void expiryCancelsEachOrderInItsOwnTransaction() throws Exception {
        String broken = f.createOrderId(1);
        String plain = f.createOrderId(1);
        String pendingOnline = f.createOrderId(1);
        // 找不到原消费流水的储值付款：退回原卡必然失败。
        jdbc.update("INSERT INTO ticket_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel, status,"
                + " created_at, updated_at) VALUES (?, 'ticket_order', ?, 1000, 'CNY', 'stored_value', 'succeeded', now(), now())",
                "svpay_missing_" + f.suffix, broken);
        f.startOnlinePayment(pendingOnline, "wechat").andExpect(status().isOk());
        jdbc.update("UPDATE finance_payment_intents SET created_at = TIMESTAMPTZ '2020-01-01 00:00:00+08' WHERE business_order_id = ?",
                pendingOnline);
        for (String[] row : new String[][] {{broken, "1"}, {plain, "2"}, {pendingOnline, "3"}}) {
            jdbc.update("UPDATE ticket_orders SET created_at = TIMESTAMPTZ '2020-01-01 00:00:00+08' + ? * INTERVAL '1 minute' WHERE id = ?",
                    Integer.parseInt(row[1]), row[0]);
        }
        List<String> committedWhileQuerying = new ArrayList<>();
        when(gateway.queryStatus(anyString())).thenAnswer(invocation -> {
            committedWhileQuerying.add(CompletableFuture.supplyAsync(() -> (String) f.order(plain).get("status")).join());
            return new PaymentGatewayResult(PaymentGatewayResult.Status.PENDING, CustomerTicketPaymentFixture.GATEWAY,
                    invocation.getArgument(0), "pending");
        });

        try {
            assertThatCode(() -> ticketingService.cancelExpiredUnpaidTicketOrders(Instant.parse("2020-01-02T00:00:00Z")))
                    .doesNotThrowAnyException();
            assertThat(f.order(broken)).containsEntry("status", "created");
            assertThat(f.order(plain)).containsEntry("status", "cancelled");
            assertThat(f.order(pendingOnline)).containsEntry("status", "cancelled");
            assertThat(committedWhileQuerying).containsExactly("cancelled");
        } finally {
            // 退不成的那单不留给别的用例反复取消。
            jdbc.update("UPDATE ticket_orders SET status = 'cancelled' WHERE ticket_type_id = ?", f.ticketTypeId);
        }
    }

    /** 客人在渠道付完款即离开：渠道单已成功，客户端从未调确认；作业只看 30 秒前创建的待付单。 */
    private String paidButNeverConfirmed(String orderId) throws Exception {
        String intentId = CustomerTicketPaymentFixture.read(f.startOnlinePayment(orderId, "wechat").andExpect(status().isOk()),
                "$.data.payment_intent_id");
        f.markPaid(intentId);
        jdbc.update("UPDATE finance_payment_intents SET created_at = created_at - INTERVAL '5 minutes' WHERE id = ?", intentId);
        return intentId;
    }
}
