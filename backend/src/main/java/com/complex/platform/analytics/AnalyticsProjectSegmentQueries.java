package com.complex.platform.analytics;

// 文件版本：V0.01

import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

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
 * 同谓词，只多取项目列、按项目分组；键＝真实项目编号，项目为空的行只进平台段（这里不出）。营业日窗由调用方按平台口径传入。
 * 另含出租与到期页车位出租明细（第十八批 DB 段 J438-06，与 JdbcAnalyticsRepository.occupancyAreasByProject 车位两列同谓词）。
 */
@Component
class AnalyticsProjectSegmentQueries {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditDisplayNames displayNames;

    AnalyticsProjectSegmentQueries(NamedParameterJdbcTemplate jdbc, AuditDisplayNames displayNames) {
        this.jdbc = jdbc;
        this.displayNames = displayNames;
    }

    /** 售票收入（同 sumTicketRevenueCents），项目取订单所属项目（V463）。 */
    Map<String, BigDecimal> ticketRevenue(Instant start, Instant end) {
        return byProject("""
                SELECT project_id, COALESCE(SUM(amount_cent), 0)
                  FROM ticket_orders
                 WHERE pay_status = 'paid' AND created_at >= :start AND created_at < :end
                 GROUP BY project_id
                """, window(start, end));
    }

    /** 售票退款（同 sumTicketRefundCents），项目取所退订单的项目。 */
    Map<String, BigDecimal> ticketRefund(Instant start, Instant end) {
        return byProject("""
                SELECT o.project_id, COALESCE(SUM(r.refund_amount_cent), 0)
                  FROM ticket_refunds r
                  JOIN ticket_orders o ON o.id = r.target_id
                 WHERE r.status = 'success' AND r.succeeded_at >= :start AND r.succeeded_at < :end
                 GROUP BY o.project_id
                """, window(start, end));
    }

    /** 票务核销数、拒绝数（同 countTicketVerification…ByMerchant），项目取权益所属订单的项目。 */
    Map<String, BigDecimal> ticketVerifications(String status, Instant start, Instant end) {
        return byProject("""
                SELECT o.project_id, COUNT(*)
                  FROM ticket_verifications v
                  JOIN issued_entitlements ie ON ie.id = v.entitlement_id
                  JOIN ticket_orders o ON o.id = ie.order_id
                 WHERE v.status = :status AND v.created_at >= :start AND v.created_at < :end
                 GROUP BY o.project_id
                """, window(start, end).addValue("status", status));
    }

    /** 权益发放数（同 countTicketIssuedByMerchant），发放时不落商户的权益也计入。 */
    Map<String, BigDecimal> ticketIssued(Instant start, Instant end) {
        return byProject("""
                SELECT o.project_id, COUNT(*)
                  FROM issued_entitlements ie
                  JOIN ticket_orders o ON o.id = ie.order_id
                 WHERE ie.created_at >= :start AND ie.created_at < :end
                 GROUP BY o.project_id
                """, window(start, end));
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
                   AND p.payment_time >= :start AND p.payment_time < :end
                 GROUP BY i.project_id
                """, window(start, end));
    }

    /** 本月应收（同 arReceivableDueCentsBetween）。 */
    Map<String, BigDecimal> arReceivableDue(LocalDate from, LocalDate toExclusive) {
        return byProject("""
                SELECT project_id, COALESCE(SUM(amount_cent), 0)
                  FROM ar_ap_items
                 WHERE direction = 'receivable'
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
                      FILTER (WHERE responded_at >= :start AND responded_at < :end) AS response_p50,
                  percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (completed_at - assigned_at)) / 3600.0)
                      FILTER (WHERE completed_at >= :start AND completed_at < :end AND assigned_at IS NOT NULL) AS handle_p50,
                  COUNT(*) FILTER (WHERE handle_due_at >= :start AND handle_due_at < :end) AS due_count,
                  COUNT(*) FILTER (WHERE handle_due_at >= :start AND handle_due_at < :end
                      AND (completed_at > handle_due_at OR (completed_at IS NULL AND handle_due_at < :as_of))) AS overdue_count,
                  COUNT(*) FILTER (WHERE created_at <= :as_of AND completed_at IS NULL AND status <> 'closed') AS backlog
                  FROM facility_work_orders
                 WHERE project_id IS NOT NULL
                 GROUP BY project_id
                """, window(start, end).addValue("as_of", timestampWithTimeZone(asOf)), (RowCallbackHandler) rs ->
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
                 WHERE r.status = 'reviewed' AND r.read_at >= :start AND r.read_at < :end AND m.project_id IS NOT NULL
                 GROUP BY m.project_id, m.meter_type
                 ORDER BY m.project_id, m.meter_type
                """, window(start, end), (RowCallbackHandler) rs -> out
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
                 WHERE r.read_at >= :start AND r.read_at < :end
                 GROUP BY m.project_id
                """, window(start, end));
    }

    /** 招商漏斗（同 leasingFunnel），按线索所属项目。 */
    Map<String, AnalyticsRecords.LeasingFunnel> leasingFunnel(Instant start, Instant end) {
        Map<String, AnalyticsRecords.LeasingFunnel> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT project_id, COUNT(*) AS lead_count,
                       COUNT(*) FILTER (WHERE status IN ('converted_to_intent', 'negotiating', 'signed')) AS intent_count,
                       COUNT(*) FILTER (WHERE status = 'signed') AS signed_count
                  FROM leasing_leads
                 WHERE created_at >= :start AND created_at < :end AND project_id IS NOT NULL
                 GROUP BY project_id
                """, window(start, end), (RowCallbackHandler) rs -> out.put(rs.getString("project_id"),
                new AnalyticsRecords.LeasingFunnel(rs.getLong("lead_count"), rs.getLong("intent_count"), rs.getLong("signed_count"))));
        return out;
    }

    /** 在用项目（projects 状态为启用）。 */
    java.util.List<String> activeProjects() {
        return jdbc.queryForList("SELECT id FROM projects WHERE status = 'active' ORDER BY id", new MapSqlParameterSource(), String.class);
    }

    /** 项目编号→名称（全部状态）。 */
    Map<String, String> projectNames() {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT id, name FROM projects", new MapSqlParameterSource(), (RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getString(2)));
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
                 WHERE v.status = 'active' AND u.status = 'active'
                   AND (:all_projects OR v.project_id IN (:project_ids))
                 ORDER BY v.plate_no, v.id
                """, params, (rs, n) -> new AnalyticsRecords.StaffVehicleRow(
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

    private static MapSqlParameterSource window(Instant start, Instant end) {
        return new MapSqlParameterSource()
                .addValue("start", timestampWithTimeZone(start))
                .addValue("end", timestampWithTimeZone(end));
    }
}
