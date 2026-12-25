package com.complex.platform.settlement;

// 文件版本：V0.05

import static com.complex.platform.settlement.InternalPriceRetroFixture.at;
import static com.complex.platform.settlement.InternalPriceRetroFixture.master;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.ticketing.TicketRewardFacts;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1P-R6（追-17、追-55、追-166、追-167、追-177）：原单冲了差额才冲——核销冲正逐笔从合并行冲回（编号与来源编号按单据散列，重放不双冲）；
 * 指定店套餐两层都冲；退票打款只冲指定店套餐；补偿没付的取消、已付的另挂；成本跟着回到 0；详情逐笔「已冲回」与券失效的说明。
 * 冲正与退票监听直接收事件（同一事务、与生产同步监听同形）；另有三例走真实入口：后台核销冲正、异常复核「作废并冲正」、退票确认打款。
 * 旧码没有冲回：冲正后不出冲回行，红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class InternalPriceRetroReversal395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private InternalPriceRetroPosting posting;
    @Autowired private PlatformTransactionManager transactions;

    private InternalPriceRetroFixture f;
    private String s;
    private Instant day3;
    private int seq;
    private StaffRequestFixture supervisors;

    @BeforeEach
    void seed() throws Exception {
        f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays);
        s = f.s;
        day3 = at(f.today.minusDays(3), 14);
        f.allFinal();
        supervisors = new StaffRequestFixture(jdbc);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** ① 两杯合并应付 1000：冲一杯另挂应收 500（款项名以「追溯冲回）」结尾、回指合并行），再冲另一杯再一行 500；同一事件重放不增行。 */
    @Test
    void giftReversalPerDocument() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, entry, 3000, day3);
        String b = f.drink(f.bar, entry, 3000, day3.plusSeconds(600));
        String app = f.run(f.reprice("k1_" + s, 3500));
        String merged = merged(app, "pass_drink_settlement");

        reverse(a);
        reverse(b);
        reverse(a);
        assertThat(reversals(merged)).containsExactlyInAnyOrder("receivable|pass_drink_settlement|500|通票送酒（内部结算价追溯冲回）",
                "receivable|pass_drink_settlement|500|通票送酒（内部结算价追溯冲回）");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_price_retro_reversals WHERE application_id = ?", Integer.class, app)).isEqualTo(2);
        assertThat(costSum(f.platform, app)).isZero();
    }

    /** ② 有价牛肉面 +600 执行后冲正：店家应收 ticket_distribution_recovery 600、城市项目公司应付 pass_domain_direct_settlement 600；成本回到 0。 */
    @Test
    void exclusiveReversalBothLayers() throws Exception {
        String entry = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        String v = f.exclusive(f.noodle, entry, 5000, 5000L, day3);
        String app = f.run(f.reprice("k2_" + s, 5600));

        reverse(v);
        assertThat(reversals(merged(app, "ticket_distribution"))).containsExactly(
                "receivable|ticket_distribution_recovery|600|通票指定本店的套餐（内部结算价追溯冲回）");
        assertThat(reversals(merged(app, "pass_domain_direct_settlement"))).containsExactly(
                "payable|pass_domain_direct_settlement|600|通票指定店代付（内部结算价追溯冲回）");
        assertThat(costSum(f.city, app)).isZero();
    }

    /** ③ 同一综合体里牛肉面 +600、送酒 +500 都执行过；牛肉面那张退票打款成功 → 只冲牛肉面两层，送酒不动（追-166、追-167）。 */
    @Test
    void refundOnlyReversesExclusive() throws Exception {
        String noodle = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        String v = f.exclusive(f.noodle, noodle, 5000, 5000L, day3);
        String drinkEntry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String d = f.drink(f.bar, drinkEntry, 3000, day3);
        String appNoodle = f.run(f.reprice("k2_" + s, 5600));
        String appDrink = f.run(f.reprice("k1_" + s, 3500));

        String refund = refund(v);
        refund(d);
        posting.onRefunded(new TicketRewardFacts.Refunded(refund));
        assertThat(reversals(merged(appNoodle, "ticket_distribution"))).hasSize(1);
        assertThat(reversals(merged(appNoodle, "pass_domain_direct_settlement"))).hasSize(1);
        assertThat(reversals(merged(appDrink, "pass_drink_settlement"))).isEmpty();
        assertThat(costSum(f.city, appNoodle)).isZero();
    }

    /**
     * ④ 同店同公司两笔补偿 1500→1800、合并应付 600 没付：冲一笔 → 冲正行 −600、重述行 300（未付 300、有固化行），没有应收，冲正行成本 −300；
     * 再冲另一笔 → 重述行被冲正、不再有重述行，成本回到 0。
     */
    @Test
    void compensationUnpaidCancelled() throws Exception {
        String entry = f.item(f.bar, "k4_" + s, "补偿特饮", 1500);
        String a = f.compensation(f.bar, entry, 1500, f.amusementCo, day3);
        String b = f.compensation(f.bar, entry, 1500, f.amusementCo, day3.plusSeconds(600));
        String app = f.run(f.reprice("k4_" + s, 1800));
        String merged = merged(app, "compensation_fulfillment");
        String month = jdbc.queryForObject("SELECT accounting_period FROM ar_ap_items WHERE id = ?", String.class, merged);

        reverseCompensation(a);
        assertThat(chain(merged)).containsExactlyInAnyOrder("arap_rtx_|-600|-600|reversed|" + month, "arap_rtc_|300|300|pending_payment|" + month);
        String restated = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE origin_item_id = ? AND left(id, 9) = 'arap_rtc_'", String.class, merged);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_schedules WHERE ar_ap_item_id = ?", Integer.class, restated)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'compensation_fulfillment_recovery' AND counterparty_id = ?",
                Integer.class, f.bar)).isZero();
        assertThat(costSum(f.amusementCo, app)).isEqualTo(300L);

        reverseCompensation(b);
        assertThat(chain(restated)).containsExactly("arap_rtx_|-300|-300|reversed|" + month);
        assertThat(costSum(f.amusementCo, app)).isZero();
    }

    /** ④ 续：合并应付 600 已付清后冲一笔 → 另挂应收 compensation_fulfillment_recovery 300，原行不动。 */
    @Test
    void compensationPaidThenReversed() throws Exception {
        String entry = f.item(f.bar, "k4_" + s, "补偿特饮", 1500);
        String a = f.compensation(f.bar, entry, 1500, f.amusementCo, day3);
        f.compensation(f.bar, entry, 1500, f.amusementCo, day3.plusSeconds(600));
        String app = f.run(f.reprice("k4_" + s, 1800));
        String merged = merged(app, "compensation_fulfillment");
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled' WHERE id = ?", merged);

        reverseCompensation(a);
        assertThat(chain(merged)).isEmpty();
        assertThat(reversals(merged)).containsExactly("receivable|compensation_fulfillment_recovery|300|补偿给客人的（内部结算价追溯冲回）");
    }

    /** ⑤ 送酒 3000→2600（多退 400）执行后冲正 → 应付 400 还店家。 */
    @Test
    void overCollectedThenReversed() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String v = f.drink(f.bar, entry, 3000, day3);
        String app = f.run(f.reprice("k1_" + s, 2600));
        reverse(v);
        assertThat(reversals(merged(app, "pass_drink_settlement"))).containsExactly("payable|pass_drink_settlement|400|通票送酒（内部结算价追溯冲回）");
    }

    /** ⑧ 同一条目两杯送酒各 +500 与一张没核销的积分券 +1000：冲一杯 → 该笔「已冲回 5.00 元」；券过期 → 「券没核销就失效，没有发生补退」，净额 500。 */
    @Test
    void netOnDetail() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, entry, 3000, day3);
        f.drink(f.bar, entry, 3000, day3.plusSeconds(600));
        String voucher = f.pointsVoucher(f.bar, "k1_" + s, entry, 2500, f.today.minusDays(3), false);
        String app = f.run(f.reprice("k1_" + s, 3500));

        reverse(a);
        jdbc.update("UPDATE voucher_instances SET status = 'expired' WHERE id = ?", voucher);
        JsonNode detail = f.detail(master(), app);
        assertThat(detail.path("executed_impact_cent").asLong()).isEqualTo(2000L);
        assertThat(detail.path("net_impact_cent").asLong()).isEqualTo(500L);
        for (JsonNode item : detail.path("items")) {
            if (item.path("document_id").asText().equals(a)) {
                assertThat(item.path("reversed_note").asText()).isEqualTo("已冲回 5.00 元");
            } else if (item.path("document_id").asText().equals(voucher)) {
                assertThat(item.path("reversed_note").asText()).isEqualTo("券没核销就失效，没有发生补退");
            }
        }
    }

    /**
     * ① 走真实冲正入口（POST /ticketing/verifications/{id}/reverse）：两杯合并补付 1000，逐杯冲各另挂应收 500、回指合并行，原应付 3000 两条不动；
     * 同一杯再冲 409、不增行；成本回到 0（追-55、追-177）。
     */
    @Test
    void giftReversalThroughEndpoint() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, entry, 3000, day3);
        String b = f.drink(f.bar, entry, 3000, day3.plusSeconds(600));
        String app = f.run(f.reprice("k1_" + s, 3500));
        String merged = merged(app, "pass_drink_settlement");

        reverseThroughEndpoint(a).andExpect(status().isOk());
        reverseThroughEndpoint(b).andExpect(status().isOk());
        isolated(() -> reverseThroughEndpoint(a)).andExpect(status().isConflict());
        assertThat(reversals(merged)).containsExactly("receivable|pass_drink_settlement|500|通票送酒（内部结算价追溯冲回）",
                "receivable|pass_drink_settlement|500|通票送酒（内部结算价追溯冲回）");
        assertThat(jdbc.queryForList("SELECT amount_cent || '|' || unpaid_amount_cent FROM ar_ap_items WHERE source_type = 'pass_drink_settlement'"
                + " AND source_id IN (?, ?)", String.class, a, b)).containsExactly("3000|3000", "3000|3000");
        assertThat(costSum(f.platform, app)).isZero();
    }

    /** 走异常复核「作废并冲正」出口（店员提起异常 → 平台主管处置 voided_reversed）：送酒 +500 的差额同样另挂应收 500。 */
    @Test
    void anomalyVoidThroughEndpoint() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String v = f.drink(f.bar, entry, 3000, day3);
        String app = f.run(f.reprice("k1_" + s, 3500));

        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        RequestPostProcessor verifier = staffs.staff("usr_ipr_vf_" + s, "staff", f.project, f.bar, "verification.execute", "verification.view");
        String anomaly = f.read(mockMvc.perform(post("/api/v1/ticketing/verifications/" + v + "/anomaly").with(verifier)
                .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\": \"ipr-an-" + s + "\", \"reason\": \"现场闸机未放行\"}"))
                .andExpect(status().isOk())).path("data").path("id").asText();
        mockMvc.perform(post("/api/v1/ticketing/verification-anomalies/" + anomaly + "/resolve").with(supervisor())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\": \"ipr-rs-" + s + "\", \"resolution\": \"voided_reversed\", \"reason\": \"核实现场未放行\"}"))
                .andExpect(status().isOk());
        assertThat(reversals(merged(app, "pass_drink_settlement"))).containsExactly("receivable|pass_drink_settlement|500|通票送酒（内部结算价追溯冲回）");
        assertThat(costSum(f.platform, app)).isZero();
    }

    /**
     * ③ 走真实退票打款确认（POST /ticketing/refunds/{id}/confirm-payout）：牛肉面 +600、送酒 +500 都执行过，牛肉面那张（安全例外、已通过、付款确认已批）
     * 确认打款 → 只冲牛肉面两层，送酒不动；城市项目公司成本回到 0（追-166、追-167）。
     */
    @Test
    void refundPayoutThroughEndpoint() throws Exception {
        String noodle = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        String v = f.exclusive(f.noodle, noodle, 5000, 5000L, day3);
        String drinkEntry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        f.drink(f.bar, drinkEntry, 3000, day3);
        String appNoodle = f.run(f.reprice("k2_" + s, 5600));
        String appDrink = f.run(f.reprice("k1_" + s, 3500));

        String refund = refund(v, "approved");
        PaymentConfirmationFixture.approved(jdbc, "ticket_refund", refund, 10000, "ticket_refund");
        mockMvc.perform(post("/api/v1/ticketing/refunds/" + refund + "/confirm-payout").with(master()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"ipr-payout-" + refund + "\", \"reason\": \"已原路退回客人\"}")).andExpect(status().isOk());
        assertThat(reversals(merged(appNoodle, "ticket_distribution"))).containsExactly(
                "receivable|ticket_distribution_recovery|600|通票指定本店的套餐（内部结算价追溯冲回）");
        assertThat(reversals(merged(appNoodle, "pass_domain_direct_settlement"))).containsExactly(
                "payable|pass_domain_direct_settlement|600|通票指定店代付（内部结算价追溯冲回）");
        assertThat(reversals(merged(appDrink, "pass_drink_settlement"))).isEmpty();
        assertThat(costSum(f.city, appNoodle)).isZero();
        assertThat(costSum(f.platform, appDrink)).isEqualTo(500L);
    }

    /**
     * 第 1221 条（ENUM:257「餐饮、零售商户因费率追溯补得的差额，按执行当月的档位计入抽成；追溯退回的，按原账期的档位冲回」）：面馆 200 张券从 30 元改 33 元，
     * 执行补 600 元、没付，合同页出当月账就收 10% 的 60 元。改前要等付款，当月收不到。
     */
    @Test
    void cateringTopUpIsBilledInTheExecutionMonth() throws Exception {
        f.item(f.noodle, "k6_" + s, "牛肉面", 3000);
        for (int i = 0; i < 200; i++) {
            f.giftVoucher(f.noodle, "k6_" + s, 3000, f.today.minusDays(3));
        }
        f.run(f.reprice("k6_" + s, 3300));
        turnoverContract();

        assertThat(rent(YearMonth.from(f.today))).isEqualTo(6000L);
    }

    /** 第 1221 条：面馆两笔补偿 15 元改 18 元，上月执行补 6 元、没付，上月账收 0.60；本月撤销一笔，按上月 10% 冲回 0.30。 */
    @Test
    void cateringCancelledTopUpIsReversedFromTheExecutionMonth() throws Exception {
        String entry = f.item(f.noodle, "k4_" + s, "补偿套餐", 1500);
        String a = f.compensation(f.noodle, entry, 1500, f.amusementCo, day3);
        f.compensation(f.noodle, entry, 1500, f.amusementCo, day3.plusSeconds(600));
        String merged = merged(f.run(f.reprice("k4_" + s, 1800)), "compensation_fulfillment");
        jdbc.update("UPDATE settlement_config_retro_ledger SET created_at = created_at - interval '1 month' WHERE ar_ap_item_id = ?", merged);
        turnoverContract();
        YearMonth month = YearMonth.from(f.today);
        assertThat(rent(month.minusMonths(1))).isEqualTo(60L);

        reverseCompensation(a);
        rent(month);
        assertThat(jdbc.queryForList("SELECT i.amount_cent FROM ar_ap_items i JOIN ar_ap_items x ON x.id = i.source_id AND x.origin_item_id = ?"
                + " WHERE i.source_type = 'turnover_rent_reversal' AND i.counterparty_id = ?", Long.class, merged, f.noodle)).containsExactly(30L);
    }

    /**
     * 第 1246 条（ENUM:257「追溯退回的，按原账期的档位冲回」）：几张补偿 200 元（前月付出、10% 档）和一张 400 元（上月付出、8% 档）合并追收，执行后把 200 元的
     * 都撤掉，店家本月付清剩下的 400 元。本月自己的 11,000 元照收 900 元；400 元全按上月 8% 冲 32 元，不当成本月少卖（会收成 860），也不分给撤掉的（会冲 34.66）。
     */
    @ParameterizedTest(name = "撤 {0} 张，分 {1} 付")
    @CsvSource({"1, 40000, 3200", "1, 10000|30000, 800|2400", "2, 40000, 3200"})
    void theRestOfAPartlyCancelledRecoveryIsReversedAtItsOwnMonthTier(int cancelled, String payments, String expected) throws Exception {
        YearMonth month = YearMonth.from(f.today);
        String entry = f.item(f.noodle, "k4_" + s, "补偿套餐", 60_000);
        sale("early", 1_000_000, at(month.minusMonths(2).atDay(5), 14));
        List<String> dropped = new java.util.ArrayList<>();
        for (int i = 0; i < cancelled; i++) {
            dropped.add(f.compensation(f.noodle, entry, 40_000, f.amusementCo, day3.plusSeconds(600L * i)));
            paid(payable(dropped.get(i)), 40_000, at(month.minusMonths(2).atDay(6 + i), 14));
        }
        paid(payable(f.compensation(f.noodle, entry, 60_000, f.amusementCo, day3.plusSeconds(3600))), 60_000, at(month.minusMonths(1).atDay(5), 14));
        String recovery = merged(f.run(f.reprice("k4_" + s, 20_000)), "compensation_fulfillment_recovery");
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE id = ?", Long.class, recovery)).isEqualTo(40_000L + 20_000L * cancelled);
        turnoverContract();
        jdbc.update("INSERT INTO turnover_rent_rule_tiers (id, rule_id, seq, upper_bound_cent, rate_bps) VALUES (?, ?, 1, 1000000, 800), (?, ?, 2, NULL, 1000)",
                "tier1_" + s, "trr_ipr_" + s, "tier2_" + s, "trr_ipr_" + s);
        markRangeFinal(jdbc, "project", f.project, month.minusMonths(2).atDay(1), month.minusMonths(1).atDay(1));
        rent(month.minusMonths(2));
        rent(month.minusMonths(1));

        for (String fulfillment : dropped) {
            reverseCompensation(fulfillment);
        }
        sale("now", 1_100_000, Instant.now());
        RequestPostProcessor cashier = supervisors.staff("usr_ipr_pay_" + s, "platform_admin", f.project, null, "finance.payment.register");
        for (String cent : payments.split("\\|")) {
            String due = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'compensation_fulfillment_recovery' AND counterparty_id = ?"
                    + " AND amount_cent = 40000 AND unpaid_amount_cent > 0", String.class, f.noodle);
            PaymentConfirmationFixture.approvedArAp(jdbc, due);
            mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + due + "/payments").with(cashier).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"idempotency_key\": \"ipr-pay-" + cent + "-" + s + "\", \"amount_cent\": " + cent
                            + ", \"payment_method\": \"bank_transfer\", \"payment_time\": \"" + Instant.now() + "\"}")).andExpect(status().isOk());
        }

        assertThat(rent(month)).isEqualTo(90_000L);
        assertThat(jdbc.queryForList("SELECT amount_cent || ' ' || origin_period FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal'"
                + " AND counterparty_id = ? ORDER BY amount_cent", String.class, f.noodle))
                .containsExactlyElementsOf(java.util.Arrays.stream(expected.split("\\|")).map(cent -> cent + " " + month.minusMonths(1)).toList());
    }

    // ---------- 夹具 ----------

    /** 面馆的一笔券结算，at 付讫。 */
    private void sale(String tag, long cent, Instant at) {
        String id = "arap_ipr_sale_" + tag + "_" + s;
        f.payable(id, f.noodle, "partner_voucher", "src_ipr_" + tag + "_" + s, cent, null);
        paid(id, cent, at);
    }

    /** 该往来在 at 付出一笔。 */
    private void paid(String item, long cent, Instant at) {
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at)"
                + " VALUES (?, ?, ?, 'bank_transfer', ?, now())", "pay_ipr_" + (++seq) + "_" + s, item, cent, java.sql.Timestamp.from(at));
    }

    private String payable(String fulfillment) {
        return jdbc.queryForObject("SELECT payable_item_id FROM amusement_compensation_fulfillments WHERE id = ?", String.class, fulfillment);
    }

    /** 面馆的纯抽成合同：10%，没有保底；上月、本月数据都已最终。 */
    private void turnoverContract() {
        MerchantFeeScheduleFixture.seed(jdbc, f.project);
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?, ?, ?, ?, DATE '2020-01-01', DATE '2099-12-31', 'effective', ?,
                    '{"rentBillingMode":"turnover_only","baseRentCent":0}', now(), now())""",
                "ct_ipr_" + s, f.noodle, "ct_ipr_subj_" + s, "ct_ipr_subj_" + s, f.project);
        jdbc.update("INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, '面馆抽成', 1000, DATE '2020-01-01', 'active', FALSE)", "trr_ipr_" + s, "ct_ipr_" + s, f.noodle);
        YearMonth month = YearMonth.from(f.today);
        markRangeFinal(jdbc, "project", f.project, month.minusMonths(1).atDay(1), month.atEndOfMonth());
    }

    /** 财务在合同页出 month 的账，返回那张抽成账单的金额；没有为空。 */
    private Long rent(YearMonth month) throws Exception {
        mockMvc.perform(post("/api/v1/contracts/ct_ipr_" + s + "/period-bills")
                .with(supervisors.staff("usr_ipr_fin_" + s, "platform_admin", f.project, null, "finance.ar_ap.manage"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"ipr-pb-" + month + "-" + s + "\", \"period\": \"" + month + "\"}")).andExpect(status().isOk());
        return jdbc.queryForList("SELECT amount_cent FROM contract_rent_bills WHERE contract_id = ? AND period = ? AND fee_type = 'rent'", Long.class,
                "ct_ipr_" + s, month.toString()).stream().findFirst().orElse(null);
    }

    /** 后台「核销冲正」真实请求（平台主管；幂等键、原因）。 */
    private ResultActions reverseThroughEndpoint(String verification) throws Exception {
        return mockMvc.perform(post("/api/v1/ticketing/verifications/" + verification + "/reverse").with(supervisor())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"ipr-rev-" + verification + "-" + (++seq) + "\", \"reason\": \"扫错票撤销\"}"));
    }

    /** 平台侧主管：持核销冲正与异常处置两项码（不挂商户；挂商户员工的普通冲正另受其合同准入闸）。 */
    private RequestPostProcessor supervisor() {
        return supervisors.staff("usr_ipr_sup_" + s, "platform_admin", f.project, null, "ticket.verify.reverse", "ticket.verify.anomaly.resolve");
    }

    /** 预期失败的请求放在保存点里发（同 InternalPriceRetro395Tests）。 */
    private ResultActions isolated(Request call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                ResultActions result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }

    /** 原核销记冲正并发冲正事件（生产由核销冲正服务在同一事务里发）。 */
    private void reverse(String verification) {
        jdbc.update("UPDATE ticket_verifications SET reversed_at = COALESCE(reversed_at, now()) WHERE id = ?", verification);
        String ent = jdbc.queryForObject("SELECT entitlement_id FROM ticket_verifications WHERE id = ?", String.class, verification);
        posting.onReversed(new VerificationReversedEvent(verification, "rev_" + verification, ent, null, null, 1));
    }

    private void reverseCompensation(String fulfillment) {
        reverse(jdbc.queryForObject("SELECT verification_id FROM amusement_compensation_fulfillments WHERE id = ?", String.class, fulfillment));
    }

    /** 该核销所在权益的一张成功退款单。返回退款编号。 */
    private String refund(String verification) {
        return refund(verification, "success");
    }

    /** 该核销所在权益的一张安全例外退款单（status：success 已打款、approved 已通过待确认打款）。返回退款编号。 */
    private String refund(String verification, String status) {
        String[] e = jdbc.queryForObject("SELECT e.id, e.order_id FROM ticket_verifications v JOIN issued_entitlements e ON e.id = v.entitlement_id"
                + " WHERE v.id = ?", (rs, n) -> new String[] {rs.getString(1), rs.getString(2)}, verification);
        String id = "trf_ipr_" + verification;
        jdbc.update("INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at, updated_at,"
                + " reason_code) VALUES (?, ?, 10000, '安全例外', 'original', ?, 'tester', now(), now(), 'safety_exception')", id, e[1], status);
        jdbc.update("INSERT INTO ticket_refund_lines (id, refund_id, order_id, entitlement_id, entitlement_type, line_type, refund_amount_cent,"
                + " remaining_times_before, used_times_before, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'meal', 'entitlement', 1, 0, 1, 'approved', now(), now())", id + "_l", id, e[1], e[0]);
        return id;
    }

    private String merged(String app, String sourceType) {
        return jdbc.queryForObject("SELECT i.id FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ? AND i.source_type = ? AND l.entry = 'adjust' AND i.origin_item_id IS NULL", String.class, app, sourceType);
    }

    /** 回指 item 的冲回行「方向|来源|金额|款项名」。 */
    private List<String> reversals(String item) {
        return jdbc.queryForList("SELECT i.direction || '|' || i.source_type || '|' || i.amount_cent || '|' || i.display_label FROM ar_ap_items i"
                + " JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id WHERE l.reverses_item_id = ? AND l.entry = 'reversal'", String.class, item);
    }

    /** 回指 item 的冲正行与重述行「编号前缀|金额|未付|状态|会计月」。 */
    private List<String> chain(String item) {
        return jdbc.queryForList("SELECT left(id, 9) || '|' || amount_cent || '|' || unpaid_amount_cent || '|' || status || '|' || accounting_period"
                + " FROM ar_ap_items WHERE origin_item_id = ?", String.class, item);
    }

    /** 本申请挂过的台账（含冲回、冲正）上某公司的成本合计。 */
    private long costSum(String entity, String app) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(c.cost_cent), 0) FROM internal_price_retro_costs c JOIN settlement_config_retro_ledger l"
                + " ON l.ar_ap_item_id = c.ar_ap_item_id WHERE l.application_id = ? AND c.bearer_entity_id = ?", Long.class, app, entity);
    }

    @Test
    void cancellationOfLastUnpaidRecoveryClearsArrears() throws Exception {
        String entry = f.item(f.bar, "k4_" + s, "补偿特饮", 1500);
        String a = f.compensation(f.bar, entry, 1500, f.amusementCo, day3);
        String b = f.compensation(f.bar, entry, 1500, f.amusementCo, day3.plusSeconds(600));
        String app = f.run(f.reprice("k4_" + s, 1200));
        String id = merged(app, "compensation_fulfillment_recovery");
        assertThat(jdbc.queryForObject("SELECT unpaid_amount_cent FROM ar_ap_items WHERE id = ?", Long.class, id)).isEqualTo(600L);
        var settlement = TicketArrearsFixture.pending(jdbc, f.bar, f.platform);

        reverseCompensation(a);
        assertThat(settlement.status()).isEqualTo("arrears_collecting");
        reverseCompensation(b);
        assertThat(settlement.status()).isEqualTo("settled");
    }
}
