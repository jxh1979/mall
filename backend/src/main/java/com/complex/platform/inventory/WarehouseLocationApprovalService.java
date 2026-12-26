package com.complex.platform.inventory;

// 文件版本：V0.03

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.gate.TerminalSwitchGuard;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 第 573 条。收货人按原业务权限申请，审批通过时只登记正式库位，数量、批次和应付均由原单据确认。 */
@Service
public class WarehouseLocationApprovalService {
    private static final String ACTION = "inventory.warehouse_location.register";
    private static final String OBJECT = "warehouse_location_request";
    private static final String POLICY = "inventory_location_registration";

    public record Request(String idempotencyKey, String warehouseId, String locationId, String sourceType,
                          String sourceId, String fromLocationId) {}
    public record WarehouseLocationRequestResult(String reviewId, String status, String warehouseId, String locationId) {}
    public record Warehouse(String id, String name) {}
    public record Location(String id, String warehouseId) {}
    public record Options(List<Warehouse> warehouses, List<Location> locations) {}
    private record Scope(String project, String merchant) {}
    private record Source(String type, String id, String from) {
        String permission() {
            return permissionFor(type);
        }
    }

    private static String permissionFor(String type) {
        return switch (type == null ? "" : type.trim()) {
            case "movement" -> "inventory.stock.move";
            case "transfer" -> InventoryTransferFlowService.MANAGE;
            case "purchase" -> "inventory.purchase_request.manage";
            default -> "not_applicable";
        };
    }

    private static String identifier(String value, String field, int limit) {
        String id = requireText(value, field);
        if (id.codePointCount(0, id.length()) > limit) {
            throw ApiException.badRequest("VALIDATION_FAILED", "编号不能超过 " + limit + " 个字符");
        }
        return id;
    }

    private static String auditId(String value) {
        return value == null || value.codePointCount(0, value.length()) > 128 ? null : value;
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final AccessRepository access;
    private final JdbcStaffRepository staff;
    private final TerminalSwitchGuard terminals;
    private final InventoryRepository inventory;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository chains;
    private final IdempotencyService idem;
    private final AuditEventService audit;

    public WarehouseLocationApprovalService(JdbcTemplate jdbc, AuthorizationService auth, AccessRepository access,
            JdbcStaffRepository staff, TerminalSwitchGuard terminals, InventoryRepository inventory,
            SupervisorReviewService reviews, SupervisorReviewRepository chains, IdempotencyService idem, AuditEventService audit) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.access = access;
        this.staff = staff;
        this.terminals = terminals;
        this.inventory = inventory;
        this.reviews = reviews;
        this.chains = chains;
        this.idem = idem;
        this.audit = audit;
    }

    private Source source(String type, String id, String from) {
        String kind = requireText(type, "source_type");
        if ("not_applicable".equals(permissionFor(kind))) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请选择实际收货业务");
        }
        Source source = new Source(kind, identifier(id, "source_id", 128),
                "movement".equals(kind) ? identifier(from, "from_location_id", 128) : null);
        // 沿用各收货入口的能力开关。跨主体签收的 manage 是权限码，原入口只挂终端总开关。
        if ("transfer".equals(kind)) {
            terminals.checkTerminalEnabled();
        } else {
            terminals.check(source.permission());
        }
        auth.requirePermission(source.permission());
        return source;
    }

    @Transactional
    public Options options(String type, String id, String from) {
        try {
            Source source = source(type, id, from);
            Options result = receiptOptions(scope(source, auth.currentActor()));
            audit.recordSuccess("inventory.warehouse_location.receipt_options", source.permission(), "warehouse_location",
                    source.id(), null, null, Map.of("source_type", source.type(), "warehouses", result.warehouses().size(),
                            "locations", result.locations().size()));
            return result;
        } catch (RuntimeException ex) {
            audit.recordFailure("inventory.warehouse_location.receipt_options_failed", permissionFor(type), "warehouse_location",
                    auditId(id), null, null, ex instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw ex;
        }
    }

    private Options receiptOptions(Scope scope) {
        List<Warehouse> warehouses = jdbc.query("""
                SELECT id,name FROM warehouses
                WHERE status='active' AND project_id=? AND merchant_id IS NOT DISTINCT FROM ?
                ORDER BY name,id
                """, (rs, n) -> new Warehouse(rs.getString(1), rs.getString(2)), scope.project(), scope.merchant());
        List<Location> locations = jdbc.query("""
                SELECT l.id,l.warehouse_id FROM warehouse_locations l JOIN warehouses w ON w.id=l.warehouse_id
                WHERE w.status='active' AND w.project_id=? AND w.merchant_id IS NOT DISTINCT FROM ?
                ORDER BY l.warehouse_id,l.id
                """, (rs, n) -> new Location(rs.getString(1), rs.getString(2)), scope.project(), scope.merchant());
        return new Options(warehouses, locations);
    }

    @Transactional
    public WarehouseLocationRequestResult request(Request request) {
        try {
            if (request == null) throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
            requireIdempotencyKey(request.idempotencyKey());
            return requestLocation(request);
        } catch (RuntimeException ex) {
            audit.recordFailure("inventory.warehouse_location.request_failed", permissionFor(request == null ? null : request.sourceType()),
                    "warehouse_location", request == null ? null : auditId(request.locationId()), null,
                    request == null ? null : auditId(request.idempotencyKey()), ex instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw ex;
        }
    }

    private WarehouseLocationRequestResult requestLocation(Request request) {
        Source source = source(request.sourceType(), request.sourceId(), request.fromLocationId());
        String warehouse = identifier(request.warehouseId(), "warehouse_id", 64);
        String location = identifier(request.locationId(), "location_id", 64);
        if (location.equals(source.from())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "调拨的出入库位置不能相同");
        }
        AccessActor actor = auth.currentActor();
        Scope scope = scope(source, actor);
        checkTarget(warehouse, location, scope);
        WarehouseLocationRequestResult result = idem.execute("inventoryLocationRequest:" + actor.id(), request.idempotencyKey(), request,
                () -> submit(source, actor, scope, warehouse, location, request.idempotencyKey()), WarehouseLocationRequestResult.class);
        if (result.reviewId() == null) return result;
        String status = jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id=?",
                String.class, result.reviewId());
        return new WarehouseLocationRequestResult(result.reviewId(), status, warehouse, location);
    }

    private WarehouseLocationRequestResult submit(Source source, AccessActor actor, Scope scope, String warehouse, String location, String key) {
        // 库位编号全平台唯一。不同提交编号同时申请同一库位也只能生成一份待审单。
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "warehouse-location:" + location);
        if (inventory.isWarehouseLocation(warehouse, location)) {
            throw ApiException.conflict("WAREHOUSE_LOCATION_TAKEN", "库位已登记，请刷新后按原单确认收货");
        }
        var pending = jdbc.queryForList("""
                SELECT r.*,d.initiated_by FROM warehouse_location_requests r
                JOIN supervisor_review_decisions d ON d.review_id=r.review_id
                WHERE r.location_id=? AND r.registered_at IS NULL AND d.review_status='pending_review'
                """, location);
        if (!pending.isEmpty()) {
            var row = pending.get(0);
            if (warehouse.equals(row.get("warehouse_id")) && actor.id().equals(row.get("initiated_by"))
                    && source.type().equals(row.get("source_type")) && source.id().equals(row.get("source_id"))
                    && Objects.equals(source.from(), row.get("from_location_id"))) {
                return new WarehouseLocationRequestResult((String) row.get("review_id"), "pending_review", warehouse, location);
            }
            throw ApiException.conflict("WAREHOUSE_LOCATION_REQUEST_PENDING", "该库位已有待审申请，请等待审批结果");
        }
        if (auth.isMasterAuthority(actor)) {
            // 规矩 3：最高权限不需任何人批准，提交即登记，不建复核单。
            register(warehouse, location);
            audit.recordSuccess("inventory.warehouse_location.registration_approved", source.permission(), "warehouse_location", location,
                    null, key, Map.of("warehouse_id", warehouse, "source_type", source.type(), "source_id", source.id(),
                            "master_self_initiated", true));
            return new WarehouseLocationRequestResult(null, "approved", warehouse, location);
        }
        var policy = jdbc.queryForList("""
                SELECT approval_level,required_level FROM supervisor_review_policies
                WHERE policy_code=? AND action_type=? AND object_type=? AND enabled AND outcome='block'
                  AND approval_level IN ('one_level_up','two_levels_up','top_authority') AND required_level>0 FOR SHARE
                """, POLICY, ACTION, OBJECT);
        if (policy.isEmpty()) {
            throw ApiException.conflict("APPROVAL_POLICY_NOT_CONFIGURED", "请先配置库位登记的上级审批层级");
        }
        if (!"top_authority".equals(policy.get(0).get("approval_level")) && chains.findDirectSuperior(actor.id()).isEmpty()) {
            throw ApiException.conflict("DIRECT_SUPERIOR_REQUIRED", "库位登记须由上级审批，请先维护有效的直属上级");
        }
        String id = "wlr_" + UUID.randomUUID();
        var review = reviews.blockForAdmission(POLICY, ACTION, OBJECT, id,
                (String) policy.get(0).get("approval_level"), (Integer) policy.get(0).get("required_level"));
        jdbc.update("""
                INSERT INTO warehouse_location_requests
                  (id,review_id,source_type,source_id,from_location_id,project_id,merchant_id,warehouse_id,location_id)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, id, review.reviewId(), source.type(), source.id(), source.from(), scope.project(), scope.merchant(), warehouse, location);
        String context = switch (source.type()) {
            case "purchase" -> "采购单 " + source.id();
            case "transfer" -> "调拨单 " + source.id();
            default -> "物料 " + source.id() + " 从 " + source.from() + " 调入";
        };
        jdbc.update("UPDATE supervisor_review_decisions SET reason=? WHERE review_id=?",
                context + "，申请在库房 " + warehouse + " 登记正式库位 " + location + "，批准后由收货人另行确认入库", review.reviewId());
        audit.recordSuccess("inventory.warehouse_location.requested", source.permission(), "warehouse_location", location,
                null, key, Map.of("warehouse_id", warehouse, "review_id", review.reviewId(),
                        "source_type", source.type(), "source_id", source.id()));
        return new WarehouseLocationRequestResult(review.reviewId(), "pending_review", warehouse, location);
    }

    private void register(String warehouse, String location) {
        if (!inventory.saveWarehouseLocation(new WarehouseLocationRecord(location, warehouse, Instant.now()))
                && !inventory.isWarehouseLocation(warehouse, location)) {
            throw ApiException.conflict("WAREHOUSE_LOCATION_TAKEN", "库位编号已被占用");
        }
    }

    /** 规矩 48：没批的申请由申请人本人或最高权限撤回，复核单一并撤掉，编号随之放开。 */
    @Transactional
    public WarehouseLocationRequestResult withdraw(String reviewId) {
        String permission = permissionFor(null);
        try {
            // 锁复核单再读状态，与审批排队。
            var row = jdbc.queryForList("""
                    SELECT r.*,d.initiated_by,d.review_status FROM warehouse_location_requests r
                    JOIN supervisor_review_decisions d ON d.review_id=r.review_id WHERE r.review_id=? FOR UPDATE OF d
                    """, reviewId).stream().findFirst()
                    .orElseThrow(() -> ApiException.notFound("WAREHOUSE_LOCATION_REQUEST_NOT_FOUND", "库位申请不存在"));
            Source source = source((String) row.get("source_type"), (String) row.get("source_id"), (String) row.get("from_location_id"));
            permission = source.permission();
            AccessActor actor = auth.currentActor();
            if (!actor.id().equals(row.get("initiated_by")) && !auth.isMasterAuthority(actor)) {
                throw ApiException.forbidden("WAREHOUSE_LOCATION_REQUEST_NOT_REQUESTER", "只有申请人本人或最高权限能撤回这条申请");
            }
            if (!"pending_review".equals(row.get("review_status"))) {
                throw ApiException.conflict("WAREHOUSE_LOCATION_REQUEST_NOT_WITHDRAWABLE", "只有待审批的申请可以撤回");
            }
            reviews.cancelPendingReview(reviewId, actor.id(), "库位登记申请已撤回", true);
            String warehouse = (String) row.get("warehouse_id"), location = (String) row.get("location_id");
            audit.recordSuccess("inventory.warehouse_location.request_withdrawn", permission, "warehouse_location", location,
                    null, null, Map.of("warehouse_id", warehouse, "review_id", reviewId));
            return new WarehouseLocationRequestResult(reviewId, "withdrawn", warehouse, location);
        } catch (RuntimeException ex) {
            audit.recordFailure("inventory.warehouse_location.request_withdraw_failed", permission, "supervisor_review",
                    auditId(reviewId), null, null, ex instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw ex;
        }
    }

    /** 只取实际业务单或出库余额上的归属，不能由请求指定项目、商户或审核层级。 */
    private Scope scope(Source source, AccessActor actor) {
        List<Map<String, Object>> rows = switch (source.type()) {
            case "purchase" -> jdbc.queryForList("""
                    SELECT project_id, merchant_id FROM inventory_purchase_requests
                    WHERE id=? AND status IN ('ordered','expected','arrived')
                        AND quantity>accepted_quantity+terminated_quantity FOR SHARE
                    """, source.id());
            case "transfer" -> jdbc.queryForList("""
                    SELECT project_id,to_owner_id AS merchant_id FROM inventory_transfer_orders WHERE id=?
                      AND ((transfer_type='supply' AND status='pending_receipt')
                        OR (transfer_type='lending' AND lending_mode='purchase' AND status='shipped')) FOR SHARE
                    """, source.id());
            case "movement" -> jdbc.queryForList("""
                    SELECT b.project_id,b.merchant_id FROM inventory_stock_balances b
                    JOIN inventory_items i ON i.id=b.item_id AND i.merchant_id IS NOT DISTINCT FROM b.merchant_id
                    WHERE b.item_id=? AND b.location_id=? AND b.available_quantity>0 AND i.status='active' FOR SHARE
                    """, source.id(), source.from());
            default -> throw ApiException.badRequest("VALIDATION_FAILED", "请选择实际收货业务");
        };
        if (rows.isEmpty()) {
            throw ApiException.conflict("RECEIPT_SOURCE_UNAVAILABLE", "当前单据不在收货阶段，或出库位置没有该物料的可用库存");
        }
        var row = rows.get(0);
        Scope scope = new Scope((String) row.get("project_id"), (String) row.get("merchant_id"));
        if (scope.project() == null || !auth.canReachProject(actor, scope.project(), source.permission())) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "不在可办理收货的项目范围内");
        }
        if (!auth.isPlatformAdmin(actor) && !auth.isMasterAuthority(actor)) {
            var dispatch = staff.dispatchMerchantIdsAt(actor.id(), Instant.now());
            String merchant = dispatch.size() == 1 ? dispatch.get(0) : actor.merchantId();
            if ((merchant != null && !merchant.equals(scope.merchant())) || (merchant == null && "transfer".equals(source.type()))) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "只可为本店收货申请库位");
            }
        }
        return scope;
    }

    private void checkTarget(String warehouse, String location, Scope scope) {
        var target = jdbc.queryForList("SELECT project_id,merchant_id FROM warehouses WHERE id=? AND status='active' FOR SHARE", warehouse);
        if (target.isEmpty() || !scope.project().equals(target.get(0).get("project_id"))
                || !Objects.equals(scope.merchant(), target.get(0).get("merchant_id"))) {
            throw ApiException.badRequest("TRANSFER_RECEIVE_WAREHOUSE_INVALID", "请选择所属项目和货权一致的在用接收库房");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM warehouses WHERE id=?
                    UNION ALL SELECT 1 FROM warehouse_locations WHERE id=? AND warehouse_id<>?
                    UNION ALL SELECT 1 FROM inventory_stock_balances WHERE location_id=? AND
                       (warehouse_id IS DISTINCT FROM ? OR merchant_id IS DISTINCT FROM ? OR project_id IS DISTINCT FROM ?))
                """, Boolean.class, location, location, warehouse, location, warehouse, scope.merchant(), scope.project()))) {
            throw ApiException.conflict("WAREHOUSE_LOCATION_TAKEN", "该编号已被库房、其他库位或其他货权的库存占用");
        }
    }

    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (!ACTION.equals(d.actionType()) || !OBJECT.equals(d.objectType()) || !"approved".equals(d.reviewStatus())) return;
        // 在最终裁决事务内核对真实审批单及原申请；被驳回、未到终审或重复事件都不能触发建档。
        var rows = jdbc.queryForList("""
                SELECT r.*,d.initiated_by FROM warehouse_location_requests r
                JOIN supervisor_review_decisions d ON d.review_id=r.review_id AND d.object_id=r.id
                WHERE r.id=? AND r.review_id=? AND r.registered_at IS NULL AND d.review_status='approved'
                  AND d.action_type=? AND d.object_type=? AND d.policy_code=? FOR UPDATE OF r
                """, d.objectId(), d.reviewId(), ACTION, OBJECT, POLICY);
        if (rows.isEmpty()) return;
        var r = rows.get(0);
        Source source = new Source((String) r.get("source_type"), (String) r.get("source_id"), (String) r.get("from_location_id"));
        access.lockGrantAuthorizationFacts();
        var user = access.findUserById((String) r.get("initiated_by"))
                .orElseThrow(() -> ApiException.forbidden("PERMISSION_DENIED", "申请账号已不存在"));
        AccessActor applicant = new AccessActor(user.id(), user.username(), user.accountType(), user.organizationId(), user.merchantId(), user.status());
        if (!auth.hasEffectivePermission(applicant, source.permission())) {
            throw ApiException.forbidden("PERMISSION_DENIED", "申请人已无收货权限，不能登记库位");
        }
        var current = scope(source, applicant);
        if (!current.project().equals(r.get("project_id")) || !Objects.equals(current.merchant(), r.get("merchant_id"))) {
            throw ApiException.conflict("RECEIPT_SOURCE_CHANGED", "申请后收货项目或货权已变化，请重新发起");
        }
        String warehouse = (String) r.get("warehouse_id"), location = (String) r.get("location_id");
        checkTarget(warehouse, location, current);
        register(warehouse, location);
        jdbc.update("UPDATE warehouse_location_requests SET registered_at=now() WHERE id=?", d.objectId());
        audit.recordSuccess("inventory.warehouse_location.registration_approved", "governance.supervisor_review.approve",
                "warehouse_location", location, null, null, Map.of("warehouse_id", warehouse, "review_id", d.reviewId(),
                        "source_type", source.type(), "source_id", source.id(), "requested_by", applicant.id()));
    }
}
