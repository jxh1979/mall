package com.complex.platform.inventory;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;
import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.MerchantDataReadScope;
import com.complex.platform.access.staff.StaffDispatchDirectory;
import com.complex.platform.access.staff.StaffDispatchDirectory.StaffDispatchOption;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EY 段第 785 条 785-R3（BSM「派驻人员的成本与报酬」专用服装、专用物料逐人分别记录；BSM「商户领用或出库时就按这个平均单价计成本」）：
 * 店内库存普通出库领给了哪名派驻人员。成本已随出库计入该店净利润，这里只登记给了谁、多少件，按出库成本计到人；不改流水、不进费用台账，
 * 故不判分红关账锁。登记错了作废重登（规矩 32）。四个动作都用库存出库权限，外部人员账号一律拒；返回里不带任何金额（PGM:660）。
 */
@Service
public class DispatchStockCostService {

    private static final String PERM = "inventory.stock.move";
    private static final String BUSINESS_TYPE = "staff_dispatch_stock_cost";
    private static final Set<String> COST_KINDS = Set.of("uniform", "supplies", "other");
    private static final int MAX_PAGE_SIZE = 200;

    /** 普通出库：本店从自己库位领出、没有目标库位的手工出库。没有商户的流水（平台管理员代出库）成本没计入任何店，不在此列。 */
    private static final String ISSUED = "m.movement_type = 'outbound' AND m.business_type = 'manual'"
            + " AND m.source_location_id IS NOT NULL AND m.target_location_id IS NULL AND m.merchant_id IS NOT NULL";

    private static final String ASSIGNMENT_SELECT = "SELECT c.id, c.movement_id, c.dispatch_record_id, d.user_id, c.cost_kind, c.quantity,"
            + " c.created_at, c.merchant_id, c.voided_at FROM staff_dispatch_stock_costs c"
            + " JOIN staff_dispatch_records d ON d.id = c.dispatch_record_id";

    public record AssignRequest(String idempotencyKey, String movementId, String dispatchRecordId, String costKind, Integer quantity) {
    }

    public record VoidRequest(String idempotencyKey, String reason) {
    }

    /** 一笔登记：这笔出库里的多少件给了谁。 */
    public record DispatchIssueAssignment(String id, String movementId, String dispatchRecordId, String staffLabel, String costKind,
            int quantity, Instant createdAt) {
    }

    /** 一笔普通出库及其未作废的登记。locationName 只有按整库记的货才有（同 StockBalanceView）。 */
    public record DispatchIssueRow(String movementId, String merchantId, String merchantName, String itemName, String unit,
            String locationId, String locationName, int quantity, int assignedQuantity, int remainingQuantity, Instant createdAt,
            List<DispatchIssueAssignment> assignments) {
    }

    private record Movement(String id, String merchantId, String projectId, int quantity, Long totalCostCent, Instant createdAt, boolean issued) {
    }

    private record Assignment(String id, String movementId, String dispatchRecordId, String userId, String costKind, int quantity,
            Instant createdAt, String merchantId, boolean voided) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorization;
    private final AuditedOperationExecutor operations;
    private final MerchantDataReadScope readScope;
    private final StaffDispatchDirectory directory;
    private final BusinessDayResolver businessDays;

    public DispatchStockCostService(NamedParameterJdbcTemplate jdbc, AuthorizationService authorization, AuditedOperationExecutor operations,
            MerchantDataReadScope readScope, StaffDispatchDirectory directory, BusinessDayResolver businessDays) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.operations = operations;
        this.readScope = readScope;
        this.directory = directory;
        this.businessDays = businessDays;
    }

    /** 本店普通出库清单。period 只作查找用，按出库时刻的北京自然月筛；登记写入的月份另按该店营业日取。 */
    public PageResponse<DispatchIssueRow> list(String period, int page, int pageSize) {
        authorization.requirePermission(PERM);
        return operations.readPageResult(
                AuditedOperation.of("inventory.dispatch_issue.listed", "inventory.dispatch_issue.list_failed", PERM, BUSINESS_TYPE),
                () -> {
                    MerchantDataReadScope.Read read = readScope.forWrite(PERM);
                    YearMonth month = trimToNull(period) == null ? null : month(period.trim());
                    int safePage = Math.max(page, 1);
                    int safeSize = Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
                    if (read.merchantIds() != null && read.merchantIds().isEmpty()) {
                        return new PageResponse<DispatchIssueRow>(List.of(), safePage, safeSize, 0L);
                    }
                    MapSqlParameterSource params = new MapSqlParameterSource()
                            .addValue("merchant_id", read.merchantId())
                            .addValue("merchant_ids", read.merchantIds())
                            .addValue("limit", safeSize)
                            .addValue("offset", (long) (safePage - 1) * safeSize);
                    String where = " WHERE " + ISSUED
                            + (read.merchantId() == null ? "" : " AND m.merchant_id = :merchant_id")
                            + (read.merchantIds() == null ? "" : " AND m.merchant_id IN (:merchant_ids)")
                            + AuditDataWindow.andInstant("m.created_at");
                    if (month != null) {
                        where += " AND m.created_at >= :from AND m.created_at < :to";
                        params.addValue("from", timestampWithTimeZone(month.atDay(1).atStartOfDay(LocalZone.ID).toInstant()))
                                .addValue("to", timestampWithTimeZone(month.plusMonths(1).atDay(1).atStartOfDay(LocalZone.ID).toInstant()));
                    }
                    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM inventory_stock_movements m" + where, params, Long.class);
                    List<DispatchIssueRow> rows = jdbc.query("""
                            SELECT m.id, m.merchant_id, mc.merchant_name, i.item_name, i.unit, m.source_location_id, w.name AS location_name,
                                   m.quantity, m.created_at
                              FROM inventory_stock_movements m
                              LEFT JOIN merchants mc ON mc.id = m.merchant_id
                              LEFT JOIN inventory_items i ON i.id = m.item_id
                              LEFT JOIN warehouses w ON w.id = m.source_location_id
                            """ + where + " ORDER BY m.created_at DESC, m.id LIMIT :limit OFFSET :offset", params,
                            (rs, n) -> new DispatchIssueRow(rs.getString("id"), rs.getString("merchant_id"), rs.getString("merchant_name"),
                                    rs.getString("item_name"), rs.getString("unit"), rs.getString("source_location_id"),
                                    rs.getString("location_name"), rs.getInt("quantity"), 0, 0, nullableInstant(rs, "created_at"), List.of()));
                    return new PageResponse<>(withAssignments(rows), safePage, safeSize, total == null ? 0L : total);
                });
    }

    /** 可登记的派驻人员：该店全部派驻登记，含已结束的。 */
    public List<StaffDispatchOption> staffOptions(String merchantId) {
        authorization.requirePermission(PERM);
        return operations.readSingle(
                AuditedOperation.of("inventory.dispatch_issue.staff_options_viewed", "inventory.dispatch_issue.staff_options_view_failed",
                        PERM, BUSINESS_TYPE),
                () -> {
                    MerchantDataReadScope.Read scope = readScope.forWrite(PERM);
                    String id = requireText(merchantId, "merchant_id");
                    readScope.requireReadable(scope, id);
                    return directory.options(id);
                },
                result -> "merchant:" + merchantId);
    }

    @Transactional
    public DispatchIssueAssignment assign(AssignRequest request) {
        authorization.requirePermission(PERM);
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        AuditedOperation operation = AuditedOperation.of("inventory.dispatch_issue.assigned", "inventory.dispatch_issue.assign_failed",
                PERM, BUSINESS_TYPE);
        // 范围闸在幂等之前：同一编号重发也按当前范围判。流水只追加，行上的商户与类型不会变，只核一次。
        String movementId = operations.recordingFailure(operation.failureEvent(), PERM, BUSINESS_TYPE, null, request.idempotencyKey(), () -> {
            MerchantDataReadScope.Read scope = readScope.forWrite(PERM);
            Movement movement = movement(requireText(request.movementId(), "movement_id"), "")
                    .orElseThrow(() -> ApiException.notFound("STOCK_MOVEMENT_NOT_FOUND", "出库记录不存在"));
            if (movement.merchantId() != null) {
                readScope.requireReadable(scope, movement.merchantId());
            }
            if (!movement.issued()) {
                throw ApiException.conflict("STOCK_MOVEMENT_NOT_ASSIGNABLE", "只有本店的普通出库才能登记给派驻人员");
            }
            return movement.id();
        });
        return operations.executeWrite("assignDispatchIssue", request.idempotencyKey(), request, DispatchIssueAssignment.class, operation,
                () -> doAssign(request, movementId), saved -> ((DispatchIssueAssignment) saved).id(), Map.of());
    }

    private DispatchIssueAssignment doAssign(AssignRequest request, String movementId) {
        Movement movement = movement(movementId, " FOR UPDATE").orElseThrow();
        String dispatchRecordId = requireText(request.dispatchRecordId(), "dispatch_record_id");
        Map<String, Object> dispatch = jdbc.queryForList("SELECT user_id, merchant_id FROM staff_dispatch_records WHERE id = :id",
                        Map.of("id", dispatchRecordId)).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("STAFF_DISPATCH_NOT_FOUND", "派驻记录不存在"));
        if (!movement.merchantId().equals(dispatch.get("merchant_id"))) {
            throw ApiException.badRequest("VALIDATION_FAILED", "该派驻人员不在这家店");
        }
        String costKind = requireText(request.costKind(), "cost_kind");
        if (!COST_KINDS.contains(costKind)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "费用种类只能是专用服装、专用物料或其他");
        }
        if (request.quantity() == null || request.quantity() < 1) {
            throw ApiException.badRequest("VALIDATION_FAILED", "数量必须大于 0");
        }
        int quantity = request.quantity();
        Map<String, Object> used = jdbc.queryForMap("SELECT COALESCE(SUM(quantity), 0) AS quantity,"
                + " CAST(COALESCE(SUM(amount_cent), 0) AS BIGINT) AS amount FROM staff_dispatch_stock_costs"
                + " WHERE movement_id = :id AND voided_at IS NULL", Map.of("id", movementId));
        long remaining = movement.quantity() - (Long) used.get("quantity");
        if (quantity > remaining) {
            throw ApiException.conflict("DISPATCH_STOCK_QUANTITY_EXCEEDED", "这笔出库还没登记的数量只剩 " + remaining);
        }
        Long amount = null;
        if (movement.totalCostCent() != null) {
            // 登满的那一笔取剩余金额，几人合计才等于流水成本；四舍五入不得超过剩余金额。
            long left = movement.totalCostCent() - (Long) used.get("amount");
            amount = quantity == remaining ? left
                    : Math.min(MoneyRounding.prorate(movement.totalCostCent(), quantity, movement.quantity()), left);
        }
        String id = "sdc_" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO staff_dispatch_stock_costs (id, movement_id, dispatch_record_id, merchant_id, cost_kind, quantity, amount_cent,
                                                        period, created_by, created_at)
                VALUES (:id, :movement_id, :dispatch_record_id, :merchant_id, :cost_kind, :quantity, :amount_cent, :period, :created_by, :created_at)
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("movement_id", movementId)
                .addValue("dispatch_record_id", dispatchRecordId)
                .addValue("merchant_id", movement.merchantId())
                .addValue("cost_kind", costKind)
                .addValue("quantity", quantity)
                .addValue("amount_cent", amount, Types.BIGINT)
                .addValue("period", YearMonth.from(businessDays.merchantBusinessDate(
                        movement.projectId(), movement.merchantId(), movement.createdAt())).toString())
                .addValue("created_by", authorization.currentActor().id())
                .addValue("created_at", timestampWithTimeZone(now)));
        String userId = (String) dispatch.get("user_id");
        return new DispatchIssueAssignment(id, movementId, dispatchRecordId, directory.labels(List.of(userId)).get(userId), costKind, quantity, now);
    }

    /** 作废一笔登记：数量放回这笔出库，可重新登记给正确的人。 */
    @Transactional
    public DispatchIssueAssignment voidAssignment(String assignmentId, VoidRequest request) {
        authorization.requirePermission(PERM);
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        AuditedOperation operation = AuditedOperation.of("inventory.dispatch_issue.voided", "inventory.dispatch_issue.void_failed",
                PERM, BUSINESS_TYPE);
        String movementId = operations.recordingFailure(operation.failureEvent(), PERM, BUSINESS_TYPE, assignmentId, request.idempotencyKey(), () -> {
            MerchantDataReadScope.Read scope = readScope.forWrite(PERM);
            Assignment row = assignment(assignmentId);
            readScope.requireReadable(scope, row.merchantId());
            return row.movementId();
        });
        return operations.executeWrite("voidDispatchIssue:" + assignmentId, request.idempotencyKey(), request, DispatchIssueAssignment.class,
                operation, () -> {
                    String reason = requireText(request.reason(), "reason");
                    if (reason.length() > 500) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "作废理由最长 500 字");
                    }
                    movement(movementId, " FOR UPDATE");
                    Assignment row = assignment(assignmentId);
                    if (row.voided()) {
                        throw ApiException.conflict("DISPATCH_STOCK_COST_ALREADY_VOIDED", "这笔登记已作废");
                    }
                    jdbc.update("UPDATE staff_dispatch_stock_costs SET voided_by = :by, voided_at = now(), void_reason = :reason WHERE id = :id",
                            Map.of("by", authorization.currentActor().id(), "reason", reason, "id", assignmentId));
                    return view(row, directory.labels(List.of(row.userId())));
                }, saved -> assignmentId, Map.of());
    }

    private List<DispatchIssueRow> withAssignments(List<DispatchIssueRow> rows) {
        if (rows.isEmpty()) {
            return rows;
        }
        List<Assignment> assignments = jdbc.query(ASSIGNMENT_SELECT
                        + " WHERE c.voided_at IS NULL AND c.movement_id IN (:ids) ORDER BY c.created_at, c.id",
                Map.of("ids", rows.stream().map(DispatchIssueRow::movementId).toList()), DispatchStockCostService::mapAssignment);
        Map<String, String> labels = directory.labels(assignments.stream().map(Assignment::userId).toList());
        Map<String, List<DispatchIssueAssignment>> byMovement = assignments.stream().map(row -> view(row, labels))
                .collect(Collectors.groupingBy(DispatchIssueAssignment::movementId));
        return rows.stream().map(row -> {
            List<DispatchIssueAssignment> mine = byMovement.getOrDefault(row.movementId(), List.of());
            int assigned = mine.stream().mapToInt(DispatchIssueAssignment::quantity).sum();
            return new DispatchIssueRow(row.movementId(), row.merchantId(), row.merchantName(), row.itemName(), row.unit(), row.locationId(),
                    row.locationName(), row.quantity(), assigned, row.quantity() - assigned, row.createdAt(), mine);
        }).toList();
    }

    private Optional<Movement> movement(String id, String lock) {
        return jdbc.query("SELECT m.id, m.merchant_id, m.project_id, m.quantity, m.total_cost_cent, m.created_at, (" + ISSUED
                        + ") AS issued FROM inventory_stock_movements m WHERE m.id = :id" + lock, Map.of("id", id),
                (rs, n) -> new Movement(rs.getString("id"), rs.getString("merchant_id"), rs.getString("project_id"), rs.getInt("quantity"),
                        rs.getObject("total_cost_cent", Long.class), nullableInstant(rs, "created_at"), rs.getBoolean("issued")))
                .stream().findFirst();
    }

    private Assignment assignment(String id) {
        return jdbc.query(ASSIGNMENT_SELECT + " WHERE c.id = :id", Map.of("id", id), DispatchStockCostService::mapAssignment).stream()
                .findFirst().orElseThrow(() -> ApiException.notFound("DISPATCH_STOCK_COST_NOT_FOUND", "领用登记不存在"));
    }

    private static Assignment mapAssignment(ResultSet rs, int rowNumber) throws SQLException {
        return new Assignment(rs.getString("id"), rs.getString("movement_id"), rs.getString("dispatch_record_id"), rs.getString("user_id"),
                rs.getString("cost_kind"), rs.getInt("quantity"), nullableInstant(rs, "created_at"), rs.getString("merchant_id"),
                nullableInstant(rs, "voided_at") != null);
    }

    private static DispatchIssueAssignment view(Assignment row, Map<String, String> labels) {
        return new DispatchIssueAssignment(row.id(), row.movementId(), row.dispatchRecordId(), labels.get(row.userId()), row.costKind(),
                row.quantity(), row.createdAt());
    }

    private static YearMonth month(String period) {
        try {
            return YearMonth.parse(period);
        } catch (DateTimeException exception) {
            throw ApiException.badRequest("VALIDATION_FAILED", "月份格式不正确，应为年-月（如 2026-07）");
        }
    }
}
