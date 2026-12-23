package com.complex.platform.analytics;

// 文件版本：V0.03

import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.ProjectDayWindows;
import com.complex.platform.contract.SpaceRentalDerivationSql;
import com.complex.platform.evidence.AuditDisplayNames;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DB 段 439-R2（裁决 M737-iter1「汇总按项目拆分登记给 M287，审到它时做。」；PGM:448「只逐个勾选了项目的人，只能分别查看被选中项目
 * 各自的数据。」；PGM:413「所有基础对象都要带“综合体项目归属”」）：经营指标快照项目段取数。每条与 JdbcAnalyticsRepository 对应的平台口径
 * 同谓词，只多取项目列、按项目分组；键＝真实项目编号，项目为空的行只进平台段（这里不出）。调用方传默认口径的营业日窗，
 * 各项目按自己的窗取（第十八批 EO 段 585-R1，{@link ProjectDayWindows}）。
 * 另含出租与到期页车位出租明细（第十八批 DB 段 J438-06，与 JdbcAnalyticsRepository.occupancyAreasByProject 车位两列同谓词）。
 */
@Component
class AnalyticsProjectSegmentQueries {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditDisplayNames displayNames;
    private final BusinessDayResolver days;

    /**
     * 第十八批 EO 段第 589 条 589-R1（BSM:1438「月租和员工车位占用计入车位出租率」；第十二批操作员裁决补充第 5 条「已登记且在职的员工车辆数」；
     * PGM:581「停岗、离职在人事流程批准并到生效时点后，立即撤销其员工业务权限」）：计入车位出租的员工车辆，卡片与明细共用。停岗、离职状态集同
     * JdbcAccessRepository.isEmploymentBusinessBlocked；没有人员档案的启用账号照旧计。
     */
    static final String ACTIVE_STAFF_VEHICLE = """
            v.status = 'active' AND u.status = 'active' AND NOT EXISTS (
                SELECT 1 FROM staff_profiles p WHERE p.user_id = v.user_id AND p.employment_status IN ('suspended', 'departed'))""";

    AnalyticsProjectSegmentQueries(NamedParameterJdbcTemplate jdbc, AuditDisplayNames displayNames, BusinessDayResolver days) {
        this.jdbc = jdbc;
        this.displayNames = displayNames;
        this.days = days;
    }

    /** 售票收入（同 sumTicketRevenueCents），项目取订单所属项目（V463）。 */
    Map<String, BigDecimal> ticketRevenue(Instant start, Instant end) {
        return byProject("""
                SELECT project_id, COALESCE(SUM(amount_cent), 0)
                  FROM ticket_orders
                 WHERE pay_status = 'paid' AND __IN_DAY__
                 GROUP BY project_id
                """.replace("__IN_DAY__", ProjectDayWindows.within("created_at", "project_id")), window(start, end));
    }

    /** 售票退款（同 sumTicketRefundCents），项目取所退订单的项目。 */
    Map<String, BigDecimal> ticketRefund(Instant start, Instant end) {
        return byProject("""
                SELECT o.project_id, COALESCE(SUM(r.refund_amount_cent), 0)
                  FROM ticket_refunds r
                  JOIN ticket_orders o ON o.id = r.target_id
                 WHERE r.status = 'success' AND __IN_DAY__
                 GROUP BY o.project_id
                """.replace("__IN_DAY__", ProjectDayWindows.within("r.succeeded_at", "o.project_id")), window(start, end));
    }

    /** 票务核销数、拒绝数（同 countTicketVerification…ByMerchant），项目取权益所属订单的项目。 */
    Map<String, BigDecimal> ticketVerifications(String status, Instant start, Instant end) {
        return byProject("""
                SELECT o.project_id, COUNT(*)
                  FROM ticket_verifications v
                  JOIN issued_entitlements ie ON ie.id = v.entitlement_id
                  JOIN ticket_orders o ON o.id = ie.order_id
                 WHERE v.status = :status AND __IN_DAY__
                 GROUP BY o.project_id
                """.replace("__IN_DAY__", ProjectDayWindows.within("v.created_at", "o.project_id")), window(start, end).addValue("status", status));
    }

    /** 权益发放数（同 countTicketIssuedByMerchant），发放时不落商户的权益也计入。 */
    Map<String, BigDecimal> ticketIssued(Instant start, Instant end) {
        return byProject("""
                SELECT o.project_id, COUNT(*)
                  FROM issued_entitlements ie
                  JOIN ticket_orders o ON o.id = ie.order_id
                 WHERE __IN_DAY__
                 GROUP BY o.project_id
                """.replace("__IN_DAY__", ProjectDayWindows.within("ie.created_at", "o.project_id")), window(start, end));
    }

    /** 库存余额（同 sumInventoryBalanceByMerchant；余额行的商户可为空）。 */
    Map<String, BigDecimal> inventoryBalance() {
        return byProject("""
                SELECT project_id, COALESCE(SUM(quantity), 0)
                  FROM inventory_stock_balances
                 GROUP BY project_id
                """, new MapSqlParameterSource());
    }

    /** 缺货预警（同 countLowStockByMerchantProject：余额按（商品, 项目）汇总后比该商品的安全库存阈值）。 */
    Map<String, BigDecimal> lowStock() {
        return byProject("""
                SELECT b.project_id, COUNT(*)
                  FROM inventory_items i
                  JOIN (
                        SELECT item_id, project_id, COALESCE(SUM(available_quantity), 0) AS available
                          FROM inventory_stock_balances
                         GROUP BY item_id, project_id
                       ) b ON b.item_id = i.id
                 WHERE i.min_quantity > 0
                   AND b.available < i.min_quantity
                 GROUP BY b.project_id
                """, new MapSqlParameterSource());
    }

    /** 补录数量（同 countManualBackfillByMerchant；考勤补证一类商户为空，按项目计）。 */
    Map<String, BigDecimal> manualBackfill(Instant start, Instant end) {
        return byProject("SELECT b.project_id, COUNT(*)\n  FROM " + JdbcAnalyticsRepository.MANUAL_BACKFILL_SOURCE + " GROUP BY b.project_id",
                window(start, end));
    }

    /** 本月实收（同 arCollectedCentsBetween），项目取所收应收的项目。 */
    Map<String, BigDecimal> arCollected(Instant start, Instant end) {
        return byProject("""
                SELECT i.project_id, COALESCE(SUM(p.amount_cent), 0)
                  FROM ar_ap_payments p
                  JOIN ar_ap_items i ON i.id = p.ar_ap_item_id
                 WHERE i.direction = 'receivable'
                   AND __IN_DAY__
                 GROUP BY i.project_id
                """.replace("__IN_DAY__", ProjectDayWindows.within("p.payment_time", "i.project_id")), window(start, end));
    }

    /** 本月应收（同 arReceivableDueCentsBetween）。 */
    Map<String, BigDecimal> arReceivableDue(LocalDate from, LocalDate toExclusive) {
        return byProject("""
                SELECT project_id, COALESCE(SUM(amount_cent), 0)
                  FROM ar_ap_items
                 WHERE direction = 'receivable' AND source_type IS DISTINCT FROM 'service_order'
                   AND due_date >= :from AND due_date < :to
                 GROUP BY project_id
                """, new MapSqlParameterSource().addValue("from", from).addValue("to", toExclusive));
    }

    /** 到期预警（同 countExpiringContracts）。 */
    Map<String, BigDecimal> expiringContracts(LocalDate asOf, int windowDays) {
        return byProject("""
                SELECT project_id, COUNT(*)
                  FROM contracts
                 WHERE lifecycle_status = 'effective'
                   AND expiry_date >= :as_of AND expiry_date <= :until
                 GROUP BY project_id
                """, new MapSqlParameterSource().addValue("as_of", asOf).addValue("until", asOf.plusDays(windowDays)));
    }

    /** 设施工单时效五项（同 workOrderSla），按工单所属项目。 */
    Map<String, AnalyticsRecords.WorkOrderSla> workOrderSla(Instant start, Instant end, Instant asOf) {
        Map<String, AnalyticsRecords.WorkOrderSla> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT project_id,
                  percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (responded_at - created_at)) / 3600.0)
                      FILTER (WHERE __RESPONDED__) AS response_p50,
                  percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (completed_at - assigned_at)) / 3600.0)
                      FILTER (WHERE __COMPLETED__ AND assigned_at IS NOT NULL) AS handle_p50,
                  COUNT(*) FILTER (WHERE __DUE__) AS due_count,
                  COUNT(*) FILTER (WHERE __DUE__
                      AND (completed_at > handle_due_at OR (completed_at IS NULL AND handle_due_at < :as_of))) AS overdue_count,
                  COUNT(*) FILTER (WHERE created_at <= :as_of AND completed_at IS NULL AND status <> 'closed') AS backlog
                  FROM facility_work_orders
                 WHERE project_id IS NOT NULL
                 GROUP BY project_id
                """.replace("__RESPONDED__", ProjectDayWindows.within("responded_at", "project_id"))
                .replace("__COMPLETED__", ProjectDayWindows.within("completed_at", "project_id"))
                .replace("__DUE__", ProjectDayWindows.within("handle_due_at", "project_id")), window(start, end).addValue("as_of", timestampWithTimeZone(asOf)), (RowCallbackHandler) rs ->
                out.put(rs.getString("project_id"), new AnalyticsRecords.WorkOrderSla(rs.getBigDecimal("response_p50"),
                        rs.getBigDecimal("handle_p50"), rs.getLong("due_count"), rs.getLong("overdue_count"), rs.getLong("backlog"))));
        return out;
    }

    /** 能耗（同 energyConsumptionByType），按表计所属项目、表计类型分列。 */
    Map<String, Map<String, BigDecimal>> energyByType(Instant start, Instant end) {
        Map<String, Map<String, BigDecimal>> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT m.project_id, m.meter_type, SUM(r.effective_consumption) AS total
                  FROM energy_effective_meter_readings r
                  JOIN energy_meters m ON m.id = r.meter_id
                 WHERE r.status = 'reviewed' AND __IN_DAY__ AND m.project_id IS NOT NULL
                 GROUP BY m.project_id, m.meter_type
                 ORDER BY m.project_id, m.meter_type
                """.replace("__IN_DAY__", ProjectDayWindows.within("r.read_at", "m.project_id")), window(start, end), (RowCallbackHandler) rs -> out
                .computeIfAbsent(rs.getString("project_id"), ignored -> new LinkedHashMap<>())
                .put(rs.getString("meter_type"), rs.getBigDecimal("total")));
        return out;
    }

    /** 异常读数（同 countAbnormalReadings）：有读数落窗的项目各出一行（无异常为 0）。 */
    Map<String, BigDecimal> abnormalReadings(Instant start, Instant end) {
        return byProject("""
                SELECT m.project_id, COUNT(*) FILTER (WHERE r.abnormal_reason IS NOT NULL OR r.prev_reading_value IS NULL)
                  FROM energy_meter_readings r
                  JOIN energy_meters m ON m.id = r.meter_id
                 WHERE __IN_DAY__
                 GROUP BY m.project_id
                """.replace("__IN_DAY__", ProjectDayWindows.within("r.read_at", "m.project_id")), window(start, end));
    }

    /** 招商漏斗（同 leasingFunnel），按线索所属项目。 */
    Map<String, AnalyticsRecords.LeasingFunnel> leasingFunnel(Instant start, Instant end) {
        Map<String, AnalyticsRecords.LeasingFunnel> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT project_id, COUNT(*) AS lead_count,
                       COUNT(*) FILTER (WHERE status IN ('converted_to_intent', 'negotiating', 'signed')) AS intent_count,
                       COUNT(*) FILTER (WHERE status = 'signed') AS signed_count
                  FROM leasing_leads
                 WHERE __IN_DAY__ AND project_id IS NOT NULL
                 GROUP BY project_id
                """.replace("__IN_DAY__", ProjectDayWindows.within("created_at", "project_id")),
                        window(start, end), (RowCallbackHandler) rs -> out.put(rs.getString("project_id"),
                new AnalyticsRecords.LeasingFunnel(rs.getLong("lead_count"), rs.getLong("intent_count"), rs.getLong("signed_count"))));
        return out;
    }

    /** 在用项目（projects 状态为启用）。 */
    java.util.List<String> activeProjects() {
        return jdbc.queryForList("SELECT id FROM projects WHERE status = 'active' ORDER BY id", new MapSqlParameterSource(), String.class);
    }

    /** 第十八批 EO 段 486-R1：全部综合体，启用的在前、按名称排。 */
    List<AnalyticsRecords.ProjectOption> projects() {
        return jdbc.query("SELECT id, name FROM projects ORDER BY CASE WHEN status = 'active' THEN 0 ELSE 1 END, name, id",
                new MapSqlParameterSource(), (rs, n) -> new AnalyticsRecords.ProjectOption(rs.getString(1), rs.getString(2)));
    }

    /** 该综合体不晚于 latest 的最近一天日快照；一天都没有时就是 latest。 */
    LocalDate latestSnapshotDate(String projectId, LocalDate latest) {
        LocalDate found = jdbc.queryForObject("""
                SELECT MAX(business_date) FROM analytics_business_metric_snapshots
                 WHERE period_type = 'daily' AND segment_type = 'project' AND segment_id = :project_id AND business_date <= :latest
                """, new MapSqlParameterSource("project_id", projectId).addValue("latest", latest), LocalDate.class);
        return found == null ? latest : found;
    }

    /** 补录数量按状态分列（同 manualBackfillStatusCounts），只取一个综合体。 */
    Map<String, Long> manualBackfillStatusCounts(Instant start, Instant end, String projectId) {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.query("SELECT b.status, COUNT(*)\n  FROM " + JdbcAnalyticsRepository.MANUAL_BACKFILL_SOURCE
                        + "   AND b.project_id = :project_id\n GROUP BY b.status ORDER BY b.status",
                window(start, end).addValue("project_id", projectId), (RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getLong(2)));
        return out;
    }

    /** 票务核销成功数按所在地钟点（同 hourlyTrafficCounts 的票务部分），只取一个综合体。 */
    Map<Integer, Long> hourlyTicketVerifications(Instant start, Instant end, String projectId) {
        Map<Integer, Long> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT date_part('hour', v.created_at AT TIME ZONE :zone)::int, COUNT(*)
                  FROM ticket_verifications v
                  JOIN issued_entitlements ie ON ie.id = v.entitlement_id
                  JOIN ticket_orders o ON o.id = ie.order_id
                 WHERE v.status = 'success' AND o.project_id = :project_id AND __IN_DAY__
                 GROUP BY 1
                """.replace("__IN_DAY__", ProjectDayWindows.within("v.created_at", "o.project_id")),
                window(start, end).addValue("project_id", projectId).addValue("zone", LocalZone.ID.getId()),
                (RowCallbackHandler) rs -> out.put(rs.getInt(1), rs.getLong(2)));
        return out;
    }

    /** 项目编号→名称（全部状态）。 */
    Map<String, String> projectNames() {
        return names("SELECT id, name FROM projects");
    }

    /** 主体编号→名称（全部状态）。 */
    Map<String, String> businessEntityNames() {
        return names("SELECT id, entity_name FROM business_entities");
    }

    private Map<String, String> names(String sql) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query(sql, new MapSqlParameterSource(), (RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getString(2)));
        return out;
    }

    /**
     * 车位出租明细（J438-06）：未标不可租的车位逐个列出，已租的带所绑合同；另列已登记且员工在职的员工车辆。
     * projectIds 同 JdbcAnalyticsRepository.listVacantSpaces：null＝不过滤（只有平台管理员），否则只出项目落在集合内的行，空集合一行不出。
     * ponytail: 一次取全部车位；车位上万时改为进入聚焦再取。
     */
    AnalyticsRecords.ParkingRentalDetail parkingRental(LocalDate asOf, Collection<String> projectIds) {
        if (projectIds != null && projectIds.isEmpty()) {
            return new AnalyticsRecords.ParkingRentalDetail(List.of(), List.of());
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("as_of", asOf)
                .addValue("all_projects", projectIds == null)
                .addValue("project_ids", projectIds == null ? List.of("") : projectIds);
        List<AnalyticsRecords.ParkingSpaceRow> spaces = jdbc.query("""
                SELECT s.id, s.space_name, s.floor_no,
                       CASE WHEN COALESCE(__IS_LET__, false) THEN l.contract_id END AS contract_id
                  FROM spaces s
                  LEFT JOIN LATERAL (__LATEST__) l ON true
                 WHERE s.space_type = 'parking' AND s.status <> 'unavailable'
                   AND (:all_projects OR s.project_id IN (:project_ids))
                 ORDER BY s.floor_no NULLS LAST, s.space_name, s.id
                """.replace("__LATEST__", SpaceRentalDerivationSql.LATEST_CONTRACT_LATERAL)
                .replace("__IS_LET__", SpaceRentalDerivationSql.IS_LET), params, (rs, n) -> new AnalyticsRecords.ParkingSpaceRow(
                rs.getString("id"), rs.getString("space_name"), rs.getString("floor_no"), rs.getString("contract_id")));
        List<AnalyticsRecords.StaffVehicleRow> vehicles = jdbc.query("""
                SELECT v.id, v.plate_no, v.user_id
                  FROM parking_staff_vehicles v
                  JOIN access_users u ON u.id = v.user_id
                 WHERE __ACTIVE_STAFF_VEHICLE__
                   AND (:all_projects OR v.project_id IN (:project_ids))
                 ORDER BY v.plate_no, v.id
                """.replace("__ACTIVE_STAFF_VEHICLE__", ACTIVE_STAFF_VEHICLE), params, (rs, n) -> new AnalyticsRecords.StaffVehicleRow(
                rs.getString("id"), rs.getString("plate_no"), rs.getString("user_id"), null));
        // 员工档案姓名经 PiiCipher 加密落库：经 AuditDisplayNames.staffNames 按账号取最新一份解密，没有档案或解出为空的留空
        Map<String, String> names = displayNames.staffNames(vehicles.stream().map(AnalyticsRecords.StaffVehicleRow::userId).distinct().toList());
        return new AnalyticsRecords.ParkingRentalDetail(spaces, vehicles.stream().map(v -> new AnalyticsRecords.StaffVehicleRow(
                v.vehicleId(), v.plateNo(), v.userId(), names.get(v.userId()))).toList());
    }

    private Map<String, BigDecimal> byProject(String sql, MapSqlParameterSource params) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        jdbc.query(sql, params, (RowCallbackHandler) rs -> {
            if (rs.getString(1) != null) {
                out.put(rs.getString(1), rs.getBigDecimal(2));
            }
        });
        return out;
    }

    private MapSqlParameterSource window(Instant start, Instant end) {
        return ProjectDayWindows.bind(new MapSqlParameterSource(), start, end, days);
    }
}
