package com.complex.platform.analytics;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EO 段第 585 条 585-R1（BSM:1683「起止时点由后台配置（安全阈值，按综合体分别配置……）」「全系统的钱账统一按「营业日」归集」；ENUM:187
 * 「按每个项目、每家酒吧可配」；BSM:1840「卡片上的数字就是它下面明细的合计」）：两个启用综合体各按自己的营业日切，项目段、商户段、平台段与明细
 * 同一取窗，平台段＝各综合体之和；没有归属综合体的行按平台默认窗。
 *
 * <p>第 486 条、第 584 条按综合体看板与点开的明细也用这一套流水（两个综合体各一份）。
 *
 * <p>真库、随测试事务回滚。甲没有配置（出厂 10:00 起），乙 06:00 起；营业日取库里没有别的数据的过去固定日。改前所有综合体都按 10:00 切。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class ProjectBusinessDayMetricsJdbcIntegrationTests {

    private static final LocalDate D = LocalDate.of(2019, 5, 15);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AnalyticsRepository repository;
    @Autowired private FinanceRepository financeRepository;
    @Autowired private BusinessDayResolver days;
    @Autowired private com.complex.platform.access.AuthorizationService authorization;
    @Autowired private com.complex.platform.evidence.AuditedOperationExecutor operations;
    @Autowired private AnalyticsProjectSegmentQueries segments;
    @Autowired private AmusementBusinessDayAnalytics amusementDays;
    @Autowired private ParkingMetricDetails parkingDetails;

    private final String s = String.valueOf(System.nanoTime());
    private final String first = "pbd_a_" + s;
    private final String second = "pbd_b_" + s;

    @BeforeEach
    void seed() {
        project(first, "营业日看板甲综合体");
        project(second, "营业日看板乙综合体");
        cutoff(second, 6, D.minusDays(100).atStartOfDay(LocalZone.ID).toInstant());
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at) "
                + "VALUES (?, '营业日看板票种', 'fixed', FALSE, 'published', now(), now())", "tt_pbd_" + s);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, "
                + "created_at, updated_at) VALUES (?, '营业日看板权益', 'drink', 1, 0, 'active', now(), now())", "et_pbd_" + s);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', now(), now())", "td_pbd_" + s, "td_pbd_" + s, "td_pbd_" + s);
    }

    /** ① 甲、乙各在 D 日 07:30 发生同样的业务：乙（06:00 起）归 D，甲（10:00 起）归 D−1；平台段＝两个项目段之和。 */
    @Test
    void eachComplexIsCutByItsOwnBusinessDayAndThePlatformIsTheirSum() {
        facts("a", first, beijing(D, 7, 30), 1);
        facts("b", second, beijing(D, 7, 30), 2);
        order("a_noon", first, 500, beijing(D, 12, 0));
        refresh(D.minusDays(1));
        refresh(D);

        // 键 → 甲、乙各自的值；乙是甲的 2 倍（计数类除外）。本月实收按月累计，D 日含 D−1。
        Map<String, List<Long>> values = Map.ofEntries(
                Map.entry("revenue.ticket", List.of(1000L, 2000L)), Map.entry("revenue.ticket_refund", List.of(100L, 200L)),
                Map.entry("revenue.net", List.of(900L, 1800L)), Map.entry("revenue.ticket_bar_share", List.of(1000L, 2000L)),
                Map.entry("verify.done", List.of(1L, 1L)), Map.entry("verify.issued", List.of(1L, 1L)),
                Map.entry("risk.manual_backfill", List.of(1L, 1L)), Map.entry("parking.revenue", List.of(300L, 600L)),
                Map.entry("energy.total_electricity", List.of(10L, 20L)), Map.entry("energy.abnormal_count", List.of(1L, 1L)),
                Map.entry("leasing.lead_count", List.of(1L, 1L)), Map.entry("wo.overdue_rate", List.of(1L, 1L)));
        assertSoftly(softly -> {
            values.forEach((key, pair) -> {
                softly.assertThat(snapshot(key, D, "project", second)).as("乙 D " + key).isNotNull().isEqualByComparingTo(String.valueOf(pair.get(1)));
                softly.assertThat(zeroIfNull(snapshot(key, D.minusDays(1), "project", second))).as("乙 D-1 " + key).isEqualByComparingTo("0");
                softly.assertThat(snapshot(key, D.minusDays(1), "project", first)).as("甲 D-1 " + key).isNotNull()
                        .isEqualByComparingTo(String.valueOf(pair.get(0)));
                softly.assertThat(zeroIfNull(snapshot(key, D, "project", first))).as("甲 D " + key)
                        .isEqualByComparingTo("revenue.ticket".equals(key) ? "500" : "0");
                softly.assertThat(snapshot(key, D, "platform", null)).as("平台 D " + key).isNotNull()
                        .isEqualByComparingTo(String.valueOf(pair.get(1) + ("revenue.ticket".equals(key) ? 500 : 0)));
                softly.assertThat(snapshot(key, D.minusDays(1), "platform", null)).as("平台 D-1 " + key).isNotNull()
                        .isEqualByComparingTo(String.valueOf(pair.get(0)));
            });
            for (String key : List.of("wo.response_hours_p50", "wo.handle_hours_p50")) {
                softly.assertThat(snapshot(key, D, "project", second)).as("乙 D " + key).isNotNull().isEqualByComparingTo("2");
                softly.assertThat(snapshot(key, D, "platform", null)).as("平台 D " + key).isNotNull().isEqualByComparingTo("2");
                softly.assertThat(snapshot(key, D.minusDays(1), "platform", null)).as("平台 D-1 " + key).isNotNull().isEqualByComparingTo("1");
            }
            // 车位使用率＝在场 80÷100；乙 05:30 的入场属 D−1，D−1 止它还没有回传过车位数，周转次数不产出。
            softly.assertThat(snapshot("parking.utilization_rate", D, "project", second)).as("乙 D 车位使用率").isNotNull().isEqualByComparingTo("0.8");
            softly.assertThat(snapshot("parking.utilization_rate", D, "platform", null)).as("平台 D 车位使用率").isNotNull().isEqualByComparingTo("0.8");
            softly.assertThat(snapshot("parking.daily_turnover", D.minusDays(1), "project", second)).as("乙 D-1 周转").isNull();
            softly.assertThat(snapshot("parking.daily_turnover", D.minusDays(1), "project", first)).as("甲 D-1 周转").isNotNull()
                    .isEqualByComparingTo("0.01");
            softly.assertThat(snapshot("ar.collected_mtd", D.minusDays(1), "project", second)).as("乙 D-1 本月实收").isEqualByComparingTo("0");
            softly.assertThat(snapshot("ar.collected_mtd", D, "project", second)).as("乙 D 本月实收").isEqualByComparingTo("1400");
            softly.assertThat(snapshot("ar.collected_mtd", D.minusDays(1), "platform", null)).as("平台 D-1 本月实收").isEqualByComparingTo("700");
            softly.assertThat(snapshot("ar.collected_mtd", D, "platform", null)).as("平台 D 本月实收").isEqualByComparingTo("2100");
            // 只有商户、没有综合体列的来源按商户所属综合体：第三方回流、商户服务工单。
            softly.assertThat(snapshot("revenue.thirdparty", D, "merchant", "mch_pbd_b_" + s)).as("乙商户 D 回流").isNotNull().isEqualByComparingTo("12000");
            softly.assertThat(snapshot("revenue.thirdparty", D, "platform", null)).as("平台 D 回流").isEqualByComparingTo("12000");
            softly.assertThat(snapshot("revenue.thirdparty", D.minusDays(1), "platform", null)).as("平台 D-1 回流").isEqualByComparingTo("6000");
            softly.assertThat(snapshot("mwo.handle_hours_p50", D, "platform", null)).as("平台 D 商户工单处理").isNotNull().isEqualByComparingTo("2");
            softly.assertThat(snapshot("mwo.handle_hours_p50", D.minusDays(1), "platform", null)).as("平台 D-1 商户工单处理").isNotNull()
                    .isEqualByComparingTo("1");
            // 商户段、商户分项目段与分时客流。
            for (String[] segment : new String[][] {{"merchant", "mch_pbd_b_" + s}, {"merchant_project", "mch_pbd_b_" + s + "|" + second}}) {
                softly.assertThat(snapshot("verify.done", D, segment[0], segment[1])).as("乙 D 核销 " + segment[0]).isNotNull().isEqualByComparingTo("1");
                softly.assertThat(snapshot("revenue.net", D, segment[0], segment[1])).as("乙 D 净收入 " + segment[0]).isNotNull().isEqualByComparingTo("1800");
            }
            softly.assertThat(repository.hourlyTrafficCounts(D, java.util.Optional.empty())).as("分时客流").isEqualTo(Map.of(7, 1L));
        });
    }

    /** ② 真实接口：明细合计＝平台段快照；其余登记明细、清单与快照同一取窗；接不上订单的退款照旧计入（默认窗）。 */
    @Test
    void metricDetailAndListsUseTheSameWindowsAsTheSnapshots() throws Exception {
        facts("a", first, beijing(D, 7, 30), 1);
        facts("b", second, beijing(D, 7, 30), 2);
        order("a_noon", first, 500, beijing(D, 12, 0));
        refund("lone", "to_pbd_gone_" + s, 50, null, beijing(D, 12, 0));
        refresh(D);

        RequestPostProcessor admin = new WebLoginFixture(mockMvc, jdbc)
                .staff("usr_pbd_admin_" + s, "platform_admin", "org_pbd", null, "analytics.dashboard.view", "ticket.verify.view",
                        "energy.reading.manage");
        assertThat(detailSummary(admin, "revenue.ticket", D, D)).isEqualByComparingTo("2500");
        for (String metric : List.of("revenue.ticket", "verify.done", "energy.total_electricity", "revenue.thirdparty")) {
            assertThat(detailSummary(admin, metric, D, D)).as(metric).isEqualByComparingTo(snapshot(metric, D, "platform", null));
        }
        assertThat(detailSummary(admin, "revenue.ticket", D.minusDays(1), D)).as("两天区间").isEqualByComparingTo("3500");
        assertThat(snapshot("revenue.ticket_refund", D, "platform", null)).as("乙 200 加接不上订单的 50").isEqualByComparingTo("250");

        Instant start = days.start(null, null, D);
        Instant end = days.end(null, null, D);
        assertSoftly(softly -> {
            softly.assertThat(repository.ticketOrderDetail(start, end, true, 50, 0).summaryValue()).as("已支付订单数").isEqualByComparingTo("2");
            softly.assertThat(repository.ticketPendingIssueDetail(start, 50, 0).summaryValue()).as("截至 D-1 待出票：甲的在 D-1 之内，乙的不在")
                    .isEqualByComparingTo("1");
            softly.assertThat(repository.settlementTransactionDetail(start, end, "amount", 50, 0, null).summaryValue()).as("结算流水")
                    .isEqualByComparingTo("800");
            softly.assertThat(repository.listOverdueWorkOrders(start, end, end, 50, 0, null)).as("超时设施工单").hasSize(1);
            softly.assertThat(repository.listAbnormalReadings(start, end, 50, 0, null)).as("异常读数").hasSize(1);
            softly.assertThat(repository.manualBackfillStatusCounts(start, end, null)).as("补录数量").isEqualTo(Map.of("pending", 1L));
            softly.assertThat(repository.listOverdueMerchantWorkOrders(start, end, end, 50, 0, null)).as("超时商户工单").hasSize(1);
            softly.assertThat(repository.abandonedEntitlementRevenue(D, D.plusDays(1)).stream()
                    .mapToLong(AnalyticsRecords.AbandonedEntitlementCell::amountCent).sum()).as("放弃权益收入").isEqualTo(120);
        });
    }

    /** BSM:1829「本月该收多少实际收回多少」：服务点单当场收款、不记收款流水，算进应收会让全部收回的综合体显示成没收齐。 */
    @Test
    void serviceOrdersPaidOnTheSpotDoNotLowerTheCollectionRate() {
        for (String[] row : new String[][] {{"rent", "contract_rent", "100000"}, {"svc", "service_order", "20000"}}) {
            jdbc.update("""
                    INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, status, created_at, updated_at, project_id)
                    VALUES (?, ?, 'receivable', 'cp_pbd', ?, ?, ?, ?, 0, 'CNY', ?, 'paid', now(), now(), ?)
                    """, "ar_" + row[0] + s, "ar_" + row[0] + s, row[1], row[0] + s, Long.parseLong(row[2]), Long.parseLong(row[2]), D, first);
        }
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) "
                + "VALUES (?, ?, 100000, 'bank_transfer', ?, now())", "ap_rent" + s, "ar_rent" + s, Timestamp.from(beijing(D, 12, 0)));
        refresh(D);
        assertSoftly(softly -> {
            for (String[] segment : new String[][] {{"project", first}, {"platform", null}}) {
                softly.assertThat(snapshot("ar.receivable_mtd", D, segment[0], segment[1])).as(segment[0] + " 本月应收").isEqualByComparingTo("100000");
                softly.assertThat(snapshot("ar.collection_rate_mtd", D, segment[0], segment[1])).as(segment[0] + " 本月回款率").isEqualByComparingTo("1");
            }
        });
    }

    /** ③ 只有一个启用综合体且 06:00 起：默认口径就是它的营业日，与改前一致。 */
    @Test
    void soleActiveComplexKeepsItsOwnBusinessDay() {
        jdbc.update("UPDATE projects SET status = 'inactive' WHERE id <> ?", second);
        facts("b", second, beijing(D, 7, 30), 2);
        order("b_early", second, 40, beijing(D, 5, 30));
        refresh(D);
        assertThat(snapshot("revenue.ticket", D, "project", second)).isEqualByComparingTo("2000");
        assertThat(snapshot("revenue.ticket", D, "platform", null)).isEqualByComparingTo("2000");
        assertThat(repository.ticketRevenueDetail(days.start(second, null, D), days.end(second, null, D), 50, 0).summaryValue())
                .isEqualByComparingTo("2000");
    }

    /** ④ 起点从 10:00 调到 06:00、D 日 12:00 生效（BSM:1683「营业日配置的变更只影响未来，不回改历史」）：D 日 07:30 仍归 D−1，次日 07:30 归次日。 */
    @Test
    void cutoffChangeOnlyMovesTheDaysAfterItTakesEffect() {
        String third = "pbd_c_" + s;
        project(third, "营业日看板丙综合体");
        cutoff(third, 6, beijing(D, 12, 0));
        order("c_before", third, 10, beijing(D, 7, 30));
        order("c_after", third, 30, beijing(D.plusDays(1), 7, 30));
        for (int offset = -1; offset <= 1; offset++) {
            refresh(D.plusDays(offset));
        }
        assertThat(snapshot("revenue.ticket", D.minusDays(1), "project", third)).as("切换前一日").isEqualByComparingTo("10");
        assertThat(snapshot("revenue.ticket", D, "project", third)).as("切换当日").isEqualByComparingTo("0");
        assertThat(snapshot("revenue.ticket", D.plusDays(1), "project", third)).as("切换次日").isEqualByComparingTo("30");
    }

    /**
     * ⑥⑦ 租售比的营业额与营业额抽成计费同一取窗（FinanceService.calculateTurnoverRent：商户所属综合体的营业日，月首起点至月末止点）：6 月 1 日
     * 07:30 的回流，甲商户归 5 月、乙商户归 6 月；没有归属商户的回流按默认窗归 5 月，只进平台级分母。
     * 第 1211 条（ENUM:257「在本综合体内」）：两个综合体都经营的商户，按各店所在综合体分开。
     */
    @Test
    void rentToSalesTurnoverMatchesTheTurnoverRentWindow() {
        LocalDate june = LocalDate.of(2019, 6, 1);
        merchant("a", first);
        merchant("b", second);
        merchant("c", first);
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", "mch_pbd_c_" + s, second);
        reflow("a", "mch_pbd_a_" + s, first, 6000, beijing(june, 7, 30));
        reflow("b", "mch_pbd_b_" + s, second, 12000, beijing(june, 7, 30));
        reflow("ca", "mch_pbd_c_" + s, first, 3000, beijing(june, 7, 30));
        reflow("cb", "mch_pbd_c_" + s, second, 4500, beijing(june, 7, 30));
        reflow("none", null, null, 900, beijing(june, 7, 30));
        for (String period : List.of("2019-05", "2019-06")) {
            java.time.YearMonth month = java.time.YearMonth.parse(period);
            AnalyticsRecords.RentToSalesAggregate aggregate = repository.rentToSales(period);
            Map<String, Long> stores = new java.util.HashMap<>();
            for (String[] row : new String[][] {{"mch_pbd_a_" + s, first}, {"mch_pbd_b_" + s, second}, {"mch_pbd_c_" + s, first},
                    {"mch_pbd_c_" + s, second}}) {
                long billed = financeRepository.listMerchantReflowTurnoverRows(row[0], row[1], days.start(row[1], null, month.atDay(1)),
                        days.end(row[1], null, month.atEndOfMonth())).stream().mapToLong(FinanceRepository.TurnoverSourceRow::amountCent).sum();
                stores.merge(row[0], billed, Long::sum);
                assertThat(aggregate.merchantProjects().stream().filter(m -> m.merchantId().equals(row[0]) && row[1].equals(m.projectId()))
                        .mapToLong(AnalyticsRecords.RentToSalesMerchantProjectRow::salesCent).sum()).as(period + " 店分项目 " + row[0] + row[1]).isEqualTo(billed);
            }
            stores.forEach((merchant, billed) -> assertThat(aggregate.merchants().stream().filter(m -> m.merchantId().equals(merchant))
                    .mapToLong(AnalyticsRecords.RentToSalesMerchantRow::salesCent).sum()).as(period + " 店级 " + merchant).isEqualTo(billed));
            assertThat(aggregate.unattributedSalesCent()).as(period + " 未归属").isEqualTo("2019-05".equals(period) ? 900 : 0);
        }
        // 平台级分母：5 月 31 日＝甲综合体的店与未归属，6 月 1 日＝乙综合体的店。
        assertThat(repository.sumThirdpartyTurnoverCents(june.minusDays(1), "leasing")).isEqualByComparingTo("9900");
        assertThat(repository.sumThirdpartyTurnoverCents(june, "leasing")).isEqualByComparingTo("16500");
    }

    // ---------- 第 486 条、第 584 条：按综合体看板与点开的明细 ----------

    private static final String VIEW = "analytics.dashboard.view";
    private static final String ANALYTICS = "/api/v1/analytics";
    private static final String OVERVIEW = ANALYTICS + "/dashboards/p0-overview";
    private static final List<String> PARKING = List.of("parking.utilization_rate", "parking.daily_turnover", "parking.revenue",
            "parking.credit_share", "parking.avg_stay_minutes");

    /**
     * 486-R1（PGM:448「项目级操作人员只看本项目范围内的 KPI……全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看；只逐个勾选了项目的人，
     * 只能分别查看被选中项目各自的数据。」）：员工一次看一个综合体，能看全平台的人默认仍是全平台合计、也能换成单个综合体。改前项目员工三个入口都是 403。
     */
    @Test
    void dashboardsShowOneReachableComplexAtATimeAndThePlatformTotalOnlyToThoseAllowed() throws Exception {
        facts("a", first, beijing(D, 12, 0), 1);
        facts("b", second, beijing(D, 12, 0), 2);
        refresh(D);

        // ① 甲的普通员工：三个入口都只见甲；没传日期时取甲最近一天的快照。
        RequestPostProcessor own = staff("own", first, List.of(), VIEW);
        String board = read(own, OVERVIEW);
        assertThat(boardOf(board)).isEqualTo(List.of(first, "营业日看板甲综合体", D.toString(), "1000"));
        assertThat(this.<List<String>>at(board, "projects[*].id")).containsExactly(first);
        assertThat(this.<Object>at(board, "scope")).isNull();
        assertThat(number(board, "metrics['risk.manual_backfill'].value")).isEqualByComparingTo("1");
        assertThat(this.<Map<String, Integer>>at(board, "metrics['risk.manual_backfill'].dimension.statusCounts")).isEqualTo(Map.of("pending", 1));
        assertThat(number(read(own, ANALYTICS + "/dashboards/leasing"), "metrics['parking.revenue'].value")).isEqualByComparingTo("300");
        String hourly = read(own, ANALYTICS + "/traffic-hourly", "date", D.toString());
        assertThat(this.<String>at(hourly, "project_id")).isEqualTo(first);
        assertThat(this.<Integer>at(hourly, "buckets[12].count")).isEqualTo(1);
        // ⑦ 只有全平台合计的指标不给数，说明是中文。
        for (String key : List.of("member.new", "risk.pending_review", "revenue.thirdparty", "leasing.rent_to_sales", "mwo.backlog")) {
            assertThat(this.<Object>at(board, "metrics['" + key + "'].value")).as(key).isNull();
            assertThat(this.<String>at(board, "metrics['" + key + "'].note")).as(key).isEqualTo("本指标只有全平台合计");
        }

        // ② 只勾了乙：默认就是乙，点名看甲被拒。
        RequestPostProcessor ticked = staff("ticked", first, List.of(second), VIEW);
        assertThat(boardOf(read(ticked, OVERVIEW))).isEqualTo(List.of(second, "营业日看板乙综合体", D.toString(), "2000"));
        // ③ 甲、乙都勾：默认本人所属的甲，可以换成乙，从不给两个综合体的合计。
        RequestPostProcessor both = staff("both", first, List.of(first, second), VIEW);
        String mine = read(both, OVERVIEW);
        assertThat(boardOf(mine)).isEqualTo(List.of(first, "营业日看板甲综合体", D.toString(), "1000"));
        assertThat(this.<List<String>>at(mine, "projects[*].name")).containsExactlyInAnyOrder("营业日看板甲综合体", "营业日看板乙综合体");
        assertThat(boardOf(read(both, OVERVIEW, "project_id", second))).isEqualTo(List.of(second, "营业日看板乙综合体", D.toString(), "2000"));
        // ⑥ 所属是城市项目公司（不是综合体）又勾了乙：默认乙，清单里没有公司。
        String company = read(staff("company", "org_pbd_company", List.of(second), VIEW), OVERVIEW);
        assertThat(this.<String>at(company, "project_id")).isEqualTo(second);
        assertThat(this.<List<String>>at(company, "projects[*].id")).containsExactly(second);

        // ④ 能看全平台的三种人：不传仍是平台段的数，传了就是那个综合体；两个综合体都可选。
        RequestPostProcessor admin = web().staff("usr_pbd_badmin_" + s, "platform_admin", "org_pbd", null, VIEW);
        for (RequestPostProcessor who : List.of(admin, web().master(), staff("all", first, null, VIEW))) {
            String whole = read(who, OVERVIEW, "to", D.toString());
            assertThat(this.<Object>at(whole, "project_id")).isNull();
            assertThat(number(whole, "metrics['revenue.ticket'].value")).isEqualByComparingTo(snapshot("revenue.ticket", D, "platform", null))
                    .isEqualByComparingTo("3000");
            assertThat(this.<List<String>>at(whole, "projects[*].id")).contains(first, second);
            assertThat(boardOf(read(who, OVERVIEW, "project_id", first))).isEqualTo(List.of(first, "营业日看板甲综合体", D.toString(), "1000"));
            assertThat(this.<Integer>at(read(who, ANALYTICS + "/traffic-hourly", "date", D.toString()), "buckets[12].count")).isEqualTo(2);
        }
        denied(admin, 404, OVERVIEW, "project_id", "pbd_none_" + s);

        for (String url : List.of(OVERVIEW, ANALYTICS + "/dashboards/leasing", ANALYTICS + "/traffic-hourly")) {
            denied(ticked, 403, url, "project_id", first);
            // 所属公司不是综合体、又没勾任何综合体：没有可看的。
            denied(staff("nowhere", "org_pbd_company", List.of(), VIEW), 403, url);
        }
    }

    /** 486-R1 ⑤（M737-iter1「带商户账号照旧按商户口径」；JEO-12、JEO-15）：带商户、派驻酒吧、外包、外审时段的人照旧，传综合体也不放开。 */
    @Test
    void merchantDispatchedOutsourcedAndAuditWindowAccountsKeepTheirDashboardScope() throws Exception {
        facts("a", first, beijing(D, 12, 0), 1);
        facts("b", second, beijing(D, 12, 0), 2);
        refresh(D);
        String merchantOfB = "mch_pbd_b_" + s;
        RequestPostProcessor dispatched = staff("sent", first, List.of(), VIEW);
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status) "
                + "VALUES (?, ?, ?, ?, ?, DATE '2019-05-01', 'active')", "dsp_pbd_" + s, "usr_pbd_sent_" + s, first, merchantOfB, second);
        for (RequestPostProcessor who : List.of(web().staff("usr_pbd_mch_" + s, "staff", second, merchantOfB, VIEW), dispatched)) {
            for (String[] query : new String[][] {{}, {"project_id", first}}) {
                String board = read(who, OVERVIEW, query);
                assertThat(this.<String>at(board, "scope")).isEqualTo(merchantOfB);
                assertThat(number(board, "metrics['revenue.net'].value")).isEqualByComparingTo("1800");
                assertThat(this.<Object>at(board, "projects")).isNull();
            }
            denied(who, 403, ANALYTICS + "/metric-detail", "metric", "revenue.ticket");
        }
        for (RequestPostProcessor who : List.of(web().staff("usr_pbd_vendor_" + s, "outsourced_vendor", first, null, VIEW), audited("mark", List.of()))) {
            for (String url : List.of(OVERVIEW, ANALYTICS + "/dashboards/leasing", ANALYTICS + "/traffic-hourly")) {
                denied(who, 403, url);
                denied(who, 403, url, "project_id", first);
            }
        }
    }

    /**
     * 486-R2（BSM:1852「只看自己所在项目范围内的 KPI 和明细」；BSM:1840「卡片上的数字就是它下面明细的合计」）：看板同页的明细入口带综合体时只出那一个的行，
     * 与该综合体看板卡片同数；不带照旧。改前带了也照样出全部可触及综合体（指标明细是 400）。
     */
    @Test
    void drillDownsNarrowToTheChosenComplexAndEqualItsCards() throws Exception {
        Instant now = Instant.now();
        for (String[] each : new String[][] {{"a", first}, {"b", second}}) {
            facts(each[0], each[1], now, "a".equals(each[0]) ? 1 : 2);
            premises(each[0], each[1], "a".equals(each[0]) ? 30 : 50);
        }
        LocalDate today = days.businessDate(second, null, now);
        refresh(today);
        // 不带综合体时超时工单与异常读数按最先换日的综合体的当天查（与平台看板同一天）；还没换到那一天的综合体，它的行本来就不在里面。
        LocalDate platformDay = days.latestBusinessDate(now);
        List<String> byDay = List.of("overdue", "merchant_overdue", "abnormal");
        String[] codes = {VIEW, "contract.view", "facility.work_order.manage", "energy.reading.manage", "finance.ar_ap.view"};
        Map<String, String[]> lists = Map.of("vacant", new String[] {"/occupancy/vacant-spaces"},
                "expiring", new String[] {"/occupancy/expiring-contracts"}, "parking", new String[] {"/occupancy/parking-rental"},
                "rent", new String[] {"/rent-to-sales"}, "overdue", new String[] {"/work-order-sla/overdue-orders"},
                "merchant_overdue", new String[] {"/work-order-sla/overdue-orders", "source", "merchant"},
                "abnormal", new String[] {"/energy/abnormal-readings"}, "debtors", new String[] {"/finance-receivables/debtors"},
                "metric", new String[] {"/metric-detail", "metric", "finance.ar_balance"});
        RequestPostProcessor both = staff("both", first, List.of(first, second), codes);
        RequestPostProcessor ticked = staff("ticked", first, List.of(second), codes);
        RequestPostProcessor admin = web().staff("usr_pbd_badmin_" + s, "platform_admin", "org_pbd", null, codes);
        for (Map.Entry<String, String[]> list : lists.entrySet()) {
            String url = ANALYTICS + list.getValue()[0];
            String[] query = java.util.Arrays.copyOfRange(list.getValue(), 1, list.getValue().length);
            String[] onlyB = java.util.stream.Stream.concat(java.util.Arrays.stream(query), java.util.stream.Stream.of("project_id", second)).toArray(String[]::new);
            String[] onlyA = java.util.stream.Stream.concat(java.util.Arrays.stream(query), java.util.stream.Stream.of("project_id", first)).toArray(String[]::new);
            String everywhere = read(both, url, query);
            for (String[] each : new String[][] {{"pbd_a_" + s, first}, {"pbd_b_" + s, second}}) {
                if (!byDay.contains(list.getKey()) || platformDay.equals(days.businessDate(each[1], null, now))) {
                    assertThat(everywhere).as(list.getKey() + " 不传照旧").contains(each[0]);
                }
            }
            for (RequestPostProcessor who : List.of(both, admin)) {
                assertThat(read(who, url, onlyB)).as(list.getKey() + " 只看乙").contains("pbd_b_" + s).doesNotContain("pbd_a_" + s);
            }
            denied(ticked, 403, url, onlyA);
        }

        // 乙的看板卡片＝同一综合体明细的合计
        String leasing = read(both, ANALYTICS + "/dashboards/leasing", "project_id", second);
        assertThat(this.<String>at(leasing, "business_date")).isEqualTo(today.toString());
        String vacant = read(both, ANALYTICS + "/occupancy/vacant-spaces", "project_id", second);
        assertThat(this.<List<Number>>at(vacant, "items[*].area_sqm").stream().mapToDouble(Number::doubleValue).sum()).isEqualTo(50)
                .isEqualTo(number(leasing, "metrics['occupancy.vacant_area'].value").doubleValue());
        assertThat(this.<List<Object>>at(read(both, ANALYTICS + "/occupancy/expiring-contracts", "project_id", second), "items"))
                .hasSize(number(leasing, "metrics['contract.expiring_90d'].value").intValueExact()).hasSize(1);
        String overview = read(both, OVERVIEW, "project_id", second);
        assertThat(this.<List<Number>>at(read(both, ANALYTICS + "/finance-receivables/debtors", "project_id", second), "items[*].outstanding_cent")
                .stream().mapToLong(Number::longValue).sum()).isEqualTo(50_000)
                .isEqualTo(number(overview, "metrics['ar.balance'].value").longValueExact());
        assertThat(this.<List<Object>>at(read(both, ANALYTICS + "/energy/abnormal-readings", "project_id", second), "items"))
                .hasSize(number(overview, "metrics['energy.abnormal_count'].value").intValueExact()).hasSize(1);
        assertThat(this.<List<Object>>at(read(both, ANALYTICS + "/work-order-sla/overdue-orders", "project_id", second), "items")).hasSize(1);
        assertThat(number(overview, "metrics['wo.overdue_rate'].value")).isEqualByComparingTo("1");
    }

    /**
     * 486-R2、585-R2（BSM:1840「卡片上的数字就是它下面明细的合计」）：明细与同页看板同一天——选了综合体取它此刻的营业日，没选取最先换日的综合体的当天。
     * 北京 08:00 时乙（06:00 起）已是 D 日，出厂起点（10:00）还在 D−1；改前没选综合体的明细停在 D−1，与平台看板差一天。
     */
    @Test
    void abnormalReadingsFollowTheBusinessDayOfTheChosenComplex() {
        facts("b", second, beijing(D, 7, 0), 2);
        refresh(D);
        java.time.Clock clock = java.time.Clock.fixed(beijing(D, 8, 0), java.time.ZoneOffset.UTC);
        AnalyticsService fixed = serviceAt(clock);
        assertThat(fixed.listAbnormalReadings(50, 0, java.util.Set.of(second), second)).hasSize(1);
        assertThat(fixed.listAbnormalReadings(50, 0, java.util.Set.of(second), null)).hasSize(1);
        assertThat(fixed.listAbnormalReadings(50, 0, null, null)).hasSize(snapshot("energy.abnormal_count", D, "platform", null).intValueExact());
        assertThat(fixed.listOverdueWorkOrders("facility", 50, 0, null, null)).hasSize(1);
        ParkingMetricDetails.Detail parking = parkingDetails.detail("parking.revenue", false, null, null, clock.instant(), null, null, 50, 0);
        assertThat(parking.to()).isEqualTo(D);
        assertThat(parking.summary()).isEqualByComparingTo(snapshot("parking.revenue", D, "platform", null)).isEqualByComparingTo("600");
        AnalyticsRecords.OverviewResponse board = new ProjectDashboards(authorization, fixed, repository, segments, amusementDays, days, operations, clock)
                .overview(new ProjectDashboards.Selection(second, "营业日看板乙综合体", List.of()), null, null);
        assertThat(board.businessDate()).isEqualTo(D);
        assertThat(board.metrics().get("energy.abnormal_count").value()).isEqualByComparingTo("1");
    }

    /**
     * 585-R2（BSM:1840「卡片上的数字就是它下面明细的合计」）：乙 06:00 换日后，甲（10:00 起）的看板仍是 D−1，欠费账龄、空置面积等存量取最新一天写的数，
     * 与下面的实时明细一致；用电等流量仍是 D−1 的数，指定日期照旧看当天快照。改前存量停在乙换日前最后一次。
     */
    @Test
    void stockCardsStayCurrentWhileALaterComplexIsStillOnYesterday() {
        LocalDate yesterday = D.minusDays(1);
        facts("a", first, beijing(yesterday, 12, 0), 1);
        premises("a", first, 40, yesterday);
        refresh(yesterday);
        // 乙换日后：甲收回 15000 分、一间铺位的空置面积由 40 变 25，定时刷新只写 D 日的存量。
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = 15000, unpaid_amount_cent = 25000 WHERE id = ?", "od_pbd_a_" + s);
        jdbc.update("UPDATE spaces SET area_square_meter = 25 WHERE id = ?", "sp_shop_pbd_a_" + s);
        refresh(D);

        java.time.Clock clock = java.time.Clock.fixed(beijing(D, 8, 0), java.time.ZoneOffset.UTC);
        ProjectDashboards boards = new ProjectDashboards(authorization, serviceAt(clock), repository, segments, amusementDays, days, operations, clock);
        ProjectDashboards.Selection selection = new ProjectDashboards.Selection(first, "营业日看板甲综合体", List.of());
        AnalyticsRecords.OverviewResponse board = boards.overview(selection, null, null);
        assertThat(board.businessDate()).isEqualTo(yesterday);
        assertThat(aging(board)).isEqualTo(25_000).isEqualTo(repository.listOverdueDebtors(D, null, 50, 0, List.of(first)).stream()
                .mapToLong(row -> row.outstandingCent().longValueExact()).sum());
        assertThat(board.metrics().get("occupancy.vacant_area").value()).isEqualByComparingTo("25")
                .isEqualByComparingTo(repository.listVacantSpaces(D, 50, 0, List.of(first)).stream()
                        .map(AnalyticsRecords.VacantSpaceRow::areaSqm).reduce(BigDecimal.ZERO, BigDecimal::add));
        assertThat(board.metrics().get("energy.total_electricity").value()).isEqualByComparingTo("10");
        assertThat(aging(boards.overview(selection, null, yesterday))).as("指定日期看当天快照").isEqualTo(40_000);
    }

    /** 看板上账龄四桶之和。 */
    private static long aging(AnalyticsRecords.OverviewResponse board) {
        return java.util.stream.Stream.of("ar.aging_0_30", "ar.aging_31_60", "ar.aging_61_90", "ar.aging_90p")
                .mapToLong(key -> board.metrics().get(key).value().longValueExact()).sum();
    }

    private AnalyticsService serviceAt(java.time.Clock clock) {
        AnalyticsService service = new AnalyticsService(repository, operations, clock, null);
        service.setBusinessDayResolver(days);
        return service;
    }

    /**
     * 486-R4（BSM:1840「总控上每一张汇总卡片都能点开看明细——卡片上的数字就是它下面明细的合计」；BSM:1852）：票务收入、票务核销、酒吧收入、用电量、每平米电耗
     * 对项目员工按本综合体出明细，合计＝该综合体项目段快照。改前项目员工是 403。
     */
    @Test
    void splittableMetricsOpenDetailsForTheComplexOnTheBoard() throws Exception {
        facts("a", first, beijing(D, 12, 0), 1);
        facts("b", second, beijing(D, 12, 0), 2);
        premises("a", first, 40);
        premises("b", second, 50);
        order("none", null, 70, beijing(D, 12, 0));
        refresh(D);
        String[] codes = {VIEW, "ticket.verify.view", "energy.reading.manage", "customer.account.manage"};
        List<String> split = List.of("revenue.ticket", "verify.done", "revenue.bar", "energy.total_electricity", "energy.electricity_per_sqm");

        RequestPostProcessor own = staff("own", first, List.of(), codes);
        RequestPostProcessor both = staff("both", first, List.of(first, second), codes);
        for (String metric : split) {
            // 只到甲的人，和能看两个综合体又没指定的人（与看板同一默认：本人所属）都是甲的数，说明写综合体名称。
            for (RequestPostProcessor who : List.of(own, both)) {
                String detail = detail(who, metric);
                assertThat(number(detail, "summary_value")).as(metric).isEqualByComparingTo(zeroIfNull(snapshot(metric, D, "project", first)));
                assertThat(this.<String>at(detail, "summary_note")).as(metric).contains("本明细只含综合体「营业日看板甲综合体」");
            }
            assertThat(number(detail(both, metric, "project_id", second), "summary_value")).as(metric)
                    .isEqualByComparingTo(zeroIfNull(snapshot(metric, D, "project", second)));
        }
        assertThat(number(detail(own, "revenue.ticket"), "summary_value")).isEqualByComparingTo("1000");
        assertThat(this.<List<String>>at(detail(own, "revenue.ticket"), "rows[*].id")).containsExactly("to_pbd_a_" + s);
        assertThat(number(detail(own, "energy.electricity_per_sqm"), "summary_value")).as("10 度÷40 平方米").isEqualByComparingTo("0.25");
        assertThat(this.<List<String>>at(detail(own, "energy.electricity_per_sqm", "part", "denominator"), "rows[*].id"))
                .containsExactly("sp_shop_pbd_a_" + s);

        // 勾了全部项目的人不指定时仍是平台全量，含没有综合体的那一单。
        RequestPostProcessor all = staff("all", first, null, codes);
        for (String metric : List.of("revenue.ticket", "verify.done", "energy.total_electricity")) {
            assertThat(number(detail(all, metric), "summary_value")).as(metric).isEqualByComparingTo(snapshot(metric, D, "platform", null));
        }
        assertThat(number(detail(all, "revenue.ticket"), "summary_value")).isEqualByComparingTo("3070");
        assertThat(number(detail(all, "revenue.ticket", "project_id", second), "summary_value")).isEqualByComparingTo("2000");

        // 只有平台口径的指标照旧不给；处于外审时段的项目员工照旧不给，勾了全部项目的照旧是平台全量（第 643 条统一放开）。
        denied(own, 403, ANALYTICS + "/metric-detail", "metric", "member.new");
        denied(own, 403, ANALYTICS + "/metric-detail", "metric", "revenue.thirdparty");
        denied(audited("mark", List.of(), codes), 403, ANALYTICS + "/metric-detail", "metric", "revenue.ticket");
        assertThat(number(detail(audited("markall", null, codes), "revenue.ticket"), "summary_value")).isEqualByComparingTo("3070");
    }

    /**
     * 584-R1（BSM:1840；BSM:1830「停车场另列车位使用率、日周转次数、停车收入、抵免占比、平均停留时长」）：五张停车卡点开的明细，合计＝该段快照。改前五项都未登记。
     */
    @Test
    void parkingCardsOpenDetailsWhoseTotalsAreTheCards() throws Exception {
        facts("a", first, beijing(D, 12, 0), 1);
        facts("b", second, beijing(D, 12, 0), 2);
        refresh(D);
        RequestPostProcessor own = staff("own", first, List.of(), VIEW);
        RequestPostProcessor all = staff("all", first, null, VIEW);
        RequestPostProcessor audited = audited("markall", null, VIEW);
        for (String metric : PARKING) {
            String mine = detail(own, metric);
            assertThat(number(mine, "summary_value")).as(metric).isEqualByComparingTo(snapshot(metric, D, "project", first));
            assertThat(mine).as(metric).contains("营业日看板甲综合体").doesNotContain("营业日看板乙综合体");
            assertThat(number(detail(all, metric), "summary_value")).as(metric + " 全平台")
                    .isEqualByComparingTo(snapshot(metric, D, "platform", null));
            denied(audited, 403, ANALYTICS + "/metric-detail", "metric", metric);
            denied(staff("other", first, List.of(), "contract.view"), 403, ANALYTICS + "/metric-detail", "metric", metric);
        }
        assertThat(number(detail(own, "parking.revenue"), "summary_value")).isEqualByComparingTo("300");
        assertThat(this.<List<String>>at(detail(own, "parking.revenue"), "rows[*].source")).containsExactly("停车系统自收的临停费");
    }

    /** 587-R1（PGM:287 界面全中文，「可以不用中文的只有四样」）：指标定义表与看板的说明都是中文。改前是英文句子，还带表名列名。 */
    @Test
    void metricNotesOnTheDefinitionTableAndTheBoardAreChinese() throws Exception {
        refresh(D);
        RequestPostProcessor admin = web().staff("usr_pbd_notes_" + s, "platform_admin", "org_pbd", null, VIEW);
        java.util.Set<String> keys = AnalyticsService.METRIC_CATALOG.stream().map(AnalyticsService.MetricCatalogEntry::metricCode)
                .collect(java.util.stream.Collectors.toSet());
        List<Map<String, Object>> definitions = this.<List<Map<String, Object>>>at(read(admin, ANALYTICS + "/metric-definitions"), "items[*]")
                .stream().filter(row -> keys.contains(row.get("metric_key"))).toList();
        assertThat(definitions).hasSize(keys.size()).allSatisfy(row -> assertThat((String) row.get("calculation_note"))
                .as(String.valueOf(row.get("metric_key"))).isNotBlank().doesNotContainPattern("[A-Za-z]{2,}"));
        // 没有快照的一天：各卡的说明。
        String empty = read(admin, OVERVIEW, "to", D.minusYears(1).toString());
        assertThat(this.<String>at(empty, "metrics['revenue.net'].note")).isEqualTo("该营业日还没有快照");
        assertThat(this.<List<String>>at(empty, "metrics[*].note").stream().filter(java.util.Objects::nonNull))
                .isNotEmpty().allSatisfy(note -> assertThat(note).doesNotContainPattern("[A-Za-z]{2,}"));
    }

    // ---------- 夹具 ----------

    private WebLoginFixture web;

    private WebLoginFixture web() {
        web = web == null ? new WebLoginFixture(mockMvc, jdbc) : web;
        return web;
    }

    /** 员工账号：ticked 为所挂角色逐个勾选的综合体，空＝普通角色（只到本人所属），null＝勾了「可以查看全部项目」。 */
    private RequestPostProcessor staff(String tag, String organization, List<String> ticked, String... codes) throws Exception {
        String user = "usr_pbd_" + tag + "_" + s;
        boolean exists = !jdbc.queryForList("SELECT 1 FROM access_users WHERE id = ?", user).isEmpty();
        RequestPostProcessor session = web().staff(user, "staff", organization, null, codes);
        if (!exists && ticked == null) {
            jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user);
        } else if (!exists) {
            ticked.forEach(id -> jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + user, id));
        }
        return session;
    }

    /** 甲的员工挂着外部审计角色、处于外审数据时段内（第 613 条）。 */
    private RequestPostProcessor audited(String tag, List<String> ticked, String... codes) throws Exception {
        RequestPostProcessor session = staff(tag, first, ticked, codes.length == 0 ? new String[] {VIEW} : codes);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2019-01-01', DATE '2019-12-31')",
                "usr_pbd_" + tag + "_" + s);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", "usr_pbd_" + tag + "_" + s);
        return session;
    }

    /** 一间空置商铺、一个车位、一份 30 天后到期的合同、一笔逾期应收（金额＝面积×1000 分）。 */
    private void premises(String tag, String project, int area) {
        premises(tag, project, area, LocalDate.now(LocalZone.ID));
    }

    private void premises(String tag, String project, int area, LocalDate today) {
        String id = "pbd_" + tag + "_" + s;
        for (String type : List.of("shop", "parking")) {
            jdbc.update("""
                    INSERT INTO spaces (id, project_id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, created_at, updated_at)
                    VALUES (?, ?, '营业日看板铺位', ?, '1F', ?, '[]'::jsonb, 'active', now(), now())
                    """, "sp_" + type + "_" + id, project, type, area);
        }
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, created_at, updated_at, project_id)
                VALUES (?, ?, 'subj_pbd', 'subj_pbd', ?, ?, 'effective', now(), now(), ?)
                """, "ct_" + id, "mch_" + id, today.minusDays(100), today.plusDays(30), project);
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, amount_cent, paid_amount_cent, unpaid_amount_cent, currency,
                    due_date, status, created_at, updated_at, merchant_id, project_id)
                VALUES (?, ?, 'receivable', ?, ?, 0, ?, 'CNY', ?, 'open', now(), now(), ?, ?)
                """, "od_" + id, "od_" + id, "mch_" + id, area * 1000, area * 1000, today.minusDays(10), "mch_" + id, project);
    }

    private String read(RequestPostProcessor who, String url, String... query) throws Exception {
        return request(who, 200, url, query);
    }

    private void denied(RequestPostProcessor who, int status, String url, String... query) throws Exception {
        request(who, status, url, query);
    }

    private String request(RequestPostProcessor who, int status, String url, String... query) throws Exception {
        var request = get(url).with(who);
        for (int i = 0; i < query.length; i += 2) {
            request.param(query[i], query[i + 1]);
        }
        var response = mockMvc.perform(request).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(url + " " + List.of(query) + " " + body).isEqualTo(status);
        return body;
    }

    /** D 日的指标明细。 */
    private String detail(RequestPostProcessor who, String metric, String... query) throws Exception {
        List<String> all = new java.util.ArrayList<>(List.of("metric", metric, "from", D.toString(), "to", D.toString()));
        all.addAll(List.of(query));
        return read(who, ANALYTICS + "/metric-detail", all.toArray(String[]::new));
    }

    private <T> T at(String body, String path) {
        return JsonPath.read(body, "$.data." + path);
    }

    private BigDecimal number(String body, String path) {
        return new BigDecimal(String.valueOf(this.<Object>at(body, path)));
    }

    /** 看板的综合体编号、名称、营业日、票务收入。 */
    private List<String> boardOf(String body) {
        return List.of(at(body, "project_id"), at(body, "project_name"), at(body, "business_date"),
                number(body, "metrics['revenue.ticket'].value").toBigInteger().toString());
    }

    private void refresh(LocalDate date) {
        new DashboardAggregationJob(repository, days, false).refreshSnapshots(date);
    }

    private static Instant beijing(LocalDate date, int hour, int minute) {
        return date.atTime(hour, minute).atZone(LocalZone.ID).toInstant();
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private BigDecimal snapshot(String key, LocalDate date, String segmentType, String segmentId) {
        List<BigDecimal> values = jdbc.queryForList("""
                SELECT actual_value FROM analytics_business_metric_snapshots
                 WHERE metric_key = ? AND period_type = 'daily' AND business_date = ? AND segment_type = ? AND segment_id IS NOT DISTINCT FROM ?
                """, BigDecimal.class, key, date, segmentType, segmentId);
        return values.isEmpty() ? null : values.getFirst();
    }

    private BigDecimal detailSummary(RequestPostProcessor session, String metric, LocalDate from, LocalDate to) throws Exception {
        String body = mockMvc.perform(get("/api/v1/analytics/metric-detail").param("metric", metric)
                        .param("from", from.toString()).param("to", to.toString()).with(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return new BigDecimal(String.valueOf((Object) JsonPath.read(body, "$.data.summary_value")));
    }

    private void project(String id, String name) {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())", id, name);
    }

    /** 已批准的综合体营业日版本（审批链见各配置服务的测试）。 */
    private void cutoff(String project, int hour, Instant effectiveAt) {
        jdbc.update("""
                INSERT INTO amusement_business_day_configs(id,project_id,version,zone_id,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES(?,?,'V0.01','Asia/Shanghai',?,0,23,5,0,23,?,'approved','营业日看板已批准版本','usr_pbd',?,'usr_pbd',?)
                """, "abd_" + project, project, hour, Timestamp.from(effectiveAt),
                Timestamp.from(effectiveAt.minusSeconds(7200)), Timestamp.from(effectiveAt.minusSeconds(3600)));
    }

    /** 某综合体在同一时刻的一整套流水：票、发放、核销、退款、停车、能耗、设施工单、实收、线索、回流、商户工单、结算流水。 */
    private void facts(String tag, String project, Instant instant, long factor) {
        String id = "pbd_" + tag + "_" + s;
        Timestamp at = Timestamp.from(instant);
        Timestamp earlier = Timestamp.from(instant.minusSeconds(3600 * factor));
        merchant(tag, project);
        order(tag, project, 1000 * factor, instant);
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,
                    merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at, num_people, allocated_revenue_cent)
                VALUES (?, ?, ?, ?, ?, 'drink', ?, 1, 1, 'active', ?, ?, ?, ?, 1, ?)
                """, "ie_" + id, "tt_pbd_" + s, "to_" + id, "et_pbd_" + s, "ie_" + id, "mch_" + id, at, at, at, at, 1000 * factor);
        jdbc.update("""
                INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type, credential_payload,
                    device_id, point_id, status, source_type, created_at, merchant_id, verified_people)
                VALUES (?, ?, ?, ?, 'qr', ?, ?, 'pt_pbd', 'success', 'android_terminal_online', ?, ?, 1)
                """, "tv_" + id, "tv_" + id, "ie_" + id, "ie_" + id, "ie_" + id, "td_pbd_" + s, at, "mch_" + id);
        refund(tag, "to_" + id, 100 * factor, "mch_" + id, instant);
        jdbc.update("INSERT INTO parking_sessions(id,project_id,vendor_session_ref,plate_no,vehicle_kind,entered_at,exited_at,status) "
                + "VALUES(?,?,?,'粤A00001','temporary',?,?,'exited')", "ps_" + id, project, "ref_" + id, earlier, at);
        jdbc.update("INSERT INTO parking_occupancy_snapshots(project_id,reported_at,total_spaces,occupied_total) VALUES(?,?,100,?)", project, at, 40 * factor);
        jdbc.update("INSERT INTO parking_vendor_payments(id,project_id,vendor_payment_ref,session_id,amount_cent,paid_at) VALUES(?,?,?,?,?,?)",
                "pv_" + id, project, "pv_" + id, "ps_" + id, 300 * factor, at);
        jdbc.update("INSERT INTO energy_meters (id, name, meter_type, gather_object, read_mode, project_id) "
                + "VALUES (?, '营业日看板电表', 'electricity', 'public_area', 'manual', ?)", "em_" + id, project);
        jdbc.update("INSERT INTO energy_meter_readings (id, meter_id, period, reading_value, prev_reading_value, consumption, status, abnormal_reason, read_mode, read_at) "
                + "VALUES (?, ?, '2019-05', ?, 0, ?, 'reviewed', 'surge', 'manual', ?)", "er_" + id, "em_" + id, 10 * factor, 10 * factor, at);
        jdbc.update("""
                INSERT INTO facility_work_orders (id, code, work_order_type, priority, status, title, source, project_id,
                    created_at, updated_at, assigned_at, responded_at, handle_due_at, completed_at)
                VALUES (?, ?, 'repair', 'normal', 'closed', '营业日看板工单', 'platform', ?, ?, ?, ?, ?, ?, ?)
                """, "fw_" + id, "F" + tag + s, project, earlier, at, earlier, at, Timestamp.from(instant.minusSeconds(60)), at);
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, amount_cent, paid_amount_cent, unpaid_amount_cent, currency,
                    due_date, status, created_at, updated_at, project_id)
                VALUES (?, ?, 'receivable', 'cp_pbd', ?, ?, 0, 'CNY', ?, 'closed', now(), now(), ?)
                """, "ar_" + id, "ar_" + id, 700 * factor, 700 * factor, D.plusDays(60), project);
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) "
                + "VALUES (?, ?, ?, 'bank_transfer', ?, now())", "ap_" + id, "ar_" + id, 700 * factor, at);
        jdbc.update("INSERT INTO leasing_leads (id, contact_name, source, status, project_id, created_at, updated_at) "
                + "VALUES (?, '营业日看板线索', 'outbound', 'following_up', ?, ?, ?)", "ld_" + id, project, at, at);
        jdbc.update("""
                INSERT INTO manual_backfills (id, target_type, target_id, project_id, business_at, occurred_at, proposed, original_snapshot, reason,
                    responsible_staff_id, evidence_attachment_ids, review_id, submitted_by, submitted_at)
                VALUES (?, 'bar_session_sales', ?, ?, ?, ?, '{}'::jsonb, '{}'::jsonb, '营业日看板补录', 'usr_pbd', '["att_pbd"]'::jsonb, ?, 'usr_pbd', ?)
                """, "mb_" + id, "mb_" + id, project, at, at, "mb_" + id, at);
        reflow(tag, "mch_" + id, project, 6000 * factor, instant);
        jdbc.update("""
                INSERT INTO merchant_service_work_orders (id, merchant_id, work_order_type, priority, status, title, description,
                    reported_by_user_id, reported_channel, due_at, closed_at, created_at, updated_at, sla_breached)
                VALUES (?, ?, 'repair', 'high', 'closed', '营业日看板商户工单', '营业日看板', 'usr_pbd', 'web', ?, ?, ?, ?, TRUE)
                """, "mw_" + id, "mch_" + id, at, at, earlier, at);
        for (String[] row : new String[][] {{"verification_settled", "merchant"}, {"unverified_expired", "project"}}) {
            long amount = ("verification_settled".equals(row[0]) ? 400 : 60) * factor;
            jdbc.update("""
                    INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                        total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type,
                        merchant_id, project_id, settlement_status, entitlement_valid_to, business_at, discount_amount_cent, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'drink', 1, 1, 1, ?, ?, ?, ?, ?, ?, 'draft', ?, ?, 0, ?, ?)
                    """, "st_" + row[1] + id, "st_" + row[1] + id, row[0], "ie_" + id, amount,
                    "merchant".equals(row[1]) ? amount : 0, "merchant".equals(row[1]) ? 0 : amount, row[1],
                    "merchant".equals(row[1]) ? "mch_" + id : null, project, at, at, at, at);
        }
    }

    private void merchant(String tag, String project) {
        String id = "mch_pbd_" + tag + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id) "
                + "VALUES (?, '营业日看板餐厅', 'catering', 'active', now(), now(), ?)", id, project);
    }

    private void order(String tag, String project, long cent, Instant at) {
        String id = "to_pbd_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, "
                + "status, project_id, created_at, updated_at) VALUES (?, ?, ?, 1, 'online', ?, 'paid', 'pending', 'created', ?, ?, ?)",
                id, id, "tt_pbd_" + s, cent, project, Timestamp.from(at), Timestamp.from(at));
    }

    private void refund(String tag, String target, long cent, String merchant, Instant at) {
        Timestamp time = Timestamp.from(at);
        jdbc.update("""
                INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, succeeded_at, created_at, updated_at, merchant_id)
                VALUES (?, ?, ?, '营业日看板退款', 'original', 'success', ?, ?, ?, ?)
                """, "tr_pbd_" + tag + "_" + s, target, cent, time, time, time, merchant);
    }

    private void reflow(String tag, String merchant, String project, long cent, Instant at) {
        jdbc.update("""
                INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id, status,
                    amount_cent, created_at, updated_at, merchant_id, project_id)
                VALUES (?, 'pos_pbd', 'catering', 'order', ?, 'synced', ?, ?, ?, ?, ?)
                """, "io_pbd_" + tag + "_" + s, "ext_pbd_" + tag + "_" + s, cent, Timestamp.from(at), Timestamp.from(at), merchant, project);
    }
}
