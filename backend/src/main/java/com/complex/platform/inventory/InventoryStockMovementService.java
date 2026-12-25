package com.complex.platform.inventory;

// 文件版本：V0.12

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.inventory.dto.RegisterTraceCodeRequest;
import com.complex.platform.inventory.dto.StockAdjustmentRequest;
import com.complex.platform.inventory.dto.StockInRequest;
import com.complex.platform.inventory.dto.StockMovementRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.Strings.requireText;

final class InventoryStockMovementService {


    private static final String MOVE = "inventory.stock.move";

    // P1-4: adjustmentType 白名单，防止任意字符串触发扣减
    private static final Set<String> ALLOWED_ADJUSTMENT_TYPES =
            Set.of("gain", "loss", "damage", "waste", "count_correction");

    // P1-2: movementType 白名单，明确拒绝 "inbound" 绕过入库审计
    // R3 P0-7: 新增 redeem_consume（积分兑换扣减），替代此前误用的 "loss" 调整
    // FS-018 R1: 报损族（damage/loss/waste）移出直接扣减白名单——该族由 Controller 转入 createStockAdjustment
    //（高价值判定 + 照片/视频双证据 + 主管复核批准后才扣库存），服务层不再有先扣库存的直接路径。
    private static final Set<String> ALLOWED_TYPED_MOVEMENT_TYPES =
            // 第十八批 M 段 112-R3：加 gift_claim_consume（礼物领取消耗，营销赠发的店内实物券核销），与积分兑换消耗分开记（BSM:1194）。
            Set.of("outbound", "redeem_consume", "gift_claim_consume");

    static final Set<String> TYPED_DAMAGE_FAMILY = Set.of("damage", "loss", "waste");

    // R5 T6-4：报损/盘点差异高价值判定——调整类型到复核 subject_type 的映射。
    // 报损族（loss/damage/waste）→ damage_report；盘点差异（count_correction）→ stock_variance；
    // gain（报溢/增加库存）不视为高价值（不存在价值损失，维持即时调整）。
    private static final Map<String, String> HIGH_VALUE_SUBJECT_BY_TYPE = Map.of(
            "loss", InventoryHighValueReviewService.SUBJECT_DAMAGE_REPORT,
            "damage", InventoryHighValueReviewService.SUBJECT_DAMAGE_REPORT,
            "waste", InventoryHighValueReviewService.SUBJECT_DAMAGE_REPORT,
            "count_correction", InventoryHighValueReviewService.SUBJECT_STOCK_VARIANCE);

    private final InventoryRepository repository;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;
    private final InventoryHighValueReviewService highValueReviewService;
    private final HighValueDecisionService highValueDecisionService;
    /** 第十八批 DF 段第 463 条 463-R5：流水读取的商户与项目范围（不挂商户的员工按库存查看码可触及的项目，成本列按成本查看码可触及的范围）；登记同用（第 568 条）。 */
    private final com.complex.platform.access.MerchantDataReadScope readScope;

    InventoryStockMovementService(
            InventoryRepository repository,
            IdempotencyService idempotencyService,
            AuditEventService auditEventService,
            AuthorizationService authorizationService,
            InventoryHighValueReviewService highValueReviewService,
            HighValueDecisionService highValueDecisionService,
            com.complex.platform.access.MerchantDataReadScope readScope
    ) {
        this.repository = repository;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
        this.highValueReviewService = highValueReviewService;
        this.highValueDecisionService = highValueDecisionService;
        this.readScope = readScope;
    }

    /** permissionCode：入口核过的那个码，范围按它算——直接调整、报损、更正报损三个入口各核各的。 */
    StockAdjustmentRecord createStockAdjustment(StockAdjustmentRequest request, String permissionCode) {
        return executeWrite(
                "createStockAdjustment",
                request == null ? null : request.idempotencyKey(),
                request,
                StockAdjustmentRecord.class,
                "inventory.counted",
                "inventory.adjustment_failed",
                "inventory.stock.adjust",
                "inventory_stock_adjustment",
                () -> {
                    // 一单只办第一行，同写内。
                    Map<String, Object> first = request == null || request.items() == null || request.items().isEmpty() ? null : request.items().getFirst();
                    if (first != null) {
                        requireReach(List.of(first), permissionCode, textFromItem(first, "location_id"));
                    }
                },
                () -> {
                    StockAdjustmentRequest actual = requireRequest(request);
                    Map<String, Object> item = firstItem(actual.items(), "items");
                    String itemId = requireItemText(item, "item_id");
                    String locationId = requireItemText(item, "location_id");
                    // C1/C4：入口显式校验物料存在（404）+ 本人办得了（403），杜绝越权改库存/靠 DB FK 兜底成 500。
                    InventoryItemRecord owned = requireItemOwnership(itemId, permissionCode, locationId);
                    String adjustmentType = requireText(actual.adjustmentType(), "adjustment_type");
                    // P1-4: 白名单校验
                    if (!ALLOWED_ADJUSTMENT_TYPES.contains(adjustmentType)) {
                        throw ApiException.badRequest("INVALID_ADJUSTMENT_TYPE",
                                "调整类型「" + adjustmentType + "」不允许");
                    }
                    // 第 570 条（BSM:1197 的两种报损情形没有排除已开封的酒）：报损可按毫升登记，只扣已开瓶余量，与瓶数二选一。
                    boolean byVolume = textFromItem(item, "volume_ml") != null;
                    if (byVolume && !TYPED_DAMAGE_FAMILY.contains(adjustmentType)) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "只有报损可以按毫升登记");
                    }
                    if (byVolume && textFromItem(item, "quantity") != null) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "瓶数与报损毫升只能填一个");
                    }
                    int quantity = byVolume ? 0 : requirePositiveItemQuantity(item, "quantity");
                    Integer volumeMl = byVolume ? requirePositiveItemQuantity(item, "volume_ml") : null;
                    String reason = requireText(actual.reason(), "reason");
                    Long unitCostCents = nonNegativeOrNull(actual.unitCostCents(), "unit_cost_cents");
                    // NEW1（BSM:1933）：单据归物料的商户，平台侧代办时操作人没有商户。
                    String merchantId = owned.merchantId();
                    String createdBy = authorizationService.currentActor().id();
                    List<String> photos = InventoryHighValueReviewService.cleaned(actual.photoAttachmentIds());
                    List<String> videos = InventoryHighValueReviewService.cleaned(actual.videoAttachmentIds());
                    Instant now = Instant.now();
                    String adjustmentId = "adjust_" + slug(actual.idempotencyKey());

                    // 报损(damage_report)/盘点差异(stock_variance)高价值入口接入域内复核。
                    // V350 归一：命中判定（物品进货价 > 后台单一阈值 / 手工标记 / 阈值未配置 / 进货价未知）→
                    // 不直接扣减：建 pending 复核单（要求照片+视频双证据各非空）+ 调整置 pending_review（库存不变）。
                    // 主管 approve 后由 applyDecisionEffect 真正扣减并置 completed；reject 置 rejected（不扣）。
                    // OBS-13-02（BSM L1072「转库存之后的报废……必须走审批并保留操作记录」；第十四批第 4 条门店主管与财务审批）：
                    // 存酒库房里的报损族（报废）不论高低价值一律先审批；证据沿用既有报损口径——高价值才强制照片+视频。
                    String subjectType = HIGH_VALUE_SUBJECT_BY_TYPE.get(adjustmentType);
                    boolean savedBottleDisposal = TYPED_DAMAGE_FAMILY.contains(adjustmentType)
                            && repository.isSavedBottleWarehouse(locationId);
                    boolean highValue = subjectType != null && isHighValue(itemId, merchantId);
                    if (highValue || savedBottleDisposal) {
                        StockAdjustmentRecord pending = repository.saveStockAdjustment(new StockAdjustmentRecord(
                                adjustmentId, itemId, locationId, adjustmentType, quantity, reason,
                                safeList(actual.evidenceAttachmentIds()), "pending_review", now, merchantId,
                                unitCostCents, volumeMl, createdBy, photos, videos, List.of()));
                        InventoryHighValueReviewRecord review = highValueReviewService.createPending(
                                actual.idempotencyKey(),
                                savedBottleDisposal ? InventoryHighValueReviewService.SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL : subjectType,
                                pending.id(),
                                merchantId,
                                actual.photoAttachmentIds(),
                                actual.videoAttachmentIds(),
                                highValue);
                        return highValueReviewService.approveOwnByMaster(review, highValueReviewService::applyDecisionEffect)
                                ? repository.findStockAdjustmentByIdForUpdate(pending.id()).orElseThrow() : pending;
                    }

                    // 非高价值：维持即时调整（向后兼容）。照片视频可空，传了的当场核真假——假编号一旦落单没有办法删掉（第 794 条）。
                    highValueReviewService.requireGenuineEvidence(photos, videos);
                    boolean adjustmentIncrease = "gain".equals(adjustmentType);
                    WarehouseRecord target = adjustmentIncrease ? requireInboundWarehouse(locationId) : null;
                    List<StockAdjustmentRecord.ConsumedBatch> consumed = List.of();
                    if (adjustmentIncrease) {
                        requireSameOwner(target, owned);
                        increaseBalance(itemId, locationId, quantity, target);
                    } else {
                        decreaseBalance(itemId, locationId, quantity, volumeMl);
                        consumed = consumeBatchesFefo(itemId, locationId, quantity);
                    }
                    // 裁决#7 守恒账本：即时调整改了余额，必须在同事务补写一条 inventory_stock_movements，
                    // 否则"按流水重建库存"对不平、内部人经调整单报损/盘溢无流水痕迹。
                    // movement_type = adjustmentType（gain/loss/damage/waste，DB 无 CHECK 约束，取值落在合理集合）；
                    // gain（增加）→ 目标库位入；loss/damage/waste（减少）→ 源库位出。
                    saveMovement(
                            "movement_" + slug(actual.idempotencyKey() + ":" + itemId + ":adjust"),
                            adjustmentType,
                            itemId,
                            adjustmentIncrease ? null : locationId,
                            adjustmentIncrease ? locationId : null,
                            quantity,
                            // V296：报溢(gain)=入库，携带申报单价滚动均价；减少类出库成本按均价自动计，不用申报价。
                            adjustmentIncrease ? unitCostCents : null,
                            "inventory_stock_adjustment",
                            adjustmentId,
                            null,
                            safeList(actual.evidenceAttachmentIds()),
                            adjustmentIncrease ? target.merchantId() : merchantId,
                            adjustmentIncrease ? target.projectId() : null,
                            volumeMl
                    );
                    return repository.saveStockAdjustment(new StockAdjustmentRecord(
                            adjustmentId,
                            itemId,
                            locationId,
                            adjustmentType,
                            quantity,
                            reason,
                            safeList(actual.evidenceAttachmentIds()),
                            "completed",
                            now,
                            merchantId,
                            unitCostCents,
                            volumeMl,
                            createdBy,
                            photos,
                            videos,
                            consumed
                    ));
                }
        );
    }

    StockMovementRecord createStockIn(StockInRequest request) {
        return executeWrite(
                "createStockIn",
                request == null ? null : request.idempotencyKey(),
                request,
                StockMovementRecord.class,
                "inventory.inbound_confirmed",
                "inventory.inbound_failed",
                "inventory.stock.move",
                "inventory_stock_movement",
                () -> requireReach(request == null ? null : request.items(), MOVE, request == null ? null : request.warehouseId()),
                () -> {
                    StockInRequest actual = requireRequest(request);
                    String warehouseId = requireText(actual.warehouseId(), "warehouse_id");
                    // 2e 进货查验 C9：堵采购旁路——采购类入库必须走 PurchaseRequestService.receive（经供应商资质卡控），
                    // 不可经通用 stock-in 以 source_type=purchase 绕过资质/查验直接入库不合格品/无证货。
                    String inboundSourceType = requireText(actual.sourceType(), "source_type");
                    if (java.util.Set.of("purchase", "procurement", "purchase_request", "purchase_inbound")
                            .contains(inboundSourceType.toLowerCase(java.util.Locale.ROOT))) {
                        throw ApiException.badRequest("STOCK_IN_PURCHASE_BYPASS_FORBIDDEN",
                                "采购入库必须走采购申请收货流程（供应商资质闸），" + "直接入库不能使用采购来源类型");
                    }
                    // warehouse_id 可填库房编号或其下库位编号。
                    WarehouseRecord target = requireInboundWarehouse(warehouseId);
                    StockMovementRecord last = null;
                    for (Map<String, Object> item : requireItems(actual.items(), "items")) {
                        String itemId = requireItemText(item, "item_id");
                        // C1/C4：入库前校验物料存在 + 本人办得了。
                        requireSameOwner(target, requireItemOwnership(itemId, MOVE, warehouseId));
                        int quantity = requirePositiveItemQuantity(item, "quantity");
                        increaseBalance(itemId, warehouseId, quantity, target);
                        createInboundBatch(actual.idempotencyKey(), itemId, warehouseId, quantity, target,
                                parseOptionalExpireAt(item));
                        last = saveMovement(
                                "movement_" + slug(actual.idempotencyKey() + ":" + itemId + ":in"),
                                "inbound",
                                itemId,
                                null,
                                warehouseId,
                                quantity,
                                // V296：入库行可携带进货单价 item.unit_cost_cent（可空，兼容存量调用）。
                                parseOptionalUnitCostCent(item),
                                requireText(actual.sourceType(), "source_type"),
                                trimToNull(actual.sourceId()),
                                null,
                                safeList(actual.evidenceAttachmentIds()),
                                target.merchantId(),
                                target.projectId(),
                                null
                        );
                    }
                    return last;
                }
        );
    }

    PageResponse<StockMovementRecord> listStockMovements(int page, int size) {
        return readPage(
                "inventory.stock_movement.viewed",
                "inventory.stock_movement.view_failed",
                "inventory.stock.view",
                "inventory_stock_movement",
                () -> {
                    // C2 + 463-R5（看-39；PGM:659）：商户员工按本商户；不挂商户的员工按库存查看码可触及的项目；平台管理员、最高权限全量。
                    // AUD-013: 真分页在 SQL 层, 租户谓词经 nullable merchantId/projectIds 下推（463-R6 外审时段也在 SQL 层）。
                    com.complex.platform.access.MerchantDataReadScope.Read read = readScope.forReach("inventory.stock.view");
                    if (read.projectIds() != null && read.projectIds().isEmpty()) {
                        return new PageResponse<>(List.of(), page, size, 0);
                    }
                    PageResponse<StockMovementRecord> rows = repository.listStockMovementsPaged(read.merchantId(), read.projectIds(), page, size);
                    // 463-R5（PGM:660「没有相应价格权限的……不得查看」）：持成本查看码、但该码可触及的范围窄于库存查看码的，超出那部分的行
                    // （含平台自有物料的流水，从严）隐去成本；不持该码的由控制器整页隐去。
                    if (read.projectIds() != null && authorizationService.currentActorHasPermission("inventory.cost.view")) {
                        com.complex.platform.access.MerchantDataReadScope.Read cost = readScope.forReach("inventory.cost.view");
                        if (cost.projectIds() != null && !cost.projectIds().containsAll(read.projectIds())) {
                            return new PageResponse<>(rows.items().stream()
                                    .map(row -> cost.covers(row.merchantId()) ? row : row.withoutCosts()).toList(),
                                    rows.page(), rows.pageSize(), rows.total());
                        }
                    }
                    return rows;
                }
        );
    }

    StockMovementRecord createStockMovement(StockMovementRequest request) {
        return executeWrite(
                "createStockMovement",
                request == null ? null : request.idempotencyKey(),
                request,
                StockMovementRecord.class,
                "inventory.outbound_verified",
                "inventory.stock_movement_failed",
                "inventory.stock.move",
                "inventory_stock_movement",
                () -> requireReach(request == null ? null : request.items(), MOVE, request == null ? null : request.fromLocationId()),
                () -> createMovement(request, "outbound", false, true)
        );
    }

    StockMovementRecord transferStockMovement(StockMovementRequest request) {
        return executeWrite(
                "transferStockMovement",
                request == null ? null : request.idempotencyKey(),
                request,
                StockMovementRecord.class,
                "inventory.stock_transfer.created",
                "inventory.stock_transfer.created_failed",
                "inventory.stock.move",
                "inventory_stock_movement",
                () -> requireReach(request == null ? null : request.items(), MOVE, request == null ? null : request.fromLocationId(),
                        request == null ? null : request.toLocationId()),
                () -> createMovement(request, "transfer", true, true)
        );
    }

    StockMovementRecord createTypedStockMovement(String movementType, StockMovementRequest request) {
        String type = requireText(movementType, "movement_type");
        // P1-2: 白名单校验，明确拒绝 "inbound" 绕过入库审计
        if (!ALLOWED_TYPED_MOVEMENT_TYPES.contains(type)) {
            throw ApiException.badRequest("INVALID_MOVEMENT_TYPE",
                    "变动类型「" + type + "」不允许通过此接口操作");
        }
        return executeWrite(
                "createTypedStockMovement:" + type,
                request == null ? null : request.idempotencyKey(),
                request,
                StockMovementRecord.class,
                "inventory.stock_movement.created",
                "inventory.stock_movement.created_failed",
                "inventory.stock.move",
                "inventory_stock_movement",
                () -> requireReach(request == null ? null : request.items(), MOVE, request == null ? null : request.fromLocationId()),
                () -> createMovement(request, type, false, true)
        );
    }

    private StockMovementRecord createMovement(
            StockMovementRequest request,
            String movementType,
            boolean increaseTarget,
            boolean decreaseSource
    ) {
        StockMovementRequest actual = requireRequest(request);
        String sourceLocationId = trimToNull(actual.fromLocationId());
        String targetLocationId = trimToNull(actual.toLocationId());
        WarehouseRecord target = null;
        if (decreaseSource) {
            requireText(sourceLocationId, "from_location_id");
        }
        if (increaseTarget) {
            requireText(targetLocationId, "to_location_id");
            target = requireInboundWarehouse(targetLocationId);
            if (trimToNull(actual.warehouseId()) != null && !target.id().equals(actual.warehouseId().trim())) {
                throw ApiException.badRequest("TRANSFER_RECEIVE_WAREHOUSE_INVALID", "入库位置须在所选的在用接收库房内");
            }
        }
        // OBS-13-02（BSM L1072「转库存之后的报废、赠送、内部使用等处置必须走审批并保留操作记录」；第十四批第 4 条门店主管与财务审批）：
        // 存酒库房的存货只来自到期/放弃存酒转入，从这里出库（赠送、内部使用等）不直接扣减；调拨不是处置，照常。
        boolean savedBottleDisposal = decreaseSource && !increaseTarget && repository.isSavedBottleWarehouse(sourceLocationId);
        StockMovementRecord last = null;
        for (Map<String, Object> item : requireItems(actual.items(), "items")) {
            String itemId = requireItemText(item, "item_id");
            // C1/C4：出库/移库前校验物料存在（404）+ 本人办得了（403）；单据归物料的商户（NEW1，BSM:1933）。
            InventoryItemRecord owned = requireItemOwnership(itemId, MOVE, sourceLocationId, increaseTarget ? targetLocationId : null);
            if (target != null) {
                requireSameOwner(target, owned);
                String sourceProject = repository.findStockBalanceProjectId(itemId, sourceLocationId).orElse(null);
                if ((sourceProject != null && !sourceProject.equals(target.projectId()))
                        || (sourceProject == null && trimToNull(actual.warehouseId()) != null)) {
                    throw ApiException.badRequest("TRANSFER_RECEIVE_WAREHOUSE_INVALID", "调拨出库与接收库房须属于同一项目");
                }
                if (!authorizationService.projectReach(authorizationService.currentActor(), "inventory.stock.move").covers(target.projectId())) {
                    throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "不能在未授权项目内调拨");
                }
                var existing = repository.findStockBalance(itemId, targetLocationId);
                if (existing.isPresent() && (!java.util.Objects.equals(existing.get().merchantId(), target.merchantId())
                        || existing.get().warehouseId() != null && !target.id().equals(existing.get().warehouseId())
                        || !java.util.Objects.equals(target.projectId(), repository.findStockBalanceProjectId(itemId, targetLocationId).orElse(target.projectId())))) {
                    throw ApiException.badRequest("TRANSFER_RECEIVE_WAREHOUSE_INVALID", "库位已有库存属于其他仓库、项目或货权");
                }
            }
            int quantity = requirePositiveItemQuantity(item, "quantity");
            if (savedBottleDisposal) {
                last = requestSavedBottleStockDisposal(actual, movementType, itemId, sourceLocationId, quantity, owned.merchantId());
                continue;
            }
            if (decreaseSource) {
                decreaseBalance(itemId, sourceLocationId, quantity, null);
                consumeBatchesFefo(itemId, sourceLocationId, quantity, target, targetLocationId);
            }
            if (increaseTarget) {
                // 第十八批 CX 段第 431 条 431-R1 复核（BSM「管理库房和库位……」；第十八批 M 段 119-R1 库位归库房）：入库位余额行挂所属库房，否则采购验收、调拨入库按库房校验即拒、
                // 盘点账面按库房求和漏算；推出项 §2-2（BSM:1201；第十八批裁决 18「按业务发生地」；103-R2「按物料归属商户」）：商户、项目取目标库房。
                increaseBalance(itemId, targetLocationId, quantity, target);
            }
            last = saveMovement(
                    "movement_" + slug(actual.idempotencyKey() + ":" + itemId + ":" + movementType),
                    movementType,
                    itemId,
                    sourceLocationId,
                    // 没加余额的出库不记去向，否则盘点账面会把它当成又入了一次库。
                    increaseTarget ? targetLocationId : null,
                    quantity,
                    // V296：出库/调拨不携带单价，成本由移动加权均价自动定稿。
                    null,
                    "manual",
                    null,
                    trimToNull(actual.traceCode()),
                    safeList(actual.evidenceAttachmentIds()),
                    target != null ? target.merchantId() : owned.merchantId(),
                    target != null ? target.projectId() : null,
                    null
            );
        }
        return last;
    }

    /**
     * 第十八批 M 段第 117 条（BSM:1380「用料必须从指定库房出库并按当前平均进货价计成本」）：工单登记用料即从所选库位出库一次，流水挂工单
     * （business_type/business_id），成本由仓储层按移动加权均价定稿；幂等与审计由工单侧做。调用方已限平台口径（无商户归属），出库的是平台库房，
     * 物料与库位不过 requireItemOwnership：那道闸按库存移动码算范围，登记用料的工单人员不持该码。
     */
    StockMovementRecord issueForWorkOrder(String businessType, String workOrderId, String locationId, String itemId,
            Integer quantity, String idempotencyKey) {
        requireText(locationId, "location_id");
        repository.findInventoryItemById(requireText(itemId, "item_id"))
                .orElseThrow(() -> ApiException.notFound("INVENTORY_ITEM_NOT_FOUND", "库存商品不存在或已被删除"));
        if (quantity == null || quantity <= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "quantity 必须为正整数");
        }
        if (repository.atomicDecreaseStockBalance(itemId, locationId, quantity, null) == 0) {
            throw ApiException.conflict("STOCK_INSUFFICIENT", "可用库存不足");
        }
        consumeBatchesFefo(itemId, locationId, quantity);
        return saveMovement("movement_" + slug(idempotencyKey + ":" + itemId + ":" + businessType), "outbound", itemId, locationId,
                null, quantity, null, businessType, workOrderId, null, List.of(), null, null, null);
    }

    /**
     * 存酒库房出库待审：落 pending_review 调整单（类型取本次出库类型、原因取 operator_note 必填）＋存酒库房处置复核单，库存不动；
     * 门店主管与财务都批后由复核生效回调扣减并写同类型流水，驳回不扣。返回的流水记录状态为 pending_review（尚未入账，仅回显）；最高权限提交即批，为 completed。
     */
    private StockMovementRecord requestSavedBottleStockDisposal(
            StockMovementRequest actual, String movementType, String itemId, String locationId, int quantity, String merchantId) {
        StockAdjustmentRecord pending = repository.saveStockAdjustment(new StockAdjustmentRecord(
                "adjust_" + slug(actual.idempotencyKey() + ":" + itemId + ":" + movementType), itemId, locationId, movementType,
                quantity, requireText(actual.operatorNote(), "operator_note"), safeList(actual.evidenceAttachmentIds()),
                "pending_review", Instant.now(), merchantId, null, null, authorizationService.currentActor().id(), List.of(), List.of(), List.of()));
        InventoryHighValueReviewRecord review = highValueReviewService.createPending(actual.idempotencyKey(),
                InventoryHighValueReviewService.SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL, pending.id(), merchantId, List.of(), List.of(), false);
        boolean done = highValueReviewService.approveOwnByMaster(review, highValueReviewService::applyDecisionEffect);
        return new StockMovementRecord("movement_" + slug(pending.id() + ":hv_approve"), movementType, itemId, locationId, null,
                quantity, null, null, "inventory_stock_adjustment", pending.id(), trimToNull(actual.traceCode()), null,
                pending.evidenceAttachmentIds(), done ? "completed" : "pending_review", pending.createdAt(), merchantId);
    }

    private StockMovementRecord saveMovement(
            String id,
            String movementType,
            String itemId,
            String sourceLocationId,
            String targetLocationId,
            int quantity,
            // V296：入库进货单价（整数分，可空）。出库/调拨恒传 null，成本由仓储层按移动加权自动定稿。
            Long unitCostCent,
            String businessType,
            String businessId,
            String traceCode,
            List<String> evidenceAttachmentIds,
            String merchantId,
            String projectId,
            Integer volumeMl
    ) {
        // 流水项目：入库、调拨传目标库房的（第十八批 CX 段推出项 §2-2）；没传取来源库位余额行的（NEW1，第十八批裁决 18「按业务发生地」），仍没有才取操作人的。
        String project = projectId != null || sourceLocationId == null ? projectId
                : repository.findStockBalanceProjectId(itemId, sourceLocationId).orElse(null);
        return repository.saveStockMovement(new StockMovementRecord(
                id,
                movementType,
                itemId,
                sourceLocationId,
                targetLocationId,
                quantity,
                unitCostCent,
                null,
                businessType,
                businessId,
                traceCode,
                null,
                evidenceAttachmentIds,
                "completed",
                Instant.now(),
                merchantId,
                volumeMl,
                null
        ), project != null ? project : authorizationService.currentProjectScopeQuietly().orElse(null));
    }

    // P0-1: 原子增加余额，消除 read-modify-write 竞态。余额行的商户、库房、项目都取库位所属库房。
    private void increaseBalance(String itemId, String locationId, int quantity, WarehouseRecord target) {
        repository.atomicIncreaseStockBalance(itemId, locationId, quantity, "balance_" + slug(itemId + ":" + locationId),
                target.merchantId(), target.id(), target.projectId());
    }

    // 第十八批 CX 段推出项 §2-1（改-11「库位没建档先卡住」；119-R1 采购验收只收已建档库位）：入库位置须为已建档库位或库房本身，且库房在用。
    private WarehouseRecord requireInboundWarehouse(String locationId) {
        WarehouseRecord target = warehouseOf(locationId).orElseThrow(() -> ApiException.badRequest("TRANSFER_RECEIVE_WAREHOUSE_INVALID",
                "入库位置须为已建档的库位或库房，未建档请先选择接收库房并申请登记库位"));
        if (!"active".equals(target.status())) {
            throw ApiException.badRequest("TRANSFER_RECEIVE_WAREHOUSE_INVALID", "入库位置所在库房不在用");
        }
        return target;
    }

    // 第十八批 CX 段推出项 §2-1（BSM:1201「「调」是买断，成交时所有权转移给接收方」）：本店按物料所属商户判——平台账号代办时跟物料的商户走，
    // 平台物料只进平台库房；入库位置属其他商户或平台的不在这里直接挪，走流转单。
    private void requireSameOwner(WarehouseRecord target, InventoryItemRecord owned) {
        if (!java.util.Objects.equals(target.merchantId(), owned.merchantId())) {
            throw ApiException.badRequest("TRANSFER_RECEIVE_WAREHOUSE_INVALID",
                    "入库位置是其他商户或平台的库位；跨主体调货请在「跨主体调拨与借调」建流转单");
        }
    }

    // 库位所属库房：已建档库位取其所属库房；编号本身就是库房时取该库房；两者都不是返回空。
    // ponytail: 全表扫 warehouse_locations；库位上千时再给仓储加按编号取库位的方法（JdbcInventoryRepository 已超 1500 行，本段不加）。
    private java.util.Optional<WarehouseRecord> warehouseOf(String locationId) {
        return repository.findWarehouseById(repository.listWarehouseLocations().stream().filter(l -> l.id().equals(locationId))
                .map(WarehouseLocationRecord::warehouseId).findFirst().orElse(locationId));
    }

    // P0-1: 原子减少余额，消除 read-modify-write 竞态。volumeMl 非空＝只扣已开瓶余量：开瓶时已减过瓶数与批次。
    private void decreaseBalance(String itemId, String locationId, int quantity, Integer volumeMl) {
        String merchantScope = authorizationService.currentMerchantIdQuietly().orElse(null);
        int affected = repository.atomicDecreaseStockBalance(itemId, locationId, quantity, merchantScope, volumeMl == null ? 0 : volumeMl);
        if (affected == 0) {
            throw ApiException.conflict("STOCK_INSUFFICIENT", volumeMl == null ? "可用库存不足" : "该库位已开瓶余量不足");
        }
    }

    // 2e：入库创建批次行（FEFO 扣减的数据基础，供过期/召回/先进先出追溯）。
    // expireAt 由入库请求携带（item.expire_at）→ 落 inventory_stock_batches.expire_at，使 FEFO（expire_at ASC NULLS LAST）真正生效；
    // 缺省 null 时退化按 created_at（FIFO）。supplier 仍缺省 null（后续增强）。
    private void createInboundBatch(String idSeed, String itemId, String locationId, int quantity,
            WarehouseRecord target, Instant expireAt) {
        Instant now = Instant.now();
        repository.saveStockBatch(new InventoryStockBatchRecord(
                "batch_" + slug(idSeed + ":" + itemId + ":" + locationId),
                itemId,
                locationId,
                "B" + now.toEpochMilli() + "-" + itemId,
                null,
                quantity,
                expireAt,
                "active",
                List.of(),
                now,
                now,
                target.merchantId()), target.projectId());
    }

    // 卖货等出库多数只扣余额不扣批次：按先到先出取批次前，把批次合计多出余额的部分从最早批次冲掉，已卖光的批次才不会再被当成在库。
    static void alignBatches(InventoryRepository repository, String itemId, String locationId, int onHand) {
        List<InventoryStockBatchRecord> batches = repository.listActiveBatchesForConsumption(itemId, locationId);
        int excess = batches.stream().mapToInt(InventoryStockBatchRecord::quantity).sum() - onHand;
        for (InventoryStockBatchRecord batch : batches) {
            if (excess <= 0) {
                return;
            }
            int gone = Math.min(excess, batch.quantity());
            repository.atomicDecreaseBatchQuantity(batch.id(), gone);
            excess -= gone;
        }
    }

    // V296：从入库 item map 读取可选进货单价 unit_cost_cent（整数分）；缺省 → null（无成本基准，不编造）；
    // 非法/负数 → 400（钱不允许静默吞坏值）。
    private Long parseOptionalUnitCostCent(Map<String, Object> item) {
        String raw = textFromItem(item, "unit_cost_cent");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value < 0) {
                throw ApiException.badRequest("VALIDATION_FAILED", "单位成本不能为负数");
            }
            return value;
        } catch (NumberFormatException exception) {
            throw ApiException.badRequest("VALIDATION_FAILED", "单位成本必须为整数（单位：分）");
        }
    }

    // 从入库 item map 读取可选 expire_at（ISO-8601 instant，如 2026-12-31T00:00:00Z）；缺省/非法 → null（退化 FIFO）。
    private Instant parseOptionalExpireAt(Map<String, Object> item) {
        Object raw = item == null ? null : item.get("expire_at");
        if (raw == null || raw.toString().isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.toString().trim());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    // 2e：出库 FEFO 逐批扣减批次 quantity（先到期先出，涵盖 FIFO）。balance 已权威原子扣减，批次为追溯层；
    // 历史库存无对应批次（过渡期）时 remaining>0 不阻断出库（balance 是权威，批次缺口仅影响追溯完整性）。
    private List<StockAdjustmentRecord.ConsumedBatch> consumeBatchesFefo(String itemId, String locationId, int quantity) {
        return consumeBatchesFefo(itemId, locationId, quantity, null, null);
    }

    /** 返回逐个批次实际扣了多少。 */
    private List<StockAdjustmentRecord.ConsumedBatch> consumeBatchesFefo(
            String itemId, String locationId, int quantity, WarehouseRecord target, String targetLocationId) {
        List<StockAdjustmentRecord.ConsumedBatch> consumed = new java.util.ArrayList<>();
        if (target != null) {
            // 移库把批次身份带走，先对齐；此处余额已扣，加回本次数量才是移动前的余额。隔离实物没有入库批次，不算在内。
            alignBatches(repository, itemId, locationId, quantity
                    + repository.findStockBalance(itemId, locationId).map(b -> b.availableQuantity() + b.reservedQuantity()).orElse(0));
        }
        int remaining = quantity;
        // 有界重试：每轮按 FEFO 重取活跃批次逐批 CAS 扣减；某批 CAS 失败（并发被改）则下一轮重取最新值再扣，
        // 避免并发下"扣一遍就放弃"导致批次少扣、与 balance 漂移。本轮无任何成功扣减（无可消费批次）即停。
        for (int attempt = 0; attempt < 5 && remaining > 0; attempt++) {
            boolean progressed = false;
            for (InventoryStockBatchRecord batch : repository.listActiveBatchesForConsumption(itemId, locationId)) {
                if (remaining <= 0) {
                    break;
                }
                int take = Math.min(remaining, batch.quantity());
                if (take > 0 && repository.atomicDecreaseBatchQuantity(batch.id(), take) > 0) {
                    if (target != null) {
                        // 同店移库保留最初入库批次和到货顺序，拆分后再移库也能按原验收单退供。
                        repository.saveStockBatch(new InventoryStockBatchRecord(
                                "moved_" + java.util.UUID.randomUUID(), itemId, targetLocationId, batch.batchNo(), batch.supplierId(),
                                take, batch.expireAt(), "active", batch.evidenceAttachmentIds(), batch.createdAt(), Instant.now(),
                                target.merchantId(), batch.originBatchId() == null ? batch.id() : batch.originBatchId()), target.projectId());
                    }
                    consumed.add(new StockAdjustmentRecord.ConsumedBatch(batch.id(), take));
                    remaining -= take;
                    progressed = true;
                }
            }
            if (!progressed) {
                break;
            }
        }
        // remaining>0 仅当无足够 active 批次（历史库存过渡期/批次缺口）：balance 已权威原子扣减，
        // 批次为追溯辅助层，不阻断出库（既有裁定：balance 权威）。
        return consumed;
    }

    private <T> PageResponse<T> readPage(
            String successEvent,
            String failureEvent,
            String permissionCode,
            String businessType,
            Supplier<PageResponse<T>> supplier
    ) {
        try {
            PageResponse<T> page = supplier.get();
            auditEventService.recordSuccess(
                    successEvent,
                    permissionCode,
                    businessType,
                    "all",
                    null,
                    null,
                    Map.of("count", page.total())
            );
            return page;
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    failureEvent,
                    permissionCode,
                    businessType,
                    "all",
                    null,
                    null,
                    codeOf(exception)
            );
            throw exception;
        }
    }

    private <T> T executeWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            Class<T> responseType,
            String successEvent,
            String failureEvent,
            String permissionCode,
            String businessType,
            Runnable gate,
            Supplier<T> action
    ) {
        try {
            gate.run();
            return idempotencyService.execute(
                    operationId,
                    idempotencyKey,
                    request,
                    () -> {
                        T response = action.get();
                        auditEventService.recordSuccess(
                                successEvent,
                                permissionCode,
                                businessType,
                                businessId(response),
                                null,
                                idempotencyKey,
                                Map.of("operation_id", operationId)
                        );
                        return response;
                    },
                    responseType
            );
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    failureEvent,
                    permissionCode,
                    businessType,
                    "unknown",
                    null,
                    idempotencyKey,
                    codeOf(exception)
            );
            throw exception;
        }
    }

    private String businessId(Object response) {
        if (response instanceof StockMovementRecord record) {
            return record.id();
        }
        if (response instanceof StockAdjustmentRecord record) {
            return record.id();
        }
        return "unknown";
    }

    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private Map<String, Object> firstItem(List<Map<String, Object>> items, String fieldName) {
        return requireItems(items, fieldName).getFirst();
    }

    private List<Map<String, Object>> requireItems(List<Map<String, Object>> items, String fieldName) {
        if (items == null || items.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is required");
        }
        return items;
    }

    private String requireItemText(Map<String, Object> item, String fieldName) {
        return requireText(textFromItem(item, fieldName), fieldName);
    }

    private String textFromItem(Map<String, Object> item, String fieldName) {
        return textFromMap(item, fieldName, snakeToCamel(fieldName));
    }

    private String textFromMap(Map<String, Object> map, String snakeName, String camelName) {
        Object value = map.get(snakeName);
        if (value == null) {
            value = map.get(camelName);
        }
        return value == null ? null : value.toString();
    }

    private int requirePositiveItemQuantity(Map<String, Object> item, String fieldName) {
        String raw = textFromItem(item, fieldName);
        if (raw == null || !raw.matches("[0-9]+")) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " 必须为正整数");
        }
        try {
            int quantity = Integer.parseInt(raw);
            if (quantity <= 0) {
                throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " 必须大于 0");
            }
            return quantity;
        } catch (NumberFormatException exception) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " 超出允许范围");
        }
    }

    /** 可空非负长整：null 透传（如调整单价 null=不视高价值），非空须 >= 0。 */
    private Long nonNegativeOrNull(Long value, String fieldName) {
        if (value != null && value < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " 不能为负数");
        }
        return value;
    }

    /**
     * V350 归一：报损/盘点差异的高价值判定改走全平台唯一入口
     * {@link HighValueDecisionService#decide}（物品进货价 vs 后台单一阈值，或手工标记）。
     *
     * <p>改造前是「数量 × 申报单价 ≥ 物料自带阈值」，且**物料没录阈值就直接放行**——
     * 等于「不给物料录阈值」就能绕开主管复核。现在阈值未配置/进货价未知一律按高价值拦下。
     */
    private boolean isHighValue(String itemId, String merchantId) {
        return highValueDecisionService.decide(itemId, merchantId).highValue();
    }

    /** 范围闸放在幂等之前，同号重放也先过它；没填或不存在的物料放过，由写内校验按原来的先后报错。 */
    private void requireReach(List<Map<String, Object>> items, String permissionCode, String... locationIds) {
        for (Map<String, Object> item : items == null ? List.<Map<String, Object>>of() : items) {
            String itemId = item == null ? null : trimToNull(textFromItem(item, "item_id"));
            if (itemId != null && repository.findInventoryItemById(itemId).isPresent()) {
                requireItemOwnership(itemId, permissionCode, locationIds);
            }
        }
    }

    /**
     * C1/C4 入口归属校验：物料必须存在（否则 404 INVENTORY_ITEM_NOT_FOUND，替代靠 DB FK 兜底的 500），且本人办得了（第 568 条；PGM:659 按综合体
     * 分别授权；PGM:948「库房、库存报损和盘点差异，都要看商户归属、合同范围和复核权限」）：商户员工只办本商户的，否则 403 CROSS_MERCHANT_FORBIDDEN；
     * 不挂商户的员工，物料的商户与所填库位都要在该码可触及的综合体内，否则 403 CROSS_PROJECT_FORBIDDEN；平台物料没有商户，只看库位。
     */
    InventoryItemRecord requireItemOwnership(String itemId, String permissionCode, String... locationIds) {
        com.complex.platform.access.MerchantDataReadScope.Read read = readScope.forWrite(permissionCode);
        InventoryItemRecord item = repository.findInventoryItemById(itemId)
                .orElseThrow(() -> ApiException.notFound(
                        "INVENTORY_ITEM_NOT_FOUND", "库存商品不存在或已被删除"));
        if (item.merchantId() != null || read.merchantId() != null) {
            readScope.requireReadable(read, item.merchantId());
        }
        if (read.projectIds() != null) {
            for (String locationId : locationIds) {
                if (trimToNull(locationId) != null && InventoryProjectScope.projectOf(repository, itemId, locationId.trim())
                        .filter(read.projectIds()::contains).isEmpty()) {
                    throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", AuthorizationService.PROJECT_OUT_OF_REACH);
                }
            }
        }
        return item;
    }

    /**
     * 登记物品码归哪家：商户账号归本商户；平台侧取所选商户，没选按物料的商户（第十八批 L 段 103-R2），都没有 400。
     * 不挂商户的员工，物料的商户与归属商户都要够得着（第 568 条）。
     */
    String requireTraceCodeOwner(RegisterTraceCodeRequest request) {
        com.complex.platform.access.MerchantDataReadScope.Read read = readScope.forWrite("inventory.trace_code.register");
        InventoryItemRecord item = repository.findInventoryItemById(requireText(request.itemId(), "item_id"))
                .orElseThrow(() -> ApiException.notFound("INVENTORY_ITEM_NOT_FOUND", "库存商品不存在或已被删除"));
        String merchantId = Stream.of(read.merchantId(), trimToNull(request.merchantId()), trimToNull(item.merchantId()))
                .filter(java.util.Objects::nonNull).findFirst()
                .orElseThrow(() -> ApiException.badRequest("MERCHANT_REQUIRED", "平台代登记溯源码需先选定所属商户"));
        readScope.requireReadable(read, merchantId);
        if (read.merchantIds() != null && item.merchantId() != null) {
            readScope.requireReadable(read, item.merchantId());
        }
        return merchantId;
    }

    private List<String> safeList(List<String> value) {
        return value == null ? List.of() : List.copyOf(value);
    }

    private String snakeToCamel(String value) {
        StringBuilder builder = new StringBuilder();
        boolean upperNext = false;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '_') {
                upperNext = true;
            } else if (upperNext) {
                builder.append(Character.toUpperCase(character));
                upperNext = false;
            } else {
                builder.append(character);
            }
        }
        return builder.toString();
    }

    private String slug(String seed) {
        return com.complex.platform.common.Hashing.idempotencyCode(requireText(seed, "idempotency_key"));
    }

    private String codeOf(RuntimeException exception) {
        if (exception instanceof ApiException apiException) {
            return apiException.code();
        }
        return "INTERNAL_ERROR";
    }
}
