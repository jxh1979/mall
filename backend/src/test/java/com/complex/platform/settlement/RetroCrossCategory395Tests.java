package com.complex.platform.settlement;

// 文件版本：V0.05

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.staff.PayrollCrossFixture;
import com.complex.platform.access.staff.StaffPayrollModels.CalculationDraft;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.EntityProfitService;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.ticketing.TicketRewardFacts;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 cross_tests（K12）：几类追溯叠在同一张票、同一批单、同一营业日上的互查。真实请求、真实授权链、真实月结，夹具随测试事务回滚；
 * 每例自建综合体（同一例里要比两种执行先后的，建两个一模一样的综合体各走一种）。
 * 依据：追-13「先后结果一样」、追-79、追-136、追-17、追-45；2026-12-02 E1-Q1、E1-Q3、E1C-Q4、E1-Q4；裁决 82（原单一分不动、另记追溯记录）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class RetroCrossCategory395Tests {

    static final String ROUTE = "支付通路费";
    static final String SALES = "第三方平台佣金";
    static final String GIFT = "赠送权益预估成本";
    static final String SERVICE = "门票综合服务费";
    static final List<String> FOUR = List.of(ROUTE, SALES, GIFT, SERVICE);

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementReversedConsumer reversedConsumer;
    @Autowired private JdbcPassPoolRepository passPools;
    @Autowired private EntityProfitService profits;
    @Autowired private SettlementPostingService posting;
    @Autowired private LedgerInvoiceService ledgerInvoices;
    @Autowired private JdbcLedgerInvoiceRepository ledgerRepo;
    @Autowired private CommissionRateRetroRecalculator commissionRecalculator;
    @Autowired private ObjectMapper json;

    private int seq;

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // ================= 同一订单四类票款追溯 =================

    /**
     * 一张美团组合通票 8000（酒吧 A、B 各 2000 进池，游乐 1000、3000），上月付清、全部入场：本月依次执行通路费 0.60%→0.38%、佣金 8%→10%（两份都登记足额）、
     * 预估成本 0.30→0.59 元、通票服务费 10%→12%。四种差额各自成行；每份的原费用只含本类此前差额（追-13）；快照原行不变、asOf(现在) 四列各叠各的；
     * 本月单按申请分行，各份收付三块合计＝逐笔合计；倒过来执行的另一个一模一样的综合体，本月单各家合计（含 income_*、cost_channel）、各份合计、逐笔与费用
     * 都相同（追-13「先后结果一样」；同一家的分钱按累计池摊，分到哪一份可随先后差 1 分，各家合计不变）。
     */
    @Test
    void sameOrderAllFourTicketClasses() throws Exception {
        Combo w = combo();
        String before = snapshotRow(w.ticket);
        Map<String, String> apps = new LinkedHashMap<>();
        for (String fee : FOUR) {
            apps.put(fee, w.run(fee));
        }

        assertThat(jdbc.queryForList("SELECT DISTINCT d.component || '|' || a.fee_label FROM ticket_retro_deltas d JOIN settlement_config_retro_applications a"
                + " ON a.id = d.application_id WHERE d.order_id = ?", String.class, w.order)).containsExactlyInAnyOrder("route_fee|" + ROUTE,
                "sales_fee|" + SALES, "gift_cost|" + GIFT, "service_fee|" + SERVICE);
        assertThat(w.fees(apps)).containsExactlyInAnyOrderEntriesOf(Map.of(ROUTE, "48→30", SALES, "640→800", GIFT, "30→59", SERVICE, "400→480"));

        assertThat(snapshotRow(w.ticket)).isEqualTo(before);
        JdbcPassPoolRepository.Snapshot stored = passPools.findSnapshots(List.of(w.ticket)).get(w.ticket);
        JdbcPassPoolRepository.Snapshot original = stored.asOf(Instant.EPOCH);
        JdbcPassPoolRepository.Snapshot now = stored.asOf(Instant.MAX);
        assertThat(List.of(original.routeFeeCent(), original.salesChannelFeeCent(), original.giftCostCent(), original.serviceFeeCent()))
                .containsExactly(24L, 320L, 30L, 400L);
        assertThat(List.of(now.routeFeeCent(), now.salesChannelFeeCent(), now.giftCostCent(), now.serviceFeeCent()))
                .containsExactly(24L + w.poolDelta("route_fee"), 320L + w.poolDelta("sales_fee"), 30L + w.poolDelta("gift_cost"),
                        400L + w.poolDelta("service_fee"))
                .containsExactly(15L, 400L, 59L, 480L);
        assertThat(List.of(now.salesChannelFeeConfigId(), now.giftCostConfigId())).containsExactly(w.salesNew, w.giftNew);

        String dec = w.settleCurrent();
        long parties = 0L;
        long impacts = 0L;
        for (String app : apps.values()) {
            assertThat(w.lines(dec, app)).as(app).isNotEmpty();
            JsonNode detail = w.f.detail(app);
            for (JsonNode p : detail.path("parties")) {
                parties += p.path("pay_cent").asLong() - p.path("collect_cent").asLong();
            }
            impacts += detail.path("executed_impact_cent").asLong();
        }
        assertThat(parties).isEqualTo(impacts).isNotZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM (SELECT application_id, kind, merchant_id, business_format, sign(amount_cent)"
                + " FROM settlement_bill_retro_lines WHERE bill_id = ? GROUP BY 1, 2, 3, 4, 5 HAVING count(*) > 1) x", Integer.class, dec)).isZero();

        Combo r = combo();
        Map<String, String> reversed = new LinkedHashMap<>();
        for (String fee : List.of(SERVICE, GIFT, SALES, ROUTE)) {
            reversed.put(fee, r.run(fee));
        }
        String decR = r.settleCurrent();
        assertThat(r.fees(reversed)).isEqualTo(w.fees(apps));
        assertThat(r.items(reversed)).isEqualTo(w.items(apps));
        assertThat(r.byParty(decR, reversed)).as("倒序各家合计").isNotEmpty().isEqualTo(w.byParty(dec, apps));
        assertThat(r.perApplication(decR, reversed)).as("倒序各份合计").isEqualTo(w.perApplication(dec, apps));
    }

    // ================= 各类先后与池闸 =================

    /**
     * 酒吧通票 4000（微信，通路费原 0.38% 即 15），预估成本原 0：通路费调高到 0.60%（+9）由员工提交、财务登记对方结清、池够；批准前预估成本追溯 39.84 元先执行，池只剩 1 分 →
     * 批准 409 RETRO_NOT_ALLOWED、仍待审、没有通路费差额。另一个一模一样的综合体反过来：预估成本先提交，通路费先执行，批准预估成本同样 409。
     */
    @Test
    void orderOfExecutionAndPoolGuard() throws Exception {
        BarPass a = barPass();
        String route = a.submitted(a.f.staff, "channel_fee", a.routeNew);
        a.f.register(route, 0L, 9L).andExpect(status().isOk());
        assertThat(a.f.appStatus(route)).isEqualTo("pending_review");
        String gift = a.submitted(master(), "pass_gift_cost", a.giftNew);
        a.f.execute(master(), gift).andExpect(status().isOk());
        assertThat(a.f.appStatus(gift)).isEqualTo("executed");

        assertThatThrownBy(() -> a.f.approve(review(route))).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("RETRO_NOT_ALLOWED");
            assertThat(e.getMessage()).contains("不许追溯");
        });
        assertThat(a.f.appStatus(route)).isEqualTo("pending_review");
        assertThat(deltaRows(route)).isZero();

        BarPass b = barPass();
        String giftB = b.submitted(b.f.staff, "pass_gift_cost", b.giftNew);
        String routeB = b.submitted(master(), "channel_fee", b.routeNew);
        b.f.register(routeB, 0L, 9L).andExpect(status().isOk());
        b.f.execute(master(), routeB).andExpect(status().isOk());
        assertThat(b.f.appStatus(routeB)).isEqualTo("executed");

        assertThatThrownBy(() -> b.f.approve(review(giftB))).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("RETRO_NOT_ALLOWED"));
        assertThat(b.f.appStatus(giftB)).isEqualTo("pending_review");
        assertThat(deltaRows(giftB)).isZero();
    }

    // ================= 执行后退款冲正 =================

    /**
     * 上例四份执行、本月出单后，下月这张票全部撤销入场（安全例外整单退款）：下月单原额照旧追收，四类各列「追溯冲回」行（按申请、按家），A、B 三个月净额回 0、
     * 游乐两家的域间份额两个月相抵；通路费、佣金详情标「已冲回」、已冲回数＝执行时的数；预估成本、通票服务费由月结引擎按家冲回、逐票不拆，详情标「已退票，
     * 差额随退票当月分账单冲回」（追-17）。
     */
    @Test
    void refundAfterExecutionReversesEveryClass() throws Exception {
        Combo w = combo();
        Map<String, String> apps = new LinkedHashMap<>();
        for (String fee : FOUR) {
            apps.put(fee, w.run(fee));
        }
        String dec = w.settleCurrent();
        YearMonth next = YearMonth.from(w.f.today).plusMonths(1);
        for (String merchant : List.of(w.a, w.b, w.park, w.ride)) {
            String rv = w.reverse(w.facts.get(merchant), merchant);
            AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET business_at = ?, created_at = clock_timestamp() WHERE id = ?",
                    Timestamp.from(at(next.atDay(8), 14)), rv);
        }
        jdbc.update("UPDATE issued_entitlements SET status = 'refunded', updated_at = clock_timestamp() WHERE order_id = ?", w.order);
        jdbc.update("UPDATE ticket_instances SET status = 'refunded' WHERE id = ?", w.ticket);
        jdbc.update("UPDATE pass_pool_snapshots SET status = 'void' WHERE ticket_instance_id = ?", w.ticket);
        String jan = w.settle(next);

        for (Map.Entry<String, String> e : apps.entrySet()) {
            Map<String, Long> janLines = w.lines(jan, e.getValue());
            assertThat(janLines).as(e.getKey()).isNotEmpty().allSatisfy((k, v) -> assertThat(k).startsWith("reversal|"));
            Map<String, Long> decLines = w.lines(dec, e.getValue());
            decLines.forEach((k, v) -> assertThat(janLines.get(k.replaceFirst("^adjust", "reversal"))).as(e.getKey() + " " + k).isEqualTo(-v));
        }
        assertThat(jdbc.queryForList("SELECT DISTINCT distribution_method FROM settlement_items WHERE bill_id = ? AND merchant_id IN (?, ?)",
                String.class, jan, w.a, w.b)).isNotEmpty().allSatisfy(m -> assertThat(m).contains("recovery"));
        for (String bar : List.of(w.a, w.b)) {
            long net = jdbc.queryForObject("SELECT COALESCE(SUM(final_amount_cent), 0) FROM settlement_items WHERE bill_id IN (?, ?) AND merchant_id = ?",
                    Long.class, w.lastBill, jan, bar)
                    + jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_bill_retro_lines WHERE bill_id IN (?, ?) AND merchant_id = ?",
                    Long.class, dec, jan, bar);
            assertThat(net).as(bar).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_bill_retro_lines WHERE bill_id IN (?, ?)"
                + " AND kind = 'inter_entity'", Long.class, dec, jan)).isZero();
        for (String fee : List.of(ROUTE, SALES)) {
            JsonNode detail = w.f.detail(apps.get(fee));
            assertThat(detail.path("reversed_cent").asLong()).as(fee).isEqualTo(detail.path("executed_impact_cent").asLong()).isNotZero();
            assertThat(detail.path("items").toString()).as(fee).contains("已冲回");
        }
        for (String fee : List.of(GIFT, SERVICE)) {
            JsonNode detail = w.f.detail(apps.get(fee));
            assertThat(detail.path("reversed_cent").asLong()).as(fee).isZero();
            assertThat(detail.path("items").toString()).as(fee).contains("已退票，差额随退票当月分账单冲回");
        }
    }

    // ================= 登记少了再补齐 =================

    /**
     * 同一批两单美团组合票（酒吧 A 5000 进池、游乐 5000）同时有通路费、佣金两份追溯：通路费系统 44 登记 33、佣金系统 400 登记 300，各自执行 → 第一轮差额
     * 只到登记数（E1-Q1）；执行时没入场的那张随后入场，两份都不另写差额；各补登差的 → 两份各跑第二轮、累计＝全额，执行通知按轮次各一条；再多登记 5 分
     * → 最多分到系统数、详情写多出多少（E1-Q3）。
     */
    @Test
    void partialSettlementThenTopUp() throws Exception {
        Combo w = combo(false);
        LocalDate day = w.f.today.minusDays(1);
        String o1 = w.meituanOrder(at(day, 14), 10_000L, parts(w.a, 5_000L, w.park, 5_000L));
        String o2 = w.meituanOrder(at(day, 15), 10_000L, parts(w.a, 5_000L, w.park, 5_000L));
        w.f.verify("tk_" + o1, w.a, 1, at(day, 21));
        w.f.verify("tk_" + o1, w.park, 1, at(day, 21));
        w.settleSaleMonth(day);
        String route = w.submitted(master(), "channel_fee", w.routeNew, day);
        String sales = w.submitted(master(), "channel_fee", w.salesNew, day);
        w.f.register(route, 33L, 0L).andExpect(status().isOk());
        w.f.execute(master(), route).andExpect(status().isOk());
        w.f.register(sales, 0L, 300L).andExpect(status().isOk());
        w.f.execute(master(), sales).andExpect(status().isOk());

        assertThat(paymentDeltas(route)).isEqualTo(-33L);
        assertThat(deltaSum(sales, 1)).isEqualTo(300L);
        assertThat(w.f.detail(route).toString()).contains("差 0.11 元");
        int rows = jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE application_id IN (?, ?)", Integer.class, route, sales);

        writtenNow(w.f.verify("tk_" + o2, w.a, 1, Instant.now()));
        writtenNow(w.f.verify("tk_" + o2, w.park, 1, Instant.now()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE application_id IN (?, ?)", Integer.class, route, sales))
                .isEqualTo(rows);

        w.f.register(route, 11L, 0L).andExpect(status().isOk());
        w.f.register(sales, 0L, 100L).andExpect(status().isOk());

        assertThat(paymentDeltas(route)).isEqualTo(-44L);
        assertThat(deltaSum(sales, 1) + deltaSum(sales, 2)).as("%s", jdbc.queryForList("SELECT round_no || '|' || target_type || '|' || target_id"
                + " || '|' || delta_cent || '|' || COALESCE(base_cent, 0) FROM ticket_retro_deltas WHERE application_id = ? ORDER BY round_no, target_type,"
                + " target_id", String.class, sales)).isEqualTo(400L);
        assertThat(jdbc.queryForList("SELECT DISTINCT application_id || '|' || round_no FROM ticket_retro_deltas WHERE application_id IN (?, ?)",
                String.class, route, sales)).containsExactlyInAnyOrder(route + "|1", route + "|2", sales + "|1", sales + "|2");
        for (String app : List.of(route, sales)) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.retro_application.notified'"
                    + " AND business_id = ?", Integer.class, app)).as(app).isEqualTo(2);
        }

        w.f.register(route, 5L, 0L).andExpect(status().isOk());
        assertThat(paymentDeltas(route)).isEqualTo(-44L);
        assertThat(w.f.detail(route).toString()).contains("登记多 0.05 元，留在收款公司");
    }

    // ================= 超池激励审批 =================

    /**
     * 第一段 A 固定 119.00 的酒吧通票（毛额 120.00、微信通路费 0.72，原池 119.28，余下 A、B 分）：通路费 0.60%→1.00%（+0.48）单独执行要贴 0.20，
     * 按此批了追溯激励、员工提交收下；预估成本追溯 0→28.28 要贴 28.00，也批了激励、先执行；再批通路费 → 池已在第一段之下，这 0.48 全成超池，
     * 「已批追溯激励 0.20 元，现在要贴 0.48 元」409、仍待审，重提激励批足后执行（E1-Q4）。本月单两份各一行超池贴补（只留痕），收付方娱乐平台公司
     * 激励补贴合计 28.48；娱乐平台公司本月利润＝
     * −(各酒吧池分账追溯行之和) − 渠道费追溯，成本里没有超池贴补一项（追-78、E1-R11）。另一个综合体：原来就凭第 75 条激励超池卖的票同样要追溯激励，
     * 池会变负的票有追溯激励也拦（追-136）。
     */
    @Test
    void overflowIncentiveAcrossClasses() throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        String a = f.merchant("a", "bar");
        String b = f.merchant("b", "bar");
        f.retroRoute();
        String v1 = f.route(60, 1, "inactive", f.today.minusDays(400));
        gift(f, "o0", null, 0L, true);
        String pf = platformEntity(f);
        f.scheme(a, 11_900L);
        LocalDate day = YearMonth.from(f.today).minusMonths(1).atDay(10);
        String t1 = passTicket(f, day, 12_000L, 72L, v1, parts(a, 6_000L, b, 6_000L));
        settlement.settleMonth(f.project, YearMonth.from(day));
        String routeNew = f.route(100, 2, "active", f.today);
        String giftNew = gift(f, "o1", f.type, 2_828L, false);

        retroIncentive(f, "channel_fee", routeNew, day, Map.of(t1, 20L));
        String route = submitted(f, f.staff, "channel_fee", routeNew, day);
        f.register(route, 0L, 48L).andExpect(status().isOk());
        assertThat(f.appStatus(route)).isEqualTo("pending_review");
        retroIncentive(f, "pass_gift_cost", giftNew, day, Map.of(t1, 2_800L));
        String gift = submitted(f, master(), "pass_gift_cost", giftNew, day);
        f.execute(master(), gift).andExpect(status().isOk());
        assertThat(f.appStatus(gift)).isEqualTo("executed");

        assertThatThrownBy(() -> f.approve(review(route))).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("RETRO_NOT_ALLOWED");
            assertThat(e.getMessage()).contains("已批追溯激励 0.20 元，现在要贴 0.48 元");
        });
        assertThat(f.appStatus(route)).isEqualTo("pending_review");
        assertThat(deltaRows(route)).isZero();
        retroIncentive(f, "channel_fee", routeNew, day, Map.of(t1, 48L));
        f.approve(review(route));
        if (!"executed".equals(f.appStatus(route))) {
            f.execute(master(), route).andExpect(status().isOk());
        }
        assertThat(f.appStatus(route)).isEqualTo("executed");

        YearMonth cur = YearMonth.from(f.today);
        DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, f.today, cur.atEndOfMonth());
        for (String m : List.of(a, b)) {
            DailyCloseFixture.markRangeFinal(jdbc, "bar", m, f.today, cur.atEndOfMonth());
        }
        String bill = settlement.settleMonth(f.project, cur);
        assertThat(retroLines(bill, gift)).containsEntry("adjust|self_overflow||", -2_800L);
        assertThat(retroLines(bill, route)).containsEntry("adjust|self_overflow||", -48L);
        long subsidy = 0L;
        for (String app : List.of(gift, route)) {
            for (JsonNode p : f.detail(app).path("parties")) {
                if ("self".equals(p.path("bucket").asText()) && "incentive_subsidy".equals(p.path("money_kind").asText())) {
                    subsidy += p.path("pay_cent").asLong() - p.path("collect_cent").asLong();
                }
            }
        }
        assertThat(subsidy).isEqualTo(-2_848L);
        long pooled = jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_bill_retro_lines WHERE bill_id = ? AND kind = 'pooled'",
                Long.class, bill);
        EntityProfitService.Profit profit = profits.profit(pf, cur, cur);
        Map<String, Long> costs = new TreeMap<>();
        profit.costItems().forEach(c -> costs.merge(c.costType(), c.amountCent(), Long::sum));
        assertThat(costs.keySet()).as("%s", costs).noneMatch(k -> k.contains("overflow") || k.contains("incentive") || k.contains("subsidy"));
        assertThat(profit.profitCent()).as("%s", costs).isEqualTo(-pooled - costs.getOrDefault("channel_fee_retro", 0L));

        RouteFeeRetroFixture g = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        String ga = g.merchant("a", "bar");
        String gb = g.merchant("b", "bar");
        String gv1 = g.route(60, 1, "inactive", g.today.minusDays(400));
        gift(g, "o0", null, 0L, true);
        String scheme = g.scheme(ga, 10_000L);
        jdbc.update("""
                INSERT INTO pass_incentive_applications (id, scheme_version_id, project_id, kind, status, reason, term_value, term_unit,
                    trial_result, max_excess_cent, submitted_by, decided_by, decided_at, valid_from, valid_until)
                SELECT ?, v.id, v.project_id, 'initial', 'approved', '开业季保底', 2, 'month', '[]'::jsonb, 100000, 'tester_a', 'tester_b',
                       now(), v.effective_at, now() + interval '400 days'
                  FROM ticket_distribution_scheme_versions v WHERE v.id = ?""", "pia_" + scheme, scheme);
        String t2 = passTicket(g, day, 10_000L, 60L, gv1, parts(ga, 5_000L, gb, 5_000L));
        String t3 = passTicket(g, day, 2_800L, 17L, gv1, parts(ga, 2_800L));
        settlement.settleMonth(g.project, YearMonth.from(day));
        String giftG = gift(g, "o1", g.type, 2_828L, false);
        String incG = retroIncentive(g, "pass_gift_cost", giftG, day, Map.of(t2, 5_000L, t3, 5_000L));

        g.isolated(() -> retroSubmit(g, master(), "pass_gift_cost", giftG, day)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(allOf(containsString("NO" + t3), containsString("不许追溯"))));
        jdbc.update("UPDATE pass_pool_snapshots SET status = 'void' WHERE ticket_instance_id = ?", t3);
        jdbc.update("UPDATE pass_retro_incentive_applications SET status = 'rejected' WHERE id = ?", incG);
        g.isolated(() -> retroSubmit(g, master(), "pass_gift_cost", giftG, day)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString("须先提追溯激励申请")));
        jdbc.update("UPDATE pass_retro_incentive_applications SET status = 'approved' WHERE id = ?", incG);
        retroSubmit(g, master(), "pass_gift_cost", giftG, day).andExpect(status().isOk());
    }

    // ================= 内部结算价与预估成本互不牵动 =================

    /**
     * 按件计预估成本的通票（平台出资赠饮 2 杯，上月卖票时目录价 12.00）其中一杯已在 A 酒吧兑出（原应付 12.00）：内部结算价追溯 12.00→15.00 与预估成本追溯
     * （按张 0 → 按件）两份。送酒差额 +3.00 按追溯补退规则固化付款时点、不写差额行；预估成本按卖票那一刻的价 24.00、不随内部结算价
     * （追-139）；本月平台单预扣实付表内部结算价一行预扣 0、实付 3.00（SP-Q2），预估成本另一组预扣 24.00。另一个一模一样的综合体两份先后互换，影响与表上各数相同。
     */
    @Test
    void internalPriceAndGiftCost() throws Exception {
        Map<String, Object> internalFirst = internalPriceWorld(true);
        Map<String, Object> giftFirst = internalPriceWorld(false);

        assertThat(internalFirst).isEqualTo(giftFirst);
        assertThat(internalFirst).containsEntry("internal.items", List.of("pass_gift_drink_verification|300"))
                .containsEntry("gift.retro_fee", 2_400L)
                .containsEntry("internal.variance", "0|300|-300").containsEntry("gift.variance", "2400|0|2400");
    }

    /** 一个综合体走一种先后；返回不带编号、两个综合体可比的数。 */
    private Map<String, Object> internalPriceWorld(boolean internalFirst) throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        String a = f.merchant("a", "bar");
        f.retroRoute();
        String v1 = f.route(38, 1, "active", f.today.minusDays(400));
        gift(f, "o0", null, 0L, true);
        platformEntity(f);
        String code = "sku_x395_d_" + f.s;
        String oldPrice = "ipc_x395_d1_" + f.s;
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by, effective_from,
                    created_at, updated_at, activated_at) VALUES (?, ?, ?, 'gift_item', '赠饮', 1200, 'active', FALSE, 'tester', ?, now() - interval '60 days',
                    now() - interval '60 days', now() - interval '60 days')""", oldPrice, code, a, f.today.minusDays(60));
        String template = "et_x395_d_" + f.s;
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,
                    entitlement_kind, agreement_price_cent, catalog_item_code, created_at, updated_at)
                VALUES (?, '赠饮', 'gift_item', 1, 0, 'active', ?, 'physical', NULL, ?, now(), now())""", template, a, code);
        jdbc.update("""
                INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, value_amount_cent, num_people,
                    component_price_cent, cost_bearer, created_at, updated_at) VALUES (?, ?, ?, 2, 1, 0, 1, 0, 'platform_funded', now(), now())""",
                "tte_x395_" + f.s, f.type, template);
        LocalDate day = YearMonth.from(f.today).minusMonths(1).atDay(10);
        String t = passTicket(f, day, 10_000L, 38L, v1, parts(a, 10_000L));
        String order = jdbc.queryForObject("SELECT order_id FROM ticket_instances WHERE id = ?", String.class, t);
        List<String> pieces = new ArrayList<>();
        for (int i = 1; i <= 2; i++) {
            String piece = "g_x395_" + i + "_" + f.s;
            jdbc.update("""
                    INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type, merchant_id,
                        total_times, used_times, status, valid_from, valid_to, created_at, updated_at, allocated_revenue_cent, parent_ticket_id, slot_index)
                    VALUES (?, ?, ?, ?, ?, 'gift_item', ?, 1, 0, 'active', ?, ?, now(), now(), 0, ?, 1)""", piece, f.type, order, template, piece, a,
                    Timestamp.from(at(day, 14)), Timestamp.from(at(day, 14).plusSeconds(86_400L * 365)), t);
            pieces.add(piece);
        }
        String drink = "v_x395_d_" + f.s;
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, bound_space_id, location_point_id, status,"
                + " bound_at, created_at, updated_at) VALUES (?, ?, ?, 'staff_work_phone', 'space', 'sp_x395', 'pt_x395', 'bound', now(), now(), now())",
                "td_x395_" + f.s, "td_x395_" + f.s, "td_x395_" + f.s);
        jdbc.update("""
                INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type, credential_payload, device_id,
                    point_id, status, created_at, merchant_id, settlement_price_cent, settlement_catalog_entry_id)
                VALUES (?, ?, ?, ?, 'qr', 'p', ?, 'pt_x395', 'success', ?, ?, 1200, ?)""", drink, "HX" + drink, pieces.get(0), pieces.get(0),
                "td_x395_" + f.s, Timestamp.from(at(day.plusDays(10), 21)), a, oldPrice);
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id = ?", pieces.get(0));
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent, unpaid_amount_cent,
                    currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)
                VALUES (?, ?, 'payable', ?, 'pass_drink_settlement', ?, 1200, 0, 1200, 'CNY', ?, ?, 'pending_payment', now(), now(), ?, ?)""",
                "arap_x395_d_" + f.s, "arap_x395_d_" + f.s, a, drink, day.plusDays(40), YearMonth.from(day).toString(), a, f.project);
        settlement.settleMonth(f.project, YearMonth.from(day));

        jdbc.update("UPDATE internal_price_catalog SET status = 'inactive', updated_at = now() - interval '1 hour' WHERE id = ?", oldPrice);
        String newPrice = "ipc_x395_d2_" + f.s;
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by, effective_from,
                    created_at, updated_at, activated_at) VALUES (?, ?, ?, 'gift_item', '赠饮', 1500, 'active', FALSE, 'tester', ?, now() - interval '1 hour',
                    now() - interval '1 hour', now() - interval '1 hour')""", newPrice, code, a, f.today);
        String giftNew = "pgc_x395_bi_" + f.s;
        jdbc.update("""
                INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,
                    updated_by, effective_from, activated_at, updated_at)
                VALUES (?, ?, ?, 'by_item', NULL, 'active', FALSE, 'tester', ?, now() - interval '1 hour', now() - interval '1 hour')""",
                giftNew, f.project, f.type, f.today);

        LocalDate from = YearMonth.from(day).atDay(1);
        String internal = null;
        String gift = null;
        for (String which : internalFirst ? List.of("internal", "gift") : List.of("gift", "internal")) {
            boolean ip = "internal".equals(which);
            String app = f.read(openSubmit(f, master(), ip ? "internal_price_item" : "pass_gift_cost", ip ? newPrice : giftNew, from)
                    .andExpect(status().isOk())).path("data").path("id").asText();
            f.execute(master(), app).andExpect(status().isOk());
            assertThat(f.appStatus(app)).as(which).isEqualTo("executed");
            if (ip) {
                internal = app;
            } else {
                gift = app;
            }
        }
        assertThat(deltaRows(internal)).isZero();
        List<String> refs = jdbc.queryForList("SELECT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'"
                + " AND adjustment_ref IS NOT NULL", String.class, internal);
        assertThat(refs).isNotEmpty();
        for (String ref : refs) {
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM ar_ap_items i JOIN internal_payable_schedules s ON s.ar_ap_item_id=i.id
                     WHERE i.id=? AND s.route='retro_adjustment' AND s.project_id=? AND s.counterparty_id=?
                       AND i.due_date=s.scheduled_due_date AND i.due_date>=s.objection_deadline
                    """, Integer.class, ref, f.project, a)).isEqualTo(1);
        }

        YearMonth cur = YearMonth.from(f.today);
        DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, f.today, cur.atEndOfMonth());
        DailyCloseFixture.markRangeFinal(jdbc, "bar", a, f.today, cur.atEndOfMonth());
        String bill = settlement.settleMonth(f.project, cur);
        Map<String, Object> out = new TreeMap<>();
        for (String[] e : new String[][] {{"internal", internal}, {"gift", gift}}) {
            JsonNode detail = f.detail(e[1]);
            List<String> rows = new ArrayList<>();
            long retroFee = 0L;
            for (JsonNode i : detail.path("items")) {
                rows.add(i.path("document_type").asText() + "|" + i.path("impact_cent").asLong());
                retroFee += i.path("retro_fee_cent").asLong();
            }
            rows.sort(null);
            out.put(e[0] + ".items", rows);
            out.put(e[0] + ".retro_fee", retroFee);
            out.put(e[0] + ".variance", jdbc.queryForObject("SELECT COALESCE(SUM(accrued_cost_cent), 0) || '|' || COALESCE(SUM(actual_paid_cent), 0) || '|'"
                    + " || COALESCE(SUM(variance_cent), 0) FROM pass_gift_cost_variance_ledger WHERE bill_id = ? AND retro_application_id = ?",
                    String.class, bill, e[1]));
        }
        return out;
    }

    // ================= 卡座提成追溯与工资 =================

    /**
     * 销售甲（本店 A、发薪公司是 A 的经营主体 E）上月在 A 一单提成 1500；派驻到另一经营主体的 C 期间在 C 一单提成 15000。本月 A 费率追溯 15%→20%（补 500）、
     * C 费率追溯 15%→12%（扣 3000）。本月工资单两行各列：补 500、扣到可发为止 1500，剩 1500 待下个月接着扣；下月离职，离职单再扣 1000、剩 500 记员工应收
     * （往来对方员工、不挂商户）。C 那张原账单作废：没收的 500 应收取消、已从工资扣下的 2500 由离职月补发单发回。C 的派驻拨付执行时酒吧、人员所属主体两头各一行，
     * 作废时同步冲回；C 的费用台账人工类两行说明分得清「追溯追收」与「追溯冲回（账单已作废）」。
     * 依据：已-6、已-7、追-64；EC-R1、EC-R2、EC-R5；E1-R12。
     */
    @Test
    void commissionRetroWithPayroll() throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        String home = "be_x395_ce_" + f.s;
        String away = "be_x395_cf_" + f.s;
        String a = "m_x395_ca_" + f.s;
        String c = "m_x395_cc_" + f.s;
        for (String[] bar : new String[][] {{home, a}, {away, c}}) {
            jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'management_company', 'active', now(), now())", bar[0], "跨类提成酒吧公司" + bar[0]);
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, project_id, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', ?, ?, 'active', now(), now())", bar[1], "跨类提成酒吧" + bar[1], bar[0], f.project);
        }
        String seller = "usr_x395_cs_" + f.s;
        String hrId = "usr_x395_hr_" + f.s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", seller, seller, f.project);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, merchant_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, '销售甲', ?, ?, 'approved', 'active', 'employed', now(), now())",
                "prof_" + seller, f.project, seller, home, a);
        LocalDate day = YearMonth.from(f.today).minusMonths(1).atDay(10);
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'active', now())", "dsp_x395_" + f.s, seller, home, c, f.project, day.minusDays(5));
        commissionFact(f.project, a, seller, at(day, 15), day, 10_000L, 1500);
        commissionFact(f.project, c, seller, at(day, 16), day, 100_000L, 1500);
        String billC = jdbc.queryForObject("SELECT id FROM bar_bills WHERE bar_id = ?", String.class, c);
        for (String bar : List.of(a, c)) {
            DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, day, day);
        }

        String up = commissionRetro(f, a, 2000, day);
        String down = commissionRetro(f, c, 1200, day);
        String topUp = ledgerOf(up);
        String clawback = ledgerOf(down);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM staff_commission_ledger WHERE id IN (?, ?) ORDER BY amount_cent DESC", Long.class,
                topUp, clawback)).containsExactly(500L, -3000L);
        List<String> parties = new ArrayList<>();
        for (JsonNode p : f.detail(down).path("parties")) {
            parties.add(p.path("party_type").asText() + "|" + p.path("party_id").asText() + "|" + p.path("money_kind").asText() + "|"
                    + p.path("pay_cent").asLong() + "|" + p.path("collect_cent").asLong());
        }
        assertThat(parties).as("%s", parties).contains("merchant|" + c + "|dispatch|3000|0", "entity|" + home + "|dispatch|0|3000");
        assertThat(jdbc.queryForList("SELECT direction || '|' || counterparty_id || '|' || merchant_id || '|' || amount_cent FROM ar_ap_items"
                + " WHERE source_type = 'dispatch_commission_transfer' AND source_id = ?", String.class, clawback))
                .containsExactly("receivable|" + home + "|" + c + "|3000");

        RequestPostProcessor hr = f.staffs.staff(hrId, "platform_admin", f.project, null, "staff.payroll.manage");
        YearMonth m = YearMonth.from(f.today);
        String month = m.toString();
        String next = m.plusMonths(1).toString();
        CalculationDraft monthly = payroll(hr, seller, month, PayrollCrossFixture.facts(jdbc, json, seller, f.project, a, home, hrId, month, 1_000L),
                "monthly", null);
        assertThat(PayrollCrossFixture.retroLines(json, monthly)).containsExactlyInAnyOrder(topUp + "|卡座提成追溯调整|500",
                clawback + "|卡座提成追溯调整|-1500");
        assertThat(monthly.beforeTaxCent()).isZero();
        assertThat(PayrollCrossFixture.pending(json, monthly)).anyMatch(p -> p.startsWith("RETRO_RECOVERY_PENDING|" + clawback + "|")
                && p.contains("15.00 元") && p.contains("下个月工资接着扣"));
        settlePayroll(hr, monthly, hrId, f.project, null);

        String review = departed(seller, hrId, m.plusMonths(1).atDay(5) + "T18:00:00+08:00");
        String nextFacts = PayrollCrossFixture.facts(jdbc, json, seller, f.project, a, home, hrId, next, 1_000L);
        CalculationDraft termination = payroll(hr, seller, next, terminationFacts(nextFacts, m.plusMonths(1).atDay(6)), "termination", review);
        assertThat(PayrollCrossFixture.retroLines(json, termination)).containsExactly(clawback + "#1500|卡座提成追溯调整|-1000");
        assertThat(termination.beforeTaxCent()).isZero();
        settlePayroll(hr, termination, hrId, f.project, review);
        assertThat(jdbc.queryForList("SELECT COALESCE(merchant_id, 'null') || '|' || amount_cent || '|' || unpaid_amount_cent FROM ar_ap_items"
                + " WHERE counterparty_id = ? AND source_type = 'staff_retro_recovery' AND origin_item_id IS NULL AND direction = 'receivable'",
                String.class, seller)).containsExactly("null|500|500");

        commissionRecalculator.reverseVoided(billC);
        String back = "scrv_" + Hashing.idempotencyCode(clawback);
        assertThat(jdbc.queryForObject("SELECT amount_cent || '|' || note FROM staff_commission_ledger WHERE id = ?", String.class, back))
                .isEqualTo("3000|卡座提成追溯冲回（账单 " + billC + " 已作废）");
        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_item_sources WHERE source_type = 'staff_commission_ledger' AND source_id = ?",
                Long.class, back)).containsExactly(500L);
        assertThat(jdbc.queryForList("SELECT direction || '|' || counterparty_id || '|' || merchant_id || '|' || amount_cent FROM ar_ap_items"
                + " WHERE source_type = 'dispatch_commission_transfer' AND source_id = ?", String.class, back))
                .containsExactly("payable|" + home + "|" + c + "|3000");
        CalculationDraft supplement = payroll(hr, seller, next, nextFacts, "supplemental", null);
        assertThat(PayrollCrossFixture.retroLines(json, supplement)).containsExactly(back + "|卡座提成追溯冲回|2500");
        assertThat(supplement.beforeTaxCent()).isEqualTo(2500L);
        settlePayroll(hr, supplement, hrId, f.project, null);

        mockMvc.perform(post("/api/v1/finance/merchant-expenses/sync-auto")
                        .with(f.staffs.staff("usr_x395_mex_" + f.s, "platform_admin", f.project, null, "finance.merchant_expense.manage"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\":\"" + f.key() + "\",\"period\":\"" + month + "\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT amount_cent || '|' || note FROM merchant_expense_entries WHERE merchant_id = ? AND period = ?"
                + " AND source = 'auto_payroll' AND expense_type = 'labor' ORDER BY amount_cent", String.class, c, month)).satisfiesExactly(
                r -> assertThat(r).startsWith("-3000|派驻、营销人员卡座提成追溯追收（账单 " + billC + "，营业日 ").contains("）（应收单 "),
                r -> assertThat(r).startsWith("3000|派驻、营销人员卡座提成追溯冲回（账单 " + billC + " 已作废）（应付单 "));
    }

    /** 某酒吧卡座提成费率一版（今天生效），最高权限提交并执行追溯（自 day 所在月 1 日起）。返回申请编号。 */
    private String commissionRetro(RouteFeeRetroFixture f, String bar, int rateBp, LocalDate day) throws Exception {
        String version = "bcrc_x395_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', ?, ?, 'active', FALSE)", version, f.project, bar, rateBp,
                businessDays.merchantBusinessDate(f.project, bar, Instant.now()));
        String app = f.read(openSubmit(f, master(), "commission_rate", version, YearMonth.from(day).atDay(1)).andExpect(status().isOk()))
                .path("data").path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(f.appStatus(app)).isEqualTo("executed");
        return app;
    }

    /** 申请唯一一笔非零差额的调整记录（提成台账行编号）。 */
    private String ledgerOf(String app) {
        return jdbc.queryForObject("SELECT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'"
                + " AND impact_cent <> 0", String.class, app);
    }

    /** 人事按前端请求形状（蛇形键）经真实接口算工资原件。 */
    private CalculationDraft payroll(RequestPostProcessor hr, String user, String month, String facts, String kind, String origin) throws Exception {
        String body = "{\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"user_id\":\"" + user + "\",\"month\":\"" + month + "\",\"facts_id\":\""
                + facts + "\",\"statement_kind\":\"" + kind + "\",\"origin_event_id\":" + (origin == null ? "null" : "\"" + origin + "\"") + "}";
        Map<String, Object> data = JsonPath.read(mockMvc.perform(post("/api/v1/staff/payroll/calculations").with(hr)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data");
        return json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).convertValue(data, CalculationDraft.class);
    }

    /** 本用例批准 0 分税额后经真实接口定格。返回工资单编号。 */
    private String settlePayroll(RequestPostProcessor hr, CalculationDraft calc, String hrId, String project, String origin) throws Exception {
        String tax = PayrollCrossFixture.approvedZeroTax(jdbc, json, calc, hrId, project);
        String body = "{\"facts_id\":\"" + calc.factsId() + "\",\"statement_kind\":\"" + calc.statementKind() + "\",\"calculation_id\":\"" + calc.id()
                + "\",\"tax_assessment_id\":\"" + tax + "\",\"idempotency_key\":\"" + UUID.randomUUID() + "\",\"user_id\":\"" + calc.userId()
                + "\",\"month\":\"" + calc.month() + "\",\"origin_event_id\":" + (origin == null ? "null" : "\"" + origin + "\"") + "}";
        return JsonPath.read(mockMvc.perform(post("/api/v1/staff/payroll/settlements").with(hr).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.statement.id");
    }

    /** 已批并已生效的离职复核（夹具同 PayrollFinalSnapshotCommissionJdbcIntegrationTests#departure）。返回复核编号。 */
    private String departed(String user, String hrId, String effectiveAt) {
        String review = "x395_departed_" + (++seq) + "_" + user;
        jdbc.update("INSERT INTO supervisor_review_decisions(review_id,policy_code,action_type,object_type,object_id,blocked,review_status,required_level,"
                + "evaluated_at,initiated_by) VALUES(?,'fixture','fixture','fixture',?,false,'approved',1,now(),?)", review, review, hrId);
        jdbc.update("INSERT INTO staff_employment_status_revisions(review_id,profile_id,user_id,before_status,after_status,reason,initiated_by,effective_at,"
                + "applied_at) SELECT ?,id,user_id,'employed','departed','已批准离职',?,?::timestamptz,now() FROM staff_profiles WHERE user_id=?",
                review, hrId, effectiveAt, user);
        jdbc.update("UPDATE staff_profiles SET employment_status = 'departed' WHERE user_id = ?", user);
        return review;
    }

    /** 离职单计薪依据：照该月依据另立一份，带依法结清日。返回编号。 */
    private String terminationFacts(String facts, LocalDate statutoryDue) {
        String id = "pf_x395_term_" + (++seq) + "_" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO staff_payroll_period_facts(id,user_id,month,project_id,merchant_id,payer_company_id,scheme_version_id,calendar_version_id,"
                + "component_facts,performance_facts,cycle_start,cycle_end,cycle_standard_minutes,rest_compensated_minutes,agreed_due_date,statutory_due_date,"
                + "reason,status,created_by,approved_at) SELECT ?,user_id,month,project_id,merchant_id,payer_company_id,scheme_version_id,calendar_version_id,"
                + "component_facts,performance_facts,cycle_start,cycle_end,cycle_standard_minutes,rest_compensated_minutes,agreed_due_date,?,"
                + "'测试离职结清日','approved',created_by,now() FROM staff_payroll_period_facts WHERE id=?", id, statutoryDue, facts);
        return id;
    }

    // ================= 六类日结互查 =================

    /**
     * 同一营业日（上月 10 日）同一综合体：组合通票四家入场（通路费、佣金、预估成本、通票服务费）、A 酒吧一笔卡座提成、A 酒吧一张单店票（服务费）、A 酒吧兑一杯送酒
     * （内部结算价，酒吧出品）、碰碰车一笔游乐入场（内部结算价，非酒吧）；八份追溯各执行一份。A 酒吧当日日结只挂卡座提成、单店票服务费、内部结算价（酒吧出品）；
     * 综合体当日日结挂通路费、佣金、预估成本、通票服务费、内部结算价（非酒吧）；各申请详情「受影响的日结」指回那张日结；两张日结本身一个字不变（追-27、E1-R16）。
     */
    @Test
    void dailyCloseAcrossClasses() throws Exception {
        Combo w = new Combo(new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays));
        String pf = platformEntity(w.f);
        LocalDate day = YearMonth.from(w.f.today).minusMonths(1).atDay(10);
        w.order = w.meituanOrder(at(day, 14), 8_000L, parts(w.a, 2_000L, w.b, 2_000L, w.park, 1_000L, w.ride, 3_000L));
        w.ticket = "tk_" + w.order;
        for (String m : List.of(w.a, w.b, w.park, w.ride)) {
            w.facts.put(m, w.f.verify(w.ticket, m, 1, at(day, 21)));
        }
        String seller = "usr_x395_s_" + w.f.s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", seller, seller, w.f.project);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, NULL, ?, '销售甲', 'approved', 'active', now(), now())", "stf_" + seller, w.f.project, seller);
        commissionFact(w.f.project, w.a, seller, at(day, 15), day, 100_000L, 1500);
        String singleType = "tt_x395_sb_" + w.f.s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, bar_id, refundable, status, created_at, updated_at)"
                + " VALUES (?, '单店门票', 'fixed', ?, TRUE, 'active', now(), now())", singleType, w.a);
        String singleOld = "csfc_x395_sb0_" + w.f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, effective_from) VALUES (?, ?, ?, ?, 500, NULL, NULL, 'active', FALSE, NULL)""",
                singleOld, w.f.project, w.a, singleType);
        singleBarTicket(w.f, singleType, w.a, 10_000L, at(day, 16));
        String code = "sku_x395_dc_" + w.f.s;
        String drinkOld = catalogItem(w.f, w.a, code, 3_000L, w.f.today.minusDays(60), "60 days");
        String piece = "g_x395_dc_" + w.f.s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,"
                + " entitlement_kind, agreement_price_cent, catalog_item_code, created_at, updated_at)"
                + " VALUES (?, '赠饮', 'gift_item', 1, 0, 'active', ?, 'physical', NULL, ?, now(), now())", "et_x395_dc_" + w.f.s, w.a, code);
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type, merchant_id,
                    total_times, used_times, status, valid_from, valid_to, created_at, updated_at, allocated_revenue_cent, parent_ticket_id, slot_index)
                VALUES (?, ?, ?, ?, ?, 'gift_item', ?, 1, 0, 'active', ?, ?, now(), now(), 0, ?, 1)""", piece, w.f.type, w.order, "et_x395_dc_" + w.f.s,
                piece, w.a,
                Timestamp.from(at(day, 14)), Timestamp.from(at(day, 14).plusSeconds(86_400L * 365)), w.ticket);
        drinkRedeemed(w.f, piece, w.a, drinkOld, 3_000L, at(day, 22));
        String rideCode = "sku_x395_am_" + w.f.s;
        String rideOld = catalogItem(w.f, w.park, rideCode, 2_000L, w.f.today.minusDays(60), "60 days");
        String rideVerification = drinkRedeemed(w.f, "ent_" + w.ticket + "_" + w.park, w.park, rideOld, 0L, at(day, 21).plusSeconds(60));
        jdbc.update("""
                INSERT INTO amusement_domain_settlement_lines (id, verification_id, kind, amusement_project_id, project_id, provider_merchant_id,
                    payer_entity_id, amount_cent, price_catalog_entry_id, business_at, business_date)
                VALUES (?, ?, 'settled', ?, ?, ?, ?, 2000, ?, ?, ?)""", "adsl_x395_" + w.f.s, rideVerification, "ap_x395_" + w.f.s, w.f.project, w.park,
                pf, rideOld, Timestamp.from(at(day, 21)), day);
        w.settle(YearMonth.from(day));
        for (String[] scope : new String[][] {{"project", w.f.project}, {"bar", w.a}, {"bar", w.b}}) {
            DailyCloseFixture.markRangeFinal(jdbc, scope[0], scope[1], day, day);
        }
        String barClose = jdbc.queryForObject("SELECT id FROM finance_daily_closes WHERE business_date = ? AND scope_type = 'bar' AND scope_id = ?",
                String.class, day, w.a);
        String projectClose = jdbc.queryForObject("SELECT id FROM finance_daily_closes WHERE business_date = ? AND scope_type = 'project'"
                + " AND scope_id = ?", String.class, day, w.f.project);
        Map<String, String> before = closes(barClose, projectClose);
        w.newVersions();

        Map<String, String> apps = new LinkedHashMap<>();
        for (String fee : FOUR) {
            apps.put(fee, w.run(fee));
        }
        LocalDate from = YearMonth.from(day).atDay(1);
        String commissionVersion = "bcrc_x395_" + w.f.s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', 2000, ?, 'active', FALSE)", commissionVersion, w.f.project, w.a,
                businessDays.merchantBusinessDate(w.f.project, w.a, Instant.now()));
        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE id = ?", singleOld);
        String singleNew = "csfc_x395_sb1_" + w.f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, effective_from) VALUES (?, ?, ?, ?, 800, NULL, NULL, 'active', FALSE, ?)""",
                singleNew, w.f.project, w.a, singleType, w.f.today);
        String drinkNew = reprice(w.f, drinkOld, w.a, code, 3_500L);
        String rideNew = reprice(w.f, rideOld, w.park, rideCode, 2_400L);
        for (String[] extra : new String[][] {{"卡座提成费率", "commission_rate", commissionVersion}, {"单店票服务费", "comprehensive_service_fee", singleNew},
                {"内部结算价（酒吧出品）", "internal_price_item", drinkNew}, {"内部结算价（游乐）", "internal_price_item", rideNew}}) {
            String app = w.f.read(openSubmit(w.f, master(), extra[1], extra[2], from).andExpect(status().isOk())).path("data").path("id").asText();
            w.f.execute(master(), app).andExpect(status().isOk());
            assertThat(w.f.appStatus(app)).as(extra[0]).isEqualTo("executed");
            apps.put(extra[0], app);
        }

        Map<String, String> onBar = retroRows(barClose);
        Map<String, String> onProject = retroRows(projectClose);
        assertThat(onBar.keySet()).as("%s", onBar).containsExactlyInAnyOrder(apps.get("卡座提成费率"), apps.get("单店票服务费"),
                apps.get("内部结算价（酒吧出品）"));
        assertThat(onProject.keySet()).as("%s", onProject).containsExactlyInAnyOrder(apps.get(ROUTE), apps.get(SALES), apps.get(GIFT),
                apps.get(SERVICE), apps.get("内部结算价（游乐）"));
        assertThat(onBar.get(apps.get("卡座提成费率"))).startsWith("卡座提成追溯 1 笔 补 50.00 元");
        for (String fee : FOUR) {
            assertThat(onProject.get(apps.get(fee))).as(fee).contains(fee);
        }
        apps.forEach((label, app) -> {
            try {
                assertThat(w.f.detail(app).path("daily_closes").findValuesAsText("daily_close_id")).as(label)
                        .containsExactly(onBar.containsKey(app) ? barClose : projectClose);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(closes(barClose, projectClose)).isEqualTo(before);
    }

    // ================= 单店票服务费与渠道费叠加 =================

    /**
     * 蓝调单店票上月 10000（美团，通路费 60、佣金 800、服务费 5%，当晚入场）上月单已过账、服务费账单没付：本月服务费追溯到 8%（原账单作废重开 800）、
     * 佣金追溯到 10%（登记足额）。本月单 exclusive 只有佣金差额 −200、服务费不上单；综合账单执行月单列服务费作废重开一行 800，佣金追收挂「单店门票结付
     * （第三方平台佣金追溯追收）」200；重开付清后开票 sbfr 组 300，佣金追收不进 rta。之后这张票撤销入场、整张退票：下月单佣金追溯冲回一行 +200；服务费
     * 应付退票 500 与追溯冲回 300 两行。
     */
    @Test
    void singleBarTicketServiceFeeAndChannelFees() throws Exception {
        Combo w = combo(false);
        LocalDate day = YearMonth.from(w.f.today).minusMonths(1).atDay(10);
        YearMonth last = YearMonth.from(day);
        YearMonth cur = YearMonth.from(w.f.today);
        String singleType = "tt_x395_sc_" + w.f.s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, bar_id, refundable, status, created_at, updated_at)"
                + " VALUES (?, '蓝调单店门票', 'fixed', ?, TRUE, 'active', now(), now())", singleType, w.a);
        String singleOld = "csfc_x395_sc0_" + w.f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, effective_from) VALUES (?, ?, ?, ?, 500, NULL, NULL, 'active', FALSE, NULL)""",
                singleOld, w.f.project, w.a, singleType);
        String o = w.sf.order(at(day, 14), 10_000L, "meituan", w.salesOld);
        jdbc.update("UPDATE ticket_orders SET ticket_type_id = ?, bar_id = ? WHERE id = ?", singleType, w.a, o);
        w.f.pay(o, "meituan", 10_000L, 60L, w.routeOld, at(day, 14));
        String t = w.f.ticket(o, 1, 1, parts(w.a, 10_000L));
        jdbc.update("UPDATE ticket_instances SET ticket_type_id = ?, bar_id = ? WHERE id = ?", singleType, w.a, t);
        w.f.issue(o);
        assertThat(jdbc.queryForObject("SELECT fee_cent FROM single_bar_service_fee_tickets WHERE parent_ticket_id = ?", Long.class, t)).isEqualTo(500L);
        String fact = w.f.verify(t, w.a, 1, at(day, 15));
        InternalPayDayFixtures.allWorking(jdbc, last.atDay(1), w.f.today.plusDays(150));
        for (String[] scope : new String[][] {{"project", w.f.project}, {"bar", w.a}, {"bar", w.b}}) {
            DailyCloseFixture.markRangeFinal(jdbc, scope[0], scope[1], last.atDay(1), last.atEndOfMonth());
        }
        postBill(w.settle(last));
        String original = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE counterparty_id = ? AND direction = 'receivable'"
                + " AND source_type = 'single_bar_service_fee'", String.class, w.a);

        String sales = w.run(SALES);
        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE id = ?", singleOld);
        String singleNew = "csfc_x395_sc1_" + w.f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, effective_from) VALUES (?, ?, ?, ?, 800, NULL, NULL, 'active', FALSE, ?)""",
                singleNew, w.f.project, w.a, singleType, w.f.today);
        String service = w.f.read(openSubmit(w.f, master(), "comprehensive_service_fee", singleNew, last.atDay(1)).andExpect(status().isOk()))
                .path("data").path("id").asText();
        w.f.execute(master(), service).andExpect(status().isOk());
        assertThat(w.f.appStatus(service)).isEqualTo("executed");

        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE origin_item_id = ?", Long.class, original)).isEqualTo(-500L);
        Map<String, Object> reopened = jdbc.queryForMap("""
                SELECT id, display_label FROM ar_ap_items WHERE counterparty_id = ? AND direction = 'receivable' AND source_type = 'single_bar_service_fee'
                   AND source_id LIKE 'sbfr%' AND origin_item_id IS NULL AND amount_cent = 800""", w.a);
        assertThat((String) reopened.get("display_label")).contains("作废重开");
        assertThat(w.sf.deltas(sales)).containsExactly(Map.entry("settlement_fact|" + fact, 200L));

        String dec = w.settleCurrent();
        postBill(dec);
        assertThat(retroLines(dec, sales)).containsExactly(Map.entry("adjust|exclusive|" + w.a + "|", -200L));
        assertThat(retroLines(dec, service)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT i.display_label FROM settlement_bill_retro_lines l JOIN ar_ap_items i ON i.id = l.ar_ap_item_id"
                + " WHERE l.bill_id = ? AND l.application_id = ?", String.class, dec, sales)).isEqualTo("单店门票结付（第三方平台佣金追溯追收）");
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 hour' WHERE counterparty_id = ?", w.a);
        RequestPostProcessor shop = w.f.staffs.staff("usr_x395_fs_" + w.f.s, "staff", null, w.a, "merchant.billing.view");
        JsonNode lines = w.f.read(mockMvc.perform(get("/api/v1/merchant-portal/fee-statement").param("month", cur.toString()).with(shop))
                .andExpect(status().isOk())).path("data").path("bill").path("lines");
        List<String> reopenLines = new ArrayList<>();
        lines.forEach(l -> {
            if (l.path("fee_name").asText().startsWith("单店门票综合服务费（作废重开")) {
                reopenLines.add(l.path("fee_name").asText() + "=" + l.path("amount_cent").asLong());
            }
        });
        assertThat(reopenLines).as("%s", lines).hasSize(1).allMatch(s -> s.endsWith("=800") && s.contains("（所属 "));

        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled' WHERE id = ?", reopened.get("id"));
        invoiceNextMonth(w.f.project, cur);
        RequestPostProcessor finance = w.f.staffs.staff("usr_x395_scf_" + w.f.s, "staff", w.f.project, null, "settlement.invoice.view");
        JsonNode now = invoiceList(finance, w.f.project, cur.atDay(1));
        assertThat(sources(now, "single_bar_service_fee_retro", null)).as("%s", now).containsExactly(300L);
        assertThat(sources(now, "retro_adjustment", null)).as("%s", now).isEmpty();

        YearMonth next = cur.plusMonths(1);
        String vid = fact.substring("st_vs_".length());
        AopTestUtils.<SettlementReversedConsumer>getUltimateTargetObject(reversedConsumer)
                .onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, "ent_" + t + "_" + w.a, o, w.a, 1));
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET business_at = ?, created_at = clock_timestamp() WHERE id = ?",
                Timestamp.from(at(next.atDay(8), 14)), "st_vr_rv_" + vid);
        String refund = refundWhole(w.f, o, t);
        assertThat(jdbc.queryForList("SELECT i.amount_cent || '|' || COALESCE(l.entry, '') FROM ar_ap_items i LEFT JOIN settlement_config_retro_ledger l"
                + " ON l.ar_ap_item_id = i.id WHERE i.counterparty_id = ? AND i.direction = 'payable' AND i.source_type = 'single_bar_service_fee'",
                String.class, w.a)).as(refund).containsExactlyInAnyOrder("500|", "300|reversal");
        String jan = w.settle(next);
        assertThat(retroLines(jan, sales)).containsExactly(Map.entry("reversal|exclusive|" + w.a + "|", 200L));
        assertThat(retroLines(jan, service)).isEmpty();
    }

    /** 整张退款已批准、财务确认拨付 → 退款成功（照 SettlementConfigRetroServiceFee395Tests.refundOk）。返回退款编号。 */
    private String refundWhole(RouteFeeRetroFixture f, String order, String ticket) throws Exception {
        long amount = jdbc.queryForObject("SELECT base_cent FROM single_bar_service_fee_tickets WHERE parent_ticket_id = ?", Long.class, ticket);
        String entitlement = jdbc.queryForObject("SELECT id FROM issued_entitlements WHERE parent_ticket_id = ?", String.class, ticket);
        String refund = "r_x395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at, updated_at)
                VALUES (?, ?, ?, '安全例外整张退票', 'original', 'approved', 'x395-requester', now(), now())""", refund, order, amount);
        jdbc.update("""
                INSERT INTO ticket_refund_lines (id, refund_id, order_id, entitlement_id, entitlement_type, line_type, refund_amount_cent,
                    remaining_times_before, used_times_before, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'entry', 'entitlement', ?, 1, 0, 'approved', now(), now())""", refund + "_l", refund, order, entitlement, amount);
        jdbc.update("UPDATE issued_entitlements SET status = 'refunded' WHERE id = ?", entitlement);
        jdbc.update("UPDATE ticket_instances SET status = 'refunded' WHERE id = ?", ticket);
        com.complex.platform.support.PaymentConfirmationFixture.approved(jdbc, "ticket_refund", refund, amount, "ticket_refund");
        mockMvc.perform(post("/api/v1/ticketing/refunds/" + refund + "/confirm-payout").with(f.platform("refund", "ticket.refund.approve",
                        "finance.ar_ap.manage")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\": \"x395-payout-" + refund + "\", \"reason\": \"已原路退回客人\"}"))
                .andExpect(status().isOk());
        return refund;
    }

    // ================= 开票与待红冲 =================

    /**
     * A 酒吧上月分账已开票：本月通路费 0.60%→0.38%（A 补付）、佣金 8%→10%（A 追收）都执行、出本月单并过账；A 的补付付清后另成 rta 组（期间为执行月、
     * 应开额＝已付），佣金追收不进 rta；上月单 A 的分账明细应开额扣本单佣金追溯应退、列已超开，红冲后按扣过的数重开；A 的单店票服务费 5%→8% 作废重开
     * 付清后，原月组 500 不变、追溯补收另成 sbfr 组 300。三组各算各的（追-62、追-63、改-6）。
     */
    @Test
    void invoiceAcrossClasses() throws Exception {
        Combo w = combo(false);
        LocalDate day = YearMonth.from(w.f.today).minusMonths(1).atDay(10);
        YearMonth last = YearMonth.from(day);
        YearMonth cur = YearMonth.from(w.f.today);
        w.order = w.meituanOrder(at(day, 14), 8_000L, parts(w.a, 2_000L, w.b, 2_000L, w.park, 1_000L, w.ride, 3_000L));
        w.ticket = "tk_" + w.order;
        for (String m : List.of(w.a, w.b, w.park, w.ride)) {
            w.facts.put(m, w.f.verify(w.ticket, m, 1, at(day, 21)));
        }
        String singleType = "tt_x395_iv_" + w.f.s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, bar_id, refundable, status, created_at, updated_at)"
                + " VALUES (?, '单店门票', 'fixed', ?, TRUE, 'active', now(), now())", singleType, w.a);
        String singleOld = "csfc_x395_iv0_" + w.f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, effective_from) VALUES (?, ?, ?, ?, 500, NULL, NULL, 'active', FALSE, NULL)""",
                singleOld, w.f.project, w.a, singleType);
        singleBarTicket(w.f, singleType, w.a, 10_000L, at(day, 16));
        InternalPayDayFixtures.allWorking(jdbc, last.atDay(1), w.f.today.plusDays(150));
        for (String[] scope : new String[][] {{"project", w.f.project}, {"bar", w.a}, {"bar", w.b}}) {
            DailyCloseFixture.markRangeFinal(jdbc, scope[0], scope[1], last.atDay(1), last.atEndOfMonth());
        }
        String may = w.settle(last);
        postBill(may);
        RequestPostProcessor finance = w.f.staffs.staff("usr_x395_inv_" + w.f.s, "staff", w.f.project, null, "settlement.invoice.manage",
                "settlement.invoice.view");
        Map<String, Object> itemA = jdbc.queryForMap("SELECT id, final_amount_cent FROM settlement_items WHERE bill_id = ? AND merchant_id = ?"
                + " ORDER BY final_amount_cent DESC LIMIT 1", may, w.a);
        long issuedA = ((Number) itemA.get("final_amount_cent")).longValue();
        assertThat(issuedA).isPositive();
        // 第十八批 EH 段第 705 条 705-R1：分账明细的应开额按台账账面与已付取小，A 上月这笔先付清（同下面两处写法）。
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled' WHERE direction = 'payable'"
                + " AND source_id = ?", itemA.get("id"));
        jdbc.update("""
                INSERT INTO settlement_invoice_items (id, bill_id, settlement_item_id, project_id, period_start, period_end, income_type, invoice_item_name,
                    amount_cent, status, invoice_no, source_key) VALUES (?, ?, ?, ?, ?, ?, 'spv_service', '服务费', ?, 'issued', ?, 'pass_pool_share')""",
                "sii_x395_" + w.f.s, may, itemA.get("id"), w.f.project, last.atDay(1), last.atEndOfMonth(), issuedA, "INV-X395-" + w.f.s);

        String route = w.run(ROUTE);
        String sales = w.run(SALES);
        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE id = ?", singleOld);
        String singleNew = "csfc_x395_iv1_" + w.f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, effective_from) VALUES (?, ?, ?, ?, 800, NULL, NULL, 'active', FALSE, ?)""",
                singleNew, w.f.project, w.a, singleType, w.f.today);
        String service = w.f.read(openSubmit(w.f, master(), "comprehensive_service_fee", singleNew, last.atDay(1)).andExpect(status().isOk()))
                .path("data").path("id").asText();
        w.f.execute(master(), service).andExpect(status().isOk());
        assertThat(w.f.appStatus(service)).isEqualTo("executed");
        String dec = w.settleCurrent();
        postBill(dec);

        Map<String, Long> routeA = retroItems(route, w.a);
        Map<String, Long> salesA = retroItems(sales, w.a);
        assertThat(routeA).as("%s", routeA).containsOnlyKeys("pay");
        assertThat(salesA).as("%s", salesA).containsOnlyKeys("collect");
        long topUp = routeA.get("pay");
        long recovery = salesA.get("collect");
        assertThat(List.of(topUp, recovery)).allMatch(v -> v > 0L);
        jdbc.update("UPDATE ar_ap_items i SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled' FROM settlement_config_retro_ledger l"
                + " WHERE l.ar_ap_item_id = i.id AND l.application_id = ? AND i.counterparty_id = ?", route, w.a);
        jdbc.update("""
                UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled'
                 WHERE counterparty_id = ? AND direction = 'receivable' AND source_type = 'single_bar_service_fee' AND source_id LIKE 'sbfr%'
                   AND origin_item_id IS NULL AND amount_cent = 800""", w.a);

        invoiceNextMonth(w.f.project, cur);
        JsonNode now = invoiceList(finance, w.f.project, cur.atDay(1));
        assertThat(sources(now, "retro_adjustment", w.a)).as("%s", now).containsExactly(topUp);
        assertThat(sources(now, "single_bar_service_fee_retro", null)).as("%s", now).containsExactly(300L);
        assertThat(sources(invoiceList(finance, w.f.project, last.atDay(1)), "single_bar_service_fee", null)).containsExactly(500L);

        JsonNode over = w.f.read(mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", w.f.project)
                .param("periodStart", last.atDay(1).toString()).with(finance)).andExpect(status().isOk())).path("data").path("over_issued");
        List<String> overA = new ArrayList<>();
        over.forEach(o -> {
            if (itemA.get("id").equals(o.path("settlement_item_id").asText())) {
                overA.add(o.path("due_amount_cent").asLong() + "|" + o.path("over_issued_cent").asLong() + "|" + o.path("retro_note").asText());
            }
        });
        assertThat(overA).as("%s", over).singleElement().satisfies(r -> assertThat(r).startsWith((issuedA - recovery) + "|" + recovery + "|")
                .contains("追溯应退 " + com.complex.platform.settlement.RetroText.money(recovery)));
    }

    /** 下个月的开票作业（只取本综合体的组；本月执行的追溯组期间是本月，下个月才开）。 */
    private void invoiceNextMonth(String project, YearMonth cur) {
        for (var g : ledgerRepo.groupsToInvoice(cur.plusMonths(1).atDay(1))) {
            if (project.equals(g.projectId())) {
                ledgerInvoices.generate(g, "tester");
            }
        }
    }

    private void postBill(String bill) {
        TestSecurityActors.asPlatformAdmin();
        try {
            posting.postBill(bill);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 本申请挂某家的台账（经追溯台账）：base_side → 金额合计。 */
    private Map<String, Long> retroItems(String app, String counterparty) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT l.base_side, i.amount_cent FROM settlement_config_retro_ledger l JOIN ar_ap_items i ON i.id = l.ar_ap_item_id"
                + " WHERE l.application_id = ? AND i.counterparty_id = ?", rs -> {
            out.merge(rs.getString(1), rs.getLong(2), Long::sum);
        }, app, counterparty);
        return out;
    }

    private JsonNode invoiceList(RequestPostProcessor who, String project, LocalDate periodStart) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", project)
                .param("periodStart", periodStart.toString()).param("size", "200").with(who)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).path("data").path("items");
    }

    /** 清单里某来源（可再限售方商户）各行应开额。 */
    private static List<Long> sources(JsonNode items, String source, String seller) {
        List<Long> out = new ArrayList<>();
        items.forEach(i -> {
            if (source.equals(i.path("ledger_source").asText()) && (seller == null || i.toString().contains(seller))) {
                out.add(i.path("amount_cent").asLong());
            }
        });
        return out;
    }

    /** 日结上挂的已执行追溯（真实接口）：申请编号 → 那一句。 */
    private Map<String, String> retroRows(String close) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        JsonNode rows = new com.fasterxml.jackson.databind.ObjectMapper().readTree(mockMvc.perform(get("/api/v1/finance/daily-closes/" + close
                + "/retro-adjustments").with(master())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
        rows.forEach(r -> out.put(r.path("application_id").asText(), r.path("text").asText()));
        return out;
    }

    /** 两张日结本身（含锁定的各项金额）。 */
    private Map<String, String> closes(String... ids) {
        Map<String, String> out = new TreeMap<>();
        for (String id : ids) {
            out.put(id, jdbc.queryForObject("SELECT row_to_json(c)::text FROM finance_daily_closes c WHERE id = ?", String.class, id));
        }
        return out;
    }

    // ================= 夹具 =================

    /** 一张美团组合通票的综合体（四类各有新旧两版）；withOrder 为真时建上月 10 日付清、四家全入场的那一单并出上月单。 */
    private Combo combo() throws Exception {
        return combo(true);
    }

    private Combo combo(boolean withOrder) throws Exception {
        Combo w = new Combo(new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays));
        if (withOrder) {
            LocalDate day = YearMonth.from(w.f.today).minusMonths(1).atDay(10);
            w.order = w.meituanOrder(at(day, 14), 8_000L, parts(w.a, 2_000L, w.b, 2_000L, w.park, 1_000L, w.ride, 3_000L));
            w.ticket = "tk_" + w.order;
            for (String m : List.of(w.a, w.b, w.park, w.ride)) {
                w.facts.put(m, w.f.verify(w.ticket, m, 1, at(day, 21)));
            }
            w.lastBill = w.settle(YearMonth.from(day));
        }
        w.newVersions();
        return w;
    }

    /** 一张微信付 4000 的酒吧通票（昨天，通路费原 0.38%＝15），新版通路费 0.60%、预估成本 39.84 元（追溯后池只剩 1 分）。 */
    private BarPass barPass() throws Exception {
        BarPass p = new BarPass(new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays));
        return p;
    }

    final class Combo {
        final RouteFeeRetroFixture f;
        final SalesFeeRetroFixture sf;
        final String a;
        final String b;
        final String park;
        final String ride;
        final String routeOld;
        final String salesOld;
        String routeNew;
        String salesNew;
        String giftNew;
        String serviceNew;
        String order;
        String ticket;
        String lastBill;
        final Map<String, String> facts = new LinkedHashMap<>();
        private int seq;

        Combo(RouteFeeRetroFixture f) {
            this.f = f;
            this.sf = new SalesFeeRetroFixture(f);
            jdbc.update("UPDATE ticket_types SET ticket_name = '跨域组合通票' WHERE id = ?", f.type);
            a = f.merchant("a", "bar");
            b = f.merchant("b", "bar");
            park = f.merchant("park", "amusement");
            ride = f.merchant("ride", "amusement");
            f.retroRoute();
            routeOld = f.route("meituan", 60, 1, "active", f.today.minusDays(400));
            salesOld = sf.sales(f.project, "meituan", 800, null, 1, "active", null);
            jdbc.update("""
                    INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,
                        updated_by, effective_from, activated_at, updated_at)
                    VALUES (?, ?, NULL, 'by_ticket_amount', 30, 'active', FALSE, 'tester', ?, now() - interval '60 days', now() - interval '60 days')""",
                    "pgc_x395_0_" + f.s, f.project, f.today.minusDays(60));
            jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", "csfc_rf395_" + f.s);
        }

        /** 售票之后才换上的四类新版（今天生效）。 */
        void newVersions() {
            jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id IN (?, ?)", routeOld, salesOld);
            routeNew = f.route("meituan", 38, 2, "active", f.today);
            salesNew = sf.sales(f.project, "meituan", 1000, null, 2, "active", f.today);
            giftNew = "pgc_x395_1_" + f.s;
            jdbc.update("""
                    INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,
                        updated_by, effective_from, activated_at, updated_at)
                    VALUES (?, ?, ?, 'by_ticket_amount', 59, 'active', FALSE, 'tester', ?, now() - interval '1 hour', now() - interval '1 hour')""",
                    giftNew, f.project, f.type, f.today);
            jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE id = ?", "csfc_rf395_" + f.s);
            serviceNew = "csfc_x395_" + f.s;
            jdbc.update("""
                    INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent, status,
                        is_draft, effective_from) VALUES (?, ?, NULL, ?, 1200, NULL, 'active', FALSE, ?)""", serviceNew, f.project, f.type, f.today);
        }

        /** 一单美团付清的组合票：收到时按现行佣金固化、按现行美团通路费固化一笔付款，出票（池快照走真实监听）。返回订单号。 */
        String meituanOrder(Instant paidAt, long amount, Map<String, Long> parts) {
            String o = sf.order(paidAt, amount, "meituan", salesOld);
            f.pay(o, "meituan", amount, amount * 60 / 10_000, routeOld, paidAt);
            String t = f.ticket(o, 1, 1, parts);
            f.issue(o);
            alignSnapshot(t, paidAt);
            return o;
        }

        /** 最高权限本人提交、对方足额结清（要登记的两类）、执行。返回申请编号。 */
        String run(String fee) throws Exception {
            LocalDate from = YearMonth.from(f.today).minusMonths(1).atDay(1);
            String config = switch (fee) {
                case ROUTE -> routeNew;
                case SALES -> salesNew;
                case GIFT -> giftNew;
                default -> serviceNew;
            };
            String type = switch (fee) {
                case GIFT -> "pass_gift_cost";
                case SERVICE -> "comprehensive_service_fee";
                default -> "channel_fee";
            };
            JsonNode data = f.read(submit(master(), type, config, from).andExpect(status().isOk())).path("data");
            String app = data.path("id").asText();
            if (ROUTE.equals(fee) || SALES.equals(fee)) {
                long refunded = 0L;
                long paid = 0L;
                for (JsonNode i : data.path("items")) {
                    long impact = i.path("impact_cent").asLong();
                    refunded += Math.max(impact, 0L);
                    paid += Math.max(-impact, 0L);
                }
                f.register(app, refunded, paid).andExpect(status().isOk());
            }
            f.execute(master(), app).andExpect(status().isOk());
            assertThat(f.appStatus(app)).as(fee).isEqualTo("executed");
            return app;
        }

        String submitted(RequestPostProcessor who, String type, String config, LocalDate from) throws Exception {
            return f.read(submit(who, type, config, from).andExpect(status().isOk())).path("data").path("id").asText();
        }

        ResultActions submit(RequestPostProcessor who, String type, String config, LocalDate from) throws Exception {
            return openSubmit(f, who, type, config, from);
        }

        /** 费种 → 「原费用→新费用」（执行时那一份逐笔明细合计）。 */
        Map<String, String> fees(Map<String, String> apps) throws Exception {
            Map<String, String> out = new TreeMap<>();
            for (Map.Entry<String, String> e : apps.entrySet()) {
                long before = 0L;
                long after = 0L;
                for (JsonNode i : f.detail(e.getValue()).path("items")) {
                    before += i.path("original_fee_cent").asLong();
                    after += i.path("retro_fee_cent").asLong();
                }
                out.put(e.getKey(), before + "→" + after);
            }
            return out;
        }

        /** 费种 → 逐笔「单据类型|影响」（不带编号，两个综合体可比）。 */
        Map<String, List<String>> items(Map<String, String> apps) throws Exception {
            Map<String, List<String>> out = new TreeMap<>();
            for (Map.Entry<String, String> e : apps.entrySet()) {
                List<String> rows = new ArrayList<>();
                f.detail(e.getValue()).path("items").forEach(i -> rows.add(i.path("document_type").asText() + "|" + i.path("impact_cent").asLong()));
                rows.sort(null);
                out.put(e.getKey(), rows);
            }
            return out;
        }

        /** 本单本申请追溯行：行类|类别|商户 → 合计。 */
        Map<String, Long> lines(String bill, String app) {
            return retroLines(bill, app);
        }

        /** 本单追溯行按费种、行类、类别、角色（A、B、游乐两家、空）、业态合计（两个综合体可比）。 */
        Map<String, Long> signature(String bill, Map<String, String> apps) {
            Map<String, String> roles = Map.of(a, "A", b, "B", park, "park", ride, "ride");
            Map<String, Long> out = new TreeMap<>();
            apps.forEach((fee, app) -> lines(bill, app).forEach((k, v) -> {
                String[] p = k.split("\\|", -1);
                out.merge(fee + "|" + p[0] + "|" + p[1] + "|" + roles.getOrDefault(p[2], p[2]) + "|" + p[3], v, Long::sum);
            }));
            return out;
        }

        /** 四份合在一起按家（含 income_*、cost_channel）的合计，合计为 0 的不列。 */
        Map<String, Long> byParty(String bill, Map<String, String> apps) {
            Map<String, Long> out = new TreeMap<>();
            signature(bill, apps).forEach((k, v) -> out.merge(k.substring(k.indexOf('|') + 1), v, Long::sum));
            out.values().removeIf(v -> v == 0L);
            return out;
        }

        /** 各份本月单合计。 */
        Map<String, Long> perApplication(String bill, Map<String, String> apps) {
            Map<String, Long> out = new TreeMap<>();
            signature(bill, apps).forEach((k, v) -> out.merge(k.substring(0, k.indexOf('|')), v, Long::sum));
            return out;
        }

        /** 本票池快照某费种的差额合计。 */
        long poolDelta(String component) {
            return jdbc.queryForObject("SELECT COALESCE(SUM(delta_cent), 0) FROM ticket_retro_deltas WHERE target_type = 'pool_snapshot' AND target_id = ?"
                    + " AND component = ?", Long.class, ticket, component);
        }

        String settle(YearMonth month) {
            if (!month.isBefore(YearMonth.from(f.today))) {
                LocalDate from = month.equals(YearMonth.from(f.today)) ? f.today : month.atDay(1);
                DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, from, month.atEndOfMonth());
                for (String m : List.of(a, b)) {
                    DailyCloseFixture.markRangeFinal(jdbc, "bar", m, from, month.atEndOfMonth());
                }
            }
            return settlement.settleMonth(f.project, month);
        }

        String settleCurrent() {
            return settle(YearMonth.from(f.today));
        }

        /** 售出月早于本月的先出那个月的单（追溯执行要前面月份已出单）。 */
        void settleSaleMonth(LocalDate day) {
            if (YearMonth.from(day).isBefore(YearMonth.from(f.today))) {
                settle(YearMonth.from(day));
            }
        }

        /** 撤销该家那次入场（冲正消费者本体）。返回冲正事实编号。 */
        String reverse(String fact, String merchant) {
            String vid = fact.substring("st_vs_".length());
            SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversedConsumer);
            target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, "ent_" + ticket + "_" + merchant, order, merchant, 1));
            return "st_vr_rv_" + vid;
        }
    }

    final class BarPass {
        final RouteFeeRetroFixture f;
        final String bar;
        final String routeNew;
        final String giftNew;
        final LocalDate day;

        BarPass(RouteFeeRetroFixture f) {
            this.f = f;
            bar = f.merchant("bar", "bar");
            f.retroRoute();
            String routeOld = f.route(38, 1, "inactive", f.today.minusDays(400));
            jdbc.update("""
                    INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,
                        updated_by, effective_from, activated_at, updated_at)
                    VALUES (?, ?, NULL, 'by_ticket_amount', 0, 'active', FALSE, 'tester', ?, now() - interval '60 days', now() - interval '60 days')""",
                    "pgc_x395_0_" + f.s, f.project, f.today.minusDays(60));
            day = f.today.minusDays(1);
            String o = f.order(at(day, 14), 4_000L, 15L, routeOld);
            String t = f.ticket(o, 1, 1, parts(bar, 4_000L));
            f.issue(o);
            alignSnapshot(t, at(day, 14));
            if (YearMonth.from(day).isBefore(YearMonth.from(f.today))) {
                settlement.settleMonth(f.project, YearMonth.from(day));
            }
            routeNew = f.route(60, 2, "active", f.today);
            giftNew = "pgc_x395_1_" + f.s;
            jdbc.update("""
                    INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,
                        updated_by, effective_from, activated_at, updated_at)
                    VALUES (?, ?, ?, 'by_ticket_amount', 3984, 'active', FALSE, 'tester', ?, now() - interval '1 hour', now() - interval '1 hour')""",
                    giftNew, f.project, f.type, f.today);
        }

        String submitted(RequestPostProcessor who, String type, String config) throws Exception {
            return f.read(mockMvc.perform(post(RouteFeeRetroFixture.BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"idempotency_key": "%s", "config_type": "%s", "config_id": "%s", "retro_from": "%s", "retro_to": null,
                             "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                            .formatted(f.key(), type, config, day, f.evidence))).andExpect(status().isOk())).path("data").path("id").asText();
        }
    }

    /** 某日 14:00 微信付清、出票、各家当晚都入场的一张酒吧通票（快照时刻＝付款时刻）。返回票号。 */
    private String passTicket(RouteFeeRetroFixture f, LocalDate day, long gross, long fee, String routeVersion, Map<String, Long> parts) {
        String o = f.order(at(day, 14), gross, fee, routeVersion);
        String t = f.ticket(o, 1, 1, parts);
        f.issue(o);
        alignSnapshot(t, at(day, 14));
        parts.keySet().forEach(m -> f.verify(t, m, 1, at(day, 21)));
        return t;
    }

    /** 预估成本一版（按张）：type 空＝综合体级；old 为真＝60 天前启用，否则今天生效、一小时前启用。 */
    private String gift(RouteFeeRetroFixture f, String tag, String type, long cent, boolean old) {
        String id = "pgc_x395" + tag + "_" + f.s;
        jdbc.update("""
                INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,
                    updated_by, effective_from, activated_at, updated_at)
                VALUES (?, ?, ?, 'by_ticket_amount', ?, 'active', FALSE, 'tester', ?, now() - CAST(? AS interval), now() - CAST(? AS interval))""",
                id, f.project, type, cent, old ? f.today.minusDays(60) : f.today, old ? "60 days" : "1 hour", old ? "60 days" : "1 hour");
        return id;
    }

    /** 五项全同的已批追溯激励（起止都是 day；夹具直插，同 PassPoolRetroGuardJdbcTests）。返回编号。 */
    private String retroIncentive(RouteFeeRetroFixture f, String type, String config, LocalDate day, Map<String, Long> tickets) {
        String id = "pri_x395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason, ticket_count,
                    subsidy_cent, status, submitted_by, decided_by, decided_at)
                VALUES (?, ?, ?, ?, ?, ARRAY[?], '合同晚签补扣', ?, ?, 'approved', 'usr_a', 'usr_b', now())""",
                id, type, config, day, day, f.project, tickets.size(), tickets.values().stream().mapToLong(Long::longValue).sum());
        tickets.forEach((t, cent) -> jdbc.update("INSERT INTO pass_retro_incentive_tickets (application_id, ticket_instance_id, subsidy_cent)"
                + " VALUES (?, ?, ?)", id, t, cent));
        return id;
    }

    /** 卡座提成一笔已结的销售提成（照 SettlementConfigRetroApplication395Tests：卡座、单、账单、开台会话、提成计算）。 */
    private void commissionFact(String project, String bar, String seller, Instant at, LocalDate day, long base, int rateBp) {
        String n = (++seq) + "_" + bar;
        String table = "tbl_x395_" + n;
        String order = "ord_x395_" + n;
        String bill = "bill_x395_" + n;
        jdbc.update("INSERT INTO bar_tables (id, bar_id, table_code, table_name, table_type, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '跨类卡座', 'booth', 'available', now(), now())", table, bar, table);
        jdbc.update("INSERT INTO bar_orders (id, bar_id, table_id, order_source, status, total_amount_cent, currency, created_at, updated_at,"
                + " order_type) VALUES (?, ?, ?, 'staff', 'settled', ?, 'CNY', ?, ?, 'standard')", order, bar, table, base, Timestamp.from(at),
                Timestamp.from(at));
        jdbc.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, table_id, subtotal_amount_cent, payable_amount_cent,"
                + " paid_amount_cent, currency, payment_status, settlement_status, created_at, updated_at, merchant_id, sales_staff_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'CNY', 'paid', 'settled', ?, ?, ?, ?)", bill, bill, order, bar, table, base, base, base,
                Timestamp.from(at), Timestamp.from(at), bar, seller);
        String session = "ses_x395_" + n;
        jdbc.update("INSERT INTO bar_table_sessions (id, bar_id, merchant_id, business_date, table_id, status, opened_at, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'closed', ?, now(), now())", session, bar, bar, day, table, Timestamp.from(at));
        jdbc.update("INSERT INTO bar_order_service_sources (order_id, session_id, table_id, project_id, merchant_id, business_date)"
                + " VALUES (?, ?, ?, ?, ?, ?)", order, session, table, project, bar, day);
        jdbc.update("INSERT INTO bar_commission_calculations (id, bill_id, sales_staff_id, sales_role_type, commission_base_cent,"
                + " commission_rate_bp, commission_amount_cent, status, created_at, source_bill_id) VALUES (?, ?, ?, 'sales', ?, ?, ?, 'calculated', ?, ?)",
                "cm_x395_" + n, bill, seller, base, rateBp, com.complex.platform.common.money.MoneyRounding.bpsOf(base, rateBp), Timestamp.from(at), bill);
    }

    /** 单店票一张（照 SettlementConfigRetroServiceFee395Tests.sell）：出票事实发布后由结算域逐票锁定服务费。返回票号。 */
    private String singleBarTicket(RouteFeeRetroFixture f, String type, String bar, long amount, Instant paidAt) {
        String order = "o_x395_sb" + (++seq) + "_" + f.s;
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,
                    created_at, updated_at, project_id, bar_id, paid_at) VALUES (?, ?, ?, 1, 'miniapp', ?, 'paid', 'issued', 'created', ?, ?, ?, ?, ?)""",
                order, order, type, amount, at, at, f.project, bar, at);
        String template = "et_x395_sb" + seq + "_" + f.s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at,"
                + " updated_at) VALUES (?, '单店入场', 'bar_entry', 1, 0, 'active', now(), now())", template);
        String ticket = order + "_t1";
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, status, created_at, updated_at, bar_id)
                VALUES (?, ?, ?, ?, 1, 'active', ?, ?, ?)""", ticket, ticket, order, type, at, at, bar);
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,
                    total_times, used_times, status, valid_from, valid_to, created_at, updated_at, allocated_revenue_cent, parent_ticket_id,
                    slot_index, bar_id) VALUES (?, ?, ?, ?, ?, 'bar_entry', 1, 0, 'active', ?, ?, ?, ?, ?, ?, 1, ?)""",
                ticket + "_e", type, order, template, ticket + "_e", at, Timestamp.from(paidAt.plusSeconds(86_400L * 30)), at, at, amount, ticket, bar);
        events.publishEvent(new TicketRewardFacts.Issued(order));
        return ticket;
    }

    /** 内部结算价一行（gift_item 类、60 天前或一小时前启用）。返回价目行编号。 */
    private String catalogItem(RouteFeeRetroFixture f, String merchant, String code, long price, LocalDate effective, String ago) {
        String id = "ipc_x395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by, effective_from,
                    created_at, updated_at, activated_at) VALUES (?, ?, ?, 'gift_item', '赠饮', ?, 'active', FALSE, 'tester', ?, now() - CAST(? AS interval),
                    now() - CAST(? AS interval), now() - CAST(? AS interval))""", id, code, merchant, price, effective, ago, ago, ago);
        return id;
    }

    /** 同一条目今天起换新价：旧行停用（一小时前），新行一小时前启用。返回新价目行编号。 */
    private String reprice(RouteFeeRetroFixture f, String old, String merchant, String code, long price) {
        jdbc.update("UPDATE internal_price_catalog SET status = 'inactive', updated_at = now() - interval '1 hour' WHERE id = ?", old);
        return catalogItem(f, merchant, code, price, f.today, "1 hour");
    }

    /** 某条权益在某店一次成功核销（按某价目行计价）；price 大于 0 时另挂对该店的送酒原应付（pass_drink_settlement）。返回核销编号。 */
    private String drinkRedeemed(RouteFeeRetroFixture f, String entitlement, String merchant, String catalog, long price, Instant at) {
        String device = "td_x395_" + f.s;
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, bound_space_id, location_point_id, status,"
                + " bound_at, created_at, updated_at) VALUES (?, ?, ?, 'staff_work_phone', 'space', 'sp_x395', 'pt_x395', 'bound', now(), now(), now())"
                + " ON CONFLICT DO NOTHING", device, device, device);
        String v = "v_x395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type, credential_payload, device_id,
                    point_id, status, created_at, merchant_id, settlement_price_cent, settlement_catalog_entry_id)
                VALUES (?, ?, ?, ?, 'qr', 'p', ?, 'pt_x395', 'success', ?, ?, ?, ?)""", v, "HX" + v, entitlement, entitlement, device, Timestamp.from(at),
                merchant, price, catalog);
        if (price > 0L) {
            jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id = ?", entitlement);
            jdbc.update("""
                    INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)
                    VALUES (?, ?, 'payable', ?, 'pass_drink_settlement', ?, ?, 0, ?, 'CNY', ?, ?, 'pending_payment', now(), now(), ?, ?)""",
                    "arap_" + v, "arap_" + v, merchant, v, price, price, LocalDate.ofInstant(at, java.time.ZoneId.of("Asia/Shanghai")).plusDays(30),
                    YearMonth.from(LocalDate.ofInstant(at, java.time.ZoneId.of("Asia/Shanghai"))).toString(), merchant, f.project);
        }
        return v;
    }

    /** 截止日不填（生效起始日期前一天）的追溯申请。 */
    private ResultActions openSubmit(RouteFeeRetroFixture f, RequestPostProcessor who, String type, String config, LocalDate from) throws Exception {
        return mockMvc.perform(post(RouteFeeRetroFixture.BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "%s", "config_id": "%s", "retro_from": "%s", "retro_to": null,
                 "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(f.key(), type, config, from, f.evidence)));
    }

    /** 本综合体通票票款与预估成本两条收入流归一家新建的「娱乐平台公司」。返回主体编号。 */
    private String platformEntity(RouteFeeRetroFixture f) {
        String pf = "be_x395_" + f.s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", pf, "跨类追溯娱乐平台公司" + f.s);
        for (String stream : List.of("all_pass_ticket", "pass_gift_cost")) {
            jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status,"
                    + " updated_by, updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'tester', now())", "rsa_x395_" + stream + "_" + f.s, f.project,
                    stream, pf);
        }
        return pf;
    }

    /** 起止都是 day 的追溯申请。 */
    private ResultActions retroSubmit(RouteFeeRetroFixture f, RequestPostProcessor who, String type, String config, LocalDate day) throws Exception {
        return mockMvc.perform(post(RouteFeeRetroFixture.BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "%s", "config_id": "%s", "retro_from": "%s", "retro_to": "%s",
                 "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(f.key(), type, config, day, day, f.evidence)));
    }

    private String submitted(RouteFeeRetroFixture f, RequestPostProcessor who, String type, String config, LocalDate day) throws Exception {
        return f.read(retroSubmit(f, who, type, config, day).andExpect(status().isOk())).path("data").path("id").asText();
    }

    /** 本单本申请追溯行：行类|类别|商户|业态 → 合计。 */
    private Map<String, Long> retroLines(String bill, String app) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT line_type, kind, COALESCE(merchant_id, ''), COALESCE(business_format, ''), amount_cent FROM settlement_bill_retro_lines"
                + " WHERE bill_id = ? AND application_id = ?", rs -> {
            out.merge(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4), rs.getLong(5), Long::sum);
        }, bill, app);
        return out;
    }

    /** 快照写入时刻对齐付款时刻（生产在付款出票同一事务写；卖票时刻没有客人付款时间的取它）。 */
    private void alignSnapshot(String ticket, Instant paidAt) {
        jdbc.update("UPDATE pass_pool_snapshots SET created_at = ? WHERE ticket_instance_id = ?", Timestamp.from(paidAt), ticket);
    }

    private String snapshotRow(String ticket) {
        return jdbc.queryForObject("SELECT row_to_json(s)::text FROM pass_pool_snapshots s WHERE ticket_instance_id = ?", String.class, ticket);
    }

    /** 执行之后才落账的事实：测试事务里 now() 停在事务开始，改成写入那一刻（生产在另一事务里写）。 */
    private void writtenNow(String fact) {
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET created_at = clock_timestamp() WHERE id = ?", fact);
    }

    private String review(String app) {
        return jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
    }

    private int deltaRows(String app) {
        return jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE application_id = ?", Integer.class, app);
    }

    private long paymentDeltas(String app) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(delta_cent), 0) FROM ticket_retro_deltas WHERE application_id = ? AND target_type = 'payment'",
                Long.class, app);
    }

    private long deltaSum(String app, int round) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(delta_cent), 0) FROM ticket_retro_deltas WHERE application_id = ? AND round_no = ?", Long.class,
                app, round);
    }
}
