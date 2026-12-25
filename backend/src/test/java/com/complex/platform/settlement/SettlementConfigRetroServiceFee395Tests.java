package com.complex.platform.settlement;

// 文件版本：V0.05

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.EntityIncomeService;
import com.complex.platform.finance.EntityProfitService;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.ticketing.TicketRewardFacts;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 SVC-R2～SVC-R6、SVC-R9：门票综合服务费单店票那一半的追溯适用。真实请求（蛇形键）、真实授权链、真实月结与过账、真实退票确认拨付，
 * 夹具随测试事务回滚。基准（照 SingleBarServiceFeeJdbcIntegrationTests）：售出月 2013-09，酒吧今天建档（不查最终标记）；旧版本酒吧本票种 5% 不封顶，
 * 两张共实付 100000 分＝费 2500＋2500；新版 2013-10-01 生效、现在启用。
 * 依据：追-1～追-192 中服务费各条、裁决 82、2026-12-02 SVC-Q1（退票时以前往下追的只列退票一行）、E1-Q4 类比。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SettlementConfigRetroServiceFee395Tests {

    private static final YearMonth SOLD = YearMonth.of(2013, 9);
    private static final LocalDate FROM = LocalDate.of(2013, 9, 1);
    private static final LocalDate EFFECTIVE = LocalDate.of(2013, 10, 1);
    private static final String REOPEN = "作废重开，含门票综合服务费追溯追收 ";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementPostingService posting;
    @Autowired private SingleBarServiceFeeService fees;
    @Autowired private com.complex.platform.contract.ContractRepository contracts;
    @Autowired private InternalPayDayService payDays;
    @Autowired private List<SettlementConfigRetroRecalculator> recalculators;
    @Autowired private MerchantSettlementStatementNoticeJob notice;
    @Autowired private EntityIncomeService incomes;
    @Autowired private EntityProfitService profits;
    @Autowired private LedgerInvoiceService ledgerInvoices;
    @Autowired private com.complex.platform.dividend.DividendRepository dividends;

    private RouteFeeRetroFixture f;
    private String bar;
    private String type;
    private String template;
    private String oldCfg;
    private RequestPostProcessor refunder;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        f.retroRoute();
        bar = f.merchant("bar", "bar");
        type = "tt_sv395_" + f.s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, bar_id, refundable, status, created_at, updated_at)"
                + " VALUES (?, '单店门票', 'fixed', ?, TRUE, 'active', now(), now())", type, bar);
        template = "et_sv395_" + f.s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at,"
                + " updated_at) VALUES (?, '单店入场', 'bar_entry', 1, 0, 'active', now(), now())", template);
        oldCfg = config(type, 500, null, null, "active", null);
        refunder = f.platform("refund", "ticket.refund.approve", "finance.ar_ap.manage");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // ================= SVC-R2 入账 =================

    /** 没付的原账单整张作废重开：原行不动、冲正 −5000（到期日同原行、无款项名）、新开 8000（执行月、追溯补退到期日、台账 collect 3000、原月 2013-09）。 */
    @Test
    void unpaidBillIsVoidedAndReopenedWhole() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        String v = switchTo(800, null, null, EFFECTIVE);

        JsonNode data = submitted(f.staff, v, FROM, null);

        assertThat(data.path("status").asText()).isEqualTo("pending_review");
        JsonNode item = only(data.path("items"));
        assertThat(item.path("document_type").asText()).isEqualTo("single_bar_service_fee_month");
        assertThat(List.of(item.path("original_amount_cent").asLong(), item.path("retro_amount_cent").asLong(), item.path("impact_cent").asLong()))
                .containsExactly(5_000L, 8_000L, 3_000L);
        assertThat(items("receivable")).as("提交只预览，台账不落").hasSize(1);

        String app = data.path("id").asText();
        f.approve(review(app));
        assertThat(f.appStatus(app)).isEqualTo("executed");

        Map<String, Object> orig = row(original);
        assertThat(List.of(num(orig, "amount_cent"), num(orig, "unpaid_amount_cent"))).containsExactly(5_000L, 5_000L);
        Map<String, Object> reversal = jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE origin_item_id = ?", original);
        assertThat(num(reversal, "amount_cent")).isEqualTo(-5_000L);
        assertThat(reversal.get("status")).isEqualTo("reversed");
        assertThat(reversal.get("due_date")).isEqualTo(orig.get("due_date"));
        assertThat(reversal.get("display_label")).isNull();
        Map<String, Object> reopened = reopened(8_000L);
        assertThat(reopened.get("origin_item_id")).isNull();
        YearMonth exec = fees.businessMonth(f.project, bar, Instant.now());
        assertThat(reopened.get("accounting_period")).isEqualTo(exec.toString());
        assertThat((String) reopened.get("display_label")).contains(REOPEN + "30.00 元");
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, SOLD.minusMonths(1))).isZero();
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, SOLD)).as("作废重开不移走退租截止月的旧欠款").isEqualTo(5_000L);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, exec)).isEqualTo(8_000L);
        assertThat(contracts.unpaidSettlementArForMerchant(bar, SOLD).keySet()).containsExactly(reopened.get("id").toString());
        InternalPayDayService.Schedule schedule = payDays.schedule(InternalPayDayService.ROUTE_RETRO_ADJUSTMENT, f.project, exec.atDay(1), Instant.now());
        assertThat(reopened.get("due_date").toString()).isEqualTo(schedule.dueDate().toString());
        assertThat(jdbc.queryForObject("SELECT objection_deadline::text FROM internal_payable_schedules WHERE ar_ap_item_id = ?", String.class,
                reopened.get("id"))).isEqualTo(schedule.objectionDeadline().toString());
        assertThat(ledger(reopened.get("id"))).containsExactly("collect", 3_000L, "2013-09");
        assertThat(net("receivable")).isEqualTo(8_000L);
        String id = reopened.get("id").toString();
        pay(id, 3_000L);
        assertThat(contracts.unpaidSettlementArForMerchant(bar, SOLD)).containsExactly(Map.entry(id, 2_000L));
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, exec)).isEqualTo(5_000L);
        pay(id, 5_000L);
        assertThat(contracts.unpaidSettlementArForMerchant(bar, SOLD)).isEmpty();
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, exec)).isEqualTo(3_000L);
    }

    @Test
    void reopenedPaymentFirstClearsOldDebtAndLeavesTheNewPeriodAlone() throws Exception {
        sell(2, 200_000L, sold(10, 12));
        postMonth();
        var app = submitted(f.staff, switchTo(600, null, null, EFFECTIVE), FROM, null);
        f.approve(review(app.path("id").asText()));
        String reopened = reopened(12_000L).get("id").toString();
        pay(reopened, 3_000L);
        assertThat(contracts.unpaidSettlementArForMerchant(bar, SOLD)).containsExactly(Map.entry(reopened, 7_000L));
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, null)).isEqualTo(9_000L);
        pay(reopened, 10_000L);
        assertThat(contracts.unpaidSettlementArForMerchant(bar, SOLD)).isEmpty();
        assertThat(contracts.unpaidSettlementArForMerchant(bar, null)).containsExactly(Map.entry(reopened, 2_000L));
    }

    /** 付清的另挂补收 3000：原行不动、没有冲正行；款项名「单店门票综合服务费（门票综合服务费追溯追收）」、台账 retro_cent 空。 */
    @Test
    void paidBillGetsSeparateSupplement() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 5_000L);

        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);

        assertThat(children(original)).isZero();
        List<Map<String, Object>> rows = items("receivable");
        assertThat(rows).hasSize(2);
        Map<String, Object> supplement = rows.stream().filter(r -> !original.equals(r.get("id"))).findFirst().orElseThrow();
        assertThat(num(supplement, "amount_cent")).isEqualTo(3_000L);
        assertThat(supplement.get("display_label")).isEqualTo("单店门票综合服务费（门票综合服务费追溯追收）");
        assertThat(ledger(supplement.get("id")).get(1)).isNull();
    }

    /** 付了一部分：作废行（−5000，−2000，−3000）、重述行（2000，2000，0，已结清，付款时点同原行）、新开 6000（retro_cent 3000）。 */
    @Test
    void partlyPaidBillMovesOnlyUnpaidPart() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 2_000L);

        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);

        Map<String, Object> reversal = jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE origin_item_id = ? AND amount_cent < 0", original);
        assertThat(money(reversal)).containsExactly(-5_000L, -2_000L, -3_000L);
        Map<String, Object> restated = jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE origin_item_id = ? AND amount_cent > 0", original);
        assertThat(money(restated)).containsExactly(2_000L, 2_000L, 0L);
        assertThat(restated.get("status")).isEqualTo("settled");
        assertThat(scheduleOf(restated.get("id"))).isEqualTo(scheduleOf(original));
        Map<String, Object> reopened = reopened(6_000L);
        assertThat(num(reopened, "unpaid_amount_cent")).isEqualTo(6_000L);
        assertThat(ledger(reopened.get("id")).get(1)).isEqualTo(3_000L);
        assertThat(jdbc.queryForMap("""
                SELECT SUM(amount_cent) AS a, SUM(paid_amount_cent) AS p, SUM(unpaid_amount_cent) AS u FROM ar_ap_items
                 WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee' AND counterparty_id = ?""", bar).values())
                .extracting(o -> ((Number) o).longValue()).containsExactly(8_000L, 2_000L, 6_000L);
    }

    /** 重开过的再追溯到 10%：8000 那张作废、开 10000；原 5000 的作废行只有一条；每票两条逐票记录、现用费 5000。 */
    @Test
    void reopenedBillReopensAgain() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        String first = reopened(8_000L).get("id").toString();

        approved(switchTo(1000, null, null, EFFECTIVE.plusDays(1)), FROM, null);

        assertThat(children(original)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE origin_item_id = ?", Long.class, first)).isEqualTo(-8_000L);
        assertThat((String) reopened(10_000L).get("display_label")).contains(REOPEN + "20.00 元");
        assertThat(net("receivable")).isEqualTo(10_000L);
        assertThat(jdbc.queryForList("""
                SELECT count(*) AS n, (array_agg(r.fee_cent ORDER BY r.executed_at DESC))[1] AS fee FROM single_bar_service_fee_ticket_retros r
                 WHERE r.month_id = ? GROUP BY r.parent_ticket_id""", monthId()))
                .extracting(r -> List.of(num(r, "n"), num(r, "fee"))).containsExactly(List.of(2L, 5_000L), List.of(2L, 5_000L));
    }

    /** 往下追（10%→5%）没付：冲正 −14000、重述 7000（到期日、付款时点、异议截止同原行，无款项名），没有应付；该酒吧补付侧 7000。 */
    @Test
    void lowerRateCutsUnpaidAndKeepsDates() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();

        String app = approved(switchTo(500, null, null, EFFECTIVE), FROM, null);

        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE origin_item_id = ? AND amount_cent < 0", Long.class, original))
                .isEqualTo(-14_000L);
        Map<String, Object> restated = jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE origin_item_id = ? AND amount_cent > 0", original);
        assertThat(money(restated)).containsExactly(7_000L, 0L, 7_000L);
        assertThat(restated.get("due_date")).isEqualTo(row(original).get("due_date"));
        assertThat(restated.get("display_label")).isNull();
        assertThat(scheduleOf(restated.get("id"))).isEqualTo(scheduleOf(original));
        assertThat(items("payable")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT pay_cent FROM settlement_config_retro_parties WHERE application_id = ? AND phase = 'executed'"
                + " AND party_id = ?", Long.class, app, bar)).isEqualTo(7_000L);
        assertThat(notice(app, bar)).contains("待付由 140.00 元减为 70.00 元", "10% 改 5%");
        assertThat(String.valueOf(call("merchantObjectionDeadline", app, bar))).isEqualTo(scheduleOf(original).get(1));
    }

    /** 往下追已付清：应付 7000（追溯补付、付账日规则 retro_adjustment）、原应收不动；再追到 6%：应付原样、另挂应收 1400。 */
    @Test
    void lowerRatePaidListsRefundDue() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 14_000L);

        String app = approved(switchTo(500, null, null, EFFECTIVE), FROM, null);

        Map<String, Object> due = only(items("payable"));
        assertThat(num(due, "amount_cent")).isEqualTo(7_000L);
        assertThat(due.get("origin_item_id")).isNull();
        assertThat(due.get("source_id")).isEqualTo(adjustmentId(app, monthId()));
        assertThat(due.get("display_label")).isEqualTo("单店门票综合服务费（门票综合服务费追溯补付）");
        assertThat(jdbc.queryForObject("SELECT route FROM internal_payable_schedules WHERE ar_ap_item_id = ?", String.class, due.get("id")))
                .isEqualTo("retro_adjustment");
        assertThat(children(original)).isZero();
        assertThat(notice(app, bar)).contains("退给您 70.00 元");

        approved(switchTo(600, null, null, EFFECTIVE.plusDays(1)), FROM, null);

        assertThat(items("payable")).extracting(r -> num(r, "amount_cent")).containsExactly(7_000L);
        assertThat(items("receivable")).extracting(r -> num(r, "amount_cent")).containsExactlyInAnyOrder(14_000L, 1_400L);
    }

    /** 5% 改每张 10.00 元：两张 2000；没出账的月追溯后总额 2000。 */
    @Test
    void fixedAmountSwitch() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        String v = switchTo(0, 1_000L, null, EFFECTIVE);

        JsonNode data = submitted(master(), v, FROM, null);
        assertThat(only(data.path("items")).path("retro_amount_cent").asLong()).isEqualTo(2_000L);
        f.execute(master(), data.path("id").asText()).andExpect(status().isOk());

        assertThat(fees.monthTotal(monthId())).isEqualTo(2_000L);
        assertThat(jdbc.queryForList("SELECT fee_cent FROM single_bar_service_fee_ticket_retros WHERE month_id = ?", Long.class, monthId()))
                .containsExactly(1_000L, 1_000L);
    }

    /** 酒吧已归档：补收 3000 照挂（不经准入闸，追-56）。 */
    @Test
    void archivedBarStillBilled() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 5_000L);
        jdbc.update("UPDATE merchants SET status = 'archived' WHERE id = ?", bar);

        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);

        assertThat(items("receivable")).extracting(r -> num(r, "amount_cent")).containsExactlyInAnyOrder(5_000L, 3_000L);
    }

    /** 封顶随第一张票（追-117）：第一张在范围 → 换成新封顶 6000。 */
    @Test
    void capSwitchesWhenFirstTicketInRange() throws Exception {
        sell(1, 50_000L, sold(10, 12));
        sell(1, 50_000L, sold(20, 12));
        String v = switchTo(800, null, 6_000L, EFFECTIVE);

        assertThat(only(submitted(master(), v, FROM, null).path("items")).path("retro_amount_cent").asLong()).isEqualTo(6_000L);
    }

    /** 第一张不在范围 → 封顶不换，15 日后那张按 8%：2500＋4000＝6500。 */
    @Test
    void capStaysWhenFirstTicketOutOfRange() throws Exception {
        sell(1, 50_000L, sold(10, 12));
        sell(1, 50_000L, sold(20, 12));
        String v = switchTo(800, null, 6_000L, EFFECTIVE);

        assertThat(only(submitted(master(), v, LocalDate.of(2013, 9, 15), null).path("items")).path("retro_amount_cent").asLong())
                .isEqualTo(6_500L);
    }

    /** 第一张已整张退、在范围内 → 封顶照换（只剩第二张 4000，封顶 3000）。 */
    @Test
    void capSwitchesEvenIfFirstTicketRefunded() throws Exception {
        String first = sell(1, 50_000L, sold(10, 12)).getFirst();
        sell(1, 50_000L, sold(20, 12));
        refundOk(first);
        String v = switchTo(800, null, 3_000L, EFFECTIVE);

        assertThat(only(submitted(master(), v, FROM, null).path("items")).path("retro_amount_cent").asLong()).isEqualTo(3_000L);
    }

    // ================= SVC-R3 列单、口径与闸 =================

    /** 范围按酒吧营业日（出厂 10:00 换日）：起始日 09:30 付的属前一营业日不列、10:30 列；截止次日 09:30 列、10:30 不列。 */
    @Test
    void rangeFollowsBarBusinessDay() throws Exception {
        String early = sell(1, 50_000L, at(LocalDate.of(2013, 9, 10), 9).plusSeconds(1_800)).getFirst();
        String morning = sell(1, 50_000L, at(LocalDate.of(2013, 9, 10), 10).plusSeconds(1_800)).getFirst();
        String lateNight = sell(1, 50_000L, at(LocalDate.of(2013, 9, 21), 9).plusSeconds(1_800)).getFirst();
        sell(1, 50_000L, at(LocalDate.of(2013, 9, 21), 10).plusSeconds(1_800));
        String v = switchTo(800, null, null, EFFECTIVE);

        String app = submitted(master(), v, LocalDate.of(2013, 9, 10), LocalDate.of(2013, 9, 20)).path("id").asText();

        assertThat(ticketNos(app)).containsExactlyInAnyOrder(morning, lateNight).doesNotContain(early);
    }

    /** 截止日填生效当天：启用（15:00）之前售的列、之后的不列；截止不填（＝生效前一天）两张都不列。 */
    @Test
    void effectiveDayBeforeActivation() throws Exception {
        String before = sell(1, 50_000L, at(EFFECTIVE, 14)).getFirst();
        sell(1, 50_000L, at(EFFECTIVE, 15).plusSeconds(1_800));
        String v = switchTo(800, null, null, EFFECTIVE);
        jdbc.update("UPDATE comprehensive_service_fee_configs SET activated_at = ? WHERE id = ?", Timestamp.from(at(EFFECTIVE, 15)), v);

        String app = submitted(master(), v, FROM, EFFECTIVE).path("id").asText();
        assertThat(ticketNos(app)).containsExactly(before);
        assertThat(submitted(master(), v, FROM, null).path("items")).isEmpty();
    }

    /** 具体度（追-37、追-38）：按酒吧本票种锁的票，酒吧通用版本不列；按酒吧通用锁的票，本票种版本能改到；别的酒吧的票不列。 */
    @Test
    void specificityAndRetroedSpecific() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        String general = config(null, 800, null, null, "inactive", EFFECTIVE);
        assertThat(submitted(master(), general, FROM, null).path("items")).as("本票种锁的票不归通用版本").isEmpty();

        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE id = ?", oldCfg);
        String generalOld = config(null, 500, null, null, "active", null);
        String otherType = "tt_sv395_o_" + f.s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, bar_id, refundable, status, created_at, updated_at)"
                + " VALUES (?, '单店夜场票', 'fixed', ?, TRUE, 'active', now(), now())", otherType, bar);
        String saved = type;
        type = otherType;
        String loose = sell(1, 50_000L, sold(12, 12)).getFirst();
        type = saved;
        assertThat(jdbc.queryForObject("SELECT config_id FROM single_bar_service_fee_tickets WHERE parent_ticket_id = ?", String.class, loose))
                .isEqualTo(generalOld);
        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE id = ?", generalOld);
        String specific = config(otherType, 800, null, null, "active", EFFECTIVE);

        String app = submitted(master(), specific, FROM, null).path("id").asText();
        assertThat(ticketNos(app)).containsExactly(loose);
    }

    /** 到期没用的、作废没退款的都按新版补；整张退款成功的不列钱：两张 8000、影响 3000。 */
    @Test
    void expiredAndVoidedTicketsStillBilled() throws Exception {
        List<String> t = sell(3, 150_000L, sold(10, 12));
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() - interval '1 day' WHERE id = ?", t.get(0) + "_e");
        jdbc.update("UPDATE ticket_instances SET status = 'forfeited' WHERE id = ?", t.get(1));
        refundOk(t.get(2));
        String v = switchTo(800, null, null, EFFECTIVE);

        JsonNode item = only(submitted(master(), v, FROM, null).path("items"));

        assertThat(List.of(item.path("original_amount_cent").asLong(), item.path("retro_amount_cent").asLong(), item.path("impact_cent").asLong()))
                .containsExactly(5_000L, 8_000L, 3_000L);
    }

    /** 影响为 0 的月照换版（追-109）：旧 10% 封顶 300.00、已售费 5000；新 10% 封顶 100.00 月中生效；再售 100000（锁新版费 10000），过账 10000。 */
    @Test
    void zeroImpactMonthStillSwitched() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000, monthly_cap_amount_cent = 30000 WHERE id = ?", oldCfg);
        sell(1, 50_000L, sold(10, 12));
        String v = switchTo(1000, null, 10_000L, LocalDate.of(2013, 9, 15));

        JsonNode data = submitted(master(), v, FROM, null);
        assertThat(data.path("submitted_unaffected_count").asInt()).isEqualTo(1);
        String app = data.path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(f.detail(app).path("executed_unaffected_count").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT locks_month_cap FROM single_bar_service_fee_ticket_retros WHERE application_id = ?", Boolean.class, app))
                .isTrue();
        sell(1, 100_000L, sold(20, 12));

        postMonth();

        assertThat(only(items("receivable")).get("amount_cent")).isEqualTo(10_000L);
    }

    /** 重开 8000 付清后退一张：该月已冲回 15.00、现在 15.00；提交与执行两个数不变。 */
    @Test
    void reversedAndNet() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        String app = approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        pay(reopened(8_000L).get("id").toString(), 8_000L);
        refundOk(t.get(0));

        JsonNode detail = f.detail(app);

        assertThat(detail.path("submitted_impact_cent").asLong()).isEqualTo(3_000L);
        assertThat(detail.path("executed_impact_cent").asLong()).isEqualTo(3_000L);
        assertThat(detail.path("reversed_cent").asLong()).isEqualTo(1_500L);
        assertThat(detail.path("net_impact_cent").asLong()).isEqualTo(1_500L);
        assertThat(only(detail.path("items")).path("reversed_cent").asLong()).isEqualTo(1_500L);
    }

    /** 给酒吧的汇总短信正文（服务费是酒吧补交）：应补交、作废重开、几改几；不写「补给您」「应退」与编号；没出账的写并入哪个月账单。 */
    @Test
    void merchantNotice() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String app = approved(switchTo(800, null, null, EFFECTIVE), FROM, null);

        assertThat(notice(app, bar)).contains("应补交 30.00 元", "作废，重开 80.00 元", "5% 改 8%")
                .doesNotContain("补给您", "应退", "−", "sbfr_", "csfc_");

        String other = sell(1, 50_000L, at(LocalDate.of(2013, 11, 5), 12)).getFirst();
        String open = approved(switchTo(1000, null, null, LocalDate.of(2013, 12, 1)), LocalDate.of(2013, 11, 1), null);
        assertThat(other).isNotBlank();
        assertThat(notice(open, bar)).contains("并入 2013 年 11 月账单");
    }

    /** 酒吧 60 天前建档、近日卖了票：范围内缺一天最终标记 → 提交提示写明、批准 409、没有逐票记录；补标后批准成功。 */
    @Test
    void notFinalBlocksExecute() throws Exception {
        jdbc.update("UPDATE merchants SET created_at = now() - interval '60 days' WHERE id = ?", bar);
        LocalDate d = f.today;
        sell(2, 100_000L, at(d.minusDays(5), 14));
        String v = switchTo(800, null, null, d);
        DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, d.minusDays(10), d.minusDays(6));
        DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, d.minusDays(4), d.minusDays(1));

        JsonNode body = f.read(submit(f.staff, v, d.minusDays(10), null).andExpect(status().isOk()));
        assertThat(body.toString()).contains(RetroText.date(d.minusDays(5)));
        String app = body.path("data").path("id").asText();
        assertThatThrownBy(() -> f.approve(review(app))).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.code()).isEqualTo("SETTLEMENT_DATA_NOT_FINAL"));
        assertThat(f.appStatus(app)).isEqualTo("pending_review");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM single_bar_service_fee_ticket_retros WHERE application_id = ?", Integer.class, app))
                .isZero();

        DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, d.minusDays(5), d.minusDays(5));
        f.approve(review(app));
        assertThat(f.appStatus(app)).isEqualTo("executed");
    }

    /** 已被替换（inactive）的旧版能申请且按它算；草案、没填生效起始日期的行不在 versions() 里，提交 400。 */
    @Test
    void versionsListIncludesReplaced() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        String replaced = config(type, 800, null, null, "inactive", EFFECTIVE);
        String draft = config(type, 900, null, null, "inactive", EFFECTIVE);
        jdbc.update("UPDATE comprehensive_service_fee_configs SET is_draft = TRUE WHERE id = ?", draft);
        String undated = config(type, 900, null, null, "inactive", null);

        assertThat(recalculator().versions()).extracting(SettlementConfigRetroRecalculator.RetroVersion::configId).contains(replaced)
                .doesNotContain(draft, undated, oldCfg);
        assertThat(only(submitted(master(), replaced, FROM, null).path("items")).path("retro_amount_cent").asLong()).isEqualTo(8_000L);
        for (String bad : List.of(draft, undated)) {
            f.isolated(() -> submit(master(), bad, FROM, null)).andExpect(status().isBadRequest());
        }
    }

    /** 员工提交后同范围换上新版（10%），批准仍按申请的 8% 入账：另挂 3000。 */
    @Test
    void approvalStillAppliesVersionReplacedWhilePending() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 5_000L);
        String v = switchTo(800, null, null, EFFECTIVE);
        String app = submitted(f.staff, v, FROM, null).path("id").asText();
        switchTo(1000, null, null, EFFECTIVE);

        f.approve(review(app));

        assertThat(f.appStatus(app)).isEqualTo("executed");
        assertThat(items("receivable")).extracting(r -> num(r, "amount_cent")).containsExactlyInAnyOrder(5_000L, 3_000L);
    }

    /** 两张票分属两个营业日：批准后日结关联两行（bar），各 collect 1500。 */
    @Test
    void dailyClose() throws Exception {
        sell(1, 50_000L, sold(10, 12));
        sell(1, 50_000L, sold(11, 12));
        String app = approved(switchTo(800, null, null, EFFECTIVE), FROM, null);

        assertThat(jdbc.queryForList("""
                SELECT scope_type, scope_id, business_date::text AS day, collect_cent, pay_cent FROM settlement_config_retro_days
                 WHERE application_id = ? ORDER BY business_date""", app))
                .extracting(r -> List.of(r.get("scope_type"), r.get("scope_id"), r.get("day"), num(r, "collect_cent"), num(r, "pay_cent")))
                .containsExactly(List.of("bar", bar, "2013-09-10", 1_500L, 0L), List.of("bar", bar, "2013-09-11", 1_500L, 0L));
    }

    /**
     * 只改月封顶（10% 封顶 100.00 改 200.00）：两张票单票费都不变、月合计 100.00 改 150.00（影响 50.00）；日结关联按两张票各自的营业日各一行、金额 0
     * （SVC-R3 days「每张被覆盖的未退票按其营业日一条 RetroDay(bar, 酒吧, 日, −(新费 − 旧费))」），不落到计费月 1 日、不按影响记成补。
     */
    @Test
    void dailyCloseOnlyCapChange() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000, monthly_cap_amount_cent = 10000 WHERE id = ?", oldCfg);
        sell(1, 75_000L, sold(10, 12));
        sell(1, 75_000L, sold(11, 12));

        String app = approved(switchTo(1000, null, 20_000L, EFFECTIVE), FROM, null);

        assertThat(only(f.detail(app).path("items")).path("impact_cent").asLong()).isEqualTo(5_000L);
        assertThat(jdbc.queryForList("""
                SELECT scope_type, scope_id, business_date::text AS day, collect_cent, pay_cent FROM settlement_config_retro_days
                 WHERE application_id = ? ORDER BY business_date""", app))
                .extracting(r -> List.of(r.get("scope_type"), r.get("scope_id"), r.get("day"), num(r, "collect_cent"), num(r, "pay_cent")))
                .containsExactly(List.of("bar", bar, "2013-09-10", 0L, 0L), List.of("bar", bar, "2013-09-11", 0L, 0L));
    }

    // ================= SVC-R4 没出账的月 =================

    /** 没出账：执行不挂台账、影响 6800；月底过账挂一笔 16800（无款项名），posted_retro_cent 6800，不进追溯台账。 */
    @Test
    void openMonthIsBilledOnceWithNote() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000, monthly_cap_amount_cent = 10000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));

        String app = approved(switchTo(1200, null, 20_000L, EFFECTIVE), FROM, null);

        assertThat(items("receivable")).isEmpty();
        assertThat(only(f.detail(app).path("items")).path("impact_cent").asLong()).isEqualTo(6_800L);
        assertThat(notice(app, bar)).contains("并入 2013 年 9 月账单");
        postMonth();
        Map<String, Object> bill = only(items("receivable"));
        assertThat(num(bill, "amount_cent")).isEqualTo(16_800L);
        assertThat(bill.get("display_label")).isNull();
        assertThat(jdbc.queryForObject("SELECT posted_retro_cent FROM single_bar_service_fee_months WHERE id = ?", Long.class, monthId()))
                .isEqualTo(6_800L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_ledger WHERE ar_ap_item_id = ?", Integer.class, bill.get("id")))
                .isZero();
    }

    /** 结算单已确认、还没过账时执行：同样不挂台账，过账只挂一笔 16800。 */
    @Test
    void confirmedButUnpostedMonth() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000, monthly_cap_amount_cent = 10000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));
        TestSecurityActors.asPlatformAdmin();
        String billId = settlement.settleMonth(f.project, SOLD);
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_bills WHERE id = ?", String.class, billId)).isEqualTo("confirmed");

        approved(switchTo(1200, null, 20_000L, EFFECTIVE), FROM, null);

        assertThat(items("receivable")).isEmpty();
        TestSecurityActors.asPlatformAdmin();
        posting.postBill(billId);
        assertThat(items("receivable")).extracting(r -> num(r, "amount_cent")).containsExactly(16_800L);
    }

    /** 原来 0%：过账后结算单已结清而计费月没挂；追溯到 8% → 补开 8000（来源＝调整编号）、计费月指向它；再退一张 → 冲正、重述 4000。 */
    @Test
    void zeroFeeMonthIsBilledAfterwards() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 0 WHERE id = ?", oldCfg);
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        assertThat(items("receivable")).isEmpty();

        String app = approved(switchTo(800, null, null, EFFECTIVE), FROM, null);

        Map<String, Object> bill = only(items("receivable"));
        assertThat(num(bill, "amount_cent")).isEqualTo(8_000L);
        assertThat(bill.get("source_id")).isEqualTo(adjustmentId(app, monthId()));
        assertThat(jdbc.queryForObject("SELECT ar_ap_item_id FROM single_bar_service_fee_months WHERE id = ?", String.class, monthId()))
                .isEqualTo(bill.get("id"));
        refundOk(t.get(0));
        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE origin_item_id = ? ORDER BY amount_cent", Long.class, bill.get("id")))
                .containsExactly(-8_000L, 4_000L);
    }

    // ================= SVC-R5 追溯之后退票 =================

    /** 重开 8000 付清后退一张：应付两行——退票 2500（SBF-TK、付账日规则 single_bar_service_fee）与追溯冲回 1500（retro_adjustment、reversal、collect）。 */
    @Test
    void refundAfterPaidReopenReturnsBothParts() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        pay(reopened(8_000L).get("id").toString(), 8_000L);

        String r1 = refundOk(t.get(0));

        List<Map<String, Object>> due = items("payable");
        assertThat(due).extracting(r -> num(r, "amount_cent")).containsExactlyInAnyOrder(2_500L, 1_500L);
        Map<String, Object> ticketDue = due.stream().filter(r -> num(r, "amount_cent") == 2_500L).findFirst().orElseThrow();
        assertThat(ticketDue.get("id")).isEqualTo("arap_sbf_tk_" + r1);
        assertThat(ticketDue.get("source_id")).isEqualTo(r1);
        assertThat(route(ticketDue.get("id"))).isEqualTo("single_bar_service_fee");
        Map<String, Object> retroDue = due.stream().filter(r -> num(r, "amount_cent") == 1_500L).findFirst().orElseThrow();
        assertThat((String) retroDue.get("display_label")).contains("追溯冲回");
        assertThat(route(retroDue.get("id"))).isEqualTo("retro_adjustment");
        assertThat(jdbc.queryForMap("SELECT entry, base_side FROM settlement_config_retro_ledger WHERE ar_ap_item_id = ?", retroDue.get("id")).values())
                .containsExactly("reversal", "collect");
        assertThat(adjustment(r1)).containsExactly(4_000L, 1_500L, -1_500L);

        String r2 = refundOk(t.get(1));
        assertThat(items("payable")).extracting(r -> num(r, "amount_cent")).containsExactlyInAnyOrder(2_500L, 1_500L, 2_500L, 1_500L);
        events.publishEvent(new TicketRewardFacts.Refunded(r2));
        assertThat(items("payable")).hasSize(4);
    }

    /** 重开 8000 没付：退一张只冲小（冲正 −8000、重述 4000 到期日同 8000 那张、有付款时点），没有应付；再退一张净额 0。 */
    @Test
    void refundWhileReopenedUnpaidOnlyCuts() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        Map<String, Object> reopened = reopened(8_000L);

        String r1 = refundOk(t.get(0));

        assertThat(items("payable")).isEmpty();
        Map<String, Object> restated = jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE origin_item_id = ? AND amount_cent > 0", reopened.get("id"));
        assertThat(num(restated, "amount_cent")).isEqualTo(4_000L);
        assertThat(restated.get("due_date")).isEqualTo(reopened.get("due_date"));
        assertThat(scheduleOf(restated.get("id"))).isEqualTo(scheduleOf(reopened.get("id")));
        assertThat(adjustment(r1).get(2)).isEqualTo(-1_500L);

        refundOk(t.get(1));
        assertThat(items("payable")).isEmpty();
        assertThat(net("receivable")).isZero();
    }

    /** 原 5000 已付、补收 3000 没付：退一张先冲掉补收、应付退票 1000、没有追溯冲回行；再退一张 2500＋1500，应付合计 5000＝已付。 */
    @Test
    void refundWithSupplementUnpaid() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 5_000L);
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        String supplement = items("receivable").stream().filter(r -> !original.equals(r.get("id"))).findFirst().orElseThrow().get("id").toString();

        String r1 = refundOk(t.get(0));

        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE origin_item_id = ?", Long.class, supplement)).containsExactly(-3_000L);
        assertThat(items("payable")).extracting(r -> List.of(r.get("id"), num(r, "amount_cent"))).containsExactly(List.of("arap_sbf_tk_" + r1, 1_000L));
        assertThat(adjustment(r1)).containsExactly(1_000L, 0L, -1_500L);

        refundOk(t.get(1));
        assertThat(items("payable")).extracting(r -> num(r, "amount_cent")).containsExactlyInAnyOrder(1_000L, 2_500L, 1_500L);
    }

    /** 以前往下追（14000→7000 已付、应退 7000）后退一张：只列退票一行 3500，没有追溯冲回行；carried ＋3500（2026-12-02 SVC-Q1）。 */
    @Test
    void refundAfterLoweredRate() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        List<String> t = sell(2, 140_000L, sold(10, 12));
        postMonth();
        pay(only(items("receivable")).get("id").toString(), 14_000L);
        approved(switchTo(500, null, null, EFFECTIVE), FROM, null);

        String r1 = refundOk(t.get(0));

        assertThat(items("payable")).extracting(r -> num(r, "amount_cent")).containsExactlyInAnyOrder(7_000L, 3_500L);
        assertThat(items("receivable")).hasSize(1);
        assertThat(adjustment(r1)).containsExactly(3_500L, 0L, 3_500L);
    }

    // ================= SVC-R7 分红、主体收入与主体利润 =================

    /**
     * 重开 8000（执行月晚于计费月）：计费月只剩原 5000、执行月单列追溯 3000；执行月退一张 → 计费月仍 5000，执行月（退票调整 −2500、追溯 3000、冲回 −1500）；
     * 再退一张 → 计费月仍 5000，执行月（−5000、3000、−3000）；该申请已冲回依次 15.00、30.00 元，不含退票调整。第十八批 DU 段第 517 条按新口径改期望（附一类比
     * 追-124「算退票当月；现在退票改回原月的旧毛病登记」、BSM:1761「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）：原锁定费那部分不再改回计费月，
     * 旧期望计费月 2500、0 作废。
     */
    @Test
    void carriedMonthsAfterReopen() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        String app = approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        YearMonth exec = fees.businessMonth(f.project, bar, Instant.now());

        assertThat(carried(SOLD, exec)).containsExactly("5000", "0", line("追溯补收", 3_000L));
        refundOk(t.get(0));
        assertThat(carried(SOLD, exec)).containsExactly("5000", "0", line("退票调整", -2_500L), line("追溯补收", 3_000L), line("追溯冲回", -1_500L));
        assertThat(f.detail(app).path("reversed_cent").asLong()).isEqualTo(1_500L);
        refundOk(t.get(1));
        assertThat(carried(SOLD, exec)).containsExactly("5000", "0", line("退票调整", -5_000L), line("追溯补收", 3_000L), line("追溯冲回", -3_000L));
        assertThat(f.detail(app).path("reversed_cent").asLong()).isEqualTo(3_000L);
    }

    /**
     * 往下追已付（14000 → 7000）：计费月仍 14000、执行月追溯退回 −7000；执行月退一张 → 计费月仍 14000，执行月（退票调整 −7000、追溯 −7000、冲回 ＋3500），
     * 两个月合计 3500＝剩下那张追溯后的费。第十八批 DU 段第 517 条按新口径改期望（附一类比追-124、BSM:1761），旧期望计费月 7000 作废。
     */
    @Test
    void carriedMonthsAfterLoweredRate() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        List<String> t = sell(2, 140_000L, sold(10, 12));
        postMonth();
        pay(only(items("receivable")).get("id").toString(), 14_000L);
        approved(switchTo(500, null, null, EFFECTIVE), FROM, null);
        YearMonth exec = fees.businessMonth(f.project, bar, Instant.now());

        assertThat(carried(SOLD, exec)).containsExactly("14000", "0", line("追溯退回", -7_000L));
        refundOk(t.get(0));
        assertThat(carried(SOLD, exec)).containsExactly("14000", "0", line("退票调整", -7_000L), line("追溯退回", -7_000L), line("追溯冲回", 3_500L));
    }

    /** 执行月就是计费月（当月没出账、月中执行）：不改计（carried 0），当月合计 16800、没有单列行；分红正式单主行说明「其中追溯 68.00 元」。 */
    @Test
    void sameMonthRetroStaysInBillingMonth() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000, monthly_cap_amount_cent = 10000 WHERE id = ?", oldCfg);
        YearMonth now = currentMonthSale(2, 140_000L);

        approved(switchTo(1200, null, 20_000L, now.atDay(2)), now.atDay(1), null);

        assertThat(jdbc.queryForObject("SELECT carried_cent FROM single_bar_service_fee_adjustments WHERE month_id = ?", Long.class, monthId()))
                .isZero();
        assertThat(carried(now, now)).containsExactly("16800", "16800");
        assertThat(dividendServiceFeeLine(now)).startsWith("-16800|").contains("其中追溯 68.00 元");
    }

    /** 执行月就是计费月、往下追（10% 改 5%，当月没出账）：分红正式单主行说明里的追溯带负号「其中追溯 -70.00 元」。 */
    @Test
    void sameMonthLoweredRateKeepsSign() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        YearMonth now = currentMonthSale(2, 140_000L);

        approved(switchTo(500, null, null, now.atDay(2)), now.atDay(1), null);

        assertThat(dividendServiceFeeLine(now)).startsWith("-7000|").contains("其中追溯 -70.00 元");
    }

    /**
     * 重开 8000 后：门票综合服务费归属的娱乐平台公司 2013-09 收入「单一酒吧门票综合服务费」仍 5000，执行当月另一条 3000 写「所属 2013 年 9 月」；
     * 酒吧经营主体执行当月成本 expense_ticket_service_fee_retro 3000。第十八批 DU 段第 517 条（附一类比追-124、追-61；JDU-06）：执行当月再跨月退一张——
     * 计费月收入仍 5000，执行当月另一条退票调整 −2500 写所属月；酒吧经营主体执行当月成本单列退票调整 −2500，追溯项 3000＋冲回 −1500＝1500。
     */
    @Test
    void entityIncomeAndProfitRetroLines() throws Exception {
        String platformCo = entity("pf", "娱乐平台公司");
        String barCo = entity("bc", "蓝调酒吧经营公司");
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'ticket_service_fee', ?, 'entity', 'active', 'tester', DATE '2013-01-01')", "rsa_sv395_" + f.s, f.project, platformCo);
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", barCo, bar);
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        YearMonth exec = fees.businessMonth(f.project, bar, Instant.now());
        monthReady(exec);

        assertThat(income(platformCo, SOLD)).contains("ticket|5000|单一酒吧门票综合服务费");
        assertThat(income(platformCo, exec)).contains("ticket|3000|单一酒吧门票综合服务费追溯调整（所属 2013 年 9 月）");
        assertThat(profits.profit(barCo, exec, exec).costItems()).extracting(c -> c.costType() + "|" + c.amountCent())
                .contains("expense_ticket_service_fee_retro|3000");

        refundOk(t.get(0));

        assertThat(income(platformCo, SOLD)).contains("ticket|5000|单一酒吧门票综合服务费");
        assertThat(income(platformCo, exec)).contains("ticket|-2500|单一酒吧门票综合服务费退票调整（所属 2013 年 9 月）",
                "ticket|-1500|单一酒吧门票综合服务费追溯冲回（所属 2013 年 9 月）");
        assertThat(profits.profit(barCo, exec, exec).costItems()).extracting(c -> c.costType() + "|" + c.amountCent())
                .contains("expense_ticket_service_fee_refund_adjust|-2500", "expense_ticket_service_fee_retro|1500")
                .noneMatch(c -> c.startsWith("expense_ticket_service_fee|"));
    }

    // ================= SVC-R8 开票 =================

    /** 原 5000 与补收 3000 都付清、两组各已开票后退一张：sbf 组应开 2500、sbfr 组 1500，两组都进已超开（各超 2500、1500）。 */
    @Test
    void invoiceRefundAfterRetro() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 5_000L);
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        pay(items("receivable").stream().filter(r -> !original.equals(r.get("id"))).findFirst().orElseThrow().get("id").toString(), 3_000L);
        issued("sbf:", 5_000L);
        issued("sbfr:", 3_000L);
        assertThat(groupDue("sbf:")).isEqualTo(5_000L);
        assertThat(groupDue("sbfr:")).isEqualTo(3_000L);

        refundOk(t.get(0));

        assertThat(groupDue("sbf:")).isEqualTo(2_500L);
        assertThat(groupDue("sbfr:")).isEqualTo(1_500L);
        assertThat(overIssued()).containsExactlyInAnyOrder("sbf:|2500|2500", "sbfr:|1500|1500");
    }

    /** 1202-R2（PGM:498）：服务费 2014 年换了公司，补开的 2013-09 原单与 2014-02 才入账的追溯补收都由计费月那家公司开。 */
    @Test
    void lateInvoicesAreIssuedByTheCompanyOfTheBillingMonth() throws Exception {
        String former = entity("pf", "原服务费公司");
        String current = entity("pn", "新服务费公司");
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " activated_at, updated_at) VALUES (?, ?, 'ticket_service_fee', ?, 'entity', 'inactive', 'tester', DATE '2013-01-01', DATE '2014-01-01'),"
                + " (?, ?, 'ticket_service_fee', ?, 'entity', 'active', 'tester', DATE '2014-01-01', DATE '2014-01-01')", "rsa_sv395_o_" + f.s, f.project,
                former, "rsa_sv395_n_" + f.s, f.project, current);
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        pay(original, 5_000L);
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        pay(items("receivable").stream().filter(r -> !original.equals(r.get("id"))).findFirst().orElseThrow().get("id").toString(), 3_000L);
        jdbc.update("UPDATE single_bar_service_fee_adjustments SET accounting_period = '2014-02' WHERE month_id = ?", monthId());
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (f.project.equals(g.projectId())) {
                ledgerInvoices.generate(g, "tester");
            }
        }
        assertThat(jdbc.queryForList("SELECT ledger_source || ':' || amount_cent || ':' || subject_entity_id FROM settlement_invoice_items WHERE project_id = ?",
                String.class, f.project)).containsExactlyInAnyOrder("single_bar_service_fee:5000:" + former, "single_bar_service_fee_retro:3000:" + former);
    }

    /** 往下追（14000 已开票，追到 7000）：sbf 组应开 7000、进已超开（超 7000，待红冲）；没有 sbfr 组。 */
    @Test
    void invoiceLoweredRate() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));
        postMonth();
        pay(only(items("receivable")).get("id").toString(), 14_000L); // 第十八批 DN 段 617-R2：原账单按已收出，先收齐（期望值不变）
        issued("sbf:", 14_000L);

        approved(switchTo(500, null, null, EFFECTIVE), FROM, null);

        assertThat(groupDue("sbf:")).isEqualTo(7_000L);
        assertThat(groupDue("sbfr:")).isNull();
        assertThat(overIssued()).containsExactly("sbf:|7000|7000");
    }

    /**
     * 没出账合进月账单 16800（执行月晚于计费月）：sbfr 组期间＝执行月首日；第十八批 DN 段第 617 条 617-R2（改-6「内部往来各类改成与积分月账单同口径」；
     * BSM:1750）起 sbf 组也按已收——没收时两组都为 0，收齐 16800 后 sbf 10000、sbfr 6800。
     */
    @Test
    void invoiceOpenMonthCombined() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000, monthly_cap_amount_cent = 10000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));
        approved(switchTo(1200, null, 20_000L, EFFECTIVE), FROM, null);
        postMonth();
        YearMonth exec = fees.businessMonth(f.project, bar, Instant.now());

        assertThat(groupDue("sbf:")).isZero();
        assertThat(groupDue("sbfr:")).isZero();
        assertThat(jdbc.queryForObject("SELECT g.period_start FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.group_key = ?",
                LocalDate.class, "sbfr:" + monthId())).isEqualTo(exec.atDay(1));
        pay(only(items("receivable")).get("id").toString(), 16_800L);
        assertThat(groupDue("sbf:")).isEqualTo(10_000L);
        assertThat(groupDue("sbfr:")).isEqualTo(6_800L);
    }

    // ================= SVC-R6 商户看得到 =================

    /** 冲小后酒吧账号看门票分账：原账单与重述后的待付 7000 两行，重述行异议截止同原行。 */
    @Test
    void merchantSeesNewOutstanding() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));
        postMonth();
        String original = only(items("receivable")).get("id").toString();
        approved(switchTo(500, null, null, EFFECTIVE), FROM, null);
        String restated = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE origin_item_id = ? AND amount_cent > 0", String.class, original);
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 hour' WHERE counterparty_id = ?", bar);
        RequestPostProcessor shop = f.staffs.staff("usr_sv395_shop_" + f.s, "staff", null, bar, "merchant.billing.view",
                "merchant.portal.settlement.view");

        JsonNode listed = f.read(mockMvc.perform(get("/api/v1/merchant-portal/ticket-settlements").with(shop)).andExpect(status().isOk()))
                .path("data");

        assertThat(listed.findValuesAsText("ar_ap_item_id")).containsExactlyInAnyOrder(original, restated);
        for (JsonNode row : listed) {
            assertThat(row.path("objection_deadline").asText()).isEqualTo(scheduleOf(original).get(1));
        }
    }

    /** 冲小抄来的付款时点行不再发出账短信：只多出原账单一条。 */
    @Test
    void noExtraStatementSms() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", oldCfg);
        sell(2, 140_000L, sold(10, 12));
        postMonth();
        approved(switchTo(500, null, null, EFFECTIVE), FROM, null);
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() + interval '1 day' WHERE counterparty_id = ?", bar);
        int others = notice.notifyVisibleStatements(Instant.now());
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 hour' WHERE counterparty_id = ?", bar);

        assertThat(notice.notifyVisibleStatements(Instant.now()) - others).as("原账单一条，重述行不发").isEqualTo(1);
    }

    /** 综合账单（到出账日后）：2013-09 的门票综合服务费 0 且注明已作废重开在哪个月；执行月单独一行作废重开 8000 写所属原月。 */
    @Test
    void feeStatement() throws Exception {
        sell(2, 100_000L, sold(10, 12));
        postMonth();
        approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        YearMonth exec = fees.businessMonth(f.project, bar, Instant.now());
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 hour' WHERE counterparty_id = ?", bar);

        JsonNode sold = feeLines("2013-09");
        JsonNode line = line(sold, "门票综合服务费（原账单已作废，重开在 " + RetroText.month(exec));
        assertThat(line.path("amount_cent").asLong()).isZero();
        JsonNode now = feeLines(exec.toString());
        assertThat(line(now, "单店门票综合服务费（" + REOPEN + "30.00 元）（所属 2013 年 9 月）").path("amount_cent").asLong()).isEqualTo(8_000L);
    }

    // ================= SVC-R9 看每张票 =================

    /** 提交后按月看每张票：票号、卖出日、实付、原费→新费、原来那版、锁封顶的那张；执行后与提交时一致；无查看权 403、范围外 404、商户 403。 */
    @Test
    void ticketsBeforeAndAfter() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        String app = submitted(f.staff, switchTo(800, null, null, EFFECTIVE), FROM, null).path("id").asText();
        String path = "/retro-applications/" + app + "/service-fee-months/" + monthId() + "/tickets";

        JsonNode before = f.read(f.get(f.staff, path).andExpect(status().isOk())).path("data");
        assertThat(before.path("total").asInt()).isEqualTo(2);
        assertThat(before.path("items")).extracting(i -> List.of(i.path("ticket_no").asText(), i.path("sold_on").asText(), i.path("base_cent").asLong(),
                        i.path("original_fee_cent").asLong(), i.path("retro_fee_cent").asLong(), i.path("original_label").asText(),
                        i.path("locks_month_cap").asBoolean(), i.path("refunded").asBoolean()))
                .containsExactly(List.of(t.get(0), "2013-09-10", 50_000L, 2_500L, 4_000L, "5%", true, false),
                        List.of(t.get(1), "2013-09-10", 50_000L, 2_500L, 4_000L, "5%", false, false));

        RequestPostProcessor noView = f.staffs.staff("usr_sv395_nv_" + f.s, "staff", f.project, null, "settlement.config.manage");
        f.isolated(() -> f.get(noView, path)).andExpect(status().isForbidden());
        String elsewhere = "prj_sv395o_" + f.s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '别的综合体', 'active', now(), now())",
                elsewhere);
        RequestPostProcessor outside = f.staffs.staff("usr_sv395_out_" + f.s, "staff", elsewhere, null, "settlement.config.view");
        f.isolated(() -> f.get(outside, path)).andExpect(status().isNotFound());
        RequestPostProcessor shop = f.staffs.staff("usr_sv395_m_" + f.s, "staff", null, bar, "settlement.config.view");
        f.isolated(() -> f.get(shop, path)).andExpect(status().isForbidden());

        f.approve(review(app));
        JsonNode after = f.read(f.get(f.staff, path).andExpect(status().isOk())).path("data");
        assertThat(after.path("items")).isEqualTo(before.path("items"));
    }

    /** 执行后整张退一张：该行 refunded 为真，金额仍是执行时的数。 */
    @Test
    void afterRefund() throws Exception {
        List<String> t = sell(2, 100_000L, sold(10, 12));
        String app = approved(switchTo(800, null, null, EFFECTIVE), FROM, null);
        refundOk(t.get(0));

        JsonNode items = f.read(f.get(f.staff, "/retro-applications/" + app + "/service-fee-months/" + monthId() + "/tickets")
                .andExpect(status().isOk())).path("data").path("items");

        assertThat(items).extracting(i -> List.of(i.path("ticket_no").asText(), i.path("retro_fee_cent").asLong(), i.path("refunded").asBoolean()))
                .containsExactly(List.of(t.get(0), 4_000L, true), List.of(t.get(1), 4_000L, false));
    }

    // ---------- 夹具 ----------

    /** 门票综合服务费的重算器（旧码没有，取不到即断言失败）。 */
    private SettlementConfigRetroRecalculator recalculator() {
        return recalculators.stream().filter(r -> "comprehensive_service_fee".equals(r.configType())).findFirst()
                .orElseThrow(() -> new AssertionError("没有门票综合服务费的追溯重算器"));
    }

    private String notice(String app, String merchant) {
        return recalculator().merchantNotice(app, merchant);
    }

    /** 按名调重算器上本块新加的方法（旧码编译得过）。 */
    private Object call(String method, Object... args) throws Exception {
        Class<?>[] types = new Class<?>[args.length];
        java.util.Arrays.fill(types, String.class);
        return SettlementConfigRetroRecalculator.class.getMethod(method, types).invoke(recalculator(), args);
    }

    private static String adjustmentId(String app, String month) {
        return "sbfr_" + Hashing.idempotencyCode(app + "|" + month);
    }

    /** 本综合体本酒吧一版服务费（ticketType 空＝酒吧通用）。 */
    private String config(String ticketType, int bps, Long fixed, Long cap, String status, LocalDate effective) {
        String id = "csfc_sv395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, effective_from) VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?)""",
                id, f.project, bar, ticketType, bps, fixed, cap, status, effective);
        return id;
    }

    /** 停掉本酒吧现行的、换上新一版（本票种）。 */
    private String switchTo(int bps, Long fixed, Long cap, LocalDate effective) {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE merchant_id = ? AND status = 'active'", bar);
        return config(type, bps, fixed, cap, "active", effective);
    }

    private static Instant sold(int day, int hour) {
        return at(SOLD.atDay(day), hour);
    }

    /** 售出并出票（照 SingleBarServiceFeeJdbcIntegrationTests）：出票事实发布后由结算域逐票锁定；票号与编号相同、按售出先后递增。 */
    private List<String> sell(int quantity, long amountCent, Instant paidAt) {
        String order = String.format("o_sv395_%03d_%s", ++seq, f.s);
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,
                    created_at, updated_at, project_id, bar_id, paid_at) VALUES (?, ?, ?, ?, 'miniapp', ?, 'paid', 'issued', 'created', ?, ?, ?, ?, ?)""",
                order, order, type, quantity, amountCent, at, at, f.project, bar, at);
        List<String> tickets = new ArrayList<>();
        for (int i = 1; i <= quantity; i++) {
            String ticket = order + "_t" + i;
            jdbc.update("""
                    INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, status, created_at, updated_at, bar_id)
                    VALUES (?, ?, ?, ?, ?, 'active', ?, ?, ?)""", ticket, ticket, order, type, i, at, at, bar);
            jdbc.update("""
                    INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,
                        total_times, used_times, status, valid_from, valid_to, created_at, updated_at, allocated_revenue_cent, parent_ticket_id,
                        slot_index, bar_id) VALUES (?, ?, ?, ?, ?, 'bar_entry', 1, 0, 'active', ?, ?, ?, ?, 30000, ?, 1, ?)""",
                    ticket + "_e", type, order, template, ticket + "_e", at, Timestamp.from(paidAt.plusSeconds(86_400L * 30)), at, at, ticket, bar);
            tickets.add(ticket);
        }
        events.publishEvent(new TicketRewardFacts.Issued(order));
        return tickets;
    }

    /** 整张退款已批准、权益已冻结，财务按前端请求确认拨付 → 退款成功（照 SingleBarServiceFeeJdbcIntegrationTests）。 */
    private String refundOk(String ticket) throws Exception {
        String order = jdbc.queryForObject("SELECT order_id FROM ticket_instances WHERE id = ?", String.class, ticket);
        long amount = jdbc.queryForObject("SELECT base_cent FROM single_bar_service_fee_tickets WHERE parent_ticket_id = ?", Long.class, ticket);
        String refund = "r_sv395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at, updated_at)
                VALUES (?, ?, ?, '客人使用前申请退票', 'original', 'approved', 'sv395-requester', now(), now())""", refund, order, amount);
        jdbc.update("""
                INSERT INTO ticket_refund_lines (id, refund_id, order_id, entitlement_id, entitlement_type, line_type, refund_amount_cent,
                    remaining_times_before, used_times_before, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'bar_entry', 'entitlement', ?, 1, 0, 'approved', now(), now())""", refund + "_l", refund, order, ticket + "_e", amount);
        jdbc.update("UPDATE issued_entitlements SET status = 'refunded' WHERE id = ?", ticket + "_e");
        jdbc.update("UPDATE ticket_instances SET status = 'refunded' WHERE id = ?", ticket);
        PaymentConfirmationFixture.approved(jdbc, "ticket_refund", refund, amount, "ticket_refund");
        mockMvc.perform(post("/api/v1/ticketing/refunds/" + refund + "/confirm-payout").with(refunder).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\": \"sv395-payout-" + refund + "\", \"reason\": \"已原路退回客人\"}"))
                .andExpect(status().isOk());
        return refund;
    }

    private String postMonth() {
        TestSecurityActors.asPlatformAdmin();
        String bill = settlement.settleMonth(f.project, SOLD);
        posting.postBill(bill);
        return bill;
    }

    private ResultActions submit(RequestPostProcessor who, String config, LocalDate from, LocalDate to) throws Exception {
        return mockMvc.perform(post(RouteFeeRetroFixture.BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "comprehensive_service_fee", "config_id": "%s", "retro_from": "%s", "retro_to": %s,
                 "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(f.key(), config, from, to == null ? "null" : "\"" + to + "\"", f.evidence)));
    }

    private JsonNode submitted(RequestPostProcessor who, String config, LocalDate from, LocalDate to) throws Exception {
        return f.read(submit(who, config, from, to).andExpect(status().isOk())).path("data");
    }

    /** 员工提交、最高权限经统一审批批准（批准即执行）。返回申请编号。 */
    private String approved(String config, LocalDate from, LocalDate to) throws Exception {
        String app = submitted(f.staff, config, from, to).path("id").asText();
        f.approve(review(app));
        assertThat(f.appStatus(app)).isEqualTo("executed");
        return app;
    }

    private String review(String app) {
        return jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
    }

    private String monthId() {
        return jdbc.queryForObject("SELECT id FROM single_bar_service_fee_months WHERE bar_merchant_id = ? ORDER BY billing_month LIMIT 1", String.class,
                bar);
    }

    private List<String> ticketNos(String app) throws Exception {
        List<String> out = new ArrayList<>();
        for (String month : jdbc.queryForList("SELECT document_id FROM settlement_config_retro_items WHERE application_id = ? AND document_type ="
                + " 'single_bar_service_fee_month'", String.class, app)) {
            f.read(f.get(master(), "/retro-applications/" + app + "/service-fee-months/" + month + "/tickets").andExpect(status().isOk()))
                    .path("data").path("items").forEach(i -> out.add(i.path("ticket_no").asText()));
        }
        return out;
    }

    private List<Map<String, Object>> items(String direction) {
        return jdbc.queryForList("SELECT * FROM ar_ap_items WHERE direction = ? AND source_type = 'single_bar_service_fee' AND counterparty_id = ?"
                + " ORDER BY created_at, id", direction, bar);
    }

    private long net(String direction) {
        return items(direction).stream().mapToLong(r -> num(r, "amount_cent")).sum();
    }

    private Map<String, Object> row(Object id) {
        return jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE id = ?", id);
    }

    /** 追溯新开的那张（来源为调整编号、正额、不是重述行）。 */
    private Map<String, Object> reopened(long amount) {
        return jdbc.queryForMap("""
                SELECT * FROM ar_ap_items WHERE counterparty_id = ? AND direction = 'receivable' AND source_type = 'single_bar_service_fee'
                   AND source_id LIKE 'sbfr%' AND origin_item_id IS NULL AND amount_cent = ?""", bar, amount);
    }

    private int children(String id) {
        return jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE origin_item_id = ?", Integer.class, id);
    }

    private void pay(String id, long cent) {
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = ?, unpaid_amount_cent = amount_cent - ?,"
                + " status = CASE WHEN amount_cent = ? THEN 'settled' ELSE 'partial_paid' END WHERE id = ?", cent, cent, cent, id);
    }

    /** 台账一行：base_side、retro_cent、原月。 */
    private List<Object> ledger(Object itemId) {
        Map<String, Object> r = jdbc.queryForMap("SELECT base_side, retro_cent, array_to_string(original_months, ',') AS months"
                + " FROM settlement_config_retro_ledger WHERE ar_ap_item_id = ?", itemId);
        List<Object> out = new ArrayList<>();
        out.add(r.get("base_side"));
        out.add(r.get("retro_cent") == null ? null : ((Number) r.get("retro_cent")).longValue());
        out.add(r.get("months"));
        return out;
    }

    /** 付款时点行：billing_period_start、objection_deadline、visible_at、scheduled_due_date。 */
    private List<String> scheduleOf(Object itemId) {
        Map<String, Object> r = jdbc.queryForMap("SELECT billing_period_start::text AS b, objection_deadline::text AS o, visible_at::text AS v,"
                + " scheduled_due_date::text AS d FROM internal_payable_schedules WHERE ar_ap_item_id = ?", itemId);
        return List.of(String.valueOf(r.get("b")), String.valueOf(r.get("o")), String.valueOf(r.get("v")), String.valueOf(r.get("d")));
    }

    private String route(Object itemId) {
        return jdbc.queryForObject("SELECT route FROM internal_payable_schedules WHERE ar_ap_item_id = ?", String.class, itemId);
    }

    /** 退票调整行：refund_due_cent、retro_due_cent、carried_cent。 */
    private List<Long> adjustment(String refund) {
        return jdbc.queryForMap("SELECT refund_due_cent, retro_due_cent, carried_cent FROM single_bar_service_fee_adjustments WHERE refund_id = ?",
                refund).values().stream().map(o -> ((Number) o).longValue()).toList();
    }

    private JsonNode feeLines(String month) throws Exception {
        RequestPostProcessor shop = f.staffs.staff("usr_sv395_fs_" + (++seq) + "_" + f.s, "staff", null, bar, "merchant.billing.view");
        return f.read(mockMvc.perform(get("/api/v1/merchant-portal/fee-statement").param("month", month).with(shop)).andExpect(status().isOk()))
                .path("data").path("bill").path("lines");
    }

    private static JsonNode line(JsonNode lines, String namePrefix) {
        for (JsonNode l : lines) {
            if (l.path("fee_name").asText().startsWith(namePrefix)) {
                return l;
            }
        }
        throw new AssertionError("综合账单没有「" + namePrefix + "」开头的行：" + lines);
    }

    /**
     * 计费月、执行月各自的服务费合计（barTotal），再接执行月分红单上的改计各行「说明|金额」（DividendRepository.listSingleBarServiceFeeRetro，即 barRetroLines
     * 按（所属月、种类）各一行；第十八批 DU 段第 517 条起种类为退票调整、追溯、追溯冲回）。
     */
    private List<String> carried(YearMonth billing, YearMonth exec) {
        List<String> out = new ArrayList<>();
        out.add(String.valueOf(fees.barTotal(bar, billing.atDay(1), billing.atEndOfMonth())));
        out.add(String.valueOf(fees.barTotal(bar, exec.atDay(1), exec.atEndOfMonth())));
        dividends.listSingleBarServiceFeeRetro(bar, exec.atDay(1), exec.atEndOfMonth()).forEach(l -> out.add(l.note() + "|" + l.amountCent()));
        return out;
    }

    /** 计费月 2013-09 的一行改计「说明|金额」。 */
    private static String line(String kind, long cent) {
        return "门票综合服务费" + kind + "（所属 2013 年 9 月）|" + cent;
    }

    /** 在执行当月（现在所属该酒吧营业日的月）1 日中午卖票，并把那天标最终（1 日就是建档当天时执行前要查）；返回该月。 */
    private YearMonth currentMonthSale(int quantity, long amountCent) {
        YearMonth now = fees.businessMonth(f.project, bar, Instant.now());
        sell(quantity, amountCent, at(now.atDay(1), 12));
        DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, now.atDay(1), now.atDay(1));
        return now;
    }

    /** 整月标最终，另补一张该月已确认的空票务分账单（分红正式单、主体收入都要求当月分账已确认）。 */
    private void monthReady(YearMonth month) {
        DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, month.atDay(1), month.atEndOfMonth());
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed') ON CONFLICT DO NOTHING",
                "sb_sv395_" + month + "_" + f.s, f.project, month.atDay(1), month.atEndOfMonth());
    }

    /** 该酒吧该月分红正式单（月度方案只收门票域，分红页期间作业的真实请求）上门票综合服务费那一行「金额|说明」。 */
    private String dividendServiceFeeLine(YearMonth month) throws Exception {
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_sv395_principal', 6000, 'monthly', 'ticket',"
                + " TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_sv395_" + f.s, bar);
        monthReady(month);
        RequestPostProcessor finance = f.staffs.staff("usr_sv395_div_" + f.s, "platform_admin", null, null, "finance.dividend.manage",
                "finance.dividend.view");
        JsonNode data = f.read(mockMvc.perform(post("/api/v1/finance/dividends/statements/compute").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"sv395-div-" + f.s + "\",\"period_label\":\"" + month
                                + "\",\"kind\":\"official\",\"merchant_id\":\"" + bar + "\"}"))
                .andExpect(status().isOk())).path("data");
        assertThat(data.path("computed")).as(data.toString()).hasSize(1);
        return only(jdbc.queryForList("SELECT amount_cent || '|' || detail FROM dividend_statement_lines WHERE statement_id = ?"
                + " AND line_type = 'expense_ticket_service_fee'", String.class, data.path("computed").get(0).path("id").asText()));
    }

    private String entity(String key, String name) {
        String id = "be_sv395_" + key + "_" + f.s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name + f.s);
        return id;
    }

    private List<String> income(String entity, YearMonth month) {
        return incomes.income(entity, month).stream().map(i -> i.incomeType() + "|" + i.amountCent() + "|" + i.source()).toList();
    }

    /** 该计费月开票组（sbf: 原月、sbfr: 追溯补收）的应开额；没有这一组为空。 */
    private Long groupDue(String prefix) {
        return jdbc.queryForList("SELECT g.due_cent FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.group_key = ?", Long.class,
                prefix + monthId()).stream().findFirst().orElse(null);
    }

    /** 该计费月开票组已开票 cent（占额），期间取组的；开票主体名＝组前缀＋本用例后缀，供已超开里认出。 */
    private void issued(String prefix, long cent) {
        LocalDate period = jdbc.queryForObject("SELECT g.period_start FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.group_key = ?",
                LocalDate.class, prefix + monthId());
        jdbc.update("INSERT INTO settlement_invoice_items (id, project_id, period_start, period_end, income_type, subject_name, invoice_item_name,"
                + " amount_cent, status, ledger_source, ledger_group_key) VALUES (?, ?, ?, ?, 'ticket', ?, '服务费', ?, 'issued', ?, ?)",
                "sii_sv395_" + prefix.replace(":", "") + "_" + f.s, f.project, period, YearMonth.from(period).atEndOfMonth(), prefix + f.s, cent,
                "sbf:".equals(prefix) ? "single_bar_service_fee" : "single_bar_service_fee_retro", prefix + monthId());
    }

    /** 开票汇总「已超开」里本用例那几组「组前缀|应开|超出」（真实请求）。 */
    private List<String> overIssued() throws Exception {
        RequestPostProcessor viewer = f.staffs.staff("usr_sv395_inv_" + (++seq) + "_" + f.s, "staff", f.project, null, "settlement.invoice.view");
        JsonNode over = f.read(mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", f.project).with(viewer))
                .andExpect(status().isOk())).path("data").path("over_issued");
        List<String> out = new ArrayList<>();
        over.forEach(o -> {
            String subject = o.path("subject_name").asText();
            if (subject.endsWith(f.s)) {
                out.add(subject.substring(0, subject.length() - f.s.length()) + "|" + o.path("due_amount_cent").asLong() + "|"
                        + o.path("over_issued_cent").asLong());
            }
        });
        return out;
    }

    private static List<Long> money(Map<String, Object> row) {
        return List.of(num(row, "amount_cent"), num(row, "paid_amount_cent"), num(row, "unpaid_amount_cent"));
    }

    private static <T> T only(List<T> rows) {
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private static JsonNode only(JsonNode rows) {
        assertThat(rows.size()).as("恰一行：%s", rows).isEqualTo(1);
        return rows.get(0);
    }

    private static long num(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }
}
