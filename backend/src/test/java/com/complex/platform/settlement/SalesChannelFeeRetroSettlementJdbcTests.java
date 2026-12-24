package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static com.complex.platform.settlement.SalesFeeRetroFixture.ent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1C-R4：第三方平台佣金追溯差额进执行当月分账单、过账与以后落账的读法。真实请求与授权链，夹具随测试事务回滚。
 * 基准：本综合体美团第 1 版 8%（停用）、第 2 版 10%（今天生效）；组合票 8000＝酒吧 4000 进池、游乐 1000、另一游乐 3000（设计稿此行为餐饮、另配城市项目公司；
 * 追溯行的拆法与业态无关，本类以游乐代）；订单不走支付通路（通路费 0）。
 * 依据：追-45、追-46、追-51、追-65、追-73、追-85、追-86；2026-12-02 E1-Q1、E1C-Q4。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SalesChannelFeeRetroSettlementJdbcTests {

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
    @Autowired private SettlementExpiryJob expiryJob;
    @Autowired private SettlementReversedConsumer reversedConsumer;
    @Autowired private JdbcSettlementBillRepository bills;
    @Autowired private JdbcSettlementConfigRetroRepository retroRepository;

    private static final Instant OLD = Instant.parse("2012-04-01T06:00:00Z");
    private static final LocalDate OLD_DAY = LocalDate.of(2012, 4, 1);

    private RouteFeeRetroFixture f;
    private SalesFeeRetroFixture sf;
    private String bar;
    private String park;
    private String ride;
    private String v1;
    private String v2;
    private LocalDate yesterday;

    @BeforeEach
    void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        sf = new SalesFeeRetroFixture(f);
        bar = f.merchant("bar", "bar");
        park = f.merchant("amuse", "amusement");
        ride = f.merchant("ride", "amusement");
        v1 = sf.sales(f.project, "meituan", 800, null, 1, "inactive", f.today.minusDays(400));
        v2 = sf.sales(f.project, "meituan", 1000, null, 2, "active", f.today);
        yesterday = f.today.minusDays(1);
        f.retroRoute();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /**
     * (a)（追-51、追-65）：上月三家都已入场的组合票，上月单已过账；本月执行 8%→10%（登记足额）→ 本月单追溯行酒吧 −80、游乐两家合计 −80，原月上月；
     * 过账酒吧挂 receivable 80「第三方平台佣金追溯追收」；上月单逐字不变。
     */
    @Test
    void lastMonthBusinessGoesToTheExecutionMonthBill() throws Exception {
        YearMonth last = YearMonth.from(f.today).minusMonths(1);
        LocalDate day = last.atDay(10);
        String o = sf.order(at(day, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        f.verify(t, bar, 1, at(day, 15));
        f.verify(t, park, 1, at(day, 16));
        f.verify(t, ride, 1, at(day, 17));
        InternalPayDayFixtures.allWorking(jdbc, last.atDay(1), f.today.plusDays(150));
        finalDays(last.atDay(1), last.atEndOfMonth());
        String lastBill = settlement.settleMonth(f.project, last);
        post(lastBill);
        List<String> lastRows = billRows(lastBill);

        String app = executed(v2, day, 0L, 160L);
        String bill = settleCurrentMonth();
        post(bill);

        Map<String, Long> lines = lines(bill, app);
        assertThat(lines.getOrDefault("adjust|pooled|" + bar, 0L) + lines.getOrDefault("adjust|self_deduction|", 0L)).as("%s", lines).isEqualTo(-80L);
        assertThat(lines.get("adjust|inter_entity|")).as("%s", lines).isEqualTo(-80L);
        assertThat(jdbc.queryForList("SELECT DISTINCT to_char(m.original_month, 'YYYY-MM') FROM settlement_bill_retro_line_months m"
                + " JOIN settlement_bill_retro_lines l ON l.id = m.line_id WHERE l.bill_id = ? AND l.application_id = ?", String.class, bill, app))
                .containsExactly(last.toString());
        Map<String, Object> item = jdbc.queryForMap("SELECT i.direction, i.amount_cent, i.display_label FROM settlement_bill_retro_lines l"
                + " JOIN ar_ap_items i ON i.id = l.ar_ap_item_id WHERE l.bill_id = ? AND l.application_id = ? AND l.merchant_id = ?", bill, app, bar);
        assertThat(item).containsEntry("direction", "receivable").containsEntry("amount_cent", 80L);
        assertThat((String) item.get("display_label")).contains("第三方平台佣金追溯追收");
        assertThat(billRows(lastBill)).isEqualTo(lastRows);
    }

    /** (b) 反方向（原 10% 追成 8%，执行在原业务当月）：追溯行 +80、+80，过账挂 payable「第三方平台佣金追溯补付」。 */
    @Test
    void loweredFeeIsPaidBackOnTheSameMonthBill() throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 1000 WHERE id = ?", v1);
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 800 WHERE id = ?", v2);
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        f.verify(t, bar, 1, at(yesterday, 15));
        f.verify(t, park, 1, at(yesterday, 16));
        f.verify(t, ride, 1, at(yesterday, 17));

        String app = executed(v2, yesterday, 160L, 0L);
        String bill = settleCurrentMonth();
        post(bill);

        Map<String, Long> lines = lines(bill, app);
        assertThat(lines.getOrDefault("adjust|pooled|" + bar, 0L) + lines.getOrDefault("adjust|self_deduction|", 0L)).as("%s", lines).isEqualTo(80L);
        assertThat(lines.get("adjust|inter_entity|")).as("%s", lines).isEqualTo(80L);
        Map<String, Object> item = jdbc.queryForMap("SELECT i.direction, i.display_label FROM settlement_bill_retro_lines l"
                + " JOIN ar_ap_items i ON i.id = l.ar_ap_item_id WHERE l.bill_id = ? AND l.application_id = ? AND l.merchant_id = ?", bill, app, bar);
        assertThat(item).containsEntry("direction", "payable");
        assertThat((String) item.get("display_label")).contains("第三方平台佣金追溯补付");
    }

    /** (c) 先追溯后撤销：执行后撤销 3000 那次核销 → 冲正事实按原核销那笔的差额取反（−60），月结冲正行据此与原追溯行对平。 */
    @Test
    void reversalAfterRetroGetsItsOwnLine() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        f.verify(t, park, 1, at(yesterday, 16));
        String rideFact = f.verify(t, ride, 1, at(yesterday, 17));
        String app = executed(v2, yesterday, 0L, 160L);
        assertThat(sf.deltas(app)).containsEntry("settlement_fact|" + rideFact, 60L);

        String reversal = writtenNow(reverse(rideFact, ent(t, ride), o, ride));

        assertThat(jdbc.queryForObject("SELECT " + TicketRetroDeltas.FACT_DELTA.formatted("sales_fee", "st").replace(":retro_cutoff", "clock_timestamp()")
                + " FROM settlement_transactions st WHERE st.id = ?", Long.class, reversal)).isEqualTo(-60L);
    }

    /** (c)（追-55）上月三家入场、上月单已过账；本月执行 8%→10% 后撤销 3000 那次核销 → 本月单游乐两家追溯行 −80 之外另有冲回行 +60（撤销那笔的 −60 对平）。 */
    @Test
    void reversalAfterRetroIsWrittenBackOnTheBill() throws Exception {
        YearMonth last = YearMonth.from(f.today).minusMonths(1);
        LocalDate day = last.atDay(10);
        String o = sf.order(at(day, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        f.verify(t, bar, 1, at(day, 15));
        f.verify(t, park, 1, at(day, 16));
        String rideFact = f.verify(t, ride, 1, at(day, 17));
        InternalPayDayFixtures.allWorking(jdbc, last.atDay(1), f.today.plusDays(150));
        finalDays(last.atDay(1), last.atEndOfMonth());
        post(settlement.settleMonth(f.project, last));
        String app = executed(v2, day, 0L, 160L);
        writtenNow(reverse(rideFact, ent(t, ride), o, ride));

        Map<String, Long> lines = lines(settleCurrentMonth(), app);
        assertThat(lines).as("%s", lines).containsEntry("adjust|inter_entity|", -80L).containsEntry("reversal|inter_entity|", 60L);
    }

    /**
     * (f) 8%→每张 300（三家都已入场）：快照 320→150；非池 320→150，固定额只锚该票最早一笔活着的核销（同月结）；本月单酒吧 pooled +170、
     * 游乐两家 inter_entity +170。
     */
    @Test
    void rateToFixedIsPaidBackOnceOnTheBill() throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 0, fixed_amount_cent = 300 WHERE id = ?", v2);
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        f.verify(t, bar, 1, at(yesterday, 15));
        f.verify(t, park, 1, at(yesterday, 16));
        f.verify(t, ride, 1, at(yesterday, 17));

        String app = executed(v2, yesterday, 340L, 0L);

        Map<String, Long> d = sf.deltas(app);
        assertThat(d).as("%s", d).containsEntry("pool_snapshot|" + t, -170L);
        assertThat(d.values().stream().mapToLong(Long::longValue).sum()).as("%s", d).isEqualTo(-340L);
        Map<String, Long> lines = lines(settleCurrentMonth(), app);
        assertThat(lines).as("%s", lines).containsEntry("adjust|pooled|" + bar, 170L).containsEntry("adjust|inter_entity|", 170L);
    }

    /** (d) 单店票 10000（佣金 800、上月已过账）：8%→10% → 本月单 exclusive −200，过账 receivable 200「单店门票结付（第三方平台佣金追溯追收）」。 */
    @Test
    void singleBarTicketIsRecoveredOnTheExecutionMonthBill() throws Exception {
        YearMonth last = YearMonth.from(f.today).minusMonths(1);
        LocalDate day = last.atDay(10);
        String o = sf.order(at(day, 14), 10_000L, "meituan", v1);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", bar, o);
        String t = f.ticket(o, 1, 1, parts(bar, 10_000L));
        String fact = f.verify(t, bar, 1, at(day, 15));
        InternalPayDayFixtures.allWorking(jdbc, last.atDay(1), f.today.plusDays(150));
        finalDays(last.atDay(1), last.atEndOfMonth());
        post(settlement.settleMonth(f.project, last));

        String app = executed(v2, day, 0L, 200L);
        assertThat(sf.deltas(app)).containsExactly(Map.entry("settlement_fact|" + fact, 200L));
        String bill = settleCurrentMonth();
        post(bill);

        assertThat(lines(bill, app)).containsExactly(Map.entry("adjust|exclusive|" + bar, -200L));
        Map<String, Object> item = jdbc.queryForMap("SELECT i.direction, i.source_type, i.amount_cent, i.display_label FROM settlement_bill_retro_lines l"
                + " JOIN ar_ap_items i ON i.id = l.ar_ap_item_id WHERE l.bill_id = ? AND l.application_id = ?", bill, app);
        assertThat(item).containsEntry("direction", "receivable").containsEntry("source_type", "ticket_distribution_recovery")
                .containsEntry("amount_cent", 200L).containsEntry("display_label", "单店门票结付（第三方平台佣金追溯追收）");
    }

    /** (g) 到期（追-85）：从没入场到期的组合票游乐两家差额进执行月单 unverified 合计 −80；纯游乐票的到期进 self_collected −40、不挂往来。 */
    @Test
    void expiredFactsGoToTheExecutionMonthBill() throws Exception {
        String o = sf.order(OLD, 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String pure = sf.order(OLD.plusSeconds(3_600L), 2_000L, "meituan", v1);
        sf.issued(pure, 1, 1, parts(park, 2_000L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY));
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY).plusMonths(1));

        String app = executed(v2, OLD_DAY, 0L, 160L);
        assertThat(sf.deltas(app)).containsEntry("settlement_fact|" + sf.expiredFact(ent(t, park)), 20L)
                .containsEntry("settlement_fact|" + sf.expiredFact(ent(t, ride)), 60L);
        String bill = settleCurrentMonth();
        post(bill);

        Map<String, Long> byKind = new TreeMap<>();
        lines(bill, app).forEach((k, v) -> byKind.merge(k.split("\\|")[1], v, Long::sum));
        assertThat(byKind).as("%s", lines(bill, app)).containsEntry("unverified", -80L);
        assertThat(jdbc.queryForList("SELECT amount_cent || '|' || (ar_ap_item_id IS NULL) FROM settlement_bill_retro_lines WHERE bill_id = ?"
                + " AND application_id = ? AND kind = 'self_collected' AND business_format = 'amusement'", String.class, bill, app)).containsExactly("-40|true");
    }

    /** (h)（追-73、E1C-Q4）：执行后才到期：到期事实的佣金＝固化 8%＋按未核销额摊到的 ticket 行差额（足额登记恰为 10%），不另出事实差额行。 */
    @Test
    void expiryAfterExecutionCarriesTheTicketShare() throws Exception {
        String o = sf.order(OLD, 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String app = executed(v2, OLD_DAY, 0L, 160L);
        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 80L, "ticket|" + t, 80L));

        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));

        assertThat(List.of(sf.channelFee(sf.expiredFact(ent(t, bar))), sf.channelFee(sf.expiredFact(ent(t, park))),
                sf.channelFee(sf.expiredFact(ent(t, ride))))).containsExactly(400L, 100L, 300L);
        assertThat(sf.deltas(app)).containsOnlyKeys("pool_snapshot|" + t, "ticket|" + t);
    }

    /**
     * (i)（追-2、追-73）等锁：线程甲持全局执行锁、写下某票佣金 ticket 行 +80（base 4000）未提交；线程乙调到期作业 500 毫秒内不返回，
     * 甲提交后乙落的到期事实佣金＝固化 8% 的 320＋摊到的 80。乙自己建数、随回滚；甲提交的申请与差额行用完即删。
     */
    @Test
    void expiryWaitsForTheExecutionLockAndReadsItsShare() throws Exception {
        String app = "scra_sf395i_" + f.s;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch built = new CountDownLatch(1);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> ticket = new AtomicReference<>();
        try {
            Future<Long> b = pool.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
                tx.setRollbackOnly();
                try {
                    RouteFeeRetroFixture g = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
                    SalesFeeRetroFixture sg = new SalesFeeRetroFixture(g);
                    String m = g.merchant("race", "amusement");
                    String o = sg.order(OLD, 4_000L, "meituan", sg.sales(g.project, "meituan", 800, null, 1, "active", g.today.minusDays(400)));
                    ticket.set(g.ticket(o, 1, 1, parts(m, 4_000L)));
                    built.countDown();
                    locked.await(10, TimeUnit.SECONDS);
                    expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
                    return sf.channelFee(sf.expiredFact(ent(ticket.get(), m)));
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            }));
            Future<?> a = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                try {
                    built.await(10, TimeUnit.SECONDS);
                    retroRepository.lockExecution();
                    application(app);
                    jdbc.update("""
                            INSERT INTO ticket_retro_deltas (application_id, round_no, component, target_type, target_id, order_id, delta_cent, base_cent,
                                executed_at) VALUES (?, 1, 'sales_fee', 'ticket', ?, ?, 80, 4000, clock_timestamp())""",
                            app, ticket.get(), ticket.get().substring("tk_".length()));
                    locked.countDown();
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> b.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            a.get(10, TimeUnit.SECONDS);
            assertThat(b.get(60, TimeUnit.SECONDS)).isEqualTo(400L);
        } finally {
            release.countDown();
            pool.submit(() -> {
                jdbc.update("DELETE FROM ticket_retro_deltas WHERE application_id = ?", app);
                jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id = ?", app);
            }).get(30, TimeUnit.SECONDS);
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    /** (j) 0%→每张 300 后同票第二批到期：第一批事实 0 元、差额 +300；第二批新落 0（固定额只收一道）。 */
    @Test
    void secondExpiryBatchAfterZeroToFixedPaysNothing() throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 0 WHERE id = ?", v1);
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 0, fixed_amount_cent = 300 WHERE id = ?", v2);
        String o = sf.order(OLD, 2_000L, "meituan", v1);
        String t = f.ticket(o, 2, 1, parts(park, 1_000L));
        String second = f.entitlement("ent2_" + t, "amusement_entry", o, t, park, 1, 1_000L, Timestamp.from(OLD.plusSeconds(86_400L * 10)));
        f.issue(o);
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String first = sf.expiredFact(ent(t, park));
        assertThat(sf.channelFee(first)).isZero();
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY));
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY).plusMonths(1));

        String app = executed(v2, OLD_DAY, 0L, 0L);
        assertThat(sf.deltas(app)).containsExactly(Map.entry("settlement_fact|" + first, 300L));

        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 41));
        assertThat(sf.channelFee(sf.expiredFact(second))).isZero();
    }

    /** (k)（追-45）：各家汇总：已入场的那张各家合计 160、另一张没入场的进 pending，三块相加＝逐笔合计 320。 */
    @Test
    void partiesAddUpWithPending() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        f.verify(t, bar, 1, at(yesterday, 15));
        f.verify(t, park, 1, at(yesterday, 16));
        f.verify(t, ride, 1, at(yesterday, 17));
        String unentered = sf.order(at(yesterday, 18), 8_000L, "meituan", v1);
        sf.issued(unentered, 1, 1, combo());

        String app = executed(v2, yesterday, 0L, 320L);

        JsonNode detail = f.detail(app);
        Map<String, Long> buckets = new TreeMap<>();
        detail.path("parties").forEach(p -> buckets.merge(p.path("bucket").asText(), p.path("pay_cent").asLong() - p.path("collect_cent").asLong(),
                Long::sum));
        assertThat(buckets.values().stream().mapToLong(Long::longValue).sum()).as("%s", buckets).isEqualTo(-320L)
                .isEqualTo(detail.path("executed_impact_cent").asLong());
        assertThat(buckets.get("pending")).as("%s", buckets).isEqualTo(-160L);
    }

    /** (l)（2026-12-02 E1-Q1）：登记 150／系统 160 → 差额按比例（池 +75、游乐 +19、+56），本月单两块 −75、−75；再登 10 补分后两块各 −80。 */
    @Test
    void registeredAmountIsSharedThenToppedUpOnTheBill() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        f.verify(t, bar, 1, at(yesterday, 15));
        String parkFact = f.verify(t, park, 1, at(yesterday, 16));
        String rideFact = f.verify(t, ride, 1, at(yesterday, 17));

        String app = executed(v2, yesterday, 0L, 150L);
        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 75L, "settlement_fact|" + parkFact, 19L,
                "settlement_fact|" + rideFact, 56L));
        f.register(app, 0L, 10L).andExpect(status().isOk());
        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 80L, "settlement_fact|" + parkFact, 20L,
                "settlement_fact|" + rideFact, 60L));

        Map<String, Long> lines = lines(settleCurrentMonth(), app);
        assertThat(lines.getOrDefault("adjust|pooled|" + bar, 0L) + lines.getOrDefault("adjust|self_deduction|", 0L)).as("%s", lines).isEqualTo(-80L);
        assertThat(lines.get("adjust|inter_entity|")).as("%s", lines).isEqualTo(-80L);
    }

    /** (m)/(e)（2026-12-02 E1C-Q4）：执行时没入场、登记 150：之后入场按 8%＋摊到的 ticket 行差额（19＋56），不是 10% 全额；补分后另读第 2 轮那几分。 */
    @Test
    void laterEntriesReadTheProportionalTicketShare() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String app = executed(v2, yesterday, 0L, 150L);
        writtenNow(f.verify(t, bar, 1, Instant.now()));
        writtenNow(f.verify(t, park, 1, Instant.now()));
        writtenNow(f.verify(t, ride, 1, Instant.now()));

        assertThat(monthRetroDelta()).isEqualTo(19L + 56L);

        f.register(app, 0L, 10L).andExpect(status().isOk());
        assertThat(monthRetroDelta()).isEqualTo(80L);
    }

    // ---------- 夹具 ----------

    private Map<String, Long> combo() {
        return parts(bar, 4_000L, park, 1_000L, ride, 3_000L);
    }

    private String executed(String config, LocalDate from, long refunded, long paid) throws Exception {
        String app = f.read(f.submit(master(), config, from).andExpect(status().isOk())).path("data").path("id").asText();
        if (refunded + paid > 0L) { // 单里只有游乐自己收的款，不用登记对方结清（2026-12-02 RF-Q3「游乐公司等自收那部分不等登记」；第 1113 条）
            f.register(app, refunded, paid).andExpect(status().isOk());
        }
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(f.appStatus(app)).isEqualTo("executed");
        return app;
    }

    /** 本月美团那几笔核销的佣金差额（月结 retro_delta_cent，进池行不含 ticket 行摊额）。 */
    private long monthRetroDelta() {
        Instant start = YearMonth.from(f.today).atDay(1).atStartOfDay(LocalZone.ID).toInstant();
        Instant end = YearMonth.from(f.today).plusMonths(1).atDay(1).atStartOfDay(LocalZone.ID).toInstant();
        return bills.aggregateChannelRevenue(f.project, start, end, null, end).stream().filter(r -> "meituan".equals(r.salesChannel()))
                .mapToLong(JdbcSettlementBillRepository.ChannelRevenue::retroDeltaCent).sum();
    }

    private String settleCurrentMonth() {
        finalDays(f.today, YearMonth.from(f.today).atEndOfMonth());
        return settlement.settleMonth(f.project, YearMonth.from(f.today));
    }

    private void finalDays(LocalDate from, LocalDate to) {
        DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, from, to);
        for (String m : jdbc.queryForList("SELECT id FROM merchants WHERE project_id = ? AND merchant_type = 'bar'", String.class, f.project)) {
            DailyCloseFixture.markRangeFinal(jdbc, "bar", m, from, to);
        }
    }

    private void post(String bill) {
        TestSecurityActors.asPlatformAdmin();
        try {
            posting.postBill(bill);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<String> billRows(String bill) {
        List<String> out = new ArrayList<>(jdbc.queryForList("SELECT row_to_json(b)::text FROM settlement_bills b WHERE id = ?", String.class, bill));
        out.addAll(jdbc.queryForList("SELECT row_to_json(i)::text FROM settlement_items i WHERE bill_id = ? ORDER BY id", String.class, bill));
        out.addAll(jdbc.queryForList("SELECT row_to_json(l)::text FROM settlement_bill_retro_lines l WHERE bill_id = ? ORDER BY id", String.class, bill));
        return out;
    }

    /** 本单本申请追溯行：行类|类别|商户 → 合计。 */
    private Map<String, Long> lines(String bill, String app) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT line_type, kind, COALESCE(merchant_id, ''), amount_cent FROM settlement_bill_retro_lines WHERE bill_id = ? AND application_id = ?",
                rs -> {
                    out.merge(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3), rs.getLong(4), Long::sum);
                }, bill, app);
        return out;
    }

    private String reverse(String fact, String entitlement, String o, String merchant) {
        String vid = fact.substring("st_vs_".length());
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversedConsumer);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, entitlement, o, merchant, 1));
        return "st_vr_rv_" + vid;
    }

    private void application(String id) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, 'channel_fee', 'cfc_default', DATE '2007-01-01', DATE '2007-01-31',"
                + " '并发', 'executed', 'usr_sf395', 'late_contract', '第三方平台佣金')", id);
    }

    private String writtenNow(String fact) {
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET created_at = clock_timestamp() WHERE id = ?", fact);
        return fact;
    }
}
