package com.complex.platform.parking;

// 文件版本：V0.04

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1112 条（BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算」；BSM:1775 归集到这家店的各项费用从净利润里减）：
 * 停车抵免券成本月结入账后，自动挂接进这家酒吧的费用台账，进分红净利润与公司利润；没挂齐的月份不出正式分红单。
 * 用券、月结、自动挂接、出单、查利润都走真实代码；酒吧 10 月实收 10000 元，没有别的成本费用。
 */
class ParkingCreditExpenseProdHttpTests extends ParkingVoucherProdHttpSupport {

    private static final YearMonth OCT = YearMonth.of(2026, 10);
    private static final long SALES = 1_000_000L;

    @Autowired private ParkingVoucherService vouchers;
    @Autowired private ParkingCreditCostMonthlyJob job;

    private String[] bar;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void seedBar() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        bar = f.merchant("bar", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = contract_entity_id, created_at = DATE '2020-01-01' WHERE id = ?", bar[0]);
        Instant sold = Instant.parse("2026-10-10T13:00:00Z");
        String bill = f.barBill(bar[0], null, null, SALES, sold);
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at) VALUES (?, ?, '卡座区', 'unit', 'active', now(), now())",
                "pce_space_" + f.suffix, f.project);
        jdbc.update("UPDATE bar_tables SET space_id = ? WHERE bar_id = ?", "pce_space_" + f.suffix, bar[0]);
        jdbc.update("INSERT INTO bar_bill_settlements (id, bill_id, settle_channel, cashier_staff_id, settlement_amount_cent, merchant_id, settled_at)"
                + " VALUES (?, ?, 'cash', 'usr_pce_cashier', ?, ?, ?)", "pce_bs_" + f.suffix, bill, SALES, bar[0], Timestamp.from(sold));
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_pce_principal', 6000, 'monthly', 'bar',"
                + " TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_pce_" + f.suffix, bar[0]);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar[0]);
        markRangeFinal(jdbc, "bar", bar[0], OCT.atDay(1), OCT.atEndOfMonth());
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_pce_" + f.suffix, f.project, OCT.atDay(1), OCT.atEndOfMonth());
        finance = web.staff("usr_pce_" + f.suffix, "staff", f.project, null, "finance.dividend.manage", "finance.dividend.view",
                "finance.entity_tax.view", "finance.merchant_expense.manage");
    }

    /** 两张各抵 2 小时、每小时 10 元，月结 40 元：净利润与公司利润改前 10000 元、改后 9960 元，城市项目公司停车收入一直是 40 元；后补的一张 20 元另挂一行。 */
    @Test
    void postedGiftParkingCostReducesTheBarsProfitAndDividendBase() throws Exception {
        f.hourPrice(company, 1_000);
        park(2, gift(19));
        park(2, gift(20));
        assertThat(job.run(Instant.now())).isPositive();

        long inserted = sync();
        long again = sync();
        long net = compute().at("/computed/0/net_profit_cent").asLong();
        long barProfit = profit(bar[1]).path("profit_cent").asLong();
        long parkingIncome = profit(company).path("revenue_cent").asLong();
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(expenses()).as("费用台账多一行停车抵免券成本").extracting(r -> r.get("expense_type"), r -> r.get("source"), r -> r.get("amount_cent"))
                    .containsExactly(tuple("other", "auto_parking", 4_000L));
            soft.assertThat(inserted).as("挂接结果写明新挂行数").isEqualTo(1);
            soft.assertThat(again).as("再点一次不重复").isZero();
            soft.assertThat(net).as("分红净利润").isEqualTo(SALES - 4_000);
            soft.assertThat(barProfit).as("酒吧公司利润").isEqualTo(SALES - 4_000);
            soft.assertThat(parkingIncome).as("城市项目公司停车收入不变").isEqualTo(4_000);
        });

        park(2, gift(21));
        assertThat(job.run(Instant.now())).isPositive();
        assertThat(sync()).isEqualTo(1);
        assertThat(expenses()).extracting(r -> r.get("amount_cent")).containsExactly(4_000L, 2_000L);
        assertThat(compute().at("/computed/0/net_profit_cent").asLong()).isEqualTo(SALES - 6_000);
    }

    /** 券用掉了、缺每小时内部价没入账：不出正式单；补价入账后没挂接也不出，挂接后照扣 20 元。 */
    @Test
    void officialStatementWaitsForUsedGiftsToBePostedAndAttached() throws Exception {
        park(2, gift(20));
        job.run(Instant.now());
        String waiting = "本期 2026-10 的合同租金、物业费、能源费、停车抵免券成本、退回的费用尚未出账或尚未自动挂接，请出账并在「商户费用台账」自动挂接后再出正式单";
        JsonNode unpriced = compute();
        assertThat(unpriced.at("/skipped/0/reason").asText()).as("缺内部价没入账：" + unpriced).isEqualTo(waiting);

        f.hourPrice(company, 1_000);
        assertThat(job.run(Instant.now())).isPositive();
        JsonNode unattached = compute();
        assertThat(unattached.at("/skipped/0/reason").asText()).as("已入账没挂接：" + unattached).isEqualTo(waiting);

        sync();
        assertThat(compute().at("/computed/0/net_profit_cent").asLong()).isEqualTo(SALES - 2_000);
    }

    /**
     * 1201-R3（BSM:1761「跨月退款和调整在当期生成冲正」）：10 月停车抵免 40 元 11 月收到、随后退成 10 元，城市项目公司 10 月停车收入仍 40 元、11 月冲 10 元；
     * 酒吧那边 11 月费用同减 10 元（1201-R1），两家合起来利润不变。
     */
    @Test
    void refundedGiftParkingCostReversesTheProjectCompanysParkingIncome() throws Exception {
        f.hourPrice(company, 1_000);
        park(2, gift(19));
        park(2, gift(20));
        assertThat(job.run(Instant.now())).isPositive();
        String payment = "pay_pce_" + f.suffix;
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) SELECT ?, id, amount_cent,"
                + " 'bank_transfer', TIMESTAMPTZ '2026-11-10 14:00:00+08', now() FROM ar_ap_items WHERE project_id = ? AND source_type = 'parking_credit_cost'",
                payment, f.project);
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id, source_type,"
                + " requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, 1000, 'bank_transfer', 'original', '原路退回', 'success', ?, 'ar_ap_payment',"
                + " 'usr_pce_req', now(), now(), TIMESTAMPTZ '2026-11-20 14:00:00+08')", "rf_pce_" + f.suffix, payment, f.project);
        YearMonth november = OCT.plusMonths(1);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_pce_nov_" + f.suffix, f.project, november.atDay(1), november.atEndOfMonth());

        markRangeFinal(jdbc, "bar", bar[0], november.atDay(1), november.atEndOfMonth());
        send(post("/api/v1/finance/merchant-expenses/sync-auto"), Map.of("period", november.toString()));

        assertThat(profit(company).path("revenue_cent").asLong()).as("原月不动").isEqualTo(4_000);
        assertThat(profit(company, november).path("revenue_cent").asLong()).as("退成那个月冲减").isEqualTo(-1_000);
        assertThat(profit(company, november).path("profit_cent").asLong() + profit(bar[1], november).path("profit_cent").asLong()).as("两家合计").isZero();
    }

    /** 10 月 day 日开台赠的一张券，24 小时内入场可抵。 */
    private String gift(int day) {
        Instant from = OCT.atDay(day).atTime(4, 0).toInstant(java.time.ZoneOffset.UTC);
        return f.gift(customer, bar, from, from.plusSeconds(86_400));
    }

    /** 一次停车在 10 月 20 日用掉这张赠券、抵 hours 小时，随后出场。 */
    private void park(int hours, String gift) {
        Instant at = Instant.parse("2026-10-20T08:00:00Z");
        String k = "pce_" + ++seq + "_" + f.suffix;
        String session = f.session(k, "粤E1000" + seq, at.minusSeconds(18_000).toString());
        jdbc.update("INSERT INTO parking_payments (id, project_id, session_id, customer_id, amount_cent, status, paid_at, grace_until, receiver_entity_id,"
                + " idempotency_key, voucher_count, credit_minutes, credit_offset_hours, free_until, gift_offset_hours) VALUES (?,?,?,?,0,'paid',?,?,?,?,?,?,?,?,?)", k, f.project, session,
                customer, Timestamp.from(at), Timestamp.from(at.plusSeconds(900)), company, k, 1, 0, hours, Timestamp.from(at), hours);
        vouchers.reserve(session, k, List.of(gift));
        vouchers.use(f.project, session, k, 1, hours, hours, company, at);
        jdbc.update("UPDATE parking_sessions SET status='exited', exited_at=? WHERE id=?", Timestamp.from(at), session);
    }

    private List<Map<String, Object>> expenses() {
        return jdbc.queryForList("SELECT expense_type, source, amount_cent FROM merchant_expense_entries WHERE merchant_id = ? AND period = ?"
                + " ORDER BY amount_cent DESC", bar[0], OCT.toString());
    }

    /** 财务点「自动挂接」，返回新挂的停车抵免券成本行数。 */
    private long sync() throws Exception {
        return send(post("/api/v1/finance/merchant-expenses/sync-auto"), Map.of("period", OCT.toString())).path("parking_inserted").asLong();
    }

    private JsonNode compute() throws Exception {
        return send(post("/api/v1/finance/dividends/statements/compute"), Map.of("period_label", OCT.toString(), "kind", "official", "merchant_id", bar[0]));
    }

    private JsonNode profit(String entity) throws Exception {
        return profit(entity, OCT);
    }

    private JsonNode profit(String entity, YearMonth month) throws Exception {
        return send(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity).param("start_month", month.toString())
                .param("end_month", month.toString()), Map.of());
    }

    private JsonNode send(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        Map<String, Object> keyed = new HashMap<>(body);
        keyed.put("idempotency_key", "pce-" + ++seq + "-" + f.suffix);
        MockHttpServletResponse response = mockMvc.perform(request.with(finance).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(keyed)))
                .andReturn().getResponse();
        String text = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
