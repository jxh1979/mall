package com.complex.platform.parking;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.CustomerOnlinePaymentSettlementJob;
import com.complex.platform.finance.gateway.PaymentGatewayRequest;
import com.complex.platform.finance.gateway.PaymentGatewayResult;
import com.complex.platform.finance.gateway.PaymentGatewayRouter;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.voucher.ParkingVoucherDefinitions;
import com.complex.platform.voucher.VoucherService;
import com.complex.platform.voucher.VoucherTransferService;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 886 条 R7（BSM:1437「停车费只能用停车抵免券抵扣……同一张券只能用一次」；规矩 100「一次停车按张数累加抵扣时长，每张券各自记抵了几小时、各自结算」；
 * BSM:1099 付款成功与券核销同时完成；第 868 条先付成的算数、之后又付成的原路退回）：正式环境档位、客人会话真接口、真库。
 * 本项目：免费 30 分、5 元/时、每日封顶 30 元；一张券抵 120 分；城市项目公司每小时内部价 10 元。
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
class ParkingVoucherPaymentJdbcTests {

    private static final String GATEWAY = "pk_gateway";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private CustomerOnlinePaymentSettlementJob settlementJob;
    @Autowired private ParkingVendorService vendor;
    @Autowired private VoucherService vouchers;
    @Autowired private VoucherTransferService transfers;
    @MockitoBean private PaymentGatewayRouter gateway;

    private ParkingFixture f;
    private String customer;
    private String token;
    private String company;
    private String[] bar;
    private Instant now;

    @BeforeEach
    void seed() {
        f = new ParkingFixture(jdbc, "pvp");
        f.policy();
        f.steadyDay(businessDays);
        company = f.company();
        f.hourPrice(company, 1_000);
        String[] c = f.customer(customers, "c");
        customer = c[0];
        token = c[1];
        bar = f.merchant("bar", "bar");
        now = Instant.now();
        when(gateway.isGatewayEnabled()).thenReturn(true);
        when(gateway.initiatePayment(any())).thenAnswer(inv -> new PaymentGatewayResult(PaymentGatewayResult.Status.PENDING, GATEWAY,
                "ref_" + UUID.randomUUID(), "pending"));
        when(gateway.queryStatus(anyString())).thenAnswer(inv -> new PaymentGatewayResult(PaymentGatewayResult.Status.PENDING, GATEWAY,
                inv.getArgument(0), "pending"));
    }

    // ── 用几张 ─────────────────────────────────────────────

    /** ①⑦：停 3 小时，赠券、购买券各 120 分→两张都用，先用会到期的赠券：赠券记 2 小时、购买券记 1 小时，直接已缴。 */
    @Test
    void twoVouchersCoverThreeHoursAndEachRecordsItsOwn() throws Exception {
        String bought = f.voucher(customer, "purchase");
        String gift = tonightGift();
        String session = park("粤V10001", 200);
        lookup("粤V10001", null).andExpect(status().isOk()).andExpect(jsonPath("$.data.due_cent").value(0))
                .andExpect(jsonPath("$.data.gross_fee_cent").value(1_500))
                .andExpect(jsonPath("$.data.voucher_count").value(2)).andExpect(jsonPath("$.data.voucher_available_count").value(2))
                .andExpect(jsonPath("$.data.credit_minutes").value(240)).andExpect(jsonPath("$.data.credit_offset_hours").value(3))
                .andExpect(jsonPath("$.data.credit_id").doesNotExist()).andExpect(jsonPath("$.data.credit_status").doesNotExist());
        pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"))
                .andExpect(jsonPath("$.data.amount_cent").value(0)).andExpect(jsonPath("$.data.voucher_count").value(2))
                .andExpect(jsonPath("$.data.grace_until").exists());
        used(gift, session, 2);
        used(bought, session, 1);
        Map<String, Object> g = voucher(gift);
        assertThat(g.get("hour_price_cent")).isEqualTo(1_000L);
        assertThat(g.get("price_entry_id")).isEqualTo("ipc_pk_" + f.suffix);
        assertThat(g.get("settlement_cent")).isEqualTo(2_000L);
        assertThat(g.get("cost_month").toString())
                .isEqualTo(businessDays.businessDate(f.project, null, Instant.now()).withDayOfMonth(1).toString());
        assertThat(voucher(bought)).containsEntry("hour_price_cent", null).containsEntry("settlement_cent", null).containsEntry("cost_month", null);
        assertThat(audits("parking.voucher.used")).isEqualTo(2);
    }

    /** ②：停 2 小时，一张赠券就够，购买券不动。 */
    @Test
    void theFewestVouchersThatReachTheLowestPriceAreTaken() throws Exception {
        String bought = f.voucher(customer, "purchase");
        String gift = tonightGift();
        String session = park("粤V10002", 140);
        lookup("粤V10002", null).andExpect(jsonPath("$.data.voucher_count").value(1)).andExpect(jsonPath("$.data.voucher_available_count").value(2));
        pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(1));
        used(gift, session, 2);
        unused(bought);
    }

    /** ③：客人自己选几张；多于能用的 409，负数 400。 */
    @Test
    void theCustomerChoosesHowMany() throws Exception {
        f.voucher(customer, "purchase");
        f.voucher(customer, "points_redemption");
        String session = park("粤V10003", 200);
        lookup("粤V10003", 1).andExpect(jsonPath("$.data.due_cent").value(500)).andExpect(jsonPath("$.data.voucher_count").value(1))
                .andExpect(jsonPath("$.data.voucher_available_count").value(2));
        lookup("粤V10003", 0).andExpect(jsonPath("$.data.due_cent").value(1_500)).andExpect(jsonPath("$.data.voucher_count").value(0))
                .andExpect(jsonPath("$.data.credit_minutes").value(0));
        lookup("粤V10003", 3).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_VOUCHER_UNAVAILABLE"));
        lookup("粤V10003", -1).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        pay(session, 3).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_VOUCHER_UNAVAILABLE"));
        pay(session, -1).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        pay(session, 1).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(500))
                .andExpect(jsonPath("$.data.status").value("pending")).andExpect(jsonPath("$.data.voucher_count").value(1));
    }

    /** ④：每小时 10 元、封顶 40 元、停 8 小时：3 张都算用掉、应缴 20 元，抵掉小时记 2、0、0；只选 2 张一分不少收，一张都不用。 */
    @Test
    void belowTheDailyCapLaterVouchersMayRecordZeroHours() throws Exception {
        jdbc.update("UPDATE parking_policies SET hourly_rate_cent=1000, daily_cap_cent=4000 WHERE project_id=?", f.project);
        String first = f.voucher(customer, "purchase");
        String second = f.voucher(customer, "purchase");
        String third = f.voucher(customer, "purchase");
        String session = park("粤V10004", 500);
        lookup("粤V10004", 2).andExpect(jsonPath("$.data.due_cent").value(4_000)).andExpect(jsonPath("$.data.voucher_count").value(0));
        String payment = id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(2_000))
                .andExpect(jsonPath("$.data.voucher_count").value(3)));
        confirm(payment).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(first, session, 2);
        used(second, session, 0);
        used(third, session, 0);
    }

    /** ⑤：券的分钟数远超停车时长也只抵到 0；已缴的钱多过抵后停车费时应缴 0、不倒退，也不白占券。 */
    @Test
    void vouchersNeverPushTheFeeBelowZeroOrBelowWhatWasPaid() throws Exception {
        String one = f.voucher(customer, "purchase");
        jdbc.update("UPDATE parking_vouchers SET credit_minutes=600 WHERE voucher_instance_id=?", one);
        park("粤V10005", 140);
        lookup("粤V10005", null).andExpect(jsonPath("$.data.due_cent").value(0)).andExpect(jsonPath("$.data.voucher_count").value(1));
        String paid = park("粤V10015", 200);
        paidBefore(paid, 1_500);
        lookup("粤V10015", null).andExpect(jsonPath("$.data.due_cent").value(0)).andExpect(jsonPath("$.data.voucher_count").value(0));
        pay(paid, null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_NO_FEE_DUE"));
        unused(one);
    }

    /** ⑬：赠券只抵当场次入场的车；前一场次入场的、过了这个营业日的都不能用。 */
    @Test
    void giftOnlyCoversTheStayOfItsOwnSession() throws Exception {
        f.gift(customer, bar, now.minus(Duration.ofMinutes(300)), now.plus(Duration.ofHours(5)));
        park("粤V10006", 200);
        lookup("粤V10006", null).andExpect(jsonPath("$.data.voucher_available_count").value(1)).andExpect(jsonPath("$.data.due_cent").value(500));
        park("粤V10007", 400);
        lookup("粤V10007", null).andExpect(jsonPath("$.data.voucher_available_count").value(0));
        String[] other = f.merchant("bar2", "bar");
        String[] guest = f.customer(customers, "late");
        f.gift(guest[0], other, now.minus(Duration.ofMinutes(300)), now.minus(Duration.ofMinutes(1)));
        token = guest[1];
        lookup("粤V10006", null).andExpect(jsonPath("$.data.voucher_available_count").value(0)).andExpect(jsonPath("$.data.due_cent").value(1_500));
    }

    /** ⑯：没有每小时内部价照样收费；赠券的每小时价与结算额留空、等月结补，成本月份照记。 */
    @Test
    void missingHourPriceDoesNotBlockThePayment() throws Exception {
        jdbc.update("DELETE FROM internal_price_catalog WHERE provider_entity_id=?", company);
        String bought = f.voucher(customer, "purchase");
        String gift = tonightGift();
        String session = park("粤V10008", 200);
        pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(gift, session, 2);
        used(bought, session, 1);
        assertThat(voucher(gift)).containsEntry("hour_price_cent", null).containsEntry("price_entry_id", null).containsEntry("settlement_cent", null)
                .doesNotContainEntry("cost_month", null);
    }

    // ── 付款成不成 ─────────────────────────────────────────────

    /** ⑨：换张数重下单，旧单留待付、券改指新单；旧单其实已在渠道付成的，再下单直接返回那笔已缴，不拉起新的一笔。 */
    @Test
    void reorderingKeepsTheOldOrderAndReturnsItWhenItWasPaid() throws Exception {
        String first = f.voucher(customer, "purchase");
        String second = f.voucher(customer, "purchase");
        String session = park("粤V20001", 320);
        String old = id(pay(session, 1).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(1_500)));
        String fresh = id(pay(session, 2).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(500)));
        assertThat(paymentStatus(old)).isEqualTo("pending");
        assertThat(List.of(voucher(first).get("pending_payment_id"), voucher(second).get("pending_payment_id"))).containsOnly(fresh);
        succeedAtGateway(old);
        pay(session, 2).andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(old)).andExpect(jsonPath("$.data.status").value("paid"))
                .andExpect(jsonPath("$.data.voucher_count").value(1));
        verify(gateway, times(2)).initiatePayment(any());
        used(first, session, 2);
        unused(second);
    }

    /** ⑩：新旧两单都付成→先付成的算数、券只用一次；后付成的退款中、登记一笔原路待退，不下发、不算已缴，重复确认不多登记。 */
    @Test
    void theSecondSuccessfulPaymentOfTheSameStayIsRefunded() throws Exception {
        String first = f.voucher(customer, "purchase");
        String second = f.voucher(customer, "purchase");
        String session = park("粤V20002", 320);
        String old = id(pay(session, 1).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(1)));
        String fresh = id(pay(session, 2).andExpect(status().isOk()));
        confirm(fresh).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        for (int i = 0; i < 2; i++) {
            confirm(old).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("refunding"))
                    .andExpect(jsonPath("$.data.paid_at").doesNotExist());
        }
        used(first, session, 2);
        used(second, session, 2);
        refunded(old, 1_500);
        lookup("粤V20002", null).andExpect(jsonPath("$.data.paid_cent").value(500)).andExpect(jsonPath("$.data.due_cent").value(0));
        f.vendor(true);
        assertThat(vendor.payments(f.endpoint, null)).extracting(p -> p.get("payment_id") + "|" + p.get("credit_minutes")).containsExactly(fresh + "|240");
    }

    /** ⑧⑪：甲车占着的券换给乙车；甲车那笔之后又付成→原路待退，甲车仍要全额缴。 */
    @Test
    void vouchersMoveToTheOtherCarAndTheFirstPaymentIsRefunded() throws Exception {
        String one = f.voucher(customer, "purchase");
        String two = f.voucher(customer, "purchase");
        String first = park("粤V20003", 320);
        String second = park("粤V20004", 200);
        String left = id(pay(first, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(2)));
        pay(second, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid")).andExpect(jsonPath("$.data.amount_cent").value(0));
        used(one, second, 2);
        used(two, second, 1);
        confirm(left).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("refunding"));
        refunded(left, 500);
        lookup("粤V20003", null).andExpect(jsonPath("$.data.paid_cent").value(0)).andExpect(jsonPath("$.data.due_cent").value(2_500))
                .andExpect(jsonPath("$.data.voucher_available_count").value(0));
    }

    /** ⑪：甲车其实已在渠道付成→乙车下单 409、什么都不改；结算作业补查单后券记在甲车上，乙车按剩下的算。 */
    @Test
    void theOtherCarWaitsWhenTheFirstPaymentAlreadyWentThrough() throws Exception {
        String one = f.voucher(customer, "purchase");
        String two = f.voucher(customer, "purchase");
        String first = park("粤V20005", 320);
        String second = park("粤V20006", 200);
        String paid = id(pay(first, null).andExpect(status().isOk()));
        succeedAtGateway(paid);
        pay(second, null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_VOUCHER_UNAVAILABLE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking_payments WHERE session_id=?", Integer.class, second)).isZero();
        assertThat(List.of(voucher(one).get("pending_payment_id"), voucher(two).get("pending_payment_id"))).containsOnly(paid);
        jdbc.update("UPDATE finance_payment_intents SET created_at=now() - interval '5 minutes' WHERE id=(SELECT payment_intent_id FROM parking_payments"
                + " WHERE id=?)", paid);
        settlementJob.settlePending();
        assertThat(paymentStatus(paid)).isEqualTo("paid");
        used(one, first, 2);
        used(two, first, 2);
        lookup("粤V20006", null).andExpect(jsonPath("$.data.voucher_available_count").value(0)).andExpect(jsonPath("$.data.due_cent").value(1_500));
    }

    /** ⑭：下单时有效、确认时刚过到期时刻的赠券照样算用掉（BSM:1099 开始付款时预留）。 */
    @Test
    void aVoucherReservedBeforeItExpiredStillCounts() throws Exception {
        String gift = tonightGift();
        String session = park("粤V20007", 200);
        String payment = id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(1)));
        jdbc.update("UPDATE voucher_instances SET expires_at=now() - interval '1 minute' WHERE id=?", gift);
        confirm(payment).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(gift, session, 2);
    }

    /** ⑮：下单后其中一张被后台作废→缴费照常成立、不退款；作废的那张不记使用。 */
    @Test
    void aVoucherVoidedWhilePayingDoesNotTurnThePaymentIntoARefund() throws Exception {
        String kept = f.voucher(customer, "purchase");
        String voided = f.voucher(customer, "purchase");
        String session = park("粤V20008", 320);
        String payment = id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(2)));
        jdbc.update("UPDATE voucher_instances SET status='revoked', revoked_at=now(), revoke_reason='后台作废' WHERE id=?", voided);
        confirm(payment).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(kept, session, 2);
        assertThat(voucher(voided)).containsEntry("status", "revoked").containsEntry("used_session_id", null).containsEntry("pending_payment_id", null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE target_id=?", Integer.class, payment)).isZero();
    }

    /** 同一辆车两位客人先后下单：后一位付成只扣他自己选中的券，前一位没付单占着的赠券不动、不记酒吧成本。停 320 分＝5 小时，一张抵后 3 小时 15 元。 */
    @Test
    void payingNeverTakesTheVoucherOfAnotherCustomersUnpaidOrder() throws Exception {
        String gift = tonightGift();
        String session = park("粤V20009", 320);
        pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending")).andExpect(jsonPath("$.data.amount_cent").value(1_500));
        String[] other = f.customer(customers, "d");
        String bought = f.voucher(other[0], "purchase");
        token = other[1];
        confirm(id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(1_500))
                .andExpect(jsonPath("$.data.voucher_count").value(1)))).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(bought, session, 2);
        unused(gift);
        assertThat(voucher(gift)).containsEntry("settlement_cent", null).containsEntry("cost_month", null);
    }

    /** 旧单占着的赠券过了当场次，重新下单选的是买的券：付成扣买的券，过期的赠券不记使用、不记酒吧成本。 */
    @Test
    void anExpiredGiftOnAnOldOrderIsNotTakenInsteadOfTheChosenVoucher() throws Exception {
        String gift = tonightGift();
        String bought = f.voucher(customer, "purchase");
        String session = park("粤V20010", 320);
        pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(2)).andExpect(jsonPath("$.data.amount_cent").value(500));
        jdbc.update("UPDATE voucher_instances SET expires_at=now() - interval '1 minute' WHERE id=?", gift);
        confirm(id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(1_500))
                .andExpect(jsonPath("$.data.voucher_count").value(1)))).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(bought, session, 2);
        unused(gift);
        assertThat(voucher(gift)).containsEntry("settlement_cent", null).containsEntry("cost_month", null);
    }

    // ── 续缴 ─────────────────────────────────────────────

    /** ⑫：先用 1 张、停久了再加 1 张→两张都记在这次停车上；正常续缴的下一笔不会误判成没用上；停到封顶一分没少收→两张都退回可用。 */
    @Test
    void renewingAddsVouchersAndReturnsThemWhenNothingWasSaved() throws Exception {
        String gift = f.gift(customer, bar, now.minus(Duration.ofHours(12)), now.plus(Duration.ofHours(5)));
        String session = park("粤V30001", 200);
        confirm(id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(500))
                .andExpect(jsonPath("$.data.voucher_count").value(1)))).andExpect(status().isOk());
        used(gift, session, 2);

        String bought = f.voucher(customer, "purchase");
        stayUntil(session, 320);
        pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"))
                .andExpect(jsonPath("$.data.amount_cent").value(0)).andExpect(jsonPath("$.data.voucher_count").value(2));
        used(gift, session, 2);
        used(bought, session, 2);

        stayUntil(session, 380);
        lookup("粤V30001", 0).andExpect(jsonPath("$.data.voucher_count").value(2)).andExpect(jsonPath("$.data.due_cent").value(500));
        confirm(id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(500))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));

        stayUntil(session, 600);
        confirm(id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(2_000))
                .andExpect(jsonPath("$.data.voucher_count").value(0)))).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        unused(gift);
        unused(bought);
        assertThat(voucher(gift)).containsEntry("hour_price_cent", null).containsEntry("settlement_cent", null).containsEntry("cost_month", null)
                .containsEntry("receiver_entity_id", null);
        assertThat(audits("parking.voucher.restored")).isEqualTo(2);
    }

    /** ⑫：跨营业日停到只需前 2 张→第 3 张退回。 */
    @Test
    void renewingAcrossBusinessDaysReturnsOnlyTheVoucherNoLongerNeeded() throws Exception {
        String first = f.voucher(customer, "purchase");
        String second = f.voucher(customer, "purchase");
        String third = f.voucher(customer, "purchase");
        String session = park("粤V30002", 380);
        pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(3))
                .andExpect(jsonPath("$.data.amount_cent").value(0));
        Instant dayStart = businessDays.start(f.project, null, businessDays.businessDate(f.project, null, Instant.now()));
        jdbc.update("UPDATE parking_sessions SET entered_at=? WHERE id=?", Timestamp.from(dayStart.minus(Duration.ofMinutes(270))), session);
        jdbc.update("UPDATE parking_payments SET grace_until=now() - interval '1 minute' WHERE session_id=?", session);
        confirm(id(pay(session, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(3_000))
                .andExpect(jsonPath("$.data.voucher_count").value(2)))).andExpect(status().isOk());
        used(first, session, 2);
        used(second, session, 2);
        unused(third);
    }

    // ── 查看与别的入口 ─────────────────────────────────────────

    /** 客人查本项目的停车抵免券：规则三项、兑换目录项、可用张数；购买单只列没用过或退过款的，退款进展从退款单现算。 */
    @Test
    void customerSeesRulesAvailableCountAndPurchases() throws Exception {
        String keep = order("o1", 1);
        String refunding = order("o2", 2);
        String refunded = order("o3", 3);
        String usedOrder = order("o4", 4);
        for (String[] r : new String[][] {{refunding, "processing"}, {refunded, "success"}}) {
            jdbc.update("""
                    INSERT INTO finance_refunds(id,target_id,refund_amount_cent,reason,refund_channel,status,created_at,succeeded_at,source_type,project_id)
                    VALUES(?,?,500,'客人申请退款','wechat',?,now(),CASE WHEN ?='success' THEN now() END,'parking_refund',?)""", "rf_" + r[0], r[0], r[1], r[1],
                    f.project);
            jdbc.update("UPDATE voucher_instances SET status='revoked', revoked_at=now(), revoke_reason='客人申请退款' WHERE id=(SELECT voucher_instance_id FROM parking_voucher_orders"
                    + " WHERE id=?)", r[0]);
        }
        String session = park("粤V40001", 140);
        jdbc.update("UPDATE parking_vouchers SET used_session_id=?, used_at=now(), offset_hours=2 WHERE voucher_instance_id=(SELECT voucher_instance_id"
                + " FROM parking_voucher_orders WHERE id=?)", session, usedOrder);
        jdbc.update("UPDATE voucher_instances SET status='redeemed', redeemed_at=now() WHERE id=(SELECT voucher_instance_id FROM parking_voucher_orders"
                + " WHERE id=?)", usedOrder);
        tonightGift();
        f.gift(customer, f.merchant("bar2", "bar"), now.minus(Duration.ofHours(30)), now.minus(Duration.ofHours(6)));
        String body = body(mockMvc.perform(get("/api/v1/customer/parking/vouchers").param("project_id", f.project)
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.credit_minutes").value(120)).andExpect(jsonPath("$.data.voucher_points_cost").value(100))
                .andExpect(jsonPath("$.data.voucher_price_cent").value(500)).andExpect(jsonPath("$.data.catalog_item_id").isNotEmpty())
                .andExpect(jsonPath("$.data.available_count").value(2)));
        List<Map<String, Object>> purchases = JsonPath.read(body, "$.data.purchases");
        assertThat(purchases).extracting(p -> p.get("order_id") + "|" + p.get("status") + "|" + p.get("amount_cent") + "|" + p.get("credit_minutes"))
                .containsExactlyInAnyOrder(keep + "|refundable|500|120", refunding + "|refunding|500|120", refunded + "|refunded|500|120");
    }

    /** 后台台账：来源、状态、作废原因、用在哪辆车、抵掉几小时、承担方与内部结算额；只有停车查看权能看。 */
    @Test
    void staffLedgerListsWhereEachVoucherWent() throws Exception {
        String gift = tonightGift();
        String bought = f.voucher(customer, "purchase");
        String expired = f.gift(customer, f.merchant("bar2", "bar"), now.minus(Duration.ofHours(30)), now.minus(Duration.ofHours(6)));
        String session = park("粤V40002", 200);
        pay(session, 1).andExpect(status().isOk());
        confirm(jdbc.queryForObject("SELECT id FROM parking_payments WHERE session_id=?", String.class, session)).andExpect(status().isOk());
        // 发券时没锁到出钱公司、结算时才定下的兑换券：公司只在附表上。
        String redeemed = f.voucher(customer, "points_redemption");
        jdbc.update("UPDATE parking_vouchers SET bearer_entity_id=?, settled_at=now() WHERE voucher_instance_id=?", company, redeemed);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        String url = "/api/v1/parking/vouchers?project_id=" + f.project;
        String body = body(mockMvc.perform(get(url).with(web.staff("usr_pvp_v_" + f.suffix, "staff", f.project, null, "parking.ops.view")))
                .andExpect(status().isOk()));
        List<Map<String, Object>> rows = JsonPath.read(body, "$.data.items");
        assertThat(rows).extracting(r -> r.get("id") + "|" + r.get("source_type") + "|" + r.get("status")).containsExactlyInAnyOrder(
                gift + "|parking_open_gift|redeemed", bought + "|purchase|issued", expired + "|parking_open_gift|expired",
                redeemed + "|points_redemption|issued");
        assertThat(rows.stream().filter(r -> gift.equals(r.get("id"))).findFirst().orElseThrow()).containsEntry("plate_no", "粤V40002")
                .containsEntry("offset_hours", 2).containsEntry("settlement_cent", 2_000).containsEntry("bearer_name",
                        jdbc.queryForObject("SELECT merchant_name FROM merchants WHERE id=?", String.class, bar[0]))
                .containsEntry("settled", false);
        assertThat(rows.stream().filter(r -> redeemed.equals(r.get("id"))).findFirst().orElseThrow()).containsEntry("bearer_name", "城市项目公司")
                .containsEntry("settled", true);
        mockMvc.perform(get(url).with(web.staff("usr_pvp_n_" + f.suffix, "staff", f.project, null, "parking.vehicle.manage")))
                .andExpect(status().isForbidden());
    }

    /** 886-R2：正式档位网页登录，本综合体有停车配置权的账号能存停车参数并生成券定义，只有查看权的 403。 */
    @Test
    void savingParkingParametersOverTheWebNeedsTheConfigurePermission() throws Exception {
        Map<String, Object> body = new java.util.LinkedHashMap<>(Map.of("idempotency_key", "pol_" + f.suffix));
        for (Object[] p : new Object[][] {{"free_minutes", 30, 0}, {"hourly_rate_cent", 500, 0}, {"daily_cap_cent", 3000, 0}, {"exit_grace_minutes", 15, 0},
                {"credit_minutes", 90, 1}, {"voucher_points_cost", 100, 1}, {"voucher_price_cent", 500, 1}, {"staff_discount_bp", 5000, 0}}) {
            body.put((String) p[0], p[1]);
            body.put(p[0] + "_min", p[2]);
            body.put(p[0] + "_max", 10_000);
        }
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body);
        mockMvc.perform(put("/api/v1/parking/policies/" + f.project).with(web.staff("usr_pvp_pv_" + f.suffix, "staff", f.project, null, "parking.ops.view"))
                .contentType(MediaType.APPLICATION_JSON).content(json)).andExpect(status().isForbidden());
        mockMvc.perform(put("/api/v1/parking/policies/" + f.project).with(web.staff("usr_pvp_pm_" + f.suffix, "staff", f.project, null, "parking.config.manage"))
                .contentType(MediaType.APPLICATION_JSON).content(json)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.credit_minutes").value(90)).andExpect(jsonPath("$.data.voucher_price_cent").value(500));
        assertThat(jdbc.queryForObject("SELECT name FROM voucher_definitions WHERE id=?", String.class, ParkingVoucherDefinitions.id(f.project)))
                .isEqualTo("停车抵免券（停车回归项目）");
    }

    /** 886-R8④⑤：停车抵免券不能转赠；注销时没用的一并作废。 */
    @Test
    void parkingVouchersCannotBeTransferredAndAreVoidedOnDeregistration() {
        String one = f.voucher(customer, "purchase");
        assertThatThrownBy(() -> transfers.initiate(customer, null,
                new com.complex.platform.voucher.dto.CustomerVoucherTransferRequest("pvp_tr", one, "link", null)))
                .hasMessageContaining("不可转赠");
        assertThat(vouchers.revokeAllOnDeregistration(customer, Instant.now())).isEqualTo(1);
        assertThat(voucher(one)).containsEntry("status", "revoked");
    }

    // ── 工具 ─────────────────────────────────────────────

    /** 当场次的赠券：本营业日起入场的车都能抵。 */
    private String tonightGift() {
        return f.gift(customer, bar, businessDays.start(f.project, null, businessDays.businessDate(f.project, null, now)), now.plus(Duration.ofHours(5)));
    }

    private String park(String plate, int minutesAgo) {
        return f.session("pvp_" + plate.substring(1) + "_" + f.suffix, plate, now.minus(Duration.ofMinutes(minutesAgo)).toString());
    }

    /** 车一直停到入场后 minutes 分钟，上一笔的离场宽限也过了。 */
    private void stayUntil(String session, int minutes) {
        jdbc.update("UPDATE parking_sessions SET entered_at=? WHERE id=?", Timestamp.from(now.minus(Duration.ofMinutes(minutes))), session);
        jdbc.update("UPDATE parking_payments SET grace_until=now() - interval '1 minute' WHERE session_id=? AND status='paid'", session);
    }

    private void paidBefore(String session, long amount) {
        jdbc.update("""
                INSERT INTO parking_payments(id,project_id,session_id,customer_id,amount_cent,payment_intent_id,status,paid_at,grace_until,
                    receiver_entity_id,idempotency_key) VALUES(?,?,?,?,?,?,'paid',?,?,?,?)""", "ppay_pre_" + f.suffix, f.project, session, customer, amount,
                "pi_pre_" + f.suffix, Timestamp.from(now.minus(Duration.ofMinutes(60))), Timestamp.from(now.minus(Duration.ofMinutes(45))), company,
                "pre_" + f.suffix);
    }

    private String order(String tag, int minute) {
        String voucher = f.voucher(customer, "purchase");
        String id = "pvo_" + tag + "_" + f.suffix;
        jdbc.update("""
                INSERT INTO parking_voucher_orders(id,project_id,customer_id,amount_cent,credit_minutes,payment_intent_id,receiver_entity_id,status,paid_at,
                    voucher_instance_id,idempotency_key) VALUES(?,?,?,500,120,?,?,'paid',?,?,?)""", id, f.project, customer, "pi_" + id, company,
                Timestamp.from(now.minus(Duration.ofMinutes(minute))), voucher, id);
        return id;
    }

    private Map<String, Object> voucher(String id) {
        return jdbc.queryForMap("SELECT i.status, i.redeemed_at, v.* FROM voucher_instances i JOIN parking_vouchers v ON v.voucher_instance_id=i.id"
                + " WHERE i.id=?", id);
    }

    private void used(String id, String session, int hours) {
        assertThat(voucher(id)).as(id).containsEntry("status", "redeemed").containsEntry("used_session_id", session).containsEntry("offset_hours", hours)
                .containsEntry("receiver_entity_id", company).containsEntry("pending_payment_id", null).doesNotContainEntry("redeemed_at", null);
    }

    private void unused(String id) {
        assertThat(voucher(id)).as(id).containsEntry("status", "issued").containsEntry("used_session_id", null).containsEntry("used_at", null)
                .containsEntry("offset_hours", null).containsEntry("pending_payment_id", null).containsEntry("redeemed_at", null);
    }

    private void refunded(String payment, long amount) {
        Map<String, Object> intent = jdbc.queryForMap("SELECT i.channel, i.gateway_ref FROM finance_payment_intents i JOIN parking_payments p"
                + " ON p.payment_intent_id=i.id WHERE p.id=?", payment);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT source_type, refund_amount_cent, refund_channel, original_payment_ref, project_id,"
                + " merchant_id, status FROM finance_refunds WHERE target_id=?", payment);
        assertThat(rows).singleElement().satisfies(r -> assertThat(r).containsEntry("source_type", "parking_refund")
                .containsEntry("refund_amount_cent", amount).containsEntry("refund_channel", intent.get("channel"))
                .containsEntry("original_payment_ref", intent.get("gateway_ref")).containsEntry("project_id", f.project)
                .containsEntry("merchant_id", null).containsEntry("status", "requested"));
    }

    private String paymentStatus(String payment) {
        return jdbc.queryForObject("SELECT status FROM parking_payments WHERE id=?", String.class, payment);
    }

    private int audits(String event) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name=? AND business_id IN"
                + " (SELECT voucher_instance_id FROM parking_vouchers WHERE project_id=?)", Integer.class, event, f.project);
    }

    private ResultActions lookup(String plate, Integer count) throws Exception {
        var request = get("/api/v1/customer/parking/sessions").param("project_id", f.project).param("plate_no", plate)
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token);
        return mockMvc.perform(count == null ? request : request.param("voucher_count", String.valueOf(count)));
    }

    private ResultActions pay(String session, Integer count) throws Exception {
        return mockMvc.perform(post("/api/v1/customer/parking/payments").header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"parking_session_id\":\"" + session + "\",\"idempotency_key\":\"pvp_" + UUID.randomUUID()
                        + "\"" + (count == null ? "" : ",\"voucher_count\":" + count) + "}"));
    }

    private ResultActions confirm(String payment) throws Exception {
        succeedAtGateway(payment);
        return mockMvc.perform(post("/api/v1/customer/parking/payments/" + payment + "/confirm").header("X-Terminal-Type", "miniapp")
                .header("X-Customer-Token", token).contentType(MediaType.APPLICATION_JSON).content("{}"));
    }

    /** 这笔已在渠道付成（客人还没回前台）。 */
    private void succeedAtGateway(String payment) {
        Map<String, Object> intent = jdbc.queryForMap("SELECT i.gateway_ref, i.amount_cent FROM finance_payment_intents i JOIN parking_payments p"
                + " ON p.payment_intent_id=i.id WHERE p.id=?", payment);
        String ref = (String) intent.get("gateway_ref");
        when(gateway.queryStatus(ref)).thenReturn(new PaymentGatewayResult(PaymentGatewayResult.Status.SUCCEEDED, GATEWAY, ref, "", null,
                new PaymentGatewayRequest("parking_fee", payment, ((Number) intent.get("amount_cent")).longValue(), "CNY", "wechat", ref, null, null)));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static String id(ResultActions result) throws Exception {
        return JsonPath.read(body(result), "$.data.id");
    }
}
