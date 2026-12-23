package com.complex.platform.analytics;

// 文件版本：V0.01

import com.complex.platform.analytics.AnalyticsRecords.MetricDetailRows;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.ProjectDayWindows;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EO 段第 584 条 584-R1（BSM:1840「总控上每一张汇总卡片都能点开看明细——卡片上的数字就是它下面明细的合计」；BSM:1830 停车场五项；第十二批
 * 操作员裁决补充第 6、7 条）：停车五项的逐笔明细。取数条件是与看板同一组常量（{@link JdbcAnalyticsRepository#parkingDayFacts}）。
 */
@Component
class ParkingMetricDetails {

    static final String REPORTED = ProjectDayWindows.within("o.reported_at", "o.project_id");
    static final String ENTERED = ProjectDayWindows.within("s.entered_at", "s.project_id");
    static final String EXITED = ProjectDayWindows.within("s.exited_at", "s.project_id");
    static final String TEMPORARY = "s.vehicle_kind = 'temporary'";
    static final String CREDITED = TEMPORARY
            + " AND EXISTS (SELECT 1 FROM parking_credits c WHERE c.session_id = s.id AND c.status = 'used')";
    /** 一辆车停留的分钟数：逐辆取整再相加，明细之和才等于合计。 */
    static final String STAY_MINUTES = "ROUND(EXTRACT(EPOCH FROM (s.exited_at - s.entered_at)) / 60)";

    /** 各综合体截至窗末最近一次回传的车位数。 */
    static final String LATEST_REPORTS = """
            (SELECT DISTINCT ON (o.project_id) o.project_id, o.reported_at, o.total_spaces FROM parking_occupancy_snapshots o
              WHERE o.reported_at < __TO__ ORDER BY o.project_id, o.reported_at DESC)""".replace("__TO__", ProjectDayWindows.to("o.project_id"));

    private static final String VEHICLE = "COALESCE(s.plate_no, '临时码 ' || s.temp_code)";

    /**
     * 停车收入逐笔（裁决补充第 7 条「临停停车费实收＋当期车位月租账单金额」）；平台收款的回报不重复计，员工车辆的折扣缴费不计。
     * 车位月租按计划的账期首日计（第 817 条）；作废的账期出 0 行，重算时才能把写过的快照改回来，明细里不列。
     */
    static final String REVENUE = """
            (SELECT p.id, p.project_id, p.amount_cent, '平台收的临停费' AS source, __VEHICLE__ AS subject, p.paid_at, CAST(NULL AS varchar) AS period,
                    CAST(NULL AS varchar) AS contract_id
               FROM parking_payments p JOIN parking_sessions s ON s.id = p.session_id
              WHERE p.status = 'paid' AND __PAID__ AND s.vehicle_kind = 'temporary'
             UNION ALL
             SELECT v.id, v.project_id, v.amount_cent, '停车系统自收的临停费', __VEHICLE__, v.paid_at, NULL, NULL
               FROM parking_vendor_payments v LEFT JOIN parking_sessions s ON s.id = v.session_id
              WHERE v.platform_payment_id IS NULL AND __VENDOR_PAID__ AND COALESCE(s.vehicle_kind, 'temporary') = 'temporary'
             UNION ALL
             SELECT f.id, f.project_id, CASE WHEN f.voided_at IS NULL THEN f.amount_cent ELSE 0 END, '车位月租', m.merchant_name, NULL, f.period, f.contract_id
               FROM contract_fee_plans f LEFT JOIN merchants m ON m.id = f.merchant_id
              WHERE f.fee_type = 'parking_monthly' AND f.project_id IS NOT NULL
                AND (f.period || '-01')::date BETWEEN :from_day AND :to_day)""".replace("__VEHICLE__", VEHICLE)
            .replace("__PAID__", ProjectDayWindows.within("p.paid_at", "p.project_id"))
            .replace("__VENDOR_PAID__", ProjectDayWindows.within("v.paid_at", "v.project_id"));

    /** 窗内有任一停车数据的综合体；当日什么都没有的不参与周转次数的分母。 */
    static final String PARTICIPATING = "SELECT o.project_id FROM parking_occupancy_snapshots o WHERE " + REPORTED
            + " UNION SELECT s.project_id FROM parking_sessions s WHERE " + ENTERED
            + " UNION SELECT s.project_id FROM parking_sessions s WHERE " + EXITED
            + " UNION SELECT r.project_id FROM " + REVENUE + " r";

    /** 一个指标的明细：起止日为实际统计的营业日；比率类另给分子、分母，分母为 0 时合计为空并写明原因。 */
    record Detail(LocalDate from, LocalDate to, BigDecimal summary, BigDecimal numerator, BigDecimal denominator, String note,
            MetricDetailRows rows) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver days;

    ParkingMetricDetails(NamedParameterJdbcTemplate jdbc, BusinessDayResolver days) {
        this.jdbc = jdbc;
        this.days = days;
    }

    /** projectId＝只看的那个综合体（定默认营业日与截止日）；projects＝允许的综合体，null 不限。 */
    Detail detail(String metricKey, boolean denominator, LocalDate from, LocalDate to, Instant now, String projectId, Collection<String> projects,
            int limit, int offset) {
        LocalDate latest = projectId == null ? days.latestBusinessDate(now) : days.businessDate(projectId, null, now);
        LocalDate wanted = to != null ? to : from != null ? from : latest;
        // 月度对比的停车收入是逐日快照之和，只到最新营业日；车位月租按账期首日取，不封顶会把以后账期的提前算进来。
        LocalDate last = wanted.isAfter(latest) ? latest : wanted;
        LocalDate first = from == null || DashboardAggregationJob.PARKING_DAILY_TURNOVER.equals(metricKey) ? last : from;
        MapSqlParameterSource params = ProjectDayWindows.bind(new MapSqlParameterSource(), days.start(days.soleProject(), null, first),
                        days.end(days.soleProject(), null, last), days)
                .addValue("from_day", first).addValue("to_day", last)
                .addValue("all_projects", projects == null).addValue("project_ids", projects == null || projects.isEmpty() ? List.of("") : projects)
                .addValue("limit", limit).addValue("offset", offset);
        String entered = " FROM parking_sessions s JOIN projects j ON j.id = s.project_id WHERE " + ENTERED;
        String exited = " FROM parking_sessions s JOIN projects j ON j.id = s.project_id WHERE " + EXITED;
        String reports = " FROM parking_occupancy_snapshots o JOIN projects j ON j.id = o.project_id WHERE " + REPORTED;
        return switch (metricKey) {
            case DashboardAggregationJob.PARKING_REVENUE -> {
                MetricDetailRows rows = page("r.id, r.source, j.name AS \"projectName\", r.subject, r.amount_cent AS \"amountCent\","
                                + " r.paid_at AS \"paidAt\", r.period, r.contract_id AS \"contractId\"",
                        " FROM " + REVENUE + " r JOIN projects j ON j.id = r.project_id WHERE r.amount_cent <> 0", "r.project_id",
                        "SUM(r.amount_cent)", "COALESCE(r.paid_at, (r.period || '-01')::timestamptz) DESC, r.id", params);
                yield new Detail(first, last, rows.summaryValue(), null, null, "停车收入统计到 " + last, rows);
            }
            case DashboardAggregationJob.PARKING_UTILIZATION_RATE -> ratio(first, last, 4, denominator, "停车系统回传的车位数",
                    page(REPORT_COLUMNS, reports, "o.project_id", "SUM(o.occupied_total)", "o.reported_at DESC, o.project_id", params),
                    page(REPORT_COLUMNS, reports, "o.project_id", "SUM(o.total_spaces)", "o.reported_at DESC, o.project_id", params));
            case DashboardAggregationJob.PARKING_DAILY_TURNOVER -> ratio(first, last, 4, denominator, "停车系统回传的车位数",
                    page(SESSION_COLUMNS, entered, "s.project_id", "COUNT(*)", "s.entered_at DESC, s.id", params),
                    page("j.name AS \"projectName\", o.reported_at AS \"reportedAt\", o.total_spaces AS \"totalSpaces\"",
                            " FROM " + LATEST_REPORTS + " o JOIN projects j ON j.id = o.project_id WHERE o.project_id IN (" + PARTICIPATING + ")",
                            "o.project_id", "SUM(o.total_spaces)", "j.name, o.project_id", params));
            case DashboardAggregationJob.PARKING_CREDIT_SHARE -> ratio(first, last, 4, denominator, "临停离场车次",
                    page(SESSION_COLUMNS, exited + " AND " + CREDITED, "s.project_id", "COUNT(*)", "s.exited_at DESC, s.id", params),
                    page(SESSION_COLUMNS, exited + " AND " + TEMPORARY, "s.project_id", "COUNT(*)", "s.exited_at DESC, s.id", params));
            default -> ratio(first, last, 2, denominator, "离场车次",
                    page(SESSION_COLUMNS, exited, "s.project_id", "SUM(" + STAY_MINUTES + ")", "s.exited_at DESC, s.id", params),
                    page(SESSION_COLUMNS, exited, "s.project_id", "COUNT(*)", "s.exited_at DESC, s.id", params));
        };
    }

    private static final String REPORT_COLUMNS = "j.name AS \"projectName\", o.reported_at AS \"reportedAt\", o.occupied_total AS \"occupiedTotal\","
            + " o.total_spaces AS \"totalSpaces\"";
    private static final String SESSION_COLUMNS = "s.id, j.name AS \"projectName\", " + VEHICLE + " AS vehicle,"
            + " CASE s.vehicle_kind WHEN 'temporary' THEN '临停' WHEN 'monthly' THEN '月租' ELSE '员工' END AS \"vehicleKind\","
            + " s.entered_at AS \"enteredAt\", s.exited_at AS \"exitedAt\", " + STAY_MINUTES + " AS \"stayMinutes\"";

    private static Detail ratio(LocalDate from, LocalDate to, int scale, boolean denominatorTab, String denominatorName, MetricDetailRows numerator,
            MetricDetailRows denominator) {
        boolean empty = denominator.summaryValue().signum() == 0;
        return new Detail(from, to, empty ? null : numerator.summaryValue().divide(denominator.summaryValue(), scale, RoundingMode.HALF_UP),
                numerator.summaryValue(), denominator.summaryValue(), empty ? "所选日期没有" + denominatorName + "，算不出这个数" : null,
                denominatorTab ? denominator : numerator);
    }

    /** 行与合计同一个取数条件。 */
    private MetricDetailRows page(String columns, String source, String project, String summary, String order, MapSqlParameterSource params) {
        String from = source + " AND (:all_projects OR " + project + " IN (:project_ids))";
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT " + columns + from + " ORDER BY " + order + " LIMIT :limit OFFSET :offset", params);
        rows.forEach(row -> row.replaceAll((key, value) -> value instanceof Timestamp at ? at.toInstant()
                : value instanceof java.sql.Date date ? date.toLocalDate() : value));
        Map<String, Object> totals = jdbc.queryForMap("SELECT COUNT(*) AS total_rows, COALESCE(" + summary + ", 0) AS summary" + from, params);
        return new MetricDetailRows(rows, ((Number) totals.get("total_rows")).longValue(), new BigDecimal(totals.get("summary").toString()));
    }
}
