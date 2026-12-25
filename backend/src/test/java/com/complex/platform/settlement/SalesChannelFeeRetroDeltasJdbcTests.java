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
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.ticketing.VerificationReversedEvent;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1C-R3：第三方平台佣金追溯执行写差额（池快照、执行时已落账的事实、还没落账的非池部分每张票一行），真实请求与授权链，
 * 夹具随测试事务回滚（并发例自建自清）。基准：本综合体美团第 1 版 8%（停用）、第 2 版 10%（今天生效）；组合票 8000＝酒吧 4000 进池、游乐 1000、
 * 另一游乐 3000（设计稿此行为餐饮；餐饮到期归城市项目公司、要另配公司，佣金拆法与业态无关，本类以游乐代）。
 * 依据：追-73、追-85、追-86、追-2、追-100；2026-12-02 E1-Q1、E1C-Q4（登记数按比例分、以后入场也按比例）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SalesChannelFeeRetroDeltasJdbcTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementExpiryJob expiryJob;
    @Autowired private JdbcSettlementBillRepository bills;
    @Autowired private JdbcSettlementConfigRetroRepository retroRepository;
    @Autowired private SettlementConfigRetroService service;
    @Autowired private List<SettlementConfigRetroRecalculator> recalculators;
    @Autowired private SettlementReversedConsumer reversedConsumer;

    /** 到期用例远离今日的收单时刻（北京 2012-04-01 14:00），票面 30 天后到期。 */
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
        if (!TestTransaction.isActive()) {
            return; // 并发例要提交数据，自己建自己清
        }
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

    /** (a) 都没入场：池快照 +80、ticket 行 +80（base 4000），没有事实行、没有整单行；固化行、快照、事实一分不动。 */
    @Test
    void unenteredComboGetsSnapshotAndTicketRows() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String before = untouched(o);

        String app = executed(v2, yesterday, 0L, 160L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 80L, "ticket|" + t, 80L));
        assertThat(sf.base(app, 1, t)).isEqualTo(4_000L);
        assertThat(untouched(o)).isEqualTo(before);
    }

    /** (b) 从没入场已到期：池快照 +80 与三条事实 +80、+20、+60，没有 ticket 行；纯游乐票 2000 到期 +40；原事实行不变。 */
    @Test
    void expiredFactsGetTheirOwnRows() throws Exception {
        String o = sf.order(OLD, 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String pure = sf.order(OLD.plusSeconds(3_600L), 2_000L, "meituan", v1);
        String tp = sf.issued(pure, 1, 1, parts(park, 2_000L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String[] facts = facts(t);
        String pureFact = sf.expiredFact(ent(tp, park));
        assertThat(fees(facts)).containsExactly(320L, 80L, 240L);
        settleOldMonths();
        String before = untouched(o);

        String app = executed(v2, OLD_DAY, 0L, 160L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 80L, "settlement_fact|" + facts[0], 80L,
                "settlement_fact|" + facts[1], 20L, "settlement_fact|" + facts[2], 60L, "settlement_fact|" + pureFact, 40L));
        assertThat(untouched(o)).isEqualTo(before);
    }

    /**
     * (b2)（追-2）：从没入场已到期的组合票先追 10% 再追 5%：第二份原额 800（进池到期行随快照派生、不另计）、影响 +400；
     * 执行后快照与进池到期行各 −200、两条游乐 −50、−150，酒吧份 200。
     */
    @Test
    void secondRetroOnExpiredPooledTicketCountsTheSnapshotOnce() throws Exception {
        String o = sf.order(OLD, 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String[] facts = facts(t);
        settleOldMonths();
        String first = executed(v2, OLD_DAY, 0L, 160L);
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", v2);
        String v3 = sf.sales(f.project, "meituan", 500, null, 3, "active", f.today.plusDays(1));

        String second = executed(v3, OLD_DAY, 400L, 0L);

        assertThat(itemValue(second, o, "original_fee_cent")).isEqualTo(800L);
        assertThat(itemValue(second, o, "impact_cent")).isEqualTo(400L);
        assertThat(sf.deltas(second)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, -200L, "settlement_fact|" + facts[0], -200L,
                "settlement_fact|" + facts[1], -50L, "settlement_fact|" + facts[2], -150L));
        assertThat(sf.channelFee(facts[0]) + sf.deltas(first).get("settlement_fact|" + facts[0])
                + sf.deltas(second).get("settlement_fact|" + facts[0])).isEqualTo(200L);
    }

    /**
     * (b3)（追-17）：两张组合票 16000 一单，第一张从没入场已到期（酒吧进池、有随快照派生的到期差额 +80），第二张游乐 1000 执行前已核销；执行后撤销那次核销
     * → 已冲回按本申请对本单影响 −320 折得 −20，不含派生的进池到期差额（含了得 −25）。
     */
    @Test
    void reversedIgnoresTheDerivedPooledExpiryDelta() throws Exception {
        String o = sf.order(OLD, 16_000L, "meituan", v1);
        String t1 = f.ticket(o, 1, 1, combo());
        String t2 = secondTicket(o);
        f.issue(o);
        String verified = f.verify(t2, park, 1, OLD.plusSeconds(3_600L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        settleOldMonths();
        String app = executed(v2, OLD_DAY, 0L, 320L);
        assertThat(sf.deltas(app)).containsEntry("settlement_fact|" + sf.expiredFact(ent(t1, bar)), 80L);

        reverse(verified, ent(t2, park), o, park);

        assertThat(itemValue(app, o, "impact_cent")).isEqualTo(-320L);
        assertThat(itemValue(app, o, "reversed_cent")).isEqualTo(-20L);
    }

    /** (c) 原来按出厂 0%、新版 8%：池快照 +320，事实 +320、+80、+240（按旧额放大得 0）。 */
    @Test
    void factoryZeroIsRaisedFromNothing() throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 800 WHERE id = ?", v2);
        String o = sf.order(OLD, 8_000L, "meituan", "cfc_default");
        String t = sf.issued(o, 1, 1, combo());
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String[] facts = facts(t);
        assertThat(fees(facts)).containsExactly(0L, 0L, 0L);
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 0L, 640L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 320L, "settlement_fact|" + facts[0], 320L,
                "settlement_fact|" + facts[1], 80L, "settlement_fact|" + facts[2], 240L));
    }

    /** (d) 8%→每张 300、从没入场已到期：快照 −170、进池行 −170；两条游乐按 1000:3000 累计差分 38、112，差 −42、−128，整票恰 300。 */
    @Test
    void rateToFixedSplitsTheRemainderByUnverifiedAmounts() throws Exception {
        fixed(v2, 300L);
        String o = sf.order(OLD, 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String[] facts = facts(t);
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 340L, 0L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, -170L, "settlement_fact|" + facts[0], -170L,
                "settlement_fact|" + facts[1], -42L, "settlement_fact|" + facts[2], -128L));
        assertThat(150L + (80L - 42L) + (240L - 128L)).isEqualTo(300L);
    }

    /**
     * (e) 还有一次有效核销（3000 那条；游乐 1000、酒吧到期）：游乐到期行新额 0（−80），非池剩余之差落在那笔锚点（150−240＝−90），快照 −170；
     * 该人份当天已入场（已开启），酒吧到期份按未开启份为 0、不另出差额（逐份分账按新快照）。
     */
    @Test
    void liveVerificationIsTheAnchorOfTheFixedRemainder() throws Exception {
        fixed(v2, 300L);
        String o = sf.order(OLD, 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String rideFact = f.verify(t, ride, 1, OLD.plusSeconds(3_600L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String parkFact = sf.expiredFact(ent(t, park));
        assertThat(sf.channelFee(sf.expiredFact(ent(t, bar)))).isZero();
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 340L, 0L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, -170L, "settlement_fact|" + parkFact, -80L,
                "settlement_fact|" + rideFact, -90L));
    }

    /** (f) 单人 2 次、酒吧毛额 10000、每张 1000，去过 1 次后到期（进池事实 500）→ 每张 600：事实 −200、快照 −400（opened 当 0 得 −400）。 */
    @Test
    void multiVisitExpiryKeepsTheOpenedShare() throws Exception {
        String old = sf.sales(f.project, "meituan", 0, 1_000L, 1, "inactive", f.today.minusDays(500));
        fixed(v2, 600L);
        String o = sf.order(OLD, 10_000L, "meituan", old);
        String t = sf.issued(o, 1, 2, parts(bar, 10_000L));
        f.verify(t, bar, 1, OLD.plusSeconds(3_600L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String expired = sf.expiredFact(ent(t, bar));
        assertThat(sf.channelFee(expired)).isEqualTo(500L);
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 400L, 0L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, -400L, "settlement_fact|" + expired, -200L));
    }

    /** (f) 两人票只到一人（酒吧各 5000、每张 1000）：没到那一人份到期（进池事实 500）→ 每张 600：事实 −200、快照 −400。 */
    @Test
    void twoPersonTicketKeepsTheArrivedShare() throws Exception {
        String old = sf.sales(f.project, "meituan", 0, 1_000L, 1, "inactive", f.today.minusDays(500));
        fixed(v2, 600L);
        String o = sf.order(OLD, 10_000L, "meituan", old);
        String t = f.ticket(o, 2, 1, parts(bar, 5_000L));
        String absent = f.entitlement("ent2_" + t, "entry", o, t, bar, 1, 5_000L, Timestamp.from(OLD));
        jdbc.update("UPDATE issued_entitlements SET slot_index = 2 WHERE id = ?", absent);
        f.issue(o);
        f.verify(t, bar, 1, OLD.plusSeconds(3_600L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String expired = sf.expiredFact(absent);
        assertThat(sf.channelFee(expired)).isEqualTo(500L);
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 400L, 0L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, -400L, "settlement_fact|" + expired, -200L));
    }

    /** (g) 原尾差：每张 100、三条各 1000 到期（33、33、33，尾差 1 在一行）→ 每张 200：差 +33、+33、+34，加原尾差恰 200；尾差列不变。 */
    @Test
    void originalResidualIsKeptOutOfTheNewSplit() throws Exception {
        String old = sf.sales(f.project, "meituan", 0, 100L, 1, "inactive", f.today.minusDays(500));
        fixed(v2, 200L);
        String park2 = f.merchant("amuse2", "amusement");
        String o = sf.order(OLD, 3_000L, "meituan", old);
        String t = sf.issued(o, 1, 1, parts(park, 1_000L, park2, 1_000L, ride, 1_000L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        List<String> facts = List.of(sf.expiredFact(ent(t, park)), sf.expiredFact(ent(t, park2)), sf.expiredFact(ent(t, ride)));
        String residuals = residuals(facts);
        assertThat(facts.stream().mapToLong(sf::channelFee).sum()).isEqualTo(99L);
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 0L, 0L);

        Map<String, Long> d = sf.deltas(app);
        assertThat(d.values()).containsExactlyInAnyOrder(33L, 33L, 34L);
        assertThat(99L + 1L + d.values().stream().mapToLong(Long::longValue).sum()).isEqualTo(200L);
        assertThat(residuals(facts)).isEqualTo(residuals);
    }

    /** (h) 分两批到期（第一批收了每张 100、第二批 0）→ 每张 160：只有第一批那行差 +60，第二批 0。 */
    @Test
    void onlyTheEarliestBatchCarriesTheFixedFee() throws Exception {
        String old = sf.sales(f.project, "meituan", 0, 100L, 1, "inactive", f.today.minusDays(500));
        fixed(v2, 160L);
        String o = sf.order(OLD, 2_000L, "meituan", old);
        String t = f.ticket(o, 2, 1, parts(park, 1_000L));
        String second = f.entitlement("ent2_" + t, "amusement_entry", o, t, park, 1, 1_000L, Timestamp.from(OLD));
        String first = expiredFact(ent(t, park), o, t, OLD.plusSeconds(86_400L * 10), 100L);
        String later = expiredFact(second, o, t, OLD.plusSeconds(86_400L * 30), 0L);
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 0L, 0L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("settlement_fact|" + first, 60L)).doesNotContainKey("settlement_fact|" + later);
    }

    /** (i) 10% 执行后再追 5%：第二份各目标的现行额含第一份差额，两份各自留行。 */
    @Test
    void secondApplicationStartsFromTheFirst() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String first = executed(v2, yesterday, 0L, 160L);
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", v2);
        String v3 = sf.sales(f.project, "meituan", 500, null, 3, "active", f.today.plusDays(1));

        String second = executed(v3, yesterday, 400L, 0L);

        assertThat(sf.deltas(first)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 80L, "ticket|" + t, 80L));
        assertThat(sf.deltas(second)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, -200L, "ticket|" + t, -200L));
    }

    /**
     * (j) 并发（追-2）：线程甲持全局执行锁、写下另一份的 ticket 行 +80 未提交；线程乙执行 5% 那版 500 毫秒内不返回，甲提交后乙从 8%＋80 起算得本份
     * −200、合计 −120。要提交数据，自己建自己清（乙的综合体、单与版本在乙的事务里、随回滚）。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void executionsWaitForTheGlobalLock() throws Exception {
        String key = Long.toHexString(System.nanoTime());
        String o = "o_sf395g_" + key;
        String earlier = "scra_sf395g2_" + key;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            application(earlier);
            Future<?> a = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                retroRepository.lockExecution();
                jdbc.update("""
                        INSERT INTO ticket_retro_deltas (application_id, round_no, component, target_type, target_id, order_id, delta_cent, base_cent,
                            executed_at) VALUES (?, 1, 'sales_fee', 'ticket', ?, ?, 80, 4000, clock_timestamp())""", earlier, "tk_" + o, o);
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<String> b = pool.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
                tx.setRollbackOnly();
                return laterExecution(key, o);
            }));
            assertThatThrownBy(() -> b.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            a.get(10, TimeUnit.SECONDS);
            assertThat(b.get(60, TimeUnit.SECONDS)).isEqualTo("-200|-120");
        } finally {
            release.countDown();
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
            jdbc.update("DELETE FROM ticket_retro_deltas WHERE application_id LIKE 'scra_sf395g2_%'");
            jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id LIKE 'scra_sf395g2_%'");
        }
    }

    /**
     * (k) 按比例与补分（2026-12-02 E1-Q1、E1C-Q4）：系统 −160，登记补付 150 → 池 +75、ticket +75（base 4000）；执行后游乐 1000 核销读到 19；
     * 再登 10 → 第 2 轮池 +5、游乐事实 +1、ticket +4（base 3000）；之后 3000 那条核销读到 56＋4＝60，各目标合计恰 160。
     */
    @Test
    void registeredAmountIsSharedThenToppedUp() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        String app = executed(v2, yesterday, 0L, 150L);
        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 75L, "ticket|" + t, 75L));
        assertThat(sf.base(app, 1, t)).isEqualTo(4_000L);

        String parkFact = writtenNow(f.verify(t, park, 1, Instant.now()));
        assertThat(ticketShare(parkFact)).isEqualTo(19L);

        f.register(app, 0L, 10L).andExpect(status().isOk());

        assertThat(round(app, 2)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + t, 5L, "settlement_fact|" + parkFact, 1L,
                "ticket|" + t, 4L));
        assertThat(sf.base(app, 2, t)).isEqualTo(3_000L);
        String rideFact = writtenNow(f.verify(t, ride, 1, Instant.now()));
        assertThat(ticketShare(rideFact)).isEqualTo(60L);
        Map<String, Long> d = sf.deltas(app);
        assertThat(d.get("pool_snapshot|" + t) + d.get("settlement_fact|" + parkFact) + ticketShare(parkFact) + ticketShare(rideFact)).isEqualTo(160L);
    }

    /** (k) 执行后酒吧入场（进池 4000）落账：月结 retro_delta_cent 只含游乐那笔摊到的 19，不含 ticket 行按酒吧入场额的摊额（池那份只在快照上）。 */
    @Test
    void pooledEntryAfterExecutionReadsNoTicketShare() throws Exception {
        String o = sf.order(at(yesterday, 14), 8_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, combo());
        executed(v2, yesterday, 0L, 150L);
        writtenNow(f.verify(t, bar, 1, Instant.now()));
        writtenNow(f.verify(t, park, 1, Instant.now()));

        Instant start = YearMonth.from(f.today).atDay(1).atStartOfDay(LocalZone.ID).toInstant();
        Instant end = YearMonth.from(f.today).plusMonths(1).atDay(1).atStartOfDay(LocalZone.ID).toInstant();
        long retro = bills.aggregateChannelRevenue(f.project, start, end, null, end).stream()
                .filter(r -> "meituan".equals(r.salesChannel())).mapToLong(JdbcSettlementBillRepository.ChannelRevenue::retroDeltaCent).sum();
        assertThat(retro).isEqualTo(19L);
    }

    /** (k) 到期归自己的单照进比例：纯酒吧通票从没入场已到期、组合票各 −80，登记补付 120 → 两单各 60（当自收全额共 160 即红）。 */
    @Test
    void expiredOwnStaysInTheRatio() throws Exception {
        String pure = sf.order(OLD, 4_000L, "meituan", v1);
        String tb = sf.issued(pure, 1, 1, parts(bar, 4_000L));
        String mixed = sf.order(OLD.plusSeconds(3_600L), 4_000L, "meituan", v1);
        String tc = sf.issued(mixed, 1, 1, parts(bar, 2_000L, park, 2_000L));
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        settleOldMonths();

        String app = executed(v2, OLD_DAY, 0L, 120L);

        assertThat(sf.deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("pool_snapshot|" + tb, 60L,
                "settlement_fact|" + sf.expiredFact(ent(tb, bar)), 60L, "pool_snapshot|" + tc, 30L,
                "settlement_fact|" + sf.expiredFact(ent(tc, bar)), 30L, "settlement_fact|" + sf.expiredFact(ent(tc, park)), 30L));
    }

    // ---------- 夹具 ----------

    private Map<String, Long> combo() {
        return parts(bar, 4_000L, park, 1_000L, ride, 3_000L);
    }

    private void fixed(String config, long perTicket) {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 0, fixed_amount_cent = ? WHERE id = ?", perTicket, config);
    }

    /** 最高权限提交、财务登记对方退回 refunded／补付 paid、最高权限执行。返回申请编号。 */
    private String executed(String config, LocalDate from, long refunded, long paid) throws Exception {
        String app = f.read(f.submit(master(), config, from).andExpect(status().isOk())).path("data").path("id").asText();
        if (refunded + paid > 0L) { // 单里只有游乐自己收的款，不用登记对方结清（2026-12-02 RF-Q3「游乐公司等自收那部分不等登记」；第 1113 条）
            f.register(app, refunded, paid).andExpect(status().isOk());
        }
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(f.appStatus(app)).isEqualTo("executed");
        return app;
    }

    /** 本申请明细里该单的某个数。 */
    private long itemValue(String app, String o, String field) throws Exception {
        for (var i : f.detail(app).path("items")) {
            if (o.equals(i.path("document_id").asText())) {
                return i.path(field).asLong();
            }
        }
        throw new AssertionError("明细里没有 " + o);
    }

    /** 同单第二张组合票（票号 tk2_单号，各份同 combo）。返回票号。 */
    private String secondTicket(String o) {
        String t = "tk2_" + o;
        Timestamp at = jdbc.queryForObject("SELECT paid_at FROM ticket_orders WHERE id = ?", Timestamp.class, o);
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 2, 1, 1, 'active', ?, ?)""", t, "NO" + t, o, f.type, at, at);
        combo().forEach((merchant, allocated) -> f.entitlement(o, t, merchant, 1, allocated, at));
        return t;
    }

    /** 撤销某次核销（冲正消费者本体），冲正事实写入时刻取此刻。 */
    private void reverse(String fact, String entitlement, String o, String merchant) {
        String vid = fact.substring("st_vs_".length());
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversedConsumer);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, entitlement, o, merchant, 1));
        writtenNow("st_vr_rv_" + vid);
    }

    /** 酒吧、游乐 1000、游乐 3000 三条到期事实。 */
    private String[] facts(String t) {
        return new String[] {sf.expiredFact(ent(t, bar)), sf.expiredFact(ent(t, park)), sf.expiredFact(ent(t, ride))};
    }

    private List<Long> fees(String[] facts) {
        List<Long> out = new ArrayList<>();
        for (String fact : facts) {
            out.add(sf.channelFee(fact));
        }
        return out;
    }

    /** 固化行、池快照、本单事实逐列。 */
    private String untouched(String o) {
        return jdbc.queryForList("SELECT row_to_json(x)::text FROM ticket_order_channel_fees x WHERE order_id = ?", String.class, o)
                + "" + jdbc.queryForList("SELECT row_to_json(x)::text FROM pass_pool_snapshots x WHERE order_id = ? ORDER BY ticket_instance_id",
                String.class, o)
                + jdbc.queryForList("SELECT row_to_json(x)::text FROM settlement_transactions x WHERE order_id = ? ORDER BY id", String.class, o);
    }

    private String residuals(List<String> facts) {
        List<String> out = new ArrayList<>();
        for (String fact : facts) {
            out.add(jdbc.queryForObject("SELECT COALESCE(channel_fee_residual_cent, 0) || '|' || COALESCE(channel_fee_residual_entity_id, '')"
                    + " FROM settlement_transactions WHERE id = ?", String.class, fact));
        }
        return String.join(",", out);
    }

    private Map<String, Long> round(String app, int round) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT target_type, target_id, SUM(delta_cent) FROM ticket_retro_deltas WHERE application_id = ? AND round_no = ?"
                + " AND component = 'sales_fee' GROUP BY target_type, target_id", rs -> {
            out.put(rs.getString(1) + "|" + rs.getString(2), rs.getLong(3));
        }, app, round);
        return out;
    }

    /** 该核销事实从 ticket 行摊到的佣金差额（月结同式）。 */
    private long ticketShare(String fact) {
        return jdbc.queryForObject("SELECT " + TicketRetroDeltas.TICKET_DELTA.formatted("sales_fee", "st",
                "COALESCE(st.domain_share_cent, st.verified_amount_cent)") + " FROM settlement_transactions st WHERE st.id = ?", Long.class, fact);
    }

    /** 生产里核销事实在提交后另开事务写，created_at 是那一刻；测试事务里 now() 停在事务开始，改成写入时刻。 */
    private String writtenNow(String fact) {
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET created_at = clock_timestamp() WHERE id = ?", fact);
        return fact;
    }

    /** 直插一条到期未核销事实（批次＝created_at）。返回事实编号。 */
    private String expiredFact(String entitlement, String o, String t, Instant at, long fee) {
        String id = "st_sf395_ue_" + entitlement;
        AppendOnlyTestBypass.update(jdbc, """
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                    total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type,
                    project_id, settlement_status, entitlement_valid_to, business_at, discount_amount_cent, created_at, updated_at, order_id,
                    merchant_id, parent_ticket_id, channel_fee_cent)
                VALUES (?, ?, 'unverified_expired', ?, 'amusement_entry', 0, 1, 1, 1000, 0, 1000, 'merchant', ?, 'confirmed', ?, ?, 0, ?, ?, ?, ?, ?, ?)
                """, id, id.toUpperCase(), entitlement, f.project, Timestamp.from(at), Timestamp.from(at), Timestamp.from(at), Timestamp.from(at),
                o, park, t, fee);
        return id;
    }

    private void settleOldMonths() {
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY));
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY).plusMonths(1));
    }

    private void application(String id) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, 'channel_fee', 'cfc_default', DATE '2007-01-01', DATE '2007-01-31',"
                + " '并发', 'executed', 'usr_sf395', 'late_contract', '第三方平台佣金')", id);
    }

    /** 并发例线程乙：综合体、游乐 4000 一张票的美团单（按第 1 版 8% 固化）、第 3 版 5%（今天生效），直走执行段（按费率结过）。返回「本份|该票合计」。 */
    private String laterExecution(String key, String o) {
        String project = "prj_sf395g_" + key;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '并发佣金追溯综合体', 'active', now(), now())",
                project);
        String type = "tt_sf395g_" + key;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)
                VALUES (?, '并发佣金追溯通票', 'fixed_price', FALSE, 'published', now(), now())""", type);
        String merchant = "m_sf395g_" + key;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '并发游乐', 'amusement', 'active', ?, now(), now())", merchant, project);
        LocalDate today = businessDays.businessDate(project, null, Instant.now());
        Instant paidAt = at(today.minusDays(3), 14);
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id, paid_at)
                VALUES (?, ?, ?, 1, 'meituan', 4000, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)""", o, "SFG" + key, type, at, at, project, at);
        String old = "cfc_sf395g1_" + key;
        String later = "cfc_sf395g3_" + key;
        jdbc.update("""
                INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer, version_no)
                VALUES (?, ?, 'meituan', 800, ?, 'inactive', FALSE, 'sales', 1), (?, ?, 'meituan', 500, ?, 'active', FALSE, 'sales', 3)""",
                old, project, today.minusDays(400), later, project, today);
        jdbc.update("""
                INSERT INTO ticket_order_channel_fees (order_id, project_id, sales_channel, sales_fee_config_id, sales_fee_bps, sales_fee_config_version,
                    sales_fixed_at) VALUES (?, ?, 'meituan', ?, 800, 1, ?)""", o, project, old, at);
        String ticket = "tk_" + o;
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, 1, 1, 'active', ?, ?)""", ticket, "NO" + ticket, o, type, at, at);
        String template = "et_sf395g_" + key;
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,
                    merchant_id, created_at, updated_at) VALUES (?, '入场', 'amusement_entry', 1, 0, 'active', ?, now(), now())""", template, merchant);
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code,
                    entitlement_type, merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at,
                    allocated_revenue_cent, parent_ticket_id, slot_index)
                VALUES (?, ?, ?, ?, ?, 'amusement_entry', ?, 1, 0, 'active', ?, ?, now(), now(), 4000, ?, 1)""",
                "ent_" + ticket, type, o, template, "ent_" + ticket, merchant, at, Timestamp.from(paidAt.plusSeconds(86_400L * 30)), ticket);
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by,
                    decided_by, decided_at)
                VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance', 'fixture-approver',
                    now() - interval '1 day')""", "ipdr_sf395g_" + key);
        String app = "scra_sf395g3_" + key;
        application(app);
        SettlementConfigRetroRecalculator recalculator = recalculators.stream().filter(r -> "channel_fee".equals(r.configType()) && r.owns(later)).findFirst().orElseThrow();
        LocalDate day = businessDays.businessDate(project, null, paidAt);
        SettlementConfigRetroService target = AopTestUtils.getUltimateTargetObject(service);
        target.run(new SettlementConfigRetroRecalculator.RetroScope(app, recalculator.version(later), day, day, null, Set.of(project)), recalculator,
                SettlementConfigRetroService.Mode.EXECUTE, false, 1, new SettlementConfigRetroRecalculator.CounterpartySettled(0L, 0L, true), 0L, true);
        return jdbc.queryForObject("SELECT SUM(delta_cent) FILTER (WHERE application_id = ?) || '|' || SUM(delta_cent) FROM ticket_retro_deltas"
                + " WHERE component = 'sales_fee' AND target_type = 'ticket' AND target_id = ?", String.class, app, ticket);
    }
}
