package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.AppendOnlyTestBypass;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1-RF1：通路费分摊记账（追-76「先不分，等执行时再整单重摊」、追-85、追-86「按当初同一套逐份细算」、追-88）。每次按整单分摊
 * 记一行（本份额、累计到本份），取费在累加进度之后（追溯执行持本单行锁写付款差额，分摊者等它提交后按追溯后的整单费分）；到期进池份记下到期那一刻的
 * 已开启次数与拆分权重。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class RouteFeePartsJdbcTests {

    /** 到期用例的远离今日的确定时刻：出票 T−30 天，票面 T 到期，作业 AFTER 跑。 */
    private static final Instant T = Instant.parse("2012-05-01T00:00:00Z");
    private static final Instant AFTER = T.plusSeconds(86_400L);
    private static final Instant SOLD = T.minusSeconds(86_400L * 30);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementExpiryJob expiryJob;

    private RouteFeeRetroFixture f;
    private String bar;
    private String park;

    /** 并发用例要提交数据、不建这些，其余各例先调。 */
    private void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        bar = f.merchant("bar", "bar");
        park = f.merchant("park", "amusement");
    }

    /** 一单 10000 微信付、固化 60：通票酒吧份 6000 进池、游乐首次核销 2000 → 两行分摊记账，快照 36、事实 12。 */
    @Test
    void partsRecorded() throws Exception {
        seed();
        String[] sold = combo();
        String fact = f.verify(sold[1], park, 1, SOLD.plusSeconds(3_600L));

        assertThat(rows(sold[0])).containsExactly("pool_snapshot|" + sold[1] + "|6000|6000", "settlement_fact|" + fact + "|2000|8000");
        assertThat(jdbc.queryForObject("SELECT route_fee_cent FROM pass_pool_snapshots WHERE ticket_instance_id = ?", Long.class, sold[1]))
                .isEqualTo(36L);
        assertThat(routeFee(fact)).isEqualTo(12L);
    }

    /** 已执行的追溯在付款上记了 −22：第二次游乐核销 2000 按追溯后的整单费 38 分，得 8（38−30）。 */
    @Test
    void shareAfterRetro() throws Exception {
        seed();
        String[] sold = combo();
        f.verify(sold[1], park, 1, SOLD.plusSeconds(3_600L));
        String pay = jdbc.queryForObject("SELECT payment_intent_id FROM ticket_payment_route_fees WHERE order_id = ?", String.class, sold[0]);
        f.executedDelta("route_fee", "payment", pay, sold[0], -22L);

        assertThat(routeFee(f.verify(sold[1], park, 2, SOLD.plusSeconds(7_200L)))).isEqualTo(8L);
    }

    /** 线程甲持本单行锁写付款差额 −22 未提交：线程乙分摊 500 毫秒内不返回；甲提交后乙得 8。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void shareWaitsForExecution() throws Exception {
        String key = Long.toHexString(System.nanoTime());
        String order = "o_rf395c_" + key;
        String pay = "pi_rf395c_" + key;
        String app = "scra_rf395c_" + key;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            jdbc.update("""
                    INSERT INTO ticket_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel,
                        status, created_at, updated_at) VALUES (?, 'ticket_order', ?, 10000, 'CNY', 'wechat', 'succeeded', now(), now())""", pay, order);
            jdbc.update("INSERT INTO ticket_payment_route_fees (payment_intent_id, order_id, payment_channel, amount_cent, fee_cent) VALUES (?, ?, 'wechat', 10000, 60)",
                    pay, order);
            jdbc.update("INSERT INTO ticket_order_channel_fees (order_id, route_allocated_part_cent) VALUES (?, 8000)", order);
            jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                    + " submitted_by, reason_category, fee_label) VALUES (?, 'channel_fee', 'cfc_default', DATE '2007-01-01', DATE '2007-01-31',"
                    + " '并发', 'executed', 'usr_rf395', 'late_contract', '支付通路费')", app);
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<?> a = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.queryForList("SELECT order_id FROM ticket_order_channel_fees WHERE order_id = ? FOR UPDATE", String.class, order);
                jdbc.update("""
                        INSERT INTO ticket_retro_deltas (application_id, round_no, component, target_type, target_id, order_id, delta_cent, executed_at)
                        VALUES (?, 1, 'route_fee', 'payment', ?, ?, -22, now())""", app, pay, order);
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Long> b = pool.submit(() -> shares.shareOf(order, 2_000L, "settlement_fact", "st_vs_rf395c_" + key));
            assertThatThrownBy(() -> b.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            a.get(10, TimeUnit.SECONDS);
            assertThat(b.get(10, TimeUnit.SECONDS)).isEqualTo(8L);
        } finally {
            pool.shutdownNow();
            jdbc.update("DELETE FROM ticket_route_fee_parts WHERE order_id = ?", order);
            jdbc.update("DELETE FROM ticket_retro_deltas WHERE application_id = ?", app);
            jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id = ?", app);
            jdbc.update("DELETE FROM ticket_order_channel_fees WHERE order_id = ?", order);
            jdbc.update("DELETE FROM ticket_payment_route_fees WHERE order_id = ?", order);
            AppendOnlyTestBypass.updateOnTable(jdbc, "ticket_payment_intents", "trg_append_only_d",
                    "DELETE FROM ticket_payment_intents WHERE business_order_id = ?", order);
        }
    }

    /**
     * 两次入场的通票只入一次即到期：入场 4000（2 次用 1 次）与赠饮 2000（2 次用 1 次），快照通路费 36 → 到期拆法两行 opened=1、seq 0/1、权重 2000/1000，
     * 两条到期事实 12、6。
     */
    @Test
    void expirySharesRecorded() throws Exception {
        seed();
        String[] sold = barTicket();

        expiryJob.expireUnverified(AFTER);

        assertThat(jdbc.queryForList("SELECT opened || '|' || seq || '|' || weight_cent FROM ticket_pooled_expiry_shares WHERE ticket_instance_id = ?"
                + " ORDER BY seq", String.class, sold[1])).containsExactlyInAnyOrder("1|0|" + weightOf(sold[1], 0), "1|1|" + weightOf(sold[1], 1));
        assertThat(jdbc.queryForList("SELECT weight_cent FROM ticket_pooled_expiry_shares WHERE ticket_instance_id = ?", Long.class, sold[1]))
                .containsExactlyInAnyOrder(2_000L, 1_000L);
        assertThat(expiredRouteFee(sold[2])).isEqualTo(12L);
        assertThat(expiredRouteFee(sold[3])).isEqualTo(6L);
    }

    /** 作业入参 now 之后 1 秒执行的追溯（池快照 −13，36→23）也算进：到期两行合计 11（share(23,2,1)）。 */
    @Test
    void expiryCutoffAfterLock() throws Exception {
        seed();
        String[] sold = barTicket();
        String app = f.executedDelta("route_fee", "pool_snapshot", sold[1], sold[0], -13L);
        jdbc.update("UPDATE ticket_retro_deltas SET executed_at = ? WHERE application_id = ?", Timestamp.from(AFTER.plusSeconds(1L)), app);

        expiryJob.expireUnverified(AFTER);

        assertThat(expiredRouteFee(sold[2]) + expiredRouteFee(sold[3])).isEqualTo(11L);
    }

    /** 非进池到期：纯游乐票 10000 到期 → 分摊记账一行（到期事实）；再跑作业不增行。 */
    @Test
    void nonPoolExpiryRecordsOnePart() throws Exception {
        seed();
        String order = f.order(SOLD, 10_000L, 60L, null);
        f.ticket(order, 1, 1, parts(park, 10_000L));
        f.issue(order);

        expiryJob.expireUnverified(AFTER);
        expiryJob.expireUnverified(AFTER);

        List<String> rows = rows(order);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).startsWith("settlement_fact|st_ue_").endsWith("|10000|10000");
    }

    // ---------- 夹具 ----------

    /** 组合通票：一单 10000、通路费 60；酒吧入场 6000（1 次）进池、游乐 4000（2 次）。返回 {单, 票}。 */
    private String[] combo() {
        String order = f.order(SOLD, 10_000L, 60L, null);
        String ticket = f.ticket(order, 1, 1, parts(bar, 6_000L));
        f.entitlement(order, ticket, park, 2, 4_000L, Timestamp.from(SOLD));
        f.issue(order);
        return new String[] {order, ticket};
    }

    /** 全酒吧两次入场通票：一单 6000、通路费 36；入场 4000、赠饮 2000，各 2 次用 1 次，票面 T 到期。返回 {单, 票, 入场权益, 赠饮权益}。 */
    private String[] barTicket() {
        String order = f.order(SOLD, 6_000L, 36L, null);
        String ticket = f.ticket(order, 1, 2, parts(bar, 4_000L));
        String drink = f.entitlement("ent_drink_" + ticket, "drink", order, ticket, bar, 2, 2_000L, Timestamp.from(SOLD));
        f.issue(order);
        String entry = "ent_" + ticket + "_" + bar;
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id IN (?, ?)", entry, drink);
        return new String[] {order, ticket, entry, drink};
    }

    private List<String> rows(String order) {
        return jdbc.queryForList("SELECT target_type || '|' || target_id || '|' || part_cent || '|' || part_to_cent FROM ticket_route_fee_parts"
                + " WHERE order_id = ? ORDER BY part_to_cent", String.class, order);
    }

    private long routeFee(String fact) {
        return jdbc.queryForObject("SELECT route_fee_cent FROM settlement_transactions WHERE id = ?", Long.class, fact);
    }

    private long expiredRouteFee(String entitlement) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(route_fee_cent), 0) FROM settlement_transactions WHERE entitlement_id = ?"
                + " AND transaction_type = 'unverified_expired'", Long.class, entitlement);
    }

    private long weightOf(String ticket, int seq) {
        return jdbc.queryForObject("SELECT weight_cent FROM ticket_pooled_expiry_shares WHERE ticket_instance_id = ? AND seq = ?", Long.class, ticket, seq);
    }
}
