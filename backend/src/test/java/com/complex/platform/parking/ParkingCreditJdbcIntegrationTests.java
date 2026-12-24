package com.complex.platform.parking;

// 文件版本：V0.06

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.gateway.PaymentGatewayResult;
import com.complex.platform.finance.gateway.PaymentGatewayRouter;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 886 条真库、真接口（客人端请求体蛇形键）：BSM:1437 停车费只能用停车抵免券抵扣，赠券成本按实际抵掉的计费小时数×每小时内部价。
 * 第十二批操作员裁决补充第 4 条：免费时长内离场、没抵掉计费时长的不算用掉抵免、不产生成本；第 11 条：按实际少收的钱算，一分没少收＝没用掉抵免、不计成本。
 * 本项目参数：免费 30 分、5 元/时、封顶 30 元、一张券抵 120 分；城市项目公司每小时内部结算价 10 元。多张券的用例在 {@link ParkingVoucherPaymentJdbcTests}。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        ParkingFixture.SECRET_PROPERTY
})
@AutoConfigureMockMvc
@Transactional
class ParkingCreditJdbcIntegrationTests {

    /** 第十八批 BA 段第 355 条 355-R1：内部结算价批准后待生效，到生效起始日期由系统转正（用例里直接调到日转正）。 */
    @Autowired private com.complex.platform.settlement.InternalPriceScheduledActivationService priceActivation;

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private com.complex.platform.settlement.SettlementConfigWriteService catalog;
    @Autowired private ParkingVoucherService vouchers;
    @MockitoBean private PaymentGatewayRouter gateway;

    private ParkingFixture f;
    private String customer;
    private String token;
    private String company;
    private String[] a;

    @BeforeEach
    void seed() {
        f = new ParkingFixture(jdbc, "pcr");
        f.policy();
        f.vendor(true);
        company = f.company();
        String[] c = f.customer(customers, "c");
        customer = c[0];
        token = c[1];
        a = f.merchant("a", "bar");
        when(gateway.initiatePayment(any())).thenAnswer(inv -> new PaymentGatewayResult(PaymentGatewayResult.Status.PENDING, "pk_gateway",
                "ref_" + UUID.randomUUID(), "pending"));
    }

    /** 886-R3：不按当天消费金额判断（BSM:1437）——当天酒吧消费再多也没有抵免，按全额收。 */
    @Test
    void spendingAtTheBarGivesNoParkingCredit() throws Exception {
        f.steadyDay(businessDays);
        Instant entered = Instant.now().minus(Duration.ofMinutes(140));
        f.barBill(a[0], customer, null, 60_000, entered.plus(Duration.ofMinutes(1)));
        f.session("C5", "粤A50005", entered.toString());
        lookup("粤A50005").andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_available_count").value(0))
                .andExpect(jsonPath("$.data.credit_minutes").value(0)).andExpect(jsonPath("$.data.due_cent").value(1_000));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking_vouchers WHERE customer_id=?", Integer.class, customer)).isZero();
    }

    /** 抵到 0 元的已缴记录没有资金往来，停车系统也回报不了 0 元缴费：出场不进停车缴费对账差异（BSM L1445 收入归属与对账）。 */
    @Test
    void zeroAmountCreditPaymentNotReconciledAtExit() throws Exception {
        f.voucher(customer, "points_redemption");
        String session = f.session("C12", "粤A12012", Instant.now().minus(Duration.ofMinutes(140)).toString());
        String payment = id(pay(session, "zero_" + f.suffix).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(0)));
        mockMvc.perform(f.webhook("vehicle_exited", "zx_" + f.suffix, Map.of("session_ref", "C12", "exited_at", Instant.now().toString(),
                "fee_cent", 0, "paid_cent", 0))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM parking_sessions WHERE id=?", String.class, session)).isEqualTo("exited");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM integration_reconciliation_differences WHERE external_business_id=?",
                Integer.class, payment)).isZero();
    }

    @Test
    void creditNotUsedWhenStayWithinFreeTime() throws Exception {
        String voucher = f.voucher(customer, "points_redemption");
        String session = f.session("C7", "粤A70007", Instant.now().minus(Duration.ofMinutes(10)).toString());
        lookup("粤A70007").andExpect(jsonPath("$.data.due_cent").value(0)).andExpect(jsonPath("$.data.voucher_count").value(0))
                .andExpect(jsonPath("$.data.voucher_available_count").value(1)).andExpect(jsonPath("$.data.credit_offset_hours").value(0));
        pay(session, "free_" + f.suffix).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_NO_FEE_DUE"));
        assertUnused(voucher);
    }

    /**
     * 每小时内部结算价在内部结算价目录维护（BSM「内部结算价目录」：实际提供商品或服务的主体提交价格，提交人与审批人分离）：
     * 城市项目公司作为提供主体落草案不生效，客人照样缴费、赠券的价留空；他人复核转正后用掉的赠券才按该价固化。请求体按前端 adminClient.mapKeys 蛇形键。
     */
    @Test
    void entityProvidedHourPriceDraftAppliesOnlyAfterActivation() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper snake = new com.fasterxml.jackson.databind.ObjectMapper()
                .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE);
        com.complex.platform.settlement.SettlementConfigWriteRequests.InternalPriceItemRequest request = snake.readValue("""
                {"idempotency_key":"ipc-pk-%s","provider_entity_id":"%s","category":"parking_credit","item_name":"停车抵免（每小时）","price_cent":800,"effective_from":"%s"}
                """.formatted(f.suffix, company, java.time.LocalDate.now(com.complex.platform.common.LocalZone.ID).plusDays(1)), com.complex.platform.settlement.SettlementConfigWriteRequests.InternalPriceItemRequest.class);
        String code = catalog.saveInternalPriceItem(request, "pk_drafter_" + f.suffix);
        Instant entered = Instant.now().minus(Duration.ofMinutes(140));
        String first = gift(entered);
        pay(f.session("C11", "粤A11011", entered.toString()), "dr_" + f.suffix).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        assertThat(used(first)).containsEntry("hour_price_cent", null).containsEntry("settlement_cent", null);
        String draft = jdbc.queryForObject("SELECT id FROM internal_price_catalog WHERE item_code=? AND is_draft AND status='active'",
                String.class, code);
        // 第十八批 AW 段 291-R1（PGM:432「由公司内部提交人与审批人分离审批」）：提供主体自己的另一位员工复核。
        String approver = "pk_approver_" + f.suffix;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, 'active', now())", approver, approver, company);
        com.complex.platform.support.TestSecurityActors.asPlatformAdmin(approver);
        catalog.activateDraft("internal_price_item", draft, approver);
        priceActivation.activateDue(java.time.Instant.now().plus(java.time.Duration.ofDays(2)));
        com.complex.platform.support.TestSecurityActors.clear();
        a = f.merchant("a2", "bar");
        String second = gift(entered);
        pay(f.session("C18", "粤A18018", entered.toString()), "ac_" + f.suffix).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        assertThat(used(second)).containsEntry("hour_price_cent", 800L);
    }

    // ── 第十二批裁决补充第 11 条「按实际少收的钱算」──────────────
    // 入场在上一营业日、跨当前营业日起点：抵免前后的差额只在前一营业日一段，当日一段抵免前后相同（与跑测时刻无关）。

    /** 封顶下抵免前后同价：一分没少收＝没用掉抵免——缴费不带券、券仍可用、不产生成本。 */
    @Test
    void creditNotUsedWhenDailyCapLeavesNoShortfall() throws Exception {
        f.hourPrice(company, 1_000);
        Instant entered = todayStart().minus(Duration.ofHours(8));
        String voucher = gift(entered);
        String session = f.session("C13", "粤A13013", entered.toString());
        lookup("粤A13013").andExpect(status().isOk()).andExpect(jsonPath("$.data.credit_offset_hours").value(0))
                .andExpect(jsonPath("$.data.voucher_count").value(0));
        pay(session, "cap_" + f.suffix).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending"))
                .andExpect(jsonPath("$.data.voucher_count").value(0));
        assertUnused(voucher);
    }

    /** 7 小时封顶下只少收 1 小时的钱（计费小时差为 2）：券照常占用、缴费成功算用掉，成本按 1 小时×每小时内部价。 */
    @Test
    void costCountsOnlyTheHourActuallyUncollected() throws Exception {
        f.hourPrice(company, 1_000);
        Instant entered = todayStart().minus(Duration.ofHours(7));
        String voucher = gift(entered);
        String session = f.session("C14", "粤A14014", entered.toString());
        lookup("粤A14014").andExpect(jsonPath("$.data.credit_offset_hours").value(1));
        String payment = id(pay(session, "seven_" + f.suffix).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.credit_offset_hours").value(1)));
        confirm(payment).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        assertThat(used(voucher)).containsEntry("offset_hours", 1).containsEntry("settlement_cent", 1_000L);
    }

    /** 先缴费、后拿到券再续缴：按整次停车累计不抵免应缴与累计实缴之差计少收——之前已缴到只差 1 小时，续缴抵到 0 元、成本按 1 小时。 */
    @Test
    void paidBeforeHoldingAVoucherUsesCumulativeShortfall() throws Exception {
        f.hourPrice(company, 1_000);
        Instant entered = todayStart().minus(Duration.ofHours(5));
        String session = f.session("C15", "粤A15015", entered.toString());
        long gross = ((Number) JsonPath.read(body(lookup("粤A15015").andExpect(status().isOk())), "$.data.gross_fee_cent")).longValue();
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO parking_payments(id,project_id,session_id,customer_id,amount_cent,payment_intent_id,status,paid_at,grace_until,
                    receiver_entity_id,idempotency_key) VALUES(?,?,?,?,?,?,'paid',?,?,?,?)""", "ppay_pre_" + f.suffix, f.project, session,
                customer, gross - 500, "pi_pre_" + f.suffix, java.sql.Timestamp.from(now.minus(Duration.ofMinutes(60))),
                java.sql.Timestamp.from(now.minus(Duration.ofMinutes(45))), company, "pre_" + f.suffix);
        String voucher = gift(entered);
        lookup("粤A15015").andExpect(jsonPath("$.data.due_cent").value(0)).andExpect(jsonPath("$.data.credit_offset_hours").value(1));
        pay(session, "cum_" + f.suffix).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(0))
                .andExpect(jsonPath("$.data.status").value("paid"));
        assertThat(used(voucher)).containsEntry("offset_hours", 1).containsEntry("settlement_cent", 1_000L);
    }

    /**
     * 带券缴费后继续停到每日封顶：续缴按整次停车累计重算——累计少收从 2 小时降到 1 小时，券仍算用掉，成本改按 1 小时。
     * 前一营业日入场 7.5 小时、第 3 小时带券实缴 5 元（抵掉 2 小时）；整段封顶后不抵免应缴 30 元、抵免后 25 元。
     */
    @Test
    void renewalAfterCapLowersOffsetToCumulativeShortfall() throws Exception {
        f.hourPrice(company, 1_000);
        Instant entered = todayStart().minus(Duration.ofMinutes(450));
        String voucher = gift(entered);
        String session = usedOnFirstPayment("C16", "粤A16016", entered, voucher);
        lookup("粤A16016").andExpect(jsonPath("$.data.credit_offset_hours").value(1));
        confirm(id(pay(session, "rn1_" + f.suffix).andExpect(status().isOk()))).andExpect(status().isOk());
        assertThat(used(voucher)).containsEntry("offset_hours", 1).containsEntry("settlement_cent", 1_000L);
    }

    /**
     * 第 11 条「一分没少收＝没用掉抵免、不计成本」按整次停车累计：带券缴费后停到封顶，续缴后累计实缴＝不抵免应缴——
     * 券退回未用（不挂本次停车）、不计成本。前一营业日入场 9 小时、第 3 小时带券实缴 5 元（抵掉 2 小时）。
     */
    @Test
    void renewalReturnsCreditWhenCumulativelyNothingUncollected() throws Exception {
        f.hourPrice(company, 1_000);
        Instant entered = todayStart().minus(Duration.ofHours(9));
        String voucher = gift(entered);
        String session = usedOnFirstPayment("C17", "粤A17017", entered, voucher);
        lookup("粤A17017").andExpect(jsonPath("$.data.credit_offset_hours").value(0));
        confirm(id(pay(session, "rn0_" + f.suffix).andExpect(status().isOk()))).andExpect(status().isOk());
        assertUnused(voucher);
    }

    // ── 工具 ─────────────────────────────────────────────

    /** 开台赠券：抵 entered 入场的这辆车，一小时后到期。 */
    private String gift(Instant entered) {
        return f.gift(customer, a, entered.minusSeconds(60), Instant.now().plus(Duration.ofHours(1)));
    }

    private Map<String, Object> row(String voucher) {
        return jdbc.queryForMap("""
                SELECT i.status, i.redeemed_at, v.used_session_id, v.used_at, v.pending_payment_id, v.offset_hours, v.hour_price_cent, v.settlement_cent, v.cost_month
                  FROM parking_vouchers v JOIN voucher_instances i ON i.id=v.voucher_instance_id WHERE i.id=?""", voucher);
    }

    private Map<String, Object> used(String voucher) {
        Map<String, Object> row = row(voucher);
        assertThat(row).containsEntry("status", "redeemed").containsEntry("pending_payment_id", null);
        return row;
    }

    private void assertUnused(String voucher) {
        Map<String, Object> row = row(voucher);
        assertThat(row.remove("status")).isEqualTo("issued");
        assertThat(row.values()).containsOnlyNulls();
    }

    /**
     * 前一营业日 entered 入场；入场后第 3 小时带一张券缴费成功：免费 30 分后计费 2.5 小时（按 3 小时 15 元），
     * 抵 120 分后只剩 0.5 小时（按 1 小时 5 元），实缴 5 元、实际抵掉 2 小时——按缴费成功的既有路径（占用→use）算用掉。
     */
    private String usedOnFirstPayment(String ref, String plate, Instant entered, String voucher) {
        String session = f.session(ref, plate, entered.toString());
        String first = "ppay_first_" + ref + "_" + f.suffix;
        Instant paidAt = entered.plus(Duration.ofHours(3));
        jdbc.update("""
                INSERT INTO parking_payments(id,project_id,session_id,customer_id,amount_cent,payment_intent_id,status,paid_at,grace_until,
                    receiver_entity_id,idempotency_key,voucher_count,credit_minutes,credit_offset_hours,created_at)
                VALUES(?,?,?,?,500,?,'paid',?,?,?,?,1,120,2,?)""", first, f.project, session, customer, "pi_" + first,
                java.sql.Timestamp.from(paidAt), java.sql.Timestamp.from(paidAt.plus(Duration.ofMinutes(15))), company, first,
                java.sql.Timestamp.from(paidAt));
        jdbc.update("UPDATE parking_vouchers SET pending_payment_id=? WHERE voucher_instance_id=?", first, voucher);
        vouchers.use(f.project, session, first, 1, 2, company, paidAt);
        assertThat(used(voucher)).containsEntry("offset_hours", 2).containsEntry("settlement_cent", 2_000L);
        return session;
    }

    private Instant todayStart() {
        return businessDays.start(null, null, businessDays.businessDate(null, null, Instant.now()));
    }

    private ResultActions confirm(String paymentId) throws Exception {
        Map<String, Object> intent = jdbc.queryForMap("""
                SELECT i.gateway_ref, i.amount_cent FROM finance_payment_intents i
                  JOIN parking_payments p ON p.payment_intent_id = i.id WHERE p.id=?""", paymentId);
        String ref = (String) intent.get("gateway_ref");
        when(gateway.isGatewayEnabled()).thenReturn(true);
        when(gateway.queryStatus(ref)).thenReturn(new PaymentGatewayResult(PaymentGatewayResult.Status.SUCCEEDED, "pk_gateway", ref, "", null,
                new com.complex.platform.finance.gateway.PaymentGatewayRequest("parking_fee", paymentId,
                        ((Number) intent.get("amount_cent")).longValue(), "CNY", "wechat", ref, null, null)));
        return mockMvc.perform(post("/api/v1/customer/parking/payments/" + paymentId + "/confirm")
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token).contentType(MediaType.APPLICATION_JSON).content("{}"));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private ResultActions lookup(String plate) throws Exception {
        return mockMvc.perform(get("/api/v1/customer/parking/sessions").param("project_id", f.project).param("plate_no", plate)
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token));
    }

    private ResultActions pay(String session, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/customer/parking/payments").header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parking_session_id\":\"" + session + "\",\"idempotency_key\":\"" + key + "\"}"));
    }

    private static String id(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }
}
