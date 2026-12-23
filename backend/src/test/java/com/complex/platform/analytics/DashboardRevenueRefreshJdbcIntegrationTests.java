package com.complex.platform.analytics;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.analytics.AnalyticsRecords.MetricSnapshotKey;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.RevenueRefreshMarks;
import com.complex.platform.contract.ContractRepository;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * ROOT-04-R4 收入类快照的历史营业日重算（BSM 第 1831 行「月度对比：本月对上月、对去年同月……」、第 1833 行「异常提醒：
 * 经营指标环比突变自动报出来……」、第 1839 行「卡片明细对账：……卡片上的数字就是它下面明细的合计……」；ENUM 第 187 行
 * 「全系统的钱账统一按「营业日」归集……」；实施台账 ROOT-04「仍需在本项补齐跨期月结、退费后的原经营日及月度BI快照刷新。
 * 当前计划任务只刷当日，不能用全量历史refreshSnapshots破坏存量类快照」）。
 *
 * <p>真库、随测试事务回滚；日期取很靠后的营业日，库里没有同窗的业务行。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class DashboardRevenueRefreshJdbcIntegrationTests {

    @Autowired private AnalyticsRepository repository;
    @Autowired private BusinessDayResolver businessDayResolver;
    @Autowired private RevenueRefreshMarks marks;
    @Autowired private ContractRepository contracts;
    @Autowired private JdbcTemplate jdbc;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    @Test
    void markedPastDateRefreshesRevenueAndMonthlyWithoutTouchingStockSnapshots() {
        LocalDate today = LocalDate.of(2097, 8, 5);
        LocalDate d = LocalDate.of(2097, 7, 20);
        String merchant = "mch_rr_" + suffix;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at) "
                + "VALUES (?, ?, 'catering', 'active', now(), now())", merchant, merchant);
        // D 的收入在 D 之后才落定：第三方回流（商户营业日 D）与合同租金应收（到期日 D，并入净收入）。
        reflow("late", "catering", merchant, 10_000, d.atTime(11, 0).atZone(LocalZone.ID).toInstant());
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, amount_cent, unpaid_amount_cent,
                        status, due_date, merchant_id, created_at, updated_at)
                VALUES (?, ?, 'receivable', ?, 'contract_rent', 30000, 30000, 'pending_collection', ?, ?, now(), now())
                """, "arap_rr_" + suffix, "ARAP-RR-" + suffix, merchant, d, merchant);
        // 存量类哨兵：库存余额、欠费、出租率、积压不随历史日重算改写；月度期末值同样不动。
        Instant earlier = Instant.parse("2097-07-21T00:00:00Z");
        for (String[] stock : List.of(new String[] {"supply.balance", "inventory"}, new String[] {"ar.balance", "finance"},
                new String[] {"occupancy.rate", "leasing"}, new String[] {"wo.backlog", "facility"})) {
            repository.upsertMetricSnapshot(new MetricSnapshotKey(stock[0], stock[1], "daily", d, "platform", null),
                    BigDecimal.valueOf(999), "etl_aggregate", earlier);
        }
        repository.upsertMetricSnapshot(new MetricSnapshotKey("occupancy.rate", "leasing", "monthly", d.withDayOfMonth(1), "platform", null),
                new BigDecimal("0.5"), "etl_aggregate", earlier);
        jdbc.update("INSERT INTO analytics_revenue_refresh_dates (business_date, requested_at) VALUES (?, now())", d);

        job(today.atTime(12, 0)).scheduledRefresh();

        assertThat(snapshot("revenue.thirdparty", "daily", d)).isEqualByComparingTo("10000");
        assertThat(snapshot("revenue.contract_rent", "daily", d)).isEqualByComparingTo("30000");
        assertThat(snapshot("revenue.net", "daily", d)).isEqualByComparingTo("30000");
        // 月度行按日行重卷（流量类月累计）。
        for (String key : List.of("revenue.net", "revenue.thirdparty")) {
            assertThat(snapshot(key, "monthly", d.withDayOfMonth(1))).isEqualByComparingTo(jdbc.queryForObject("""
                    SELECT SUM(actual_value) FROM analytics_business_metric_snapshots
                     WHERE metric_key = ? AND period_type = 'daily' AND segment_type = 'platform'
                       AND business_date >= ? AND business_date <= ?
                    """, BigDecimal.class, key, d.withDayOfMonth(1), d.withDayOfMonth(d.lengthOfMonth())));
        }
        for (String stock : List.of("supply.balance", "ar.balance", "occupancy.rate", "wo.backlog")) {
            assertThat(snapshot(stock, "daily", d)).as(stock).isEqualByComparingTo("999");
        }
        assertThat(snapshot("occupancy.rate", "monthly", d.withDayOfMonth(1))).isEqualByComparingTo("0.5");
        // 商户汇总是「每商户一行最新态」，只随当日刷新，不被历史日改写。
        assertThat(jdbc.queryForObject("SELECT business_date FROM analytics_merchant_summaries WHERE merchant_id = ?",
                LocalDate.class, merchant)).isEqualTo(today);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM analytics_revenue_refresh_dates WHERE business_date = ?",
                Integer.class, d)).isZero();
    }

    @Test
    void scheduledRefreshKeepsYesterdayTailInBarAndMerchantWindows() {
        LocalDate d = LocalDate.of(2097, 9, 10);
        LocalDate next = d.plusDays(1);
        String bar = "mch_rrbar_" + suffix;
        String catering = "mch_rrcat_" + suffix;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at) "
                + "VALUES (?, ?, 'catering', 'active', now(), now())", catering, catering);
        // 次日 04:30 结清的酒吧账单属酒吧营业日 D（06:00 起算）；次日 09:00 入账的餐饮回流属商户营业日 D（10:00 起算）。
        settledBarBill(bar, 50_000, next.atTime(4, 30).atZone(LocalZone.ID).toInstant());
        reflow("tail", "catering", catering, 6_000, next.atTime(9, 0).atZone(LocalZone.ID).toInstant());

        job(next.atTime(9, 30)).scheduledRefresh();

        assertThat(snapshot("revenue.bar", "daily", d)).isEqualByComparingTo("50000");
        assertThat(snapshot("revenue.thirdparty", "daily", d)).isEqualByComparingTo("6000");

        // 各域昨日窗都已收尾后不再重算昨日。
        repository.upsertMetricSnapshot(new MetricSnapshotKey("revenue.bar", "bar", "daily", d, "platform", null),
                BigDecimal.valueOf(777), "etl_aggregate", Instant.parse("2097-09-11T03:00:00Z"));
        job(next.atTime(11, 0)).scheduledRefresh();
        assertThat(snapshot("revenue.bar", "daily", d)).isEqualByComparingTo("777");
    }

    /**
     * 第 817 条：固定租金、物业费、车位月租计入自己的账期月，不随次月付账日推迟；抽成租金没有计划，照旧按到期日。
     * 合同 9 月 10 日才生效，9 月 1 日的快照早已写过，按登记重算补上。
     */
    @Test
    void contractFeesCountInTheirOwnPeriodAndNotAgainOnTheDueDate() {
        LocalDate september = LocalDate.of(1997, 9, 1);
        LocalDate october = LocalDate.of(1997, 10, 1);
        LocalDate due = LocalDate.of(1997, 10, 15);
        String project = "prj_cf_" + suffix;
        String merchant = "mch_cf_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','租金归月综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'租金归月商户','retail',?,'active',now(),now())",
                merchant, project);
        jdbc.update("""
                INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,project_id,effective_date,expiry_date,lifecycle_status,created_at,updated_at)
                VALUES(?,?,'subj_cf','subj_cf',?,DATE '1997-09-10',DATE '1998-09-09','effective',now(),now())""", "ct_cf_" + suffix, merchant, project);
        contractFee(merchant, project, "1997-09", "rent", 5_000_000, true);
        contractFee(merchant, project, "1997-09", "property_fee", 20_000, true);
        contractFee(merchant, project, "1997-09", "parking_monthly", 30_000, true);

        marks.mark(List.of(september)); // 排计划时登记，见 ContractExitVoidsLaterFeesProdHttpTests
        job(LocalDate.of(1997, 9, 10).atTime(12, 0)).scheduledRefresh();

        assertThat(segmentSnapshot("revenue.contract_rent", "daily", september, project)).isEqualByComparingTo("5050000");
        assertThat(segmentSnapshot("revenue.contract_rent", "monthly", september, project)).isEqualByComparingTo("5050000");
        assertThat(segmentSnapshot("revenue.net", "monthly", september, project)).isEqualByComparingTo("5050000");
        assertThat(segmentSnapshot("parking.revenue", "monthly", september, project)).isEqualByComparingTo("30000");

        contractFee(merchant, project, "1997-08", "rent", 7_000, false);
        for (String fee : List.of("1997-08rent", "1997-09rent", "1997-09property_fee", "1997-09parking_monthly")) {
            postFee(merchant, project, fee, due);
        }
        job(due.atTime(12, 0)).scheduledRefresh();

        assertThat(segmentSnapshot("revenue.contract_rent", "daily", due, project)).isEqualByComparingTo("7000");
        assertThat(segmentSnapshot("revenue.contract_rent", "monthly", october, project)).isEqualByComparingTo("7000");
        assertThat(repository.sumContractRentReceivableByMerchant(september, "finance").get(merchant)).isEqualByComparingTo("5050000");

        // 退租拖过月才办结作废账期：登记旧账期首日重算，已写过的商户快照归零，付账日那几行冲正也不单独留成负数。
        assertThat(contracts.voidUnpaidRentBills(List.of("ct_cf_" + suffix), "1997-09", List.of("rent", "property_fee", "parking_monthly"), "退租办结"))
                .hasSize(3);
        job(due.atTime(13, 0)).scheduledRefresh();
        assertThat(segmentSnapshot("revenue.contract_rent", "daily", september, merchant)).isEqualByComparingTo("0");
        assertThat(segmentSnapshot("parking.revenue", "daily", september, project)).isEqualByComparingTo("0");
        assertThat(repository.sumContractRentReceivableByMerchant(due, "finance").get(merchant)).isEqualByComparingTo("7000");
    }

    /** planned＝固定金额先排的计划；false＝抽成租金，不排计划。 */
    private void contractFee(String merchant, String project, String period, String feeType, long cent, boolean planned) {
        jdbc.update("""
                INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,fee_type,amount_cent,created_at,planned_at)
                VALUES(?,?,?,?,?,?,?,now(),CASE WHEN ? THEN now() END)""", "crb_" + period + feeType + suffix, "ct_cf_" + suffix, merchant, project,
                period, feeType, cent, planned);
    }

    private void postFee(String merchant, String project, String fee, LocalDate due) {
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,unpaid_amount_cent,
                    currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                SELECT 'arap_' || id,id,'receivable',merchant_id,'contract_' || fee_type,contract_id || '|' || period,amount_cent,0,amount_cent,
                    'CNY',?,period,'pending_collection',now(),now(),?,? FROM contract_rent_bills WHERE id=?""", due, merchant, project, "crb_" + fee + suffix);
        jdbc.update("UPDATE contract_rent_bills SET ar_ap_item_id='arap_' || id, billed_at=CASE WHEN planned_at IS NOT NULL THEN now() END WHERE id=?",
                "crb_" + fee + suffix);
    }

    private BigDecimal segmentSnapshot(String key, String period, LocalDate date, String segmentId) {
        List<BigDecimal> values = jdbc.queryForList("""
                SELECT actual_value FROM analytics_business_metric_snapshots
                 WHERE metric_key = ? AND period_type = ? AND business_date = ? AND segment_id = ?
                """, BigDecimal.class, key, period, date, segmentId);
        return values.isEmpty() ? null : values.getFirst();
    }

    /**
     * 第十八批 EO 段第 585 条 585-R2（BSM:1683「全系统的钱账统一按「营业日」归集」「按综合体分别配置」）：起点比默认窗晚的综合体，换日前的用电、停车
     * 这类非收入流量也随昨日重算；库存、欠费、出租、积压这些时点存量不倒改。
     */
    @Test
    void tailRefreshRecomputesFlowMetricsButNeverRewritesStock() {
        // 昨日取上月末日：月度累计随昨日重卷，期末值不动。
        LocalDate d = LocalDate.of(2097, 10, 31);
        LocalDate next = d.plusDays(1);
        String project = project("late", 12);
        // 默认口径的综合体次日 09:00 的读数属昨日；乙综合体 12:00 起，次日 10:30 的读数、停车离场也属昨日——默认窗 10:00 已收尾，乙还没有。
        reading("dawn", "prj_rrd_late_" + suffix, 7, next.atTime(9, 0).atZone(LocalZone.ID).toInstant());
        Instant late = next.atTime(10, 30).atZone(LocalZone.ID).toInstant();
        reading("late", project, 40, late);
        parkingExit("late", project, 60, late);
        List<String[]> stocks = List.of(new String[] {"supply.balance", "inventory"}, new String[] {"risk.pending_review", "risk"},
                new String[] {"ar.balance", "finance"}, new String[] {"occupancy.rate", "leasing"},
                new String[] {"contract.expiring_90d", "leasing"}, new String[] {"wo.backlog", "facility"}, new String[] {"mwo.backlog", "facility"});
        for (String[] stock : stocks) {
            for (String period : List.of("daily", "monthly")) {
                repository.upsertMetricSnapshot(new MetricSnapshotKey(stock[0], stock[1], period, "daily".equals(period) ? d : d.withDayOfMonth(1),
                        "platform", null), BigDecimal.valueOf(999), "etl_aggregate", Instant.parse("2097-10-31T12:00:00Z"));
            }
        }

        job(next.atTime(11, 0)).scheduledRefresh();
        assertThat(snapshot("energy.total_electricity", "daily", d)).as("平台段").isNotNull().isEqualByComparingTo("47");
        assertThat(snapshot("parking.avg_stay_minutes", "daily", d)).isNotNull().isEqualByComparingTo("60");
        assertThat(jdbc.queryForObject("SELECT actual_value FROM analytics_business_metric_snapshots WHERE metric_key = 'energy.total_electricity'"
                + " AND period_type = 'daily' AND business_date = ? AND segment_type = 'project' AND segment_id = ?", BigDecimal.class, d, project))
                .as("乙项目段").isEqualByComparingTo("40");
        assertThat(snapshot("energy.total_electricity", "monthly", d.withDayOfMonth(1))).as("上月累计").isNotNull().isEqualByComparingTo("47");
        for (String[] stock : stocks) {
            assertThat(snapshot(stock[0], "daily", d)).as(stock[0]).isEqualByComparingTo("999");
            assertThat(snapshot(stock[0], "monthly", d.withDayOfMonth(1))).as(stock[0] + " 期末").isEqualByComparingTo("999");
        }

        // 最晚的综合体也收尾后不再重算昨日。
        reading("over", project, 5, late);
        job(next.atTime(12, 30)).scheduledRefresh();
        assertThat(snapshot("energy.total_electricity", "daily", d)).isEqualByComparingTo("47");
    }

    /** 585-R2：乙综合体 06:00 起，07:00 已进入它的新营业日：当日快照按它写到新的一天，默认口径的昨日照旧重算。 */
    @Test
    void refreshReachesTheNewDayOfTheEarliestComplex() {
        LocalDate d = LocalDate.of(2097, 11, 12);
        String project = project("early", 6);
        reading("early", project, 30, d.atTime(6, 30).atZone(LocalZone.ID).toInstant());
        reading("night", "prj_rrd_early_" + suffix, 3, d.atTime(6, 45).atZone(LocalZone.ID).toInstant());

        job(d.atTime(7, 0)).scheduledRefresh();

        assertThat(snapshot("energy.total_electricity", "daily", d)).as("乙的新营业日").isNotNull().isEqualByComparingTo("30");
        assertThat(snapshot("energy.total_electricity", "daily", d.minusDays(1))).as("默认口径仍属昨日").isEqualByComparingTo("3");
    }

    /** 另有默认口径综合体时的一个自有起点综合体（两个都启用）。 */
    private String project(String tag, int cutoffHour) {
        String id = "prj_rr_" + tag + "_" + suffix;
        for (String each : List.of(id, "prj_rrd_" + tag + "_" + suffix)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','重算综合体','active',now(),now())", each);
        }
        jdbc.update("""
                INSERT INTO amusement_business_day_configs(id,project_id,version,zone_id,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES(?,?,'V0.01','Asia/Shanghai',?,0,23,5,0,23,'2097-01-03T00:00:00Z','approved','看板重算已批准版本','usr_rr','2097-01-01T00:00:00Z',
                  'usr_rr','2097-01-02T00:00:00Z')
                """, "abd_rr_" + tag + "_" + suffix, id, cutoffHour);
        return id;
    }

    private void reading(String tag, String project, int consumption, Instant at) {
        String id = "em_rr_" + tag + "_" + suffix;
        jdbc.update("INSERT INTO energy_meters (id, name, meter_type, gather_object, read_mode, project_id) "
                + "VALUES (?, '重算电表', 'electricity', 'public_area', 'manual', ?)", id, project);
        jdbc.update("INSERT INTO energy_meter_readings (id, meter_id, period, reading_value, prev_reading_value, consumption, status, read_mode, read_at) "
                + "VALUES (?, ?, '2097-10', ?, 0, ?, 'reviewed', 'manual', ?)", "er_rr_" + tag + "_" + suffix, id, consumption, consumption, Timestamp.from(at));
    }

    private void parkingExit(String tag, String project, int stayMinutes, Instant exitedAt) {
        jdbc.update("INSERT INTO parking_sessions(id,project_id,vendor_session_ref,plate_no,vehicle_kind,entered_at,exited_at,status) "
                + "VALUES(?,?,?,'粤A00002','temporary',?,?,'exited')", "ps_rr_" + tag + "_" + suffix, project, "ref_rr_" + tag,
                Timestamp.from(exitedAt.minusSeconds(60L * stayMinutes)), Timestamp.from(exitedAt));
    }

    private DashboardAggregationJob job(java.time.LocalDateTime beijing) {
        DashboardAggregationJob job = new DashboardAggregationJob(repository,
                Clock.fixed(beijing.atZone(LocalZone.ID).toInstant(), LocalZone.ID), businessDayResolver, true);
        job.setRevenueRefreshMarks(marks);
        return job;
    }

    private BigDecimal snapshot(String key, String period, LocalDate date) {
        List<BigDecimal> values = jdbc.queryForList("""
                SELECT actual_value FROM analytics_business_metric_snapshots
                 WHERE metric_key = ? AND period_type = ? AND business_date = ? AND segment_type = 'platform' AND segment_id IS NULL
                """, BigDecimal.class, key, period, date);
        return values.isEmpty() ? null : values.getFirst();
    }

    private void reflow(String tag, String businessType, String merchantId, long cent, Instant at) {
        jdbc.update("""
                INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id, status,
                        amount_cent, created_at, updated_at, merchant_id)
                VALUES (?, 'pos_rr_test', ?, 'order', ?, 'synced', ?, ?, ?, ?)
                """, "ios_rr_" + tag + "_" + suffix, businessType, "ext_rr_" + tag + "_" + suffix, cent,
                Timestamp.from(at), Timestamp.from(at), merchantId);
    }

    /** 整单足额结清、无服务费与小费的酒吧账单（综合体取自卡座所在空间）。 */
    private void settledBarBill(String merchant, long cent, Instant settledAt) {
        String project = "prj_rr_" + suffix;
        String space = "spc_rr_" + suffix;
        String table = "tbl_rr_" + suffix;
        String order = "ord_rr_" + suffix;
        String bill = "bil_rr_" + suffix;
        Timestamp at = Timestamp.from(settledAt);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','重算综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'重算酒吧','bar',?,'active',now(),now())",
                merchant, project);
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,status,created_at,updated_at) VALUES(?,?,?,'卡座区','unit','active',now(),now())",
                space, project, merchant);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,min_consumption_cent,currency,status,created_at,updated_at,space_id) "
                + "VALUES(?,?,?,'T','卡座','card_seat',4,0,0,'CNY','active',now(),now(),?)", table, merchant, merchant, space);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,currency,created_at,updated_at) "
                + "VALUES(?,?,?,?,'staff','created',?,'CNY',?,?)", order, merchant, merchant, table, cent, at, at);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,discount_amount_cent,deposit_deduct_amount_cent,payable_amount_cent,paid_amount_cent,currency,payment_status,settlement_status,tip_amount_cent,created_at,updated_at) "
                + "VALUES(?,?,?,?,?,?,?,0,0,?,?,'CNY','paid','settled',0,?,?)", bill, "B" + suffix, order, merchant, merchant, table, cent, cent, cent, at, at);
        jdbc.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,settlement_amount_cent,merchant_id,settled_at) VALUES(?,?,'aggregate_pay',?,?,?)",
                "pay_rr_" + suffix, bill, cent, merchant, at);
    }
}
