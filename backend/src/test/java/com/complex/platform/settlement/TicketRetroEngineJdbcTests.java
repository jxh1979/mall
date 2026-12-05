package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.ticketing.SettlementSettledEvent;
import com.complex.platform.ticketing.VerificationReversedEvent;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;

/**
 * 第十八批 DH 段第 395 条 E1-R10、E1-R4 ②：票务固化额追溯的月结引擎——执行月的单上按申请写差额行（原月不动），到期未核销按业态归行，
 * 过账经 RetroLedger 挂往来，前面月份没出单的列出来；生产口径的平台单同样认。
 *
 * <p>夹具照 SettlementPassPerTicketEngineTests：池快照直插、核销走真实结算消费者、月结走真实引擎；差额行与申请行（executed）直插。
 * 非 @Transactional（消费者 REQUIRES_NEW），@AfterEach 清理。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class TicketRetroEngineJdbcTests {

    private static final YearMonth NOV = YearMonth.of(2015, 11);
    private static final YearMonth DEC = YearMonth.of(2015, 12);
    private static final YearMonth JAN = YearMonth.of(2016, 1);
    private static final YearMonth P_MAR = YearMonth.of(2007, 3);
    private static final YearMonth P_APR = YearMonth.of(2007, 4);
    private static final Instant AT = NOV.atDay(12).atTime(13, 0).toInstant(ZoneOffset.UTC);
    private static final Instant DEC_05 = Instant.parse("2015-12-05T02:00:00Z");
    private static final Instant DEC_10 = Instant.parse("2015-12-10T02:00:00Z");
    private static final Instant DEC_20 = Instant.parse("2015-12-20T02:00:00Z");
    private static final Instant JAN_08 = Instant.parse("2016-01-08T02:00:00Z");
    private static final Instant DEC_03 = Instant.parse("2015-12-03T02:00:00Z");
    private static final Instant DEC_08 = Instant.parse("2015-12-08T02:00:00Z");
    private static final Instant DEC_15 = Instant.parse("2015-12-15T02:00:00Z");
    private static final Instant DEC_25 = Instant.parse("2015-12-25T02:00:00Z");
    private static final String FACTORY = "tdsv_factory";

    @Autowired private SettlementSettledConsumer settled;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private TicketRetroEngine engine;
    @Autowired private SettlementPostingService posting;
    @Autowired private SettlementQueryService query;
    @Autowired private com.complex.platform.finance.EntityProfitService profits;
    @Autowired private com.complex.platform.finance.EntityIncomeService incomes;
    @Autowired private com.complex.platform.dividend.DividendRepository dividends;
    @Autowired private SettlementReversedConsumer reversedConsumer;
    @Autowired private JdbcTemplate jdbc;

    private final String key = Long.toHexString(System.nanoTime());
    private final String project = "prj_k3e_" + key;
    private final String ticketType = "tt_k3e_" + key;
    private final String template = "et_k3e_" + key;
    private final List<String> merchants = new ArrayList<>();
    private final List<String> apps = new ArrayList<>();
    private final List<String> entities = new ArrayList<>();
    /** 票|商户 → 入场核销编号（撤销用）。 */
    private final Map<String, String> uses = new java.util.HashMap<>();
    private int seq;

    @BeforeEach
    void setUp() {
        com.complex.platform.support.TestSecurityActors.asPlatformAdmin();
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, project);
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)
                VALUES (?, '追溯月结测试通票', 'fixed_price', FALSE, 'published', now(), now())""", ticketType);
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,
                    created_at, updated_at) VALUES (?, '入场', 'entry', 1, 0, 'active', now(), now())""", template);
    }

    @AfterEach
    void cleanup() {
        com.complex.platform.support.TestSecurityActors.clear();
        for (String app : apps) {
            jdbc.update("DELETE FROM settlement_bill_retro_lines WHERE application_id = ?", app);
            jdbc.update("DELETE FROM settlement_config_retro_ledger WHERE application_id = ?", app);
            jdbc.update("DELETE FROM ticket_retro_deltas WHERE application_id = ?", app);
            jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id = ?", app);
        }
        // 追溯补退钱路规则只在过账用例里配，用完连同推出的付账日清掉（别的用例要验「没配不许批」）。
        jdbc.update("DELETE FROM internal_payable_schedules WHERE route_rule_id = ?", "ipdr_k3e_" + key);
        jdbc.update("DELETE FROM internal_pay_day_rules WHERE id = ?", "ipdr_k3e_" + key);
        AppendOnlyTestBypass.updateOnTable(jdbc, "pass_gift_cost_variance_ledger", "trg_append_only_ud",
                "DELETE FROM pass_gift_cost_variance_ledger WHERE project_id = ?", project);
        AppendOnlyTestBypass.update(jdbc, "DELETE FROM settlement_transactions WHERE project_id = ?", project);
        String bills = "SELECT id FROM settlement_bills WHERE project_id = ? OR (project_id IS NULL AND period_start IN (?, ?))";
        Object[] args = {project, java.sql.Date.valueOf(P_MAR.atDay(1)), java.sql.Date.valueOf(P_APR.atDay(1))};
        for (String table : List.of("settlement_items", "settlement_bill_format_shares")) {
            jdbc.update("DELETE FROM " + table + " WHERE bill_id IN (" + bills + ")", args);
        }
        jdbc.update("DELETE FROM settlement_bills WHERE id IN (" + bills + ")", args);
        jdbc.update("DELETE FROM pass_pool_snapshots WHERE project_id = ?", project);
        jdbc.update("DELETE FROM issued_entitlements WHERE ticket_type_id = ?", ticketType);
        jdbc.update("DELETE FROM ticket_instances WHERE ticket_type_id = ?", ticketType);
        jdbc.update("DELETE FROM ticket_orders WHERE ticket_type_id = ?", ticketType);
        jdbc.update("DELETE FROM entitlement_templates WHERE id = ?", template);
        jdbc.update("DELETE FROM ticket_types WHERE id = ?", ticketType);
        jdbc.update("DELETE FROM revenue_stream_attribution WHERE project_id = ?", project);
        for (String m : merchants) {
            quietly("DELETE FROM merchants WHERE id = ?", m); // 过账用例挂过的往来（不可删台账）仍指向它时留着
        }
        for (String e : entities) {
            quietly("DELETE FROM business_entities WHERE id = ?", e);
        }
        quietly("DELETE FROM projects WHERE id = ?", project);
    }

    /**
     * T1 通路费两家：11 月一张通票 bar_gross 10000、route_fee 60，A、B 两家都入场，档位 57/43，11 月单 A 5666、B 4274。12-05 执行一份申请，
     * 该池快照 route_fee 差 −22：12 月单 A 行 adjust pooled +12、B +10，原月 2015-11 合计 22、指向 11 月单；11 月单与明细不变，再结 11 月、12 月不变。
     */
    @Test
    void executionMonthBillCarriesPooledAdjustLinesAndOriginalBillStays() {
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);
        String nov = settlement.settleMonth(project, NOV);
        assertThat(item(NOV, a)).isEqualTo(5_666L);
        assertThat(item(NOV, b)).isEqualTo(4_274L);

        String app = app("r1");
        delta(app, 1, "pool_snapshot", t, -22L, DEC_05);
        String dec = settlement.settleMonth(project, DEC);

        Map<String, Long> lines = lines(dec, a, b);
        assertThat(lines).containsEntry("adjust|pooled|A||draft", 12L).containsEntry("adjust|pooled|B||draft", 10L);
        assertThat(jdbc.queryForList("""
                SELECT to_char(mo.original_month, 'YYYY-MM') || ':' || SUM(mo.amount_cent) || ':' || mo.original_bill_id
                  FROM settlement_bill_retro_line_months mo JOIN settlement_bill_retro_lines rl ON rl.id = mo.line_id
                 WHERE rl.bill_id = ? AND rl.kind = 'pooled' GROUP BY mo.original_month, mo.original_bill_id""", String.class, dec))
                .containsExactly("2015-11:22:" + nov);
        assertThat(retroLineCount(nov)).isZero();
        assertThat(item(NOV, a)).isEqualTo(5_666L);
        assertThat(item(NOV, b)).isEqualTo(4_274L);

        settlement.settleMonth(project, NOV);
        settlement.settleMonth(project, DEC);
        assertThat(item(NOV, a)).as("原月重结不变").isEqualTo(5_666L);
        assertThat(retroLineCount(nov)).isZero();
        assertThat(lines(dec, a, b)).as("执行月重结幂等").isEqualTo(lines);
    }

    /** T12 两轮：同一申请第 1 轮 12-05 −21、第 2 轮 12-20 −1，12 月单各家只一行（两轮合并）；第 3 轮在 1 月则 1 月单另出行，12 月单不变。 */
    @Test
    void roundsInOneMonthMergeAndALaterRoundGoesToItsOwnMonth() {
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);
        settlement.settleMonth(project, NOV);
        String app = app("r12");
        delta(app, 1, "pool_snapshot", t, -21L, DEC_05);
        delta(app, 2, "pool_snapshot", t, -1L, DEC_20);
        String dec = settlement.settleMonth(project, DEC);
        Map<String, Long> decLines = lines(dec, a, b);
        assertThat(decLines).containsEntry("adjust|pooled|A||draft", 12L).containsEntry("adjust|pooled|B||draft", 10L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_bill_retro_lines WHERE bill_id = ? AND kind = 'pooled'",
                Integer.class, dec)).isEqualTo(2);

        delta(app, 3, "pool_snapshot", t, -1L, JAN_08);
        String jan = settlement.settleMonth(project, JAN);
        settlement.settleMonth(project, DEC);
        assertThat(lines(dec, a, b)).as("1 月执行的一轮不进 12 月单").isEqualTo(decLines);
        long janPooled = lines(jan, a, b).entrySet().stream().filter(e -> e.getKey().startsWith("adjust|pooled|"))
                .mapToLong(Map.Entry::getValue).sum();
        assertThat(janPooled).isEqualTo(1L);
    }

    /**
     * T6 到期未核销：两张 11 月到期票的事实佣金差 +400（12-10 执行）——组合票（另含酒吧份额）的游乐到期记 unverified −400 归受益主体、待过账；
     * 只含游乐自己的（自收）记 self_collected −400、留痕不挂往来。
     */
    @Test
    void unverifiedExpiredDeltasGoToFormatLines() {
        String bar = bar("b");
        String fun = merchant("f", "amusement");
        String combo = "tk_k3e_combo_" + key;
        order(combo);
        entitlement(combo, 1, bar, "entry", 0, 3_000L);
        String own = "tk_k3e_own_" + key;
        order(own);
        String app = app("r6");
        delta(app, 1, "settlement_fact", expired(combo, fun, "ent_k3e_co_" + key), 400L, DEC_10);
        delta(app, 1, "settlement_fact", expired(own, fun, "ent_k3e_ow_" + key), 400L, DEC_10);

        String dec = settlement.settleMonth(project, DEC);

        assertThat(jdbc.queryForList("""
                SELECT line_type || '|' || kind || '|' || business_format || '|' || COALESCE(entity_id, '') || '|' || amount_cent || '|' || status
                       || '|' || COALESCE(ar_ap_item_id, '')
                  FROM settlement_bill_retro_lines WHERE bill_id = ? AND kind IN ('unverified', 'self_collected') ORDER BY kind""",
                String.class, dec)).containsExactly(
                "adjust|self_collected|amusement|ent_k3e_ow_" + key + "|-400|memo|",
                "adjust|unverified|amusement|ent_k3e_co_" + key + "|-400|draft|");
    }

    /** T8 过账：12 月单追溯行经 RetroLedger 挂往来——A +12 应付 ticket_distribution「通票分账（支付通路费追溯补付）」，追溯行全过后单置 settled。 */
    @Test
    void postingBillPostsRetroLinesThroughRetroLedger() {
        retroRoute();
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);
        settlement.settleMonth(project, NOV);
        String app = app("r8");
        delta(app, 1, "pool_snapshot", t, -22L, DEC_05);
        String dec = settlement.settleMonth(project, DEC);

        posting.postBill(dec);

        Map<String, Object> line = jdbc.queryForMap("SELECT * FROM settlement_bill_retro_lines WHERE bill_id = ? AND kind = 'pooled'"
                + " AND merchant_id = ?", dec, a);
        assertThat(line).containsEntry("status", "posted");
        Map<String, Object> item = jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE id = ?", line.get("ar_ap_item_id"));
        assertThat(item).containsEntry("direction", "payable").containsEntry("source_type", "ticket_distribution")
                .containsEntry("amount_cent", 12L).containsEntry("counterparty_id", a).containsEntry("accounting_period", "2015-12")
                .containsEntry("display_label", "通票分账（支付通路费追溯补付）");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_bill_retro_lines WHERE bill_id = ? AND status = 'draft'",
                Integer.class, dec)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_bills WHERE id = ?", String.class, dec)).isEqualTo("settled");
    }

    /** T9、E1-R4 ②：触及 11 月而 11 月没单 → 列「2015 年 11 月」；出了单就不拦；执行月本月不算。 */
    @Test
    void unsettledMonthsListsEarlierMonthsWithoutABill() {
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);

        assertThat(engine.unsettledMonths(List.of("o_" + t), DEC)).containsExactly("2015 年 11 月的分账单还没出，请先标齐最终、把它出了再批");
        assertThat(engine.unsettledMonths(List.of("o_" + t), NOV)).isEmpty();
        settlement.settleMonth(project, NOV);
        assertThat(engine.unsettledMonths(List.of("o_" + t), DEC)).isEmpty();
    }

    /**
     * T11 平台单（生产口径只出平台单、project_id 空）：3 月平台单出了即不拦；4 月平台单上出追溯行、原月指向 3 月平台单。
     * 只按综合体找单则一行不出、批准 409。
     */
    @Test
    void platformBillsCarryRetroLinesAndSatisfyTheUnsettledGate() {
        String a = bar("a");
        String b = bar("b");
        Instant marAt = P_MAR.atDay(12).atTime(13, 0).toInstant(ZoneOffset.UTC);
        String t = passTicket("t1", a, b, marAt);
        assertThat(engine.unsettledMonths(List.of("o_" + t), P_APR)).hasSize(1);
        String mar = settlement.settleMonth(null, P_MAR);
        assertThat(engine.unsettledMonths(List.of("o_" + t), P_APR)).as("平台单也算出了单").isEmpty();

        String app = app("r11");
        delta(app, 1, "pool_snapshot", t, -22L, Instant.parse("2007-04-05T02:00:00Z"));
        String apr = settlement.settleMonth(null, P_APR);

        assertThat(lines(apr, a, b)).containsEntry("adjust|pooled|A||draft", 12L).containsEntry("adjust|pooled|B||draft", 10L);
        assertThat(jdbc.queryForList("""
                SELECT DISTINCT mo.original_bill_id FROM settlement_bill_retro_line_months mo
                  JOIN settlement_bill_retro_lines rl ON rl.id = mo.line_id WHERE rl.bill_id = ?""", String.class, apr))
                .containsExactly(mar);
    }

    /**
     * E1-R11 审阅：11 月单审阅返回 retroOfThisBill 指向 12 月单（按家拆 A 12、B 10），12 月单 retroLines 带原月、列表 retro_net_cent 22；
     * 利润：归属主体 12 月成本多 pool_distribution_retro 22（各店合计）与 channel_fee_retro −22（按 entity_id 认），注明所属原月。
     */
    @Test
    void reviewAndProfitShowRetroLines() {
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);
        String nov = settlement.settleMonth(project, NOV);
        String app = app("r11b");
        delta(app, 1, "pool_snapshot", t, -22L, DEC_05);
        String dec = settlement.settleMonth(project, DEC);

        // 原月单提示与单头「追溯调整」同口径（只 exclusive、pooled、inter_entity、unverified）：cost_channel 等只留痕的行不回到原月单。
        assertThat(query.billReview(nov).retroOfThisBill().stream().filter(r -> app.equals(r.applicationId()))
                .map(r -> r.billId() + "|" + r.kind() + "|" + (r.merchantId() == null ? "" : a.equals(r.merchantId()) ? "A" : "B") + "|"
                        + r.amountCent()).sorted().toList())
                .containsExactly(dec + "|pooled|A|12", dec + "|pooled|B|10");
        assertThat(query.billReview(dec).retroLines().stream().filter(l -> "pooled".equals(l.kind()))
                .map(l -> l.amountCent() + "|" + l.months()).sorted().toList()).containsExactly("10|[2015-11]", "12|[2015-11]");
        assertThat(query.listBills(project, "2015-12", null).stream().filter(s -> dec.equals(s.id())).findFirst().orElseThrow().retroNetCent())
                .isEqualTo(22L);

        String entity = jdbc.queryForObject("SELECT entity_id FROM settlement_bill_retro_lines WHERE bill_id = ? AND kind = 'pooled' LIMIT 1",
                String.class, dec);
        var costs = profits.profit(entity, DEC, DEC).costItems();
        assertThat(costs).anySatisfy(c -> assertThat(c.costType() + "|" + c.amountCent() + "|" + c.note())
                .isEqualTo("pool_distribution_retro|22|所属 2015 年 11 月"));
        assertThat(costs).anySatisfy(c -> assertThat(c.costType() + "|" + c.amountCent()).isEqualTo("channel_fee_retro|-22"));
    }

    /**
     * T2 先追溯后撤销：12-05 执行（通路费 −22），1-08 撤销 B 的 11 月入场——1 月单 B 追收 −4274 照 FS-021 走明细，追溯冲回 −10 另列一行
     * （带本申请），A 无行；过账后 B 两笔应收：追溯冲回那笔款项名「通票分账（支付通路费追溯冲回）」、登记在本申请、指向 12 月 B 的补付，追收那笔不是。
     */
    @Test
    void reversalAfterRetroGetsItsOwnReversalLine() {
        retroRoute();
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);
        settlement.settleMonth(project, NOV);
        String app = app("r2");
        delta(app, 1, "pool_snapshot", t, -22L, DEC_05);
        String dec = settlement.settleMonth(project, DEC);
        posting.postBill(dec);

        reverse(t, b, JAN_08);
        String jan = settlement.settleMonth(project, JAN);

        Map<String, Long> janLines = lines(jan, app, a, b);
        assertThat(janLines).containsEntry("reversal|pooled|B||draft", -10L).containsEntry("reversal|self_deduction|||memo", 10L);
        assertThat(janLines.keySet()).noneMatch(k -> k.contains("|A|") || k.startsWith("adjust|"));
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(final_amount_cent), 0) FROM settlement_items WHERE bill_id = ? AND merchant_id = ?",
                Long.class, jan, b)).as("撤销追收照 FS-021 走明细").isEqualTo(-4_274L);

        posting.postBill(jan);
        String decB = jdbc.queryForObject("SELECT ar_ap_item_id FROM settlement_bill_retro_lines WHERE bill_id = ? AND kind = 'pooled'"
                + " AND merchant_id = ?", String.class, dec, b);
        List<String> receivables = jdbc.queryForList("""
                SELECT i.amount_cent || '|' || COALESCE(i.display_label, '') || '|' || COALESCE(l.application_id, '') || '|'
                       || COALESCE(l.reverses_item_id, '') || '|' || i.accounting_period
                  FROM ar_ap_items i LEFT JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id
                 WHERE i.counterparty_id = ? AND i.direction = 'receivable' ORDER BY i.amount_cent""",
                String.class, b);
        assertThat(receivables).hasSize(2);
        assertThat(receivables.get(0)).isEqualTo("10|通票分账（支付通路费追溯冲回）|" + app + "|" + decB + "|2016-01");
        assertThat(receivables.get(1)).startsWith("4274|").contains("|||").doesNotContain("追溯").doesNotContain(app);
    }

    /**
     * T3 同月先追后撤与先撤后追：两张票各一份申请、都 12-05 执行（通路费 −22）；甲票 B 的 11 月入场 12-08 撤销、乙票 B 的 12-03 撤销。
     * 12 月单上两份申请按家净额一样：A 补 12、B 净 0、未核销减除 +10、渠道费 −22；先追后撤那份 B 补 10 与冲回 −10 各成一行。
     */
    @Test
    void reversalAndRetroInOneMonthNetTheSameInEitherOrder() {
        String a1 = bar("a1");
        String b1 = bar("b1");
        String a2 = bar("a2");
        String b2 = bar("b2");
        String t1 = passTicket("t1", a1, b1, AT);
        String t2 = passTicket("t2", a2, b2, AT);
        settlement.settleMonth(project, NOV);
        String retroFirst = app("r3a");
        String reverseFirst = app("r3b");
        delta(retroFirst, 1, "pool_snapshot", t1, -22L, DEC_05);
        delta(reverseFirst, 1, "pool_snapshot", t2, -22L, DEC_05.plusSeconds(3_600L)); // 执行时刻逐份严格递增（同一把执行锁）
        reverse(t1, b1, DEC_08);
        reverse(t2, b2, DEC_03);

        String dec = settlement.settleMonth(project, DEC);

        Map<String, Long> expected = Map.of("pooled|A", 12L, "self_deduction|", 10L, "cost_channel|bar", -22L);
        assertThat(net(dec, retroFirst, a1, b1)).as("先追后撤").isEqualTo(expected);
        assertThat(net(dec, reverseFirst, a2, b2)).as("先撤后追").isEqualTo(expected);
        assertThat(lines(dec, retroFirst, a1, b1)).containsEntry("adjust|pooled|B||draft", 10L).containsEntry("reversal|pooled|B||draft", -10L);
        assertThat(lines(dec, reverseFirst, a2, b2).keySet()).noneMatch(k -> k.contains("|B|"));
    }

    /** T4 执行后才入场：11 月售出、12-05 执行 −22 时还没入场，12-25 才入场——12 月单这张票直接按新数（通路费 38）分，12 月追溯行里没有它。 */
    @Test
    void entryAfterExecutionSettlesAtTheNewFigureWithoutRetroLines() {
        String a = bar("a");
        String b = bar("b");
        order("tk_k3e_t4_" + key, AT);
        String app = app("r4");
        String t = passTicket("t4", a, b, DEC_25);
        delta(app, 1, "pool_snapshot", t, -22L, DEC_05);

        String dec = settlement.settleMonth(project, DEC);

        assertThat(item(DEC, a)).as("池 9962 × 57%").isEqualTo(5_678L);
        assertThat(item(DEC, b)).as("池 9962 × 43%").isEqualTo(4_284L);
        assertThat(retroLineCount(dec)).isZero();
    }

    /**
     * T5 两份申请同月：12-05 −22、12-15 +10——12 月单两份各自两行（A +12／B +10、A −5／B −5），各家合计＝按净 −12（通路费 48、池 9952）重分之差；
     * 1-08 撤销 B 后 1 月单各冲各的（前一份 B −10、后一份 B +5）。
     */
    @Test
    void twoApplicationsInOneMonthGetTheirOwnLinesAndReversals() {
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);
        settlement.settleMonth(project, NOV);
        String first = app("r5a");
        String second = app("r5b");
        delta(first, 1, "pool_snapshot", t, -22L, DEC_05);
        delta(second, 1, "pool_snapshot", t, 10L, DEC_15);
        String dec = settlement.settleMonth(project, DEC);

        assertThat(lines(dec, first, a, b)).containsEntry("adjust|pooled|A||draft", 12L).containsEntry("adjust|pooled|B||draft", 10L);
        assertThat(lines(dec, second, a, b)).containsEntry("adjust|pooled|A||draft", -5L).containsEntry("adjust|pooled|B||draft", -5L);
        assertThat(pooledNet(dec, a)).as("A 5673 − 5666").isEqualTo(7L);
        assertThat(pooledNet(dec, b)).as("B 4279 − 4274").isEqualTo(5L);

        reverse(t, b, JAN_08);
        String jan = settlement.settleMonth(project, JAN);
        assertThat(lines(jan, first, a, b)).containsEntry("reversal|pooled|B||draft", -10L);
        assertThat(lines(jan, second, a, b)).containsEntry("reversal|pooled|B||draft", 5L);
        assertThat(lines(jan, first, a, b).keySet()).noneMatch(k -> k.contains("|A|"));
        assertThat(lines(jan, second, a, b).keySet()).noneMatch(k -> k.contains("|A|"));
    }

    /**
     * T7 三栏：通路费 −10（60→50）——甲票只有 B 到店（A 未核销减除）：池 9940→9950，A 份 5666→5672 记未核销减除 +6、B 4274→4279 +5、
     * 尾差 0→−1；乙票只有第一段（C 固定 10.00、无第二段）：未分配 8940→8950 +10。B 行与三栏合计＝两票池差 20，渠道费 −20。
     */
    @Test
    void deductionUndistributedAndRoundingDiffsEachGetALine() {
        String a = bar("a");
        String b = bar("b");
        String c = bar("c");
        legacyEntries(a, 3, AT);
        legacyEntries(b, 1, AT);
        String t = pass("t7", AT, 10_000L, 60L, List.of(a, b), Map.of(), List.of(b));
        String u = pass("t7u", AT, 10_000L, 60L, List.of(c), Map.of(c, 1_000L), List.of(c));
        settlement.settleMonth(project, NOV);
        String app = app("r7");
        delta(app, 1, "pool_snapshot", t, -10L, DEC_05);
        delta(app, 1, "pool_snapshot", u, -10L, DEC_05);

        String dec = settlement.settleMonth(project, DEC);

        Map<String, Long> lines = lines(dec, a, b);
        assertThat(lines).containsEntry("adjust|pooled|B||draft", 5L).containsEntry("adjust|self_deduction|||memo", 6L)
                .containsEntry("adjust|self_undistributed|||memo", 10L).containsEntry("adjust|self_rounding|||memo", -1L)
                .containsEntry("adjust|cost_channel||bar|memo", -20L);
        assertThat(lines.keySet()).noneMatch(k -> k.contains("|A|") || k.contains("|" + c + "|"));
        assertThat(lines.entrySet().stream().filter(e -> e.getKey().matches("adjust\\|(pooled|self_deduction|self_undistributed|self_rounding)\\|.*"))
                .mapToLong(Map.Entry::getValue).sum()).as("B 行与三栏合计＝整票池差").isEqualTo(20L);
    }

    /**
     * T10 超池：第一段 A 固定 100.00、原池 120.00（B 第二段 20.00），12-05 预估成本追溯 +29.00、池变 91.00——12 月单 A 无行、B −2000、
     * 超池贴补 −900（只留痕）；各家汇总 paid B 追收 2000、self 超池贴补 900、pending 0，三块合计＝本轮目标 −2900。
     */
    @Test
    void overflowGrowsAndThePartiesStillAddUpToTheTarget() {
        String pf = entity("pf");
        attribute("all_pass_ticket", pf);
        attribute("pass_gift_cost", pf);
        String a = bar("a");
        String b = bar("b");
        String[] fx = overflowTicket(a, b);
        assertThat(item(NOV, b)).isEqualTo(2_000L);

        SettlementConfigRetroRecalculator.RetroParties parties = new SettlementConfigRetroRecalculator.RetroParties();
        engine.collect(new SettlementConfigRetroRecalculator.RetroExecution(fx[1], null, "赠送权益预估成本", DEC_05, false, null, "2015-12", 1,
                null, Map.of("o_" + fx[0], -2_900L), 0L, parties), figures(), engine.touchedMonths(fx[1], 1, DEC_05), Map.of());
        Map<String, String> rows = new TreeMap<>();
        parties.rows().forEach((k, v) -> rows.put(k.get(0) + "|" + k.get(1) + "|" + (k.get(2).equals(b) ? "B" : k.get(2).equals(pf) ? "PF"
                : k.get(2)) + "|" + k.get(3), v[0] + "/" + v[1]));
        assertThat(rows).as("paid B 追收 2000、self 超池贴补 900、pending 0")
                .containsExactly(Map.entry("paid|merchant|B|pooled", "0/2000"), Map.entry("self|entity|PF|incentive_subsidy", "0/900"));

        String dec = settlement.settleMonth(project, DEC);
        Map<String, Long> lines = lines(dec, a, b);
        assertThat(lines).containsEntry("adjust|pooled|B||draft", -2_000L).containsEntry("adjust|self_overflow|||memo", -900L)
                .containsEntry("adjust|income_rest||bar|memo", -2_900L).containsEntry("adjust|income_gift|||memo", 2_900L);
        assertThat(lines.keySet()).noneMatch(k -> k.contains("|A|"));
    }

    /**
     * E1-R11 超池不重复记（T10 的数）：娱乐平台公司 12 月收入多业态份额 −29.00、赠送权益预估成本 +29.00，成本只多池分账追溯 −20.00，
     * 利润 +20.00；超池贴补 9.00 不另记成本（贴补已在两项之差里）。
     */
    @Test
    void overflowIsNotBookedTwiceInPlatformProfit() {
        String pf = entity("pf");
        attribute("all_pass_ticket", pf);
        attribute("pass_gift_cost", pf);
        String a = bar("a");
        String b = bar("b");
        overflowTicket(a, b);
        settlement.settleMonth(project, DEC);

        assertThat(incomes.income(pf, DEC)).filteredOn(i -> i.source().startsWith("门票追溯调整"))
                .extracting(i -> i.incomeType() + "|" + i.amountCent() + "|" + i.source())
                .containsExactlyInAnyOrder("ticket|-2900|门票追溯调整（赠送权益预估成本，业态份额，所属 2015 年 11 月）",
                        "ticket|2900|门票追溯调整（赠送权益预估成本，赠送权益预估成本，所属 2015 年 11 月）");
        var profit = profits.profit(pf, DEC, DEC);
        assertThat(profit.costItems()).extracting(c -> c.costType() + "|" + c.amountCent()).containsExactly("pool_distribution_retro|-2000");
        assertThat(profit.profitCent()).as("B 退回的 20.00；超池贴补 9.00 不另记").isEqualTo(2_000L);
    }

    /**
     * E1-R11 按主体归属：组合票（另含酒吧份额）的游乐核销通路费 30，12-05 追溯 −9——游乐公司收入多域间份额 +9、业态份额 −9，成本多渠道费追溯 −9
     * （利润 +9）；娱乐平台公司没有任何追溯收入与成本项（利润 0）。
     */
    @Test
    void comboAmusementRouteFeeRetroBelongsToTheAmusementCompany() {
        String pf = entity("pf");
        String fun = entity("fun");
        attribute("all_pass_ticket", pf);
        attribute("amusement_ticket", fun);
        String bar = bar("b");
        String ride = merchant("f", "amusement");
        String combo = "tk_k3e_combo_" + key;
        order(combo);
        entitlement(combo, 1, bar, "entry", 0, 3_000L);
        String fact = amusementFact(combo, ride, 3_000L, 30L);
        settlement.settleMonth(project, NOV);
        String app = app("r11c");
        delta(app, 1, "route_fee", "settlement_fact", fact, -9L, DEC_05);
        String dec = settlement.settleMonth(project, DEC);

        assertThat(jdbc.queryForList("SELECT kind || '|' || entity_id || '|' || amount_cent FROM settlement_bill_retro_lines WHERE bill_id = ?"
                + " AND business_format = 'amusement' ORDER BY kind", String.class, dec))
                .containsExactly("cost_channel|" + fun + "|-9", "income_rest|" + fun + "|-9", "inter_entity|" + fun + "|9");
        assertThat(incomes.income(fun, DEC)).filteredOn(i -> i.source().startsWith("门票追溯调整"))
                .extracting(i -> i.incomeType() + "|" + i.amountCent() + "|" + i.source())
                .containsExactlyInAnyOrder("game|9|门票追溯调整（支付通路费，组合通票域间份额，所属 2015 年 11 月）",
                        "game|-9|门票追溯调整（支付通路费，业态份额，所属 2015 年 11 月）");
        var funProfit = profits.profit(fun, DEC, DEC);
        assertThat(funProfit.costItems()).extracting(c -> c.costType() + "|" + c.amountCent()).containsExactly("channel_fee_retro|-9");
        assertThat(funProfit.profitCent()).isEqualTo(9L);
        assertThat(incomes.income(pf, DEC)).noneMatch(i -> i.source().startsWith("门票追溯调整"));
        var pfProfit = profits.profit(pf, DEC, DEC);
        assertThat(pfProfit.costItems()).noneMatch(c -> c.costType().endsWith("_retro"));
        assertThat(pfProfit.profitCent()).isZero();
    }

    /** E1-R11 收入：T1 数据 12 月单确认后，A 酒吧经营主体 12 月收入多一条通票分账 0.12（写费种、类别与所属原月）；11 月收入不变。 */
    @Test
    void barEntityIncomeListsTheRetroLineInTheExecutionMonth() {
        String owner = entity("bar");
        String a = bar("a");
        String b = bar("b");
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", owner, a);
        String t = passTicket("t1", a, b, AT);
        settlement.settleMonth(project, NOV);
        String app = app("r11i");
        delta(app, 1, "pool_snapshot", t, -22L, DEC_05);
        settlement.settleMonth(project, DEC);

        assertThat(incomes.income(owner, DEC)).extracting(i -> i.incomeType() + "|" + i.amountCent() + "|" + i.source())
                .containsExactly("spv_service|12|" + a + "：门票追溯调整（支付通路费，通票分账，所属 2015 年 11 月）");
        assertThat(incomes.income(owner, NOV)).extracting(i -> i.incomeType() + "|" + i.amountCent()).containsExactly("spv_service|5666");
    }

    /** E1-R11 分红取数：已确认分账单上 A 的追溯行合计 12、说明写费种、所属原月与份数，不进已核销门票结算额；单回到草稿（未确认）即不计。 */
    @Test
    void dividendCountsRetroLinesOfConfirmedBillsOnly() {
        String a = bar("a");
        String b = bar("b");
        String t = passTicket("t1", a, b, AT);
        settlement.settleMonth(project, NOV);
        String app = app("r11d");
        delta(app, 1, "pool_snapshot", t, -22L, DEC_05);
        String dec = settlement.settleMonth(project, DEC);
        java.time.LocalDate start = DEC.atDay(1);
        java.time.LocalDate end = DEC.atEndOfMonth();

        assertThat(dividends.sumTicketRetroCent(a, start, end)).isEqualTo(12L);
        assertThat(dividends.ticketRetroNote(a, start, end)).isEqualTo("支付通路费，所属 2015 年 11 月，共 1 份");
        assertThat(dividends.sumTicketSettledCent(a, start, end)).as("不进已核销门票结算额").isZero();
        jdbc.update("UPDATE settlement_bills SET status = 'draft' WHERE id = ?", dec);
        assertThat(dividends.sumTicketRetroCent(a, start, end)).as("分账单未确认不计").isZero();
    }

    // ───────────────────────────── 夹具 ─────────────────────────────

    /** 追溯补退钱路的付账日规则（过账用例用，@AfterEach 连同推出的付账日清掉）。 */
    private void retroRoute() {
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by,
                    decided_by, decided_at)
                VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance', 'fixture-approver',
                    now() - interval '1 day')""", "ipdr_k3e_" + key);
    }

    /** T10 夹具：第一段 A 固定 100.00、原池 120.00（B 第二段 20.00），两家都入场、结 11 月；12-05 预估成本追溯 +29.00（池变 91.00）。返回 {票, 申请}。 */
    private String[] overflowTicket(String a, String b) {
        String t = pass("t10", AT, 12_000L, 0L, List.of(a, b), Map.of(a, 10_000L), List.of(a, b));
        settlement.settleMonth(project, NOV);
        String app = app("r10", "pass_gift_cost", "pgc_default", "赠送权益预估成本");
        delta(app, 1, "gift_cost", "pool_snapshot", t, 2_900L, DEC_05);
        return new String[] {t, app};
    }

    /** 引擎比的两份数取自月结服务本体（代理外直接调包内方法）。 */
    private TicketRetroEngine.FiguresFn figures() {
        TicketDistributionSettlementService target = AopTestUtils.getUltimateTargetObject(settlement);
        return target::figures;
    }

    private String entity(String tag) {
        String id = "be_k3e_" + tag + "_" + key;
        entities.add(id);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, "追溯月结测试主体" + tag + key);
        return id;
    }

    /** 本综合体某收入流归某主体（项目特例优先于平台默认）。 */
    private void attribute(String stream, String entityId) {
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status,"
                + " updated_by, updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'tester', now())", "rsa_k3e_" + stream + "_" + key, project,
                stream, entityId);
    }

    /** 11 月一笔组合票游乐核销（直插）：核销额 amount、通路费 routeFee，非自收（同单另有酒吧份额）。返回事实行 id。 */
    private String amusementFact(String ticket, String merchant, long amount, long routeFee) {
        String vid = "v_k3e_am_" + (++seq) + "_" + key;
        String id = "st_vs_" + vid;
        AppendOnlyTestBypass.update(jdbc, """
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                    total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type,
                    project_id, settlement_status, entitlement_valid_to, business_at, discount_amount_cent, created_at, updated_at, order_id,
                    merchant_id, verification_id, route_fee_cent)
                VALUES (?, ?, 'verification_settled', ?, 'entry', 1, 1, 1, ?, ?, 0, 'merchant', ?, 'draft', ?, ?, 0, now(), now(), ?, ?, ?, ?)
                """, id, "ST-VS-" + vid, "ent_k3e_am_" + seq + "_" + key, amount, amount, project, Timestamp.from(AT.plusSeconds(86_400L)),
                Timestamp.from(AT), "o_" + ticket, merchant, vid, routeFee);
        return id;
    }

    /** 撤销某票某家的入场核销，撤销业务时刻落在 at（夹具改时刻）。 */
    private void reverse(String ticket, String merchant, Instant at) {
        String rid = "rv_k3e_" + (++seq) + "_" + key;
        reversedConsumer.onVerificationReversed(new VerificationReversedEvent(uses.get(ticket + "|" + merchant), rid, null, "o_" + ticket,
                merchant, 1));
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET business_at = ? WHERE id = ?", Timestamp.from(at), "st_vr_" + rid);
    }

    private String bar(String label) {
        return merchant(label, "bar");
    }

    private String merchant(String label, String format) {
        String id = "m_k3e_" + label + "_" + key;
        merchants.add(id);
        jdbc.update("""
                INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'active', now(), now())""", id, id, format, project);
        return id;
    }

    /** 一张两家（A、B）都覆盖的通票：毛额 10000、通路费 60，A 当期入场多排第 1（57%）、B 第 2（43%），at 时两家都入场。 */
    private String passTicket(String label, String a, String b, Instant at) {
        legacyEntries(a, 2, at);
        legacyEntries(b, 1, at);
        return pass(label, at, 10_000L, 60L, List.of(a, b), Map.of(), List.of(a, b));
    }

    /** 一张池快照通票（出厂方案）：毛额 gross、通路费 route，覆盖 covered，first 第一段固定额，entering 里的各家 at 时入场。 */
    private String pass(String label, Instant at, long gross, long route, List<String> covered, Map<String, Long> first,
                        List<String> entering) {
        String t = "tk_k3e_" + label + "_" + key;
        order(t, at);
        jdbc.update("""
                INSERT INTO pass_pool_snapshots (ticket_instance_id, order_id, project_id, ticket_type_id, slots, visits,
                    bar_gross_cent, route_fee_cent, sales_channel_fee_cent, gift_cost_cent, service_fee_cent, pool_cent,
                    scheme_version_id, covered_bar_ids)
                VALUES (?, ?, ?, ?, 1, 1, ?, ?, 0, 0, 0, ?, ?, CAST(? AS text[]))""",
                t, "o_" + t, project, ticketType, gross, route, gross - route, FACTORY, "{" + String.join(",", covered) + "}");
        first.forEach((m, amount) -> jdbc.update("""
                INSERT INTO pass_pool_snapshot_first_segment (ticket_instance_id, merchant_id, rule_type, amount_cent)
                VALUES (?, ?, 'fixed', ?)""", t, m, amount));
        entering.forEach(m -> use(t, m, at));
        return t;
    }

    private void order(String ticket) {
        order(ticket, AT);
    }

    private void order(String ticket, Instant at) {
        Timestamp sold = Timestamp.from(at.minusSeconds(86_400L));
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id, paid_at)
                VALUES (?, ?, ?, 1, 'app', 10000, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)
                ON CONFLICT (id) DO NOTHING""", "o_" + ticket, "o_" + ticket, ticketType, sold, sold, project, sold);
    }

    private String entitlement(String ticket, int slot, String merchant, String type, int used, long allocated) {
        return entitlement(ticket, slot, merchant, type, used, allocated, AT);
    }

    private String entitlement(String ticket, int slot, String merchant, String type, int used, long allocated, Instant at) {
        String id = "ent_k3e_" + (++seq) + "_" + key;
        Timestamp from = Timestamp.from(at.minusSeconds(86_400L * 2));
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code,
                    entitlement_type, merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at,
                    allocated_revenue_cent, parent_ticket_id, slot_index)
                VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, 'active', ?, ?, now(), now(), ?, ?, ?)""",
                id, ticketType, "o_" + ticket, template, id, type, merchant, used, from, Timestamp.from(at.plusSeconds(86_400L)),
                allocated, ticket, slot);
        return id;
    }

    private void use(String ticket, String merchant, Instant at) {
        String ent = entitlement(ticket, 1, merchant, "entry", 1, 0L, at);
        String vid = "v_k3e_" + (++seq) + "_" + key;
        uses.put(ticket + "|" + merchant, vid);
        settled.onSettlementSettled(new SettlementSettledEvent(vid, at, ent, "o_" + ticket,
                ticketType, "entry", merchant, 1, 1, 1, 0L, at.plusSeconds(86_400L), null, null, null, project, ticket));
    }

    private void legacyEntries(String merchant, int n, Instant at) {
        for (int i = 0; i < n; i++) {
            int k = ++seq;
            settled.onSettlementSettled(new SettlementSettledEvent("v_k3e_lg_" + k + "_" + key, at.minusSeconds(3_600L),
                    "ent_k3e_lg_" + k + "_" + key, "o_k3e_lg_" + key, ticketType, "entry", merchant, 1, 1, 1, 0L,
                    at.plusSeconds(86_400L), null, null, null, project, null));
        }
    }

    /** 11 月到期未核销事实（直插）：游乐份额 5000 归 beneficiary。 */
    private String expired(String ticket, String merchant, String beneficiary) {
        String id = "st_k3e_ue_" + (++seq) + "_" + key;
        AppendOnlyTestBypass.update(jdbc, """
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                    total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type,
                    beneficiary_entity_id, project_id, settlement_status, entitlement_valid_to, business_at, discount_amount_cent, created_at,
                    updated_at, order_id, merchant_id)
                VALUES (?, ?, 'unverified_expired', ?, 'entry', 0, 1, 1, 5000, 0, 5000, 'entity', ?, ?, 'confirmed', ?, ?, 0, now(), now(), ?, ?)
                """, id, id.toUpperCase(), "ent_k3e_x_" + seq + "_" + key, beneficiary, project, Timestamp.from(AT), Timestamp.from(AT),
                "o_" + ticket, merchant);
        return id;
    }

    private String app(String tag) {
        return app(tag, "channel_fee", "cfc_k3e_" + key, "支付通路费");
    }

    private String app(String tag, String configType, String configId, String feeLabel) {
        String id = "scra_k3e_" + tag + "_" + key;
        apps.add(id);
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, ?, ?, DATE '2007-01-01', DATE '2015-11-30', '月结引擎',"
                + " 'executed', 'usr_k3e', 'late_contract', ?)", id, configType, configId, feeLabel);
        return id;
    }

    private void delta(String app, int round, String targetType, String target, long amount, Instant executedAt) {
        delta(app, round, "pool_snapshot".equals(targetType) ? "route_fee" : "sales_fee", targetType, target, amount, executedAt);
    }

    private void delta(String app, int round, String component, String targetType, String target, long amount, Instant executedAt) {
        String order = "pool_snapshot".equals(targetType) ? "o_" + target
                : jdbc.queryForObject("SELECT order_id FROM settlement_transactions WHERE id = ?", String.class, target);
        jdbc.update("""
                INSERT INTO ticket_retro_deltas (application_id, round_no, component, target_type, target_id, order_id, delta_cent, executed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", app, round, component, targetType, target, order, amount, Timestamp.from(executedAt));
    }

    private long item(YearMonth month, String merchant) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.final_amount_cent), 0) FROM settlement_items i JOIN settlement_bills b ON b.id = i.bill_id
                 WHERE b.project_id = ? AND b.period_start = ? AND i.merchant_id = ? AND i.distribution_method = 'by_rank_tier'""",
                Long.class, project, java.sql.Date.valueOf(month.atDay(1)), merchant);
    }

    /** 本单追溯行：行类|类别|A/B|业态|状态 → 金额。 */
    private Map<String, Long> lines(String billId, String a, String b) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT * FROM settlement_bill_retro_lines WHERE bill_id = ?", rs -> {
            String m = rs.getString("merchant_id");
            String who = m == null ? "" : m.equals(a) ? "A" : m.equals(b) ? "B" : m;
            out.put(rs.getString("line_type") + "|" + rs.getString("kind") + "|" + who + "|"
                    + (rs.getString("business_format") == null ? "" : rs.getString("business_format")) + "|" + rs.getString("status"),
                    rs.getLong("amount_cent"));
        }, billId);
        return out;
    }

    /** 本单某申请的追溯行：行类|类别|A/B|业态|状态 → 金额。 */
    private Map<String, Long> lines(String billId, String app, String a, String b) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT * FROM settlement_bill_retro_lines WHERE bill_id = ? AND application_id = ?", rs -> {
            String m = rs.getString("merchant_id");
            String who = m == null ? "" : m.equals(a) ? "A" : m.equals(b) ? "B" : m;
            out.put(rs.getString("line_type") + "|" + rs.getString("kind") + "|" + who + "|"
                    + (rs.getString("business_format") == null ? "" : rs.getString("business_format")) + "|" + rs.getString("status"),
                    rs.getLong("amount_cent"));
        }, billId, app);
        return out;
    }

    /** 本单某申请按（类别|A/B 或业态）的净额，0 不列（补一条、退一条、冲回相加）。 */
    private Map<String, Long> net(String billId, String app, String a, String b) {
        Map<String, Long> out = new TreeMap<>();
        lines(billId, app, a, b).forEach((k, v) -> {
            String[] p = k.split("\\|", -1);
            out.merge(p[1] + "|" + (p[2].isEmpty() ? p[3] : p[2]), v, Long::sum);
        });
        out.values().removeIf(v -> v == 0L);
        return out;
    }

    /** 本单某家池分账追溯行合计。 */
    private long pooledNet(String billId, String merchant) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_bill_retro_lines WHERE bill_id = ? AND kind = 'pooled'"
                + " AND merchant_id = ?", Long.class, billId, merchant);
    }

    private int retroLineCount(String billId) {
        return jdbc.queryForObject("SELECT count(*) FROM settlement_bill_retro_lines WHERE bill_id = ?", Integer.class, billId);
    }

    private void quietly(String sql, Object... args) {
        try {
            jdbc.update(sql, args);
        } catch (DataAccessException ignored) {
            // 不可删台账仍引用：留着
        }
    }
}
