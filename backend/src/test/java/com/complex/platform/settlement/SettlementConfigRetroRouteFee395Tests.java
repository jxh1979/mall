package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1-RF3、E1-RF4：支付通路费层追溯，真实请求、真实授权链，夹具随测试事务回滚。第 1 版 60 万分比 inactive、第 2 版 38 万分比
 * active、生效起始日期＝今天营业日；基准为昨天 14:00 微信付 10000 的组合通票（酒吧份 6000 进池、游乐 4000 两次），付款时按第 1 版固化 60。
 * 依据：追-70～追-94（列单与执行）、裁决 82（原单一分不动、另记追溯记录）、2026-12-02 RF-Q1、E1-Q1、E1-Q3、RF-Q3（对方结清与按登记数分）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SettlementConfigRetroRouteFee395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private RouteFeeRetroRecalculator recalculator;
    @Autowired private SettlementConfigScheduledActivationService activation;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementPostingService posting;
    @Autowired private SettlementExpiryJob expiryJob;
    @Autowired private SettlementReconciliationJob reconciliation;
    @Autowired private SettlementReversedConsumer reversedConsumer;
    @Autowired private JdbcSettlementConfigRetroRepository retroRepository;
    @Autowired private SettlementConfigRetroService service;

    /** 到期用例远离今日的出票时刻（北京 2012-04-01 14:00），票面 30 天后到期。 */
    private static final Instant OLD = Instant.parse("2012-04-01T06:00:00Z");
    private static final LocalDate OLD_DAY = LocalDate.of(2012, 4, 1);

    private RouteFeeRetroFixture f;
    private String bar;
    private String park;
    private String v1;
    private String v2;
    private LocalDate yesterday;
    private String order;
    private String ticket;
    private String pay;

    @BeforeEach
    void seed() throws Exception {
        if (!TestTransaction.isActive()) {
            return; // 并发例要提交数据，自己建自己清
        }
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        bar = f.merchant("bar", "bar");
        park = f.merchant("park", "amusement");
        v1 = f.route(60, 1, "inactive", f.today.minusDays(400));
        v2 = f.route(38, 2, "active", f.today);
        yesterday = f.today.minusDays(1);
        f.retroRoute();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // ================= 列单（E1-RF3） =================

    /** RF3 ①：versions 只列通路费层、非草案、生效过、填了生效起始日期的；中文摘要不露通路码、万分比与编号。 */
    @Test
    void versionsListTheRouteLayerOnly() throws Exception {
        String scheduled = f.route(50, 3, "scheduled", f.today.plusDays(5));
        String undated = f.route("alipay", 50, 1, "inactive", null);
        String draft = "cfc_rf395_draft_" + f.s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer, version_no)"
                + " VALUES (?, ?, 'wechat', 70, ?, 'active', TRUE, 'route', 4)", draft, f.project, f.today.plusDays(9));
        String sales = "cfc_rf395_sales_" + f.s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer, version_no)"
                + " VALUES (?, ?, 'meituan', 800, ?, 'active', FALSE, 'sales', 1)", sales, f.project, f.today.minusDays(400));

        JsonNode versions = f.read(f.get(f.staff, "/retro-applications").andExpect(status().isOk())).path("data").path("versions");
        Map<String, JsonNode> byId = new TreeMap<>();
        versions.forEach(v -> byId.put(v.path("config_id").asText(), v));
        assertThat(byId).containsKeys(v1, v2).doesNotContainKeys(scheduled, undated, draft);
        // 第十八批 DH 段第 395 条 E1C-R2 起第三方平台佣金层由 SalesChannelFeeRetroRecalculator 列出，本类只核通路费层不认它。
        assertThat(byId.get(v1).path("replaced").asBoolean()).isTrue();
        assertThat(byId.get(v2).path("replaced").asBoolean()).isFalse();
        assertThat(byId.get(v2).path("summary").asText())
                .isEqualTo("支付通路费：通路费追溯综合体 · 微信 0.38%（第 2 版，" + RetroText.date(f.today) + "生效）")
                .doesNotContain("wechat", "万分比", "cfc_");
        assertThat(recalculator.owns(sales)).isFalse();
        assertThat(recalculator.owns(v1)).isTrue();
    }

    /** RF3 ②：一笔票款一条，9940→9962、影响 22，费用 60→38，原费率「0.60%（第 1 版）」；固化行、池快照、事实一行未变。 */
    @Test
    void submitListsThePaymentWithoutTouchingLedgers() throws Exception {
        base();
        String app = submitted(f.staff, v2, yesterday);

        JsonNode items = f.detail(app).path("items");
        assertThat(items).hasSize(1);
        JsonNode item = items.get(0);
        assertThat(item.path("document_type").asText()).isEqualTo("ticket_payment_route_fee");
        assertThat(item.path("document_id").asText()).isEqualTo(pay);
        assertThat(item.path("original_amount_cent").asLong()).isEqualTo(9_940L);
        assertThat(item.path("retro_amount_cent").asLong()).isEqualTo(9_962L);
        assertThat(item.path("impact_cent").asLong()).isEqualTo(22L);
        assertThat(item.path("original_fee_cent").asLong()).isEqualTo(60L);
        assertThat(item.path("retro_fee_cent").asLong()).isEqualTo(38L);
        assertThat(item.path("original_label").asText()).isEqualTo("0.60%（第 1 版）");
        assertThat(item.path("document_label").asText()).contains("票款", "微信付 100.00 元");
        assertThat(jdbc.queryForObject("SELECT fee_cent FROM ticket_payment_route_fees WHERE payment_intent_id = ?", Long.class, pay)).isEqualTo(60L);
        assertThat(jdbc.queryForObject("SELECT route_fee_cent FROM pass_pool_snapshots WHERE ticket_instance_id = ?", Long.class, ticket)).isEqualTo(36L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE order_id = ?", Integer.class, order)).isZero();
    }

    /** RF3 ③：储值、支付宝、别的综合体、未付清、已取消的不列；美团回流款按美团通路费版本列。 */
    @Test
    void onlyPaidPaymentsOfThisChannelAndProjectAreListed() throws Exception {
        base();
        String stored = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_payment_route_fees SET payment_channel = 'stored_value' WHERE order_id = ?", stored);
        String alipay = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_payment_route_fees SET payment_channel = 'alipay' WHERE order_id = ?", alipay);
        String other = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_payment_route_fees SET project_id = 'prj_rf395_elsewhere' WHERE order_id = ?", other);
        String unpaid = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_orders SET pay_status = 'unpaid' WHERE id = ?", unpaid);
        String cancelled = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_orders SET status = 'cancelled' WHERE id = ?", cancelled);
        String m1 = f.route("meituan", 60, 1, "inactive", f.today.minusDays(400));
        String m2 = f.route("meituan", 38, 2, "active", f.today);
        String meituan = f.orderOnly(at(yesterday, 16), 10_000L);
        String meituanPay = f.pay(meituan, "meituan", 10_000L, 60L, m1, at(yesterday, 16));

        assertThat(documentIds(submitted(f.staff, v2, yesterday))).containsExactly(pay);
        assertThat(documentIds(submitted(f.staff, m2, yesterday))).containsExactly(meituanPay);
    }

    /** RF3 ④（追-16、追-90）：两单各 10000，一单退款成功 10000 → 只列另一单、影响 22；退款还在 approved 的照列，两单合计 44。 */
    @Test
    void refundedPaymentsAreNetted() throws Exception {
        base();
        String refunded = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        jdbc.update("""
                INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at, updated_at)
                VALUES (?, ?, 10000, '客人使用前申请退票', 'original', 'success', 'tester', now(), now())""", "rf_rf395_" + f.s, refunded);

        assertThat(documentIds(submitted(f.staff, v2, yesterday))).containsExactly(pay);
        jdbc.update("UPDATE ticket_refunds SET status = 'approved' WHERE id = ?", "rf_rf395_" + f.s);
        assertThat(f.detail(submitted(f.staff, v2, yesterday)).path("submitted_impact_cent").asLong()).isEqualTo(44L);
    }

    /** RF3 ⑤：两人票安全例外退一人（退 5000 / 整单 10000）→ 一条，净 5000，费用 30→19，影响 11。 */
    @Test
    void partialRefundKeepsTheRest() throws Exception {
        base();
        jdbc.update("""
                INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at, updated_at)
                VALUES (?, ?, 5000, '安全例外退一人', 'original', 'success', 'tester', now(), now())""", "rf_rf395_" + f.s, order);

        JsonNode item = f.detail(submitted(f.staff, v2, yesterday)).path("items").get(0);
        assertThat(item.path("original_fee_cent").asLong()).isEqualTo(30L);
        assertThat(item.path("retro_fee_cent").asLong()).isEqualTo(19L);
        assertThat(item.path("original_amount_cent").asLong()).isEqualTo(4_970L);
        assertThat(item.path("impact_cent").asLong()).isEqualTo(11L);
    }

    /** RF3 ⑥：储值先付 4000（费 24）、微信补 6000（费 36）→ 只列微信一笔，5964→5977、影响 13。 */
    @Test
    void mixedPaymentListsOnlyTheRoutePayment() throws Exception {
        String mixed = f.orderOnly(at(yesterday, 14), 10_000L);
        f.pay(mixed, "stored_value", 4_000L, 24L, null, at(yesterday, 14));
        String wechat = f.pay(mixed, "wechat", 6_000L, 36L, v1, at(yesterday, 14));

        JsonNode items = f.detail(submitted(f.staff, v2, yesterday)).path("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).path("document_id").asText()).isEqualTo(wechat);
        assertThat(items.get(0).path("original_amount_cent").asLong()).isEqualTo(5_964L);
        assertThat(items.get(0).path("retro_amount_cent").asLong()).isEqualTo(5_977L);
        assertThat(items.get(0).path("impact_cent").asLong()).isEqualTo(13L);
    }

    /** RF3 ⑦：付款时没配（编号空、费 0），新建第 1 版 50 万分比 → 影响 −50，原费率「原来没配费率」、单独一组。 */
    @Test
    void unconfiguredPaymentsShowAsNeverConfigured() throws Exception {
        String first = f.route("alipay", 50, 1, "active", f.today);
        String o = f.orderOnly(at(yesterday, 14), 10_000L);
        f.pay(o, "alipay", 10_000L, 0L, null, at(yesterday, 14));

        JsonNode app = f.detail(submitted(f.staff, first, yesterday));
        assertThat(app.path("items").get(0).path("impact_cent").asLong()).isEqualTo(-50L);
        assertThat(app.path("items").get(0).path("original_label").asText()).isEqualTo("原来没配费率");
        assertThat(app.path("by_original").toString()).contains("原来没配费率");
    }

    /**
     * RF3 ⑨（E1-RF2、E1C-R1 第三条）：按客人付款时间判，没存的取固化那一刻。X 付款时间＝起始日、固化在今天 → 列，营业日＝起始日；Y 没带付款时间、
     * 固化在范围外 → 不列；Z 付款时间早于起始日、固化在范围内 → 不列。
     */
    @Test
    void customerPaidAtDecidesTheDay() throws Exception {
        LocalDate from = yesterday.minusDays(2);
        String x = f.order(at(f.today, 1), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_orders SET customer_paid_at = ? WHERE id = ?", Timestamp.from(at(from, 14)), x);
        String y = f.order(at(f.today, 1), 10_000L, 60L, v1);
        String z = f.order(at(yesterday, 14), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_orders SET customer_paid_at = ? WHERE id = ?", Timestamp.from(at(from.minusDays(1), 14)), z);
        jdbc.update("UPDATE ticket_payment_route_fees SET fixed_at = ? WHERE order_id IN (?, ?)", Timestamp.from(at(f.today, 1).plusSeconds(3_600L * 13)), x, y);

        JsonNode items = f.detail(submitted(f.staff, v2, from)).path("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).path("document_id").asText()).isEqualTo(payOf(x));
        assertThat(items.get(0).path("business_date").asText()).isEqualTo(from.toString());
    }

    /**
     * RF3 ⑧（追-37、追-38）：全平台第 2 版不列付款时按本综合体特例付的；特例第 2 版能改当时按全平台默认付的；特例执行过的（含影响恰为 0 的）全平台第 3 版
     * 也不列，之后按全平台默认付的照列。
     */
    @Test
    void platformVersionLeavesProjectRowsAlone() throws Exception {
        String p1 = platformRoute(60, 1, "inactive", f.today.minusDays(400));
        String p2 = platformRoute(38, 2, "active", f.today);
        String byProject = payOf(f.order(at(yesterday, 14), 10_000L, 60L, v1));
        String byPlatform = payOf(f.order(at(yesterday, 15), 10_000L, 60L, p1));
        f.order(at(yesterday, 16), 10_000L, 38L, p1);

        assertThat(documentIds(chosen(p2))).containsExactly(byPlatform);
        String special = submitted(master(), v2, yesterday);
        assertThat(documentIds(special)).containsExactlyInAnyOrder(byProject, byPlatform);
        f.register(special, 44L, 0L).andExpect(status().isOk());
        f.execute(master(), special).andExpect(status().isOk());

        String p3 = platformRoute(50, 3, "active", f.today);
        String later = payOf(f.order(at(yesterday, 17), 10_000L, 60L, p1));
        assertThat(documentIds(chosen(p3))).containsExactly(later);
    }

    /** RF3 ⑩（追-34）：按综合体营业日（出厂 10 点切日）：截止日次日 02:00 付的列、起始日当天 02:00 付的不列；截止日＝生效当天、启用 15:00：14:00 付的列、15:30 付的不列。 */
    @Test
    void businessDayAndActivationMomentDecide() throws Exception {
        LocalDate from = yesterday.minusDays(1);
        String late = payOf(f.order(at(f.today, 2), 10_000L, 60L, v1));
        f.order(at(from, 2), 10_000L, 60L, v1);
        assertThat(documentIds(submitted(f.staff, v2, from))).containsExactly(late);

        String a1 = f.route("alipay", 60, 1, "inactive", f.today.minusDays(400));
        String a2 = f.route("alipay", 38, 2, "active", yesterday);
        jdbc.update("UPDATE channel_fee_configs SET activated_at = ? WHERE id = ?", Timestamp.from(at(yesterday, 15)), a2);
        String listed = f.pay(f.orderOnly(at(yesterday, 14), 10_000L), "alipay", 10_000L, 60L, a1, at(yesterday, 14));
        Instant afterActivation = at(yesterday, 15).plusSeconds(1_800L);
        f.pay(f.orderOnly(afterActivation, 10_000L), "alipay", 10_000L, 60L, a1, afterActivation);
        String app = f.read(f.submit(f.staff, a2, yesterday, yesterday).andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(documentIds(app)).containsExactly(listed);
    }

    /** RF3 ⑪（追-35）：全平台版本只勾本综合体，别的综合体的票款不列；详情 project_ids 只有本综合体。 */
    @Test
    void platformVersionListsOnlyChosenProjects() throws Exception {
        String p1 = platformRoute(60, 1, "inactive", f.today.minusDays(400));
        String p2 = platformRoute(38, 2, "active", f.today);
        String mine = payOf(f.order(at(yesterday, 14), 10_000L, 60L, p1));
        String other = "prj_rf395_other_" + f.s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '另一综合体', 'active', now(), now())", other);
        String elsewhere = f.order(at(yesterday, 15), 10_000L, 60L, p1);
        jdbc.update("UPDATE ticket_orders SET project_id = ? WHERE id = ?", other, elsewhere);
        jdbc.update("UPDATE ticket_payment_route_fees SET project_id = ? WHERE order_id = ?", other, elsewhere);

        String id = chosen(p2);
        assertThat(documentIds(id)).containsExactly(mine);
        JsonNode app = f.detail(id);
        assertThat(app.path("project_ids")).hasSize(1);
        assertThat(app.path("project_ids").get(0).asText()).isEqualTo(f.project);
    }

    /**
     * RF3 ⑫（追-74、追-75、追-19）：综合体下与这批票无关的另一家酒吧那天未标最终 → 批准 409 SETTLEMENT_DATA_NOT_FINAL、申请仍待审；范围里没卖票的
     * 那几天未标不拦，标上卖票那天即执行。
     */
    @Test
    void finalDaysAreCheckedForEveryUnitOnDaysWithSales() throws Exception {
        base();
        String other = f.merchant("other", "bar");
        jdbc.update("UPDATE merchants SET created_at = now() - interval '60 days' WHERE id = ?", other);
        String app = submitted(f.staff, v2, yesterday.minusDays(3));
        f.register(app, 22L, 0L).andExpect(status().isOk());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> f.approve(review(app)))
                .isInstanceOfSatisfying(com.complex.platform.common.api.ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("SETTLEMENT_DATA_NOT_FINAL"));
        assertThat(f.appStatus(app)).isEqualTo("pending_review");

        com.complex.platform.support.DailyCloseFixture.markRangeFinal(jdbc, "bar", other, yesterday, yesterday);
        f.approve(review(app));
        assertThat(f.appStatus(app)).isEqualTo("executed");
    }

    /** RF3 ⑬：纯游乐票 self_only=true；单一酒吧门票到期没用 self_only=true；组合票 false。 */
    @Test
    void selfCollectedPaymentsAreMarked() throws Exception {
        base();
        String amusement = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        f.ticket(amusement, 1, 1, parts(park, 10_000L));
        String single = f.order(at(yesterday, 16), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", bar, single);
        String singleTicket = f.ticket(single, 1, 1, parts(bar, 10_000L));
        expired("ent_" + singleTicket + "_" + bar, single, bar);

        Map<String, Boolean> self = new TreeMap<>();
        f.detail(submitted(f.staff, v2, yesterday)).path("items").forEach(i -> self.put(i.path("document_id").asText(), i.path("self_only").asBoolean()));
        assertThat(self).containsEntry(pay, false).containsEntry(payOf(amusement), true).containsEntry(payOf(single), true);
    }

    /** RF3 ⑮（追-1、已-3）：员工提交第 2 版后，第 3 版到日转正（activateDue 真实路径）使第 2 版下线；最高权限批准后仍按 38、影响 22，version_replaced=true。 */
    @Test
    void versionReplacedWhileWaitingStillUsesTheSubmittedRate() throws Exception {
        base();
        String app = submitted(f.staff, v2, yesterday);
        String v3 = f.route(50, 3, "scheduled", f.today);
        activation.activateDue(Instant.now());
        assertThat(jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, v2)).isEqualTo("inactive");
        assertThat(jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, v3)).isEqualTo("active");

        f.register(app, 22L, 0L).andExpect(status().isOk());
        assertThatCode(() -> f.approve(review(app))).doesNotThrowAnyException();

        assertThat(f.appStatus(app)).isEqualTo("executed");
        assertThat(deltas(app)).containsEntry("payment|" + pay, -22L);
        assertThat(f.detail(app).path("version_replaced").asBoolean()).isTrue();
    }

    /** RF3 ⑯：商户账号 POST、GET 各 403 PLATFORM_SCOPE_REQUIRED；缺 manage 403 PERMISSION_DENIED；编号不存在 400、文案不是「不能申请」；都不落申请。 */
    @Test
    void gates() throws Exception {
        base();
        RequestPostProcessor merchant = f.staffs.staff("usr_rf395_m_" + f.s, "merchant", f.project, bar, "settlement.config.manage",
                "settlement.config.view");
        f.isolated(() -> f.submit(merchant, v2, yesterday)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        f.isolated(() -> f.get(merchant, "/retro-applications")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        RequestPostProcessor viewer = f.staffs.staff("usr_rf395_v_" + f.s, "staff", f.project, null, "settlement.config.view");
        f.isolated(() -> f.submit(viewer, v2, yesterday)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        f.isolated(() -> f.submit(f.staff, "cfc_rf395_none_" + f.s, yesterday)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(not(containsString("该配置类型不能申请追溯适用"))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE submitted_by LIKE ?", Integer.class,
                "%" + f.s)).isZero();
    }

    /** RF3 ⑰（追-94）：最高权限批准后停在 approved、没有差额行；财务登记对方退回 22、凭证 1 个 → 同请求执行，付款差额 −22。 */
    @Test
    void approvedWaitsForCounterpartyThenExecutes() throws Exception {
        base();
        String app = submitted(f.staff, v2, yesterday);
        f.approve(review(app));
        assertThat(f.appStatus(app)).isEqualTo("approved");
        assertThat(f.routeDeltas(app)).isZero();

        f.register(app, 22L, 0L).andExpect(status().isOk());

        assertThat(f.appStatus(app)).isEqualTo("executed");
        assertThat(deltas(app)).containsEntry("payment|" + pay, -22L);
    }

    /** RF3 ⑰「录错」：不登记 execute 409 RETRO_COUNTERPARTY_SETTLEMENT_REQUIRED；登记 0 元并勾「对方已按此费率结过」→ 执行全额 −22。 */
    @Test
    void alreadyAtRateRegistersZeroAndExecutesInFull() throws Exception {
        base();
        String app = submitted(master(), v2, yesterday);
        f.isolated(() -> f.execute(master(), app)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_COUNTERPARTY_SETTLEMENT_REQUIRED"));

        f.register(app, true, 0L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(deltas(app)).containsEntry("payment|" + pay, -22L);
    }

    // ================= 执行（E1-RF4） =================

    /**
     * RF4 ①：基准单（游乐已核销一次）执行 → 付款 −22、快照 −13（36→23）、首次核销 −5（12→7），executed_at 等于申请的；原数不变；之后第二次核销按追溯后的
     * 整单费分得 8，快照＋两次核销连差额合计恰 38。
     */
    @Test
    void executionWritesDeltasForPaymentAndEveryAllocatedPart() throws Exception {
        base();
        String first = f.verify(ticket, park, 1, at(yesterday, 15));
        String app = executed(22L);

        assertThat(deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("payment|" + pay, -22L, "pool_snapshot|" + ticket, -13L,
                "settlement_fact|" + first, -5L));
        assertThat(jdbc.queryForList("SELECT DISTINCT d.executed_at = a.executed_at FROM ticket_retro_deltas d JOIN settlement_config_retro_applications a"
                + " ON a.id = d.application_id WHERE d.application_id = ?", Boolean.class, app)).containsExactly(true);
        assertThat(jdbc.queryForObject("SELECT fee_cent FROM ticket_payment_route_fees WHERE payment_intent_id = ?", Long.class, pay)).isEqualTo(60L);
        assertThat(jdbc.queryForObject("SELECT route_fee_cent FROM pass_pool_snapshots WHERE ticket_instance_id = ?", Long.class, ticket)).isEqualTo(36L);
        assertThat(routeFee(first)).isEqualTo(12L);

        String second = f.verify(ticket, park, 2, at(f.today, 15));
        assertThat(routeFee(second)).isEqualTo(8L);
        assertThat(36L - 13L + 12L - 5L + routeFee(second)).isEqualTo(38L);
    }

    /** RF4 ②：储值 4000（费 24）、微信 6000（费 36），先后核销 1000、9000 → 微信付款 −13，两份 −1、−12；储值付款没有差额行。 */
    @Test
    void mixedPaymentResharesWholeOrder() throws Exception {
        String park2 = f.merchant("park2", "amusement");
        String mixed = f.orderOnly(at(yesterday, 14), 10_000L);
        String stored = f.pay(mixed, "stored_value", 4_000L, 24L, null, at(yesterday, 14));
        String wechat = f.pay(mixed, "wechat", 6_000L, 36L, v1, at(yesterday, 14));
        String t = f.ticket(mixed, 1, 1, parts(park, 1_000L, park2, 9_000L));
        String a = f.verify(t, park, 1, at(yesterday, 15));
        String b = f.verify(t, park2, 1, at(yesterday, 16));
        order = mixed;

        // 单里只有游乐自己收的款，不用登记对方结清（2026-12-02 RF-Q3「游乐公司等自收那部分不等登记」；第 1113 条）。
        String app = submitted(master(), v2, yesterday);
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("payment|" + wechat, -13L, "settlement_fact|" + a, -1L,
                "settlement_fact|" + b, -12L)).doesNotContainKey("payment|" + stored);
    }

    /**
     * RF4 ③（及 RF3 ⑭）：38 执行后第二次核销，再以第 3 版 50 追溯同一天：原费率「0.38%（第 2 版，追溯过）」、9962→9950、影响 −12；执行后付款差额合计 −10，
     * 快照 +7、首次核销 +3、第二次核销 +2，各份现值合计 50；同一版再提交一次全为 0、只显示「另有 1 笔算出来没差」。
     */
    @Test
    void secondApplicationStartsFromTheRetroedFee() throws Exception {
        base();
        String first = f.verify(ticket, park, 1, at(yesterday, 15));
        executed(22L);
        String second = f.verify(ticket, park, 2, at(f.today, 15));
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", v2);
        String v3 = f.route(50, 3, "active", f.today);

        String app = submitted(master(), v3, yesterday);
        JsonNode item = f.detail(app).path("items").get(0);
        assertThat(item.path("original_label").asText()).isEqualTo("0.38%（第 2 版，追溯过）");
        assertThat(item.path("original_amount_cent").asLong()).isEqualTo(9_962L);
        assertThat(item.path("retro_amount_cent").asLong()).isEqualTo(9_950L);
        assertThat(item.path("impact_cent").asLong()).isEqualTo(-12L);
        f.register(app, 0L, 12L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("payment|" + pay, 12L, "pool_snapshot|" + ticket, 7L,
                "settlement_fact|" + first, 3L, "settlement_fact|" + second, 2L));
        assertThat(jdbc.queryForObject("SELECT SUM(delta_cent) FROM ticket_retro_deltas WHERE target_type = 'payment' AND target_id = ?", Long.class, pay))
                .isEqualTo(-10L);
        assertThat(36L + 12L + 8L + jdbc.queryForObject("SELECT SUM(delta_cent) FROM ticket_retro_deltas WHERE order_id = ? AND target_type <> 'payment'",
                Long.class, order)).isEqualTo(50L);

        JsonNode again = f.detail(submitted(master(), v3, yesterday));
        assertThat(again.path("items")).isEmpty();
        assertThat(again.path("unaffected_note").asText()).contains("另有 1 笔算出来没差");
    }

    /** RF4 ⑬：提交（预览）不留痕——差额行与分摊进度与提交前相同。 */
    @Test
    void previewLeavesNoTrace() throws Exception {
        base();
        f.verify(ticket, park, 1, at(yesterday, 15));
        long progress = jdbc.queryForObject("SELECT route_allocated_part_cent FROM ticket_order_channel_fees WHERE order_id = ?", Long.class, order);

        submitted(master(), v2, yesterday);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE order_id = ?", Integer.class, order)).isZero();
        assertThat(jdbc.queryForObject("SELECT route_allocated_part_cent FROM ticket_order_channel_fees WHERE order_id = ?", Long.class, order))
                .isEqualTo(progress);
    }

    /**
     * RF4 ⑭（2026-12-02 E1-Q1）：两单店票各影响 22，登记 33 → 付款差额 −17、−16，详情写差 0.11 元；再登记 11 → 补分 −5、−6（各成一行），合计 −22、−22。
     */
    @Test
    void registeredAmountIsSharedProportionallyThenToppedUp() throws Exception {
        String[] pays = singleBarOrders();
        String app = submitted(master(), v2, yesterday);
        f.register(app, 33L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(List.of(paymentDelta(app, pays[0]), paymentDelta(app, pays[1]))).containsExactlyInAnyOrder(-17L, -16L);
        assertThat(f.detail(app).toString()).contains("差 0.11 元");

        f.register(app, 11L, 0L).andExpect(status().isOk());

        assertThat(paymentDelta(app, pays[0])).isEqualTo(-22L);
        assertThat(paymentDelta(app, pays[1])).isEqualTo(-22L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE application_id = ? AND target_type = 'payment'", Integer.class, app))
                .isEqualTo(4);
    }

    /** RF4 ⑮：一单原按 30 万分比、一单原按 60 万分比，改 38 → 影响 −8、+22；登记退回 11、补付 8 → 第二单 −11、第一单 +8（两个方向各按各的分）。 */
    @Test
    void twoDirectionsAreSharedSeparately() throws Exception {
        String low = payOf(f.order(at(yesterday, 14), 10_000L, 30L, v1));
        String high = payOf(f.order(at(yesterday, 15), 10_000L, 60L, v1));
        String app = submitted(master(), v2, yesterday);
        f.register(app, 11L, 8L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(paymentDelta(app, high)).isEqualTo(-11L);
        assertThat(paymentDelta(app, low)).isEqualTo(8L);
    }

    /** RF4 ⑯（2026-12-02 E1-Q3）：登记 46 多于系统数 44 → 各 −22（最多按系统数分），详情写「登记多 0.02 元，留在收款公司」。 */
    @Test
    void registeredMoreThanSystemStopsAtSystem() throws Exception {
        String[] pays = singleBarOrders();
        String app = submitted(master(), v2, yesterday);
        f.register(app, 46L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(paymentDelta(app, pays[0])).isEqualTo(-22L);
        assertThat(paymentDelta(app, pays[1])).isEqualTo(-22L);
        assertThat(f.detail(app).toString()).contains("登记多 0.02 元，留在收款公司");
    }

    /** RF4 ⑰（2026-12-02 RF-Q3 答 A）：纯游乐票（自收）影响 22、通票影响 22，登记 11 → 通票付款 −11，纯游乐票全额 −22。 */
    @Test
    void selfCollectedIsLeftOutOfTheRegisteredShare() throws Exception {
        base();
        String amusement = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        f.ticket(amusement, 1, 1, parts(park, 10_000L));
        String app = submitted(master(), v2, yesterday);
        f.register(app, 11L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(paymentDelta(app, pay)).isEqualTo(-11L);
        assertThat(paymentDelta(app, payOf(amusement))).isEqualTo(-22L);
    }

    /** RF4 ⑰ 到期归自己（RF-Q3「只管娱乐平台公司收款那部分」）：X 纯酒吧通票到期没用、Y 组合票已入场，各影响 22，登记 33 → 两单按比例 17、16（Σ＝33）。 */
    @Test
    void expiredOwnStaysInTheRegisteredShare() throws Exception {
        base();
        f.verify(ticket, park, 1, at(yesterday, 15));
        String x = f.order(at(yesterday, 16), 10_000L, 60L, v1);
        String xTicket = f.ticket(x, 1, 1, parts(bar, 10_000L));
        expired("ent_" + xTicket + "_" + bar, x, bar);
        String app = submitted(master(), v2, yesterday);
        f.register(app, 33L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(List.of(paymentDelta(app, pay), paymentDelta(app, payOf(x)))).containsExactlyInAnyOrder(-17L, -16L);
    }

    /**
     * RF4 ④（追-85、追-86）：两次入场的通票只入一次即到期——入场 4000（2 次）、赠饮 2000（2 次用 1 次），到期两行原扣 12、6；执行后快照 −13、两条
     * 到期事实 −5、−2（新额 7、4，合计 11＝share(23,2,1)）。变体：赠饮只有 1 次且已用，到期只有入场一行（原扣 18、应扣 11）→ −7。
     */
    @Test
    void pooledExpirySharesFollowTheNewSnapshot() throws Exception {
        String[] two = expiringBarTicket(OLD, 2);
        String[] one = expiringBarTicket(OLD.plusSeconds(3_600L), 1);
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        assertThat(List.of(routeFee(expiredFact(two[2])), routeFee(expiredFact(two[3])), routeFee(expiredFact(one[2]))))
                .containsExactly(12L, 6L, 18L);
        settleOldMonths();

        String app = submitted(master(), v2, OLD_DAY);
        f.register(app, 26L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("payment|" + payOf(two[0]), -13L, "pool_snapshot|" + two[1], -13L,
                "settlement_fact|" + expiredFact(two[2]), -5L, "settlement_fact|" + expiredFact(two[3]), -2L,
                "payment|" + payOf(one[0]), -13L, "pool_snapshot|" + one[1], -13L, "settlement_fact|" + expiredFact(one[2]), -7L));
    }

    /**
     * RF4 ⑤：组合票游乐份 4000 到期没用（原扣 24）→ 事实差额 −9（新 15），执行月单 unverified 行归游乐公司 +9，过账挂 payable
     * pass_unverified_attribution 9「到期未核销票款归属（支付通路费追溯补付）」；纯游乐票的到期进 self_collected、不挂往来。
     */
    @Test
    void nonPooledExpiryGoesToItsCompanyOnTheExecutionBill() throws Exception {
        String combo = f.order(OLD, 10_000L, 60L, v1);
        String t = f.ticket(combo, 1, 1, parts(bar, 6_000L));
        f.entitlement(combo, t, park, 2, 4_000L, Timestamp.from(OLD));
        f.issue(combo);
        String pure = f.order(OLD.plusSeconds(3_600L), 10_000L, 60L, v1);
        String tp = f.ticket(pure, 1, 1, parts(park, 10_000L));
        f.issue(pure);
        expiryJob.expireUnverified(OLD.plusSeconds(86_400L * 31));
        String parkFact = expiredFact("ent_" + t + "_" + park);
        String pureFact = expiredFact("ent_" + tp + "_" + park);
        assertThat(routeFee(parkFact)).isEqualTo(24L);
        settleOldMonths();

        String app = submitted(master(), v2, OLD_DAY);
        f.register(app, 22L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(deltas(app)).containsEntry("settlement_fact|" + parkFact, -9L).containsEntry("settlement_fact|" + pureFact, -22L);

        String dec = settleCurrentMonth();
        post(dec);

        Map<String, Object> line = jdbc.queryForMap("SELECT * FROM settlement_bill_retro_lines WHERE bill_id = ? AND application_id = ?"
                + " AND kind = 'unverified'", dec, app);
        assertThat(line).containsEntry("business_format", "amusement").containsEntry("amount_cent", 9L).containsEntry("status", "posted")
                .containsEntry("entity_id", jdbc.queryForObject("SELECT beneficiary_entity_id FROM settlement_transactions WHERE id = ?",
                        String.class, parkFact));
        assertThat(jdbc.queryForMap("SELECT direction, source_type, amount_cent, display_label FROM ar_ap_items WHERE id = ?", line.get("ar_ap_item_id")))
                .containsEntry("direction", "payable").containsEntry("source_type", "pass_unverified_attribution").containsEntry("amount_cent", 9L)
                .containsEntry("display_label", "到期未核销票款归属（支付通路费追溯补付）");
        assertThat(jdbc.queryForList("SELECT status || '|' || amount_cent || '|' || COALESCE(ar_ap_item_id, '') FROM settlement_bill_retro_lines"
                + " WHERE bill_id = ? AND application_id = ? AND kind = 'self_collected' AND business_format = 'amusement'", String.class, dec, app))
                .containsExactly("memo|22|");
    }

    /**
     * RF4 ⑥：上月一张单店票 10000（费 60、直付 9940 已过账），本月执行 → 本月单 exclusive +22、原月上月；过账 payable ticket_distribution 22
     * 「单店门票结付（支付通路费追溯补付）」、会计月本月；上月单逐字未变。下月撤销那次核销 → 下月单追收 −9940、追溯冲回 −22。
     */
    @Test
    void singleBarRetroLandsOnTheExecutionMonthBill() throws Exception {
        YearMonth current = YearMonth.from(f.today);
        YearMonth last = current.minusMonths(1);
        YearMonth next = current.plusMonths(1);
        LocalDate day = last.atDay(10);
        String o = singleBar(at(day, 14));
        String t = f.ticket(o, 1, 1, parts(bar, 10_000L));
        String fact = f.verify(t, bar, 1, at(day, 15));
        InternalPayDayFixtures.allWorking(jdbc, last.atDay(1), f.today.plusDays(150));
        String lastBill = settlement.settleMonth(f.project, last);
        post(lastBill);
        assertThat(jdbc.queryForObject("SELECT final_amount_cent FROM settlement_items WHERE bill_id = ? AND merchant_id = ?"
                + " AND distribution_method = 'exclusive_full'", Long.class, lastBill, bar)).isEqualTo(9_940L);
        List<String> lastRows = billRows(lastBill);

        String app = submitted(master(), v2, day);
        f.register(app, 22L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(deltas(app)).containsEntry("settlement_fact|" + fact, -22L);
        String dec = settleCurrentMonth();
        post(dec);

        Map<String, Object> line = jdbc.queryForMap("SELECT * FROM settlement_bill_retro_lines WHERE bill_id = ? AND application_id = ?", dec, app);
        assertThat(line).containsEntry("line_type", "adjust").containsEntry("kind", "exclusive").containsEntry("merchant_id", bar)
                .containsEntry("amount_cent", 22L).containsEntry("status", "posted");
        assertThat(jdbc.queryForList("SELECT to_char(original_month, 'YYYY-MM') FROM settlement_bill_retro_line_months WHERE line_id = ?",
                String.class, line.get("id"))).containsExactly(last.toString());
        assertThat(jdbc.queryForMap("SELECT direction, source_type, amount_cent, display_label, accounting_period FROM ar_ap_items WHERE id = ?",
                line.get("ar_ap_item_id"))).containsEntry("direction", "payable").containsEntry("source_type", "ticket_distribution")
                .containsEntry("amount_cent", 22L).containsEntry("display_label", "单店门票结付（支付通路费追溯补付）")
                .containsEntry("accounting_period", current.toString());
        assertThat(billRows(lastBill)).isEqualTo(lastRows);

        String reversal = reverse(fact, "ent_" + t + "_" + bar, o);
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET business_at = ? WHERE id = ?", Timestamp.from(at(next.atDay(8), 14)),
                reversal);
        finalDays(next.atDay(1), next.atEndOfMonth());
        String jan = settlement.settleMonth(f.project, next);

        assertThat(jdbc.queryForList("SELECT distribution_method || '|' || final_amount_cent FROM settlement_items WHERE bill_id = ? AND merchant_id = ?",
                String.class, jan, bar)).containsExactly("exclusive_recovery|-9940");
        assertThat(lines(jan, app)).containsEntry("reversal|exclusive|" + bar, -22L);
    }

    /** RF4 ⑦：组合通票游乐两次都已核销（24→15）→ 域间游乐 +9；两家酒吧覆盖只去了 B → 快照差额 13 分到 B 的第二段与未核销减除两处，A 没有行，两处相加 13。 */
    @Test
    void interEntityAndThreeColumns() throws Exception {
        String barB = f.merchant("barb", "bar");
        order = f.order(at(yesterday, 14), 10_000L, 60L, v1);
        ticket = f.ticket(order, 1, 1, parts(bar, 3_000L, barB, 3_000L));
        f.entitlement(order, ticket, park, 2, 4_000L, Timestamp.from(at(yesterday, 14)));
        f.issue(order);
        pay = payOf(order);
        f.verify(ticket, barB, 1, at(yesterday, 15));
        f.verify(ticket, park, 1, at(yesterday, 16));
        f.verify(ticket, park, 2, at(yesterday, 17));
        String app = executed(22L);

        String dec = settleCurrentMonth();

        Map<String, Long> adjust = lines(dec, app);
        assertThat(adjust).containsEntry("adjust|inter_entity|", 9L).doesNotContainKey("adjust|pooled|" + bar);
        assertThat(jdbc.queryForList("SELECT business_format FROM settlement_bill_retro_lines WHERE bill_id = ? AND application_id = ?"
                + " AND kind = 'inter_entity'", String.class, dec, app)).containsExactly("amusement");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_bill_retro_lines WHERE bill_id = ? AND merchant_id = ?", Integer.class, dec, bar))
                .isZero();
        assertThat(adjust.get("adjust|pooled|" + barB)).as("%s", adjust).isPositive();
        assertThat(adjust.get("adjust|pooled|" + barB) + adjust.get("adjust|self_deduction|")).as("%s", adjust).isEqualTo(13L);
    }

    /** RF4 ⑧（E1-R10 四）：一单已入场、一单通票没入场、一单单店票没入场 → paid＋self＋pending 等于逐笔合计 66；通票没入场的 none 22，单店票挂该酒吧 22。 */
    @Test
    void partiesAddUpAndSingleBarPendingHangsOnTheBar() throws Exception {
        base();
        f.verify(ticket, bar, 1, at(yesterday, 15));
        f.verify(ticket, park, 1, at(yesterday, 16));
        f.verify(ticket, park, 2, at(yesterday, 17));
        String pass = f.order(at(yesterday, 15), 10_000L, 60L, v1);
        f.ticket(pass, 1, 1, parts(bar, 10_000L));
        f.issue(pass);
        String barZ = f.merchant("barz", "bar");
        String single = f.order(at(yesterday, 16), 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", barZ, single);

        String app = executed(66L);

        JsonNode detail = f.detail(app);
        Map<String, Long> parties = new TreeMap<>();
        detail.path("parties").forEach(p -> parties.merge(p.path("bucket").asText() + "|" + p.path("party_type").asText() + "|"
                + p.path("party_id").asText() + "|" + p.path("money_kind").asText(), p.path("pay_cent").asLong() - p.path("collect_cent").asLong(),
                Long::sum));
        assertThat(parties.values().stream().mapToLong(Long::longValue).sum()).isEqualTo(66L).isEqualTo(detail.path("executed_impact_cent").asLong());
        assertThat(parties).containsEntry("pending|none||pooled", 22L).containsEntry("pending|merchant|" + barZ + "|exclusive", 22L);
    }

    /** RF4 ⑧（E1-R10 四、追-16、追-90）：一单两张单店票各 5000，执行前退掉一张、另一张已核销 → 影响按净额 11、全落在核销上，该酒吧与「客人还没入场」都不挂。 */
    @Test
    void refundedHalfOfSingleBarOrderLeavesNothingPending() throws Exception {
        String o = singleBar(at(yesterday, 14));
        String t = f.ticket(o, 1, 1, parts(bar, 5_000L));
        refunded(secondTicket(o, 5_000L));
        jdbc.update("""
                INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at, updated_at)
                VALUES (?, ?, 5000, '退一张', 'original', 'success', 'tester', now(), now())""", "rf_rf395_" + f.s, o);
        f.verify(t, bar, 1, at(yesterday, 15));

        String app = executed(11L);

        Map<String, Long> parties = new TreeMap<>();
        f.detail(app).path("parties").forEach(p -> parties.merge(p.path("bucket").asText() + "|" + p.path("party_type").asText() + "|"
                + p.path("party_id").asText() + "|" + p.path("money_kind").asText(), p.path("pay_cent").asLong() - p.path("collect_cent").asLong(),
                Long::sum));
        assertThat(parties).containsEntry("paid|merchant|" + bar + "|exclusive", 11L);
        assertThat(parties.keySet()).noneMatch(k -> k.startsWith("pending|"));
    }

    /**
     * RF4 ⑨：上月单店票按 60，调成 90 执行 → 本月单该行为负 −30，过账挂 receivable ticket_distribution_recovery 30「单店门票结付（支付通路费追溯追收）」、
     * 到期取 retro_adjustment；本月按 90 付的新单照常整额应付 9910，不与追收轧差。
     */
    @Test
    void raisedFeeIsCollectedSeparately() throws Exception {
        LocalDate day = YearMonth.from(f.today).minusMonths(1).atDay(10);
        String earlier = singleBar(at(day, 14));
        f.verify(f.ticket(earlier, 1, 1, parts(bar, 10_000L)), bar, 1, at(day, 15));
        settlement.settleMonth(f.project, YearMonth.from(day));
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", v2);
        String v3 = f.route(90, 3, "active", f.today);
        String app = submitted(master(), v3, day);
        f.register(app, 0L, 30L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());
        String now = f.order(Instant.now(), 10_000L, 90L, v3);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", bar, now);
        f.verify(f.ticket(now, 1, 1, parts(bar, 10_000L)), bar, 1, Instant.now());

        String dec = settleCurrentMonth();
        post(dec);

        assertThat(lines(dec, app)).containsExactly(Map.entry("adjust|exclusive|" + bar, -30L));
        Map<String, Object> line = jdbc.queryForMap("SELECT * FROM settlement_bill_retro_lines WHERE bill_id = ? AND application_id = ?", dec, app);
        assertThat(line).containsEntry("kind", "exclusive").containsEntry("amount_cent", -30L).containsEntry("status", "posted");
        assertThat(jdbc.queryForMap("SELECT direction, source_type, amount_cent, display_label FROM ar_ap_items WHERE id = ?", line.get("ar_ap_item_id")))
                .containsEntry("direction", "receivable").containsEntry("source_type", "ticket_distribution_recovery").containsEntry("amount_cent", 30L)
                .containsEntry("display_label", "单店门票结付（支付通路费追溯追收）");
        assertThat(jdbc.queryForObject("SELECT s.route || '|' || (s.scheduled_due_date = i.due_date) FROM internal_payable_schedules s"
                + " JOIN ar_ap_items i ON i.id = s.ar_ap_item_id WHERE s.ar_ap_item_id = ?", String.class, line.get("ar_ap_item_id")))
                .isEqualTo("retro_adjustment|true");
        assertThat(jdbc.queryForList("SELECT s.distribution_method || '|' || s.final_amount_cent || '|' || i.direction || '|' || i.amount_cent"
                + " FROM settlement_items s JOIN ar_ap_items i ON i.id = s.ar_ap_item_id WHERE s.bill_id = ? AND s.merchant_id = ?", String.class, dec, bar))
                .containsExactly("exclusive_full|9910|payable|9910");
    }

    /**
     * RF4 ⑩（追-17）：执行后没入场的票退款成功 → 该笔「已退票、未发生补退 0.22 元」；入场后撤销再退票 → 「已冲回 0.22 元」；一单两张票（各 5000）一张
     * 入场后撤销退票、一张没入场就退 → 两个数各 11。
     */
    @Test
    void reversedAfterExecutionShowsTwoNumbers() throws Exception {
        String p1 = singleBar(at(yesterday, 14));
        String e1 = "ent_" + f.ticket(p1, 1, 1, parts(bar, 10_000L)) + "_" + bar;
        String p2 = singleBar(at(yesterday, 15));
        String e2 = "ent_" + f.ticket(p2, 1, 1, parts(bar, 10_000L)) + "_" + bar;
        String fact2 = f.verify("tk_" + p2, bar, 1, at(yesterday, 16));
        String p3 = singleBar(at(yesterday, 17));
        String e3 = "ent_" + f.ticket(p3, 1, 1, parts(bar, 5_000L)) + "_" + bar;
        String e3b = secondTicket(p3, 5_000L);
        String fact3 = f.verify("tk_" + p3, bar, 1, at(yesterday, 18));
        String app = executed(66L);

        refunded(e1);
        writtenNow(reverse(fact2, e2, p2));
        refunded(e2);
        writtenNow(reverse(fact3, e3, p3));
        refunded(e3);
        refunded(e3b);

        JsonNode detail = f.detail(app);
        Map<String, String> marks = new TreeMap<>();
        detail.path("items").forEach(i -> marks.put(i.path("document_id").asText(), i.path("reversed_cent").asLong() + "|"
                + i.path("never_posted_cent").asLong() + "|" + i.path("reversed_note").asText()));
        assertThat(marks).containsEntry(payOf(p1), "0|22|已退票、未发生补退 0.22 元").containsEntry(payOf(p2), "22|0|已冲回 0.22 元")
                .containsEntry(payOf(p3), "11|11|已冲回 0.11 元；已退票、未发生补退 0.11 元");
        assertThat(detail.path("reversed_cent").asLong()).isEqualTo(33L);
        assertThat(detail.path("never_posted_cent").asLong()).isEqualTo(33L);
    }

    /**
     * RF4 ⑪（追-2）：线程甲持全局执行锁、写下另一份的付款差额 −22 未提交；线程乙执行第 3 版（50 万分比）500 毫秒内不返回，甲提交后乙按 38 算得本份
     * +12，付款差额合计 −10＝后执行版本与原费之差。要提交数据，自己建自己清（乙的综合体、单与版本在乙的事务里、随回滚）。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void executionsWaitForTheGlobalLock() throws Exception {
        String key = Long.toHexString(System.nanoTime());
        String project = "prj_rf395g_" + key;
        String o = "o_rf395g_" + key;
        String payment = "pi_rf395g_" + key;
        String earlier = "scra_rf395g2_" + key;
        Instant paidAt = at(LocalDate.now(LocalZone.ID).minusDays(3), 14);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            jdbc.update("""
                    INSERT INTO ticket_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel,
                        status, created_at, updated_at) VALUES (?, 'ticket_order', ?, 10000, 'CNY', 'wechat', 'succeeded', ?, ?)""",
                    payment, o, Timestamp.from(paidAt), Timestamp.from(paidAt));
            jdbc.update("""
                    INSERT INTO ticket_payment_route_fees (payment_intent_id, order_id, project_id, payment_channel, amount_cent, fee_cent, fixed_at)
                    VALUES (?, ?, ?, 'wechat', 10000, 60, ?)""", payment, o, project, Timestamp.from(paidAt));
            jdbc.update("INSERT INTO ticket_order_channel_fees (order_id, project_id) VALUES (?, ?)", o, project);
            application(earlier);
            Future<?> a = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                retroRepository.lockExecution();
                jdbc.update("""
                        INSERT INTO ticket_retro_deltas (application_id, round_no, component, target_type, target_id, order_id, delta_cent, executed_at)
                        VALUES (?, 1, 'route_fee', 'payment', ?, ?, -22, clock_timestamp())""", earlier, payment, o);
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
                return laterExecution(key, project, o, payment, paidAt);
            }));
            assertThatThrownBy(() -> b.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            a.get(10, TimeUnit.SECONDS);
            assertThat(b.get(60, TimeUnit.SECONDS)).isEqualTo("12|-10");
        } finally {
            release.countDown(); // 先等甲提交再清（含以前中断留下的同前缀数据）
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
            jdbc.update("DELETE FROM ticket_retro_deltas WHERE application_id LIKE 'scra_rf395g2_%'");
            jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id LIKE 'scra_rf395g2_%'");
            jdbc.update("DELETE FROM ticket_order_channel_fees WHERE order_id LIKE 'o_rf395g_%'");
            jdbc.update("DELETE FROM ticket_payment_route_fees WHERE order_id LIKE 'o_rf395g_%'");
            AppendOnlyTestBypass.updateOnTable(jdbc, "ticket_payment_intents", "trg_append_only_d",
                    "DELETE FROM ticket_payment_intents WHERE business_order_id LIKE 'o_rf395g_%'");
        }
    }

    /**
     * RF4 ⑪ 线程乙换成核销分摊（同 E1-RF1 第③例，线程甲换成真的 apply）：甲写完付款差额 −22 未提交（apply 锁住本单行）；乙分摊 2000 在 500 毫秒内
     * 不返回，甲提交后乙按追溯后的 38 分得 8。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void shareWaitsForTheExecutionRowLock() throws Exception {
        String key = Long.toHexString(System.nanoTime());
        String o = "o_rf395g_" + key;
        String payment = "pi_rf395g_" + key;
        String earlier = "scra_rf395g2_" + key;
        String config = "cfc_rf395g_" + key;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            jdbc.update("""
                    INSERT INTO ticket_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel,
                        status, created_at, updated_at) VALUES (?, 'ticket_order', ?, 10000, 'CNY', 'wechat', 'succeeded', now(), now())""", payment, o);
            jdbc.update("INSERT INTO ticket_payment_route_fees (payment_intent_id, order_id, payment_channel, amount_cent, fee_cent) VALUES (?, ?, 'wechat', 10000, 60)",
                    payment, o);
            jdbc.update("INSERT INTO ticket_order_channel_fees (order_id, route_allocated_part_cent) VALUES (?, 8000)", o);
            application(earlier);
            jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer, version_no)"
                    + " VALUES (?, NULL, 'wechat', 38, DATE '2007-01-01', 'inactive', FALSE, 'route', 99)", config);
            Future<?> a = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                LocalDate day = LocalDate.now(LocalZone.ID);
                SettlementConfigRetroRecalculator.RetroScope scope = new SettlementConfigRetroRecalculator.RetroScope(earlier,
                        recalculator.version(config), day, day, null, Set.of());
                recalculator.apply(new SettlementConfigRetroRecalculator.RetroExecution(earlier, scope, "支付通路费", Instant.now(), false, day,
                        YearMonth.from(day).toString(), 1, null, Map.of(), 0L, new SettlementConfigRetroRecalculator.RetroParties()),
                        new SettlementConfigRetroRecalculator.RetroDocument(RouteFeeRetroRecalculator.DOCUMENT_TYPE, payment, "并发", day, null, null,
                                null, null, null, null, "0.60%", 9_940L, 9_962L, 60L, 38L, false, false, List.of()));
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Long> b = pool.submit(() -> shares.shareOf(o, 2_000L, "settlement_fact", "st_vs_rf395g_" + key));
            assertThatThrownBy(() -> b.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            a.get(10, TimeUnit.SECONDS);
            assertThat(b.get(10, TimeUnit.SECONDS)).isEqualTo(8L);
        } finally {
            release.countDown();
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
            jdbc.update("DELETE FROM ticket_route_fee_parts WHERE order_id LIKE 'o_rf395g_%'");
            jdbc.update("DELETE FROM ticket_retro_deltas WHERE application_id LIKE 'scra_rf395g2_%'");
            jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id LIKE 'scra_rf395g2_%'");
            jdbc.update("DELETE FROM channel_fee_configs WHERE id = ?", config);
            jdbc.update("DELETE FROM ticket_order_channel_fees WHERE order_id LIKE 'o_rf395g_%'");
            jdbc.update("DELETE FROM ticket_payment_route_fees WHERE order_id LIKE 'o_rf395g_%'");
            AppendOnlyTestBypass.updateOnTable(jdbc, "ticket_payment_intents", "trg_append_only_d",
                    "DELETE FROM ticket_payment_intents WHERE business_order_id LIKE 'o_rf395g_%'");
        }
    }

    /** RF4 ⑫：游乐第二次核销的事实丢了，由 rebuildMissingSettlements 补回（通路费 0、无记账行）→ 执行后该行没有差额行，其余各行照旧。 */
    @Test
    void rebuiltFactGetsNoDelta() throws Exception {
        base();
        String first = f.verify(ticket, park, 1, at(yesterday, 15));
        String lost = "v_rf395_lost_" + f.s;
        String device = "dev_rf395_" + f.s;
        String entitlement = "ent_" + ticket + "_" + park;
        jdbc.update("""
                INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, created_at, updated_at)
                VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', now(), now())""", device, "dev-" + device, "DC-" + device);
        jdbc.update("""
                INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type, credential_payload,
                    device_id, point_id, status, source_type, created_at, verified_people)
                VALUES (?, ?, ?, ?, 'qr', 'x', ?, 'pt', 'success', 'admin', ?, 1)""",
                lost, "VN-" + lost, entitlement, entitlement, device, Timestamp.from(at(yesterday, 16)));
        reconciliation.rebuildMissingSettlements(10_000);
        String rebuilt = "st_vs_" + lost;
        assertThat(routeFee(rebuilt)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_route_fee_parts WHERE target_id = ?", Integer.class, rebuilt)).isZero();

        String app = executed(22L);

        assertThat(deltas(app)).containsExactlyInAnyOrderEntriesOf(Map.of("payment|" + pay, -22L, "pool_snapshot|" + ticket, -13L,
                "settlement_fact|" + first, -5L));
    }

    // ---------- 夹具 ----------

    /** 基准：昨天 14:00 微信付 10000 的组合通票，酒吧入场 6000（1 次）进池、游乐 4000（2 次），固化 60（第 1 版）。 */
    private void base() {
        order = f.order(at(yesterday, 14), 10_000L, 60L, v1);
        ticket = f.ticket(order, 1, 1, parts(bar, 6_000L));
        f.entitlement(order, ticket, park, 2, 4_000L, Timestamp.from(at(yesterday, 14)));
        f.issue(order);
        pay = payOf(order);
    }

    /** 两单单店票（酒吧直付），各昨天微信付 10000、固化 60。返回两笔付款编号。 */
    private String[] singleBarOrders() {
        String[] out = new String[2];
        for (int i = 0; i < 2; i++) {
            String o = f.order(at(yesterday, 14 + i), 10_000L, 60L, v1);
            jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", bar, o);
            out[i] = payOf(o);
        }
        return out;
    }

    /** 最高权限本人提交第 2 版、财务登记对方退回 refunded、最高权限执行。返回申请编号。 */
    private String executed(long refunded) throws Exception {
        String app = submitted(master(), v2, yesterday);
        f.register(app, refunded, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(f.appStatus(app)).isEqualTo("executed");
        return app;
    }

    private String submitted(RequestPostProcessor who, String configId, LocalDate from) throws Exception {
        return f.read(f.submit(who, configId, from).andExpect(status().isOk())).path("data").path("id").asText();
    }

    /** 全平台默认的微信通路费版本（先把库里现行的全平台微信通路费行下线，随测试回滚）。 */
    private String platformRoute(int bps, int versionNo, String status, LocalDate from) {
        if ("active".equals(status)) {
            jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE project_id IS NULL AND fee_layer = 'route' AND channel = 'wechat'"
                    + " AND status = 'active'");
        }
        String id = "cfc_rf395_p" + versionNo + "_" + f.s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer, version_no)"
                + " VALUES (?, NULL, 'wechat', ?, ?, ?, FALSE, 'route', ?)", id, bps, from, status, versionNo);
        return id;
    }

    /** 最高权限本人提交全平台版本、只勾本综合体，起始日昨天。返回申请编号。 */
    private String chosen(String configId) throws Exception {
        return f.read(f.submit(master(), configId, yesterday, null, f.project).andExpect(status().isOk())).path("data").path("id").asText();
    }

    private String review(String app) {
        return jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
    }

    private List<String> documentIds(String app) throws Exception {
        List<String> out = new java.util.ArrayList<>();
        f.detail(app).path("items").forEach(i -> out.add(i.path("document_id").asText()));
        return out;
    }

    private String payOf(String o) {
        return jdbc.queryForObject("SELECT payment_intent_id FROM ticket_payment_route_fees WHERE order_id = ? AND payment_channel <> 'stored_value'",
                String.class, o);
    }

    /** 本申请通路费差额：目标类|目标 → 合计。 */
    private Map<String, Long> deltas(String app) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT target_type, target_id, SUM(delta_cent) FROM ticket_retro_deltas WHERE application_id = ? AND component = 'route_fee'"
                + " GROUP BY target_type, target_id", rs -> {
            out.put(rs.getString(1) + "|" + rs.getString(2), rs.getLong(3));
        }, app);
        return out;
    }

    private long paymentDelta(String app, String payment) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(delta_cent), 0) FROM ticket_retro_deltas WHERE application_id = ? AND target_type = 'payment'"
                + " AND target_id = ?", Long.class, app, payment);
    }

    private long routeFee(String fact) {
        return jdbc.queryForObject("SELECT route_fee_cent FROM settlement_transactions WHERE id = ?", Long.class, fact);
    }

    /** 该权益到期未核销事实（直插）。 */
    private void expired(String entitlement, String o, String merchant) {
        String id = "st_rf395_ue_" + f.s;
        com.complex.platform.support.AppendOnlyTestBypass.update(jdbc, """
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                    total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type,
                    project_id, settlement_status, entitlement_valid_to, business_at, discount_amount_cent, created_at, updated_at, order_id, merchant_id)
                VALUES (?, ?, 'unverified_expired', ?, 'entry', 0, 1, 1, 10000, 0, 10000, 'merchant', ?, 'confirmed', now(), now(), 0, now(), now(), ?, ?)
                """, id, id.toUpperCase(), entitlement, f.project, o, merchant);
    }

    /** 一单单店票（酒吧直付）：微信付 10000、固化 60（第 1 版）。返回订单号。 */
    private String singleBar(Instant paidAt) {
        String o = f.order(paidAt, 10_000L, 60L, v1);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", bar, o);
        return o;
    }

    /** 同单第二张票（一条酒吧入场权益 allocated）。返回权益编号。 */
    private String secondTicket(String o, long allocated) {
        String t = "tk2_" + o;
        Timestamp at = jdbc.queryForObject("SELECT paid_at FROM ticket_orders WHERE id = ?", Timestamp.class, o);
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 2, 1, 1, 'active', ?, ?)""", t, "NO" + t, o, f.type, at, at);
        return f.entitlement("ent_" + t + "_" + bar, "entry", o, t, bar, 1, allocated, at);
    }

    /** 出票时酒吧份进池的通票：入场 4000（2 次）、赠饮 2000（drinkTimes 次），各用 1 次。返回 {单, 票, 入场权益, 赠饮权益}。 */
    private String[] expiringBarTicket(Instant sold, int drinkTimes) {
        String o = f.order(sold, 6_000L, 36L, v1);
        String t = f.ticket(o, 1, 2, parts(bar, 4_000L));
        String drink = f.entitlement("ent_drink_" + t, "drink", o, t, bar, drinkTimes, 2_000L, Timestamp.from(sold));
        f.issue(o);
        String entry = "ent_" + t + "_" + bar;
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id IN (?, ?)", entry, drink);
        return new String[] {o, t, entry, drink};
    }

    private String expiredFact(String entitlement) {
        return jdbc.queryForObject("SELECT id FROM settlement_transactions WHERE entitlement_id = ? AND transaction_type = 'unverified_expired'",
                String.class, entitlement);
    }

    /** 到期用例的旧月份出单（建档前的营业日不查最终）。 */
    private void settleOldMonths() {
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY));
        settlement.settleMonth(f.project, YearMonth.from(OLD_DAY).plusMonths(1));
    }

    /** 本月今天起到月底综合体与各酒吧标齐最终后出本月单。返回单号。 */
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

    /** 过账要平台管理员登录态（MockMvc 请求结束会清掉线程上的登录态）。 */
    private void post(String bill) {
        TestSecurityActors.asPlatformAdmin();
        try {
            posting.postBill(bill);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 单头与明细逐字。 */
    private List<String> billRows(String bill) {
        List<String> out = new java.util.ArrayList<>(jdbc.queryForList("SELECT row_to_json(b)::text FROM settlement_bills b WHERE id = ?",
                String.class, bill));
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

    /** 撤销某次核销（冲正消费者本体）。返回冲正事实编号。 */
    private String reverse(String fact, String entitlement, String o) {
        String vid = fact.substring("st_vs_".length());
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversedConsumer);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, entitlement, o, bar, 1));
        return "st_vr_rv_" + vid;
    }

    /** 生产里冲正事实在撤销提交后另开事务写，created_at 是那一刻；测试事务里 now() 停在事务开始，改成写入时刻。 */
    private void writtenNow(String fact) {
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET created_at = clock_timestamp() WHERE id = ?", fact);
    }

    private void refunded(String entitlement) {
        jdbc.update("UPDATE issued_entitlements SET status = 'refunded', updated_at = clock_timestamp() WHERE id = ?", entitlement);
    }

    private void application(String id) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, 'channel_fee', 'cfc_default', DATE '2007-01-01', DATE '2007-01-31',"
                + " '并发', 'executed', 'usr_rf395', 'late_contract', '支付通路费')", id);
    }

    /** 并发例线程乙：建综合体、单、第 1 版 60（停用）与第 3 版 50（今天生效）、追溯补退规则，直走执行段（已登记、按费率结清）。返回「本份|本付款合计」。 */
    private String laterExecution(String key, String project, String o, String payment, Instant paidAt) {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '并发追溯综合体', 'active', now(), now())",
                project);
        String type = "tt_rf395g_" + key;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)
                VALUES (?, '并发追溯通票', 'fixed_price', FALSE, 'published', now(), now())""", type);
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id, paid_at)
                VALUES (?, ?, ?, 1, 'app', 10000, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)""", o, "RFG" + key, type, at, at, project, at);
        LocalDate today = businessDays.businessDate(project, null, Instant.now());
        String later = "cfc_rf395g3_" + key;
        jdbc.update("""
                INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer, version_no)
                VALUES (?, ?, 'wechat', 60, ?, 'inactive', FALSE, 'route', 1), (?, ?, 'wechat', 50, ?, 'active', FALSE, 'route', 3)""",
                "cfc_rf395g1_" + key, project, today.minusDays(400), later, project, today);
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by,
                    decided_by, decided_at)
                VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance', 'fixture-approver',
                    now() - interval '1 day')""", "ipdr_rf395g_" + key);
        String app = "scra_rf395g3_" + key;
        application(app);
        LocalDate day = businessDays.businessDate(project, null, paidAt);
        SettlementConfigRetroService target = AopTestUtils.getUltimateTargetObject(service);
        target.run(new SettlementConfigRetroRecalculator.RetroScope(app, recalculator.version(later), day, day, null, Set.of(project)), recalculator,
                SettlementConfigRetroService.Mode.EXECUTE, false, 1, new SettlementConfigRetroRecalculator.CounterpartySettled(0L, 0L, true), 0L, true);
        return jdbc.queryForObject("SELECT SUM(delta_cent) FILTER (WHERE application_id = ?) || '|' || SUM(delta_cent) FROM ticket_retro_deltas"
                + " WHERE target_type = 'payment' AND target_id = ?", String.class, app, payment);
    }
}
