package com.complex.platform.inventory;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.inventory.HighValueDecisionService.HighValueDecision;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第 571 条：报损、存酒作废、盘点差异登记前，先告知这件按高价值还是低价值处理——碰碎的一清理就拍不了。
 * 只是提前告知，提交时服务端重判；到货价与阈值不出响应（PGM:660「没有相应价格权限的商户人员不得查看」）。
 */
@RestController
@RequestMapping("/api/v1/inventory/high-value-decision")
public class InventoryHighValueDecisionController {

    /** 三处登记各自的操作码，任持其一。 */
    private static final List<String> PERMISSIONS = List.of("inventory.stock.move", "inventory.stock.adjust",
            "bar.saved_bottle.manage", "inventory.stocktake.variance_record");
    private static final Map<String, String> REASONS = Map.of(
            HighValueDecisionService.BASIS_THRESHOLD_UNSET, "高价值阈值还没有配置，按高价值处理",
            HighValueDecisionService.BASIS_MANUAL_MARK, "已手工标记为高价值",
            HighValueDecisionService.BASIS_COST_UNKNOWN, "没有到货价，按高价值处理",
            HighValueDecisionService.BASIS_ABOVE_THRESHOLD, "最近一次到货价达到高价值阈值",
            HighValueDecisionService.BASIS_BELOW_THRESHOLD, "最近一次到货价低于高价值阈值");

    public record HighValueDecisionView(String itemId, boolean highValue, String basis, String reason, boolean savedBottleStock) {
    }

    private final HighValueDecisionService decisions;
    private final InventoryRepository repository;
    private final AuthorizationService authorizationService;
    private final AuditEventService auditEventService;

    public InventoryHighValueDecisionController(HighValueDecisionService decisions, InventoryRepository repository,
            AuthorizationService authorizationService, AuditEventService auditEventService) {
        this.decisions = decisions;
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.auditEventService = auditEventService;
    }

    @GetMapping
    public ApiResponse<HighValueDecisionView> getHighValueDecision(@RequestParam("item_id") String itemId,
            @RequestParam(value = "location_id", required = false) String locationId) {
        String permission = PERMISSIONS.stream().filter(authorizationService::currentActorHasPermission).findFirst()
                .orElse(PERMISSIONS.getFirst());
        try {
            authorizationService.requirePermission(permission);
            InventoryItemRecord item = repository.findInventoryItemById(itemId)
                    .orElseThrow(() -> ApiException.notFound("INVENTORY_ITEM_NOT_FOUND", "库存商品不存在或已被删除"));
            String merchant = authorizationService.currentMerchantIdQuietly().orElse(null);
            if (merchant != null && !merchant.equals(item.merchantId())) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "该库存商品不属于当前商户");
            }
            HighValueDecision decision = decisions.decide(itemId, merchant);
            auditEventService.recordSuccess("inventory.high_value_decision.viewed", permission, "inventory_item", itemId, null, null,
                    Map.of("basis", decision.basis()));
            return ApiResponse.ok(new HighValueDecisionView(itemId, decision.highValue(), decision.basis(),
                    REASONS.get(decision.basis()), locationId != null && repository.isSavedBottleWarehouse(locationId)));
        } catch (RuntimeException exception) {
            auditEventService.recordFailure("inventory.high_value_decision.view_failed", permission, "inventory_item", "unknown", null, null,
                    exception instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw exception;
        }
    }
}
