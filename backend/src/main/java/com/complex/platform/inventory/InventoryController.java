package com.complex.platform.inventory;

// 文件版本：V0.19

import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.PhoneMask;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.inventory.dto.CloseStocktakeRequest;
import com.complex.platform.inventory.dto.CreateStocktakeRequest;
import com.complex.platform.inventory.dto.InventoryItemHighValueMarkRequest;
import com.complex.platform.inventory.dto.InventoryItemRequest;
import com.complex.platform.inventory.dto.InventoryItemSafetyStockRequest;
import com.complex.platform.inventory.dto.InventorySupplierRequest;
import com.complex.platform.inventory.dto.RecordVarianceRequest;
import com.complex.platform.inventory.dto.ReviewVarianceRequest;
import com.complex.platform.inventory.dto.InventoryRiskScanRequest;
import com.complex.platform.inventory.dto.InventoryStockBatchRequest;
import com.complex.platform.inventory.dto.PrintTraceCodeRequest;
import com.complex.platform.inventory.dto.PurchaseRequestApproveRequest;
import com.complex.platform.inventory.dto.PurchaseRequestCreate;
import com.complex.platform.inventory.dto.RegisterTraceCodeRequest;
import com.complex.platform.inventory.dto.PurchaseRequestReceiveRequest;
import com.complex.platform.inventory.dto.HighValueReviewDecisionRequest;
import com.complex.platform.inventory.dto.PurchaseRequestTransitionRequest;
import com.complex.platform.inventory.dto.SavedBottleCancelRequest;
import com.complex.platform.inventory.dto.SavedBottleClaimRequest;
import com.complex.platform.inventory.dto.SavedBottleTransferRequest;
import com.complex.platform.inventory.dto.SavedBottleRequest;
import com.complex.platform.inventory.dto.StockAdjustmentRequest;
import com.complex.platform.inventory.dto.StockInRequest;
import com.complex.platform.inventory.dto.StockMovementRequest;
import com.complex.platform.inventory.dto.SupplierQualificationRequest;
import com.complex.platform.inventory.dto.SupplierReconciliationRequest;
import com.complex.platform.inventory.dto.SupplierSettlementMethodRequest;
import com.complex.platform.inventory.dto.SupplyContractApproveRequest;
import com.complex.platform.inventory.dto.SupplyContractCreateRequest;
import com.complex.platform.inventory.dto.WarehouseCreateRequest;
import com.complex.platform.inventory.dto.TraceExceptionReviewRequest;
import com.complex.platform.inventory.dto.TraceHandoverCreateRequest;
import com.complex.platform.inventory.dto.TraceRobotReportRequest;
import com.complex.platform.inventory.dto.TraceScanSegmentRequest;
import com.complex.platform.ticketing.dto.VerificationRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/inventory")
public class InventoryController {

    private final InventoryService service;
    private final SupplyContractService supplyContractService;
    private final PurchaseRequestService purchaseRequestService;
    private final WarehouseService warehouseService;
    private final SupplierQualificationService supplierQualificationService;
    private final AuthorizationService authorizationService;
    private final InventoryTransferFlowService transferFlow;

    public InventoryController(
            InventoryService service,
            SupplyContractService supplyContractService,
            PurchaseRequestService purchaseRequestService,
            WarehouseService warehouseService,
            SupplierQualificationService supplierQualificationService,
            AuthorizationService authorizationService,
            InventoryTransferFlowService transferFlow
    ) {
        this.service = service;
        this.transferFlow = transferFlow;
        this.supplyContractService = supplyContractService;
        this.purchaseRequestService = purchaseRequestService;
        this.warehouseService = warehouseService;
        this.supplierQualificationService = supplierQualificationService;
        this.authorizationService = authorizationService;
    }

    @GetMapping("/items")
    public ApiResponse<PageResponse<InventoryItemRecord>> listInventoryItems() {
        authorizationService.requirePermission("inventory.stock.view");
        return ApiResponse.ok(service.listInventoryItems());
    }

    @PostMapping("/items")
    public ApiResponse<InventoryItemRecord> createInventoryItem(@RequestBody @jakarta.validation.Valid InventoryItemRequest request) {
        authorizationService.requirePermission("inventory.stock.move");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createInventoryItem(request));
    }

    /**
     * 第十八批第 24 条 24-R5（ENUM:164「或由库房主管以上岗位手工标记为高价值，标记与取消标记都必须填写理由并留痕，一线库管无此权限」）：
     * 物料手工标记或取消标记高价值，持库房主管复核码。
     */
    @PostMapping("/items/{id}/high-value-mark")
    public ApiResponse<InventoryItemRecord> markInventoryItemHighValue(
            @PathVariable String id,
            @RequestBody InventoryItemHighValueMarkRequest request
    ) {
        authorizationService.requirePermission(InventoryService.REMEDY_SUPERVISOR_APPROVE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.markInventoryItemHighValue(id, request));
    }

    /** 第十八批第 33 条 33-R4：修改已有物料安全库存（权限与新建物料同码 inventory.stock.move；权限、范围、校验与成功/失败审计在服务层）。 */
    @PostMapping("/items/{id}/safety-stock")
    public ApiResponse<InventoryItemRecord> updateInventoryItemSafetyStock(
            @PathVariable String id,
            @RequestBody InventoryItemSafetyStockRequest request
    ) {
        return ApiResponse.ok(service.updateInventoryItemSafetyStock(id, request));
    }

    @GetMapping("/purchase-requests")
    public ApiResponse<PageResponse<PurchaseRequestRecord>> listPurchaseRequests() {
        return ApiResponse.ok(service.listPurchaseRequests());
    }

    @PostMapping("/purchase-requests")
    public ApiResponse<PurchaseRequestRecord> createPurchaseRequest(@RequestBody @jakarta.validation.Valid PurchaseRequestCreate request) {
        authorizationService.requirePermission("inventory.purchase_request.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createPurchaseRequest(request));
    }

    // ── R5 T6：采购周期状态机（created/submitted → approved/rejected → ordered → expected → arrived → received）──
    @PostMapping("/purchase-requests/{id}/approve")
    public ApiResponse<PurchaseRequestRecord> approvePurchaseRequest(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid PurchaseRequestApproveRequest request
    ) {
        authorizationService.requirePermission("inventory.purchase_request.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(purchaseRequestService.approve(id, request));
    }

    @PostMapping("/purchase-requests/{id}/order")
    public ApiResponse<PurchaseRequestRecord> orderPurchaseRequest(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid PurchaseRequestTransitionRequest request
    ) {
        authorizationService.requirePermission("inventory.purchase_request.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(purchaseRequestService.order(id, request));
    }

    @PostMapping("/purchase-requests/{id}/arrive")
    public ApiResponse<PurchaseRequestRecord> arrivePurchaseRequest(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid PurchaseRequestTransitionRequest request
    ) {
        authorizationService.requirePermission("inventory.purchase_request.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(purchaseRequestService.arrive(id, request));
    }

    @PostMapping("/purchase-requests/{id}/receive")
    public ApiResponse<PurchaseRequestRecord> receivePurchaseRequest(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid PurchaseRequestReceiveRequest request
    ) {
        authorizationService.requirePermission("inventory.purchase_request.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(purchaseRequestService.receive(id, request));
    }

    @GetMapping("/saved-bottles")
    public ApiResponse<PageResponse<SavedBottleRecord>> listSavedBottles() {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        return ApiResponse.ok(service.listSavedBottles());
    }

    /** FS-016 顺带：检索存酒记录只能输入手机号（BSM L1073 / PGM L878）；手机号属 PII，走 POST body 不进 URL（AUD-020）。 */
    @PostMapping("/saved-bottles/lookup")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<PageResponse<SavedBottleRecord>> lookupSavedBottles(
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleLookupRequest request) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        return ApiResponse.ok(service.listSavedBottles(
                com.complex.platform.common.Strings.requireText(request == null ? null : request.phone(), "phone")));
    }

    @PostMapping("/saved-bottles")
    public ApiResponse<SavedBottleRecord> createSavedBottle(@RequestBody @jakarta.validation.Valid SavedBottleRequest request) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createSavedBottle(request));
    }

    @PostMapping("/saved-bottles/{id}/transfer")
    public ApiResponse<SavedBottleTransferRecord> transferSavedBottle(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid SavedBottleTransferRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.transferSavedBottle(id, request));
    }

    /** FS-016：向当前持有人手机发送短信验证码（scene=transfer|claim）。 */
    @PostMapping("/saved-bottles/{id}/verification-code")
    public ApiResponse<SavedBottleVerificationCodeReceipt> requestSavedBottleVerificationCode(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleVerificationCodeRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestSavedBottleVerificationCode(id, request));
    }

    /** 第十八批 AP 段 254-R4（第十八批裁决 57）：存酒登记前向客人手机发隐私同意验证码。 */
    @PostMapping("/saved-bottles/deposit-consent-code")
    public ApiResponse<SavedBottleVerificationCodeReceipt> requestSavedBottleDepositConsentCode(
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleDepositConsentCodeRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestSavedBottleDepositConsentCode(request));
    }

    // FS-016 人工例外取酒四步（BSM L1073）：店长发起 → 另一主管复核 → 营销确认 → 本人到场放酒。
    @PostMapping("/saved-bottles/{id}/manual-pickups")
    public ApiResponse<SavedBottleManualPickupRecord> initiateManualPickup(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleManualPickupRequest request
    ) {
        authorizationService.requirePermission(InventoryService.MANUAL_PICKUP_INITIATE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.initiateManualPickup(id, request));
    }

    @PostMapping("/saved-bottles/manual-pickups/{id}/review")
    public ApiResponse<SavedBottleManualPickupRecord> reviewManualPickup(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleManualPickupRequest request
    ) {
        authorizationService.requirePermission(InventoryService.MANUAL_PICKUP_REVIEW);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reviewManualPickup(id, request));
    }

    @PostMapping("/saved-bottles/manual-pickups/{id}/confirm-marketing")
    public ApiResponse<SavedBottleManualPickupRecord> confirmManualPickupMarketing(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleManualPickupRequest request
    ) {
        authorizationService.requirePermission(InventoryService.MANUAL_PICKUP_CONFIRM_MARKETING);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.confirmManualPickupMarketing(id, request));
    }

    @PostMapping("/saved-bottles/manual-pickups/{id}/dispense")
    public ApiResponse<SavedBottleManualPickupRecord> dispenseManualPickup(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleManualPickupDispenseRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.dispenseManualPickup(id, request));
    }

    // 第十八批 AP 段 254-R5：该瓶的人工例外取酒申请（存酒页按状态办理四步）。
    @GetMapping("/saved-bottles/{id}/manual-pickups")
    public ApiResponse<PageResponse<SavedBottleManualPickupRecord>> listSavedBottleManualPickups(@PathVariable String id) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        return ApiResponse.ok(service.listSavedBottleManualPickups(id));
    }

    // FS-025 存酒转存（延期）（ENUM L120 / BSM L1072）：员工代办（客人本人短信确认）→ 当班营销主管复核生效；转存流水列表。
    @PostMapping("/saved-bottles/{id}/renewals")
    public ApiResponse<SavedBottleRenewalRecord> renewSavedBottle(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRenewalRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.renewSavedBottle(id, request));
    }

    @PostMapping("/saved-bottles/renewals/{id}/review")
    public ApiResponse<SavedBottleRenewalRecord> reviewSavedBottleRenewal(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRenewalRequest request
    ) {
        authorizationService.requirePermission(InventoryService.RENEWAL_REVIEW);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reviewSavedBottleRenewal(id, request));
    }

    @GetMapping("/saved-bottles/{id}/renewals")
    public ApiResponse<PageResponse<SavedBottleRenewalRecord>> listSavedBottleRenewals(@PathVariable String id) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        return ApiResponse.ok(service.listSavedBottleRenewals(id));
    }

    /** 第十八批 AP 段 254-R7：读人工例外取酒消费历史条件（出厂行与各项目行；商户账号不可读，非平台管理员只看出厂行与可触及项目）。 */
    @GetMapping("/saved-bottles/manual-pickup-policy")
    public ApiResponse<PageResponse<SavedBottleManualPickupPolicyRecord>> listManualPickupPolicies() {
        authorizationService.requirePermission(InventoryService.MANUAL_PICKUP_POLICY_MANAGE);
        return ApiResponse.ok(service.listManualPickupPolicies());
    }

    /** 第十八批 AP 段 254-R7：读存酒有效期、转存次数上限（按项目）与顺延期限（按酒吧）（出厂行与可触及项目、酒吧的行）。 */
    @GetMapping("/saved-bottles/renewal-policy")
    public ApiResponse<PageResponse<SavedBottleRenewalPolicyRecord>> listRenewalPolicies() {
        authorizationService.requirePermission(InventoryService.RENEWAL_POLICY_MANAGE);
        return ApiResponse.ok(service.listRenewalPolicies());
    }

    /** FS-016：配置人工例外取酒消费历史条件（BSM L1073：按项目可配，调整须最高权限审批并留痕，须同时配置上下限）。 */
    @PutMapping("/saved-bottles/manual-pickup-policy")
    public ApiResponse<SavedBottleManualPickupPolicyRecord> configureManualPickupPolicy(
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleManualPickupPolicyRequest request
    ) {
        authorizationService.requirePermission(InventoryService.MANUAL_PICKUP_POLICY_MANAGE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.configureManualPickupPolicy(request));
    }

    /** FS-025：配置转存次数上限（按项目）与顺延期限（按酒吧）（ENUM L120：须同时配置上下限，每次保存 version+1）。 */
    @PutMapping("/saved-bottles/renewal-policy")
    public ApiResponse<SavedBottleRenewalPolicyRecord> configureRenewalPolicy(
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRenewalPolicyRequest request
    ) {
        authorizationService.requirePermission(InventoryService.RENEWAL_POLICY_MANAGE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.configureRenewalPolicy(request));
    }

    /** BSM L1072：读存酒到期提醒节点（出厂行与各项目行；非平台管理员只看出厂行与本项目）。 */
    @GetMapping("/saved-bottles/reminder-policy")
    public ApiResponse<PageResponse<SavedBottleReminderPolicyRecord>> listReminderPolicies() {
        authorizationService.requirePermission(InventoryService.REMINDER_POLICY_MANAGE);
        return ApiResponse.ok(service.listReminderPolicies());
    }

    /** BSM L1072：配置存酒到期提醒节点（业务参数，按项目可配，出厂默认到期前第 14、7、3、1 天）。 */
    @PutMapping("/saved-bottles/reminder-policy")
    public ApiResponse<SavedBottleReminderPolicyRecord> configureReminderPolicy(
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleReminderPolicyRequest request
    ) {
        authorizationService.requirePermission(InventoryService.REMINDER_POLICY_MANAGE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.configureReminderPolicy(request));
    }

    @PostMapping("/saved-bottles/{id}/claim")
    public ApiResponse<SavedBottleClaimRecord> claimSavedBottle(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid SavedBottleClaimRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.claimSavedBottle(id, request));
    }

    @PostMapping("/saved-bottles/{id}/cancel")
    public ApiResponse<SavedBottleRecord> cancelSavedBottle(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid SavedBottleCancelRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.cancelSavedBottle(id, request));
    }

    // P0#4：存酒争议受理（disputed 入状态机）。
    @PostMapping("/saved-bottles/{id}/dispute")
    public ApiResponse<SavedBottleRecord> disputeSavedBottle(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid SavedBottleCancelRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.disputeSavedBottle(id, request));
    }

    // 第十八批 AP 段 254-R6：存酒争议不成立，门店主管恢复存酒中（第十八批裁决 58）。
    @PostMapping("/saved-bottles/{id}/dispute-dismissal")
    public ApiResponse<SavedBottleRecord> dismissSavedBottleDispute(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleDisputeDismissRequest request
    ) {
        authorizationService.requirePermission(InventoryService.REMEDY_SUPERVISOR_APPROVE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.dismissSavedBottleDispute(id, request));
    }

    // ── FS-017 存酒作废后对客补存/赔付、门店退出清点通知与交接、责任归属与内部追收（BSM L1072 ①②③④）──
    @PostMapping("/saved-bottles/{id}/remedy")
    public ApiResponse<SavedBottleRemedyRecord> registerSavedBottleRemedy(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRemedyRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.registerSavedBottleRemedy(id, request));
    }

    @GetMapping("/saved-bottles/{id}/remedies")
    public ApiResponse<PageResponse<SavedBottleRemedyRecord>> listSavedBottleRemedies(@PathVariable String id) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        return ApiResponse.ok(service.listSavedBottleRemedies(id));
    }

    /** 赔付方案审批：role=supervisor 核门店主管复核码，role=finance 核财务既有应收应付管理码。 */
    @PostMapping("/saved-bottles/remedies/{id}/approve")
    public ApiResponse<SavedBottleRemedyRecord> approveSavedBottleRemedy(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRemedyActionRequest request
    ) {
        String role = request == null ? null : request.role();
        authorizationService.requirePermission("finance".equals(role)
                ? InventoryService.REMEDY_FINANCE_APPROVE : InventoryService.REMEDY_SUPERVISOR_APPROVE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveSavedBottleRemedy(id, request));
    }

    @PostMapping("/saved-bottles/remedies/{id}/settle")
    public ApiResponse<SavedBottleRemedyRecord> settleSavedBottleRemedy(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRemedyActionRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.settleSavedBottleRemedy(id, request));
    }

    /** 第十八批 AM 段第 241 条 241-R6（BSM:1803；第十八批裁决 55、65、68）：存酒对客赔付发起付款确认，权限同结案。 */
    @PostMapping("/saved-bottles/remedies/{id}/payment-confirmations")
    public ApiResponse<com.complex.platform.finance.PaymentConfirmationService.Confirmation> createSavedBottleRemedyPaymentConfirmation(
            @PathVariable String id,
            @RequestBody com.complex.platform.finance.dto.PaymentConfirmationRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestSavedBottleRemedyPaymentConfirmation(id, request));
    }

    @PostMapping("/saved-bottles/remedies/{id}/advance")
    public ApiResponse<SavedBottleRemedyRecord> advanceSavedBottleRemedyByPlatform(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRemedyActionRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.advanceSavedBottleRemedyByPlatform(id, request));
    }

    @PostMapping("/saved-bottles/remedies/{id}/staff-liability")
    public ApiResponse<SavedBottleRemedyRecord> assignSavedBottleRemedyStaffLiability(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRemedyActionRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.assignSavedBottleRemedyStaffLiability(id, request));
    }

    @PostMapping("/saved-bottles/remedies/{id}/recovery/settle")
    public ApiResponse<SavedBottleRemedyRecord> settleSavedBottleRemedyRecovery(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleRemedyActionRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.settleSavedBottleRemedyRecovery(id, request));
    }

    @PostMapping("/saved-bottles/exit-notice")
    public ApiResponse<SavedBottleExitNoticeResult> noticeSavedBottleExit(
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleExitNoticeRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.noticeSavedBottleExit(request));
    }

    @PostMapping("/saved-bottles/handover")
    public ApiResponse<SavedBottleHandoverRecord> handoverSavedBottlesToPlatform(
            @RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SavedBottleHandoverRequest request
    ) {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.handoverSavedBottlesToPlatform(request));
    }

    @GetMapping("/saved-bottles/handovers")
    public ApiResponse<PageResponse<SavedBottleHandoverRecord>> listSavedBottleHandovers() {
        authorizationService.requirePermission("bar.saved_bottle.manage");
        return ApiResponse.ok(service.listSavedBottleHandovers());
    }

    // ── R5 T6：库存域内高价值复核（saved_bottle_void/damage_report/stock_variance）──
    @GetMapping("/high-value-reviews")
    public ApiResponse<PageResponse<InventoryHighValueReviewRecord>> listHighValueReviews() {
        // 第十八批第 24 条 24-R2：后台高价值复核页门店主管与财务共用——持主管复核码或财务应收应付管理码任一可列
        // （只持财务码者服务层只列存酒库房存货处置单，财务那一道）。
        if (!authorizationService.currentActorHasPermission(InventoryService.REMEDY_FINANCE_APPROVE)) {
            authorizationService.requirePermission(InventoryService.REMEDY_SUPERVISOR_APPROVE);
        }
        return ApiResponse.ok(service.listHighValueReviews());
    }

    @PostMapping("/high-value-reviews/{id}/review")
    public ApiResponse<InventoryHighValueReviewRecord> reviewHighValue(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid HighValueReviewDecisionRequest request
    ) {
        // OBS-13-02：存酒库房存货处置的财务一道（role=finance）核财务应收应付管理码，同赔付方案审批；其余照旧核主管复核码（服务层再按复核对象核一次）。
        authorizationService.requirePermission("finance".equals(request == null ? null : request.role())
                ? InventoryService.REMEDY_FINANCE_APPROVE : InventoryService.REMEDY_SUPERVISOR_APPROVE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reviewHighValue(id, request));
    }

    // ── V108/V126：盘点录入闭环（建盘点单 → 录差异 → 差异复核(approved/rejected) → 查询）。 ──
    @GetMapping("/stocktakes")
    public ApiResponse<PageResponse<StocktakeRecord>> listStocktakes() {
        authorizationService.requirePermission("inventory.stocktake.view");
        return ApiResponse.ok(service.listStocktakes());
    }

    @GetMapping("/stocktakes/{id}")
    public ApiResponse<StocktakeDetailRecord> getStocktake(@PathVariable String id) {
        authorizationService.requirePermission("inventory.stocktake.view");
        StocktakeDetailRecord detail = service.getStocktake(id);
        if (authorizationService.currentActorHasPermission("inventory.cost.view")) {
            return ApiResponse.ok(detail);
        }
        return ApiResponse.ok(new StocktakeDetailRecord(detail.stocktake(),
                detail.variances().stream().map(InventoryVarianceRecord::withoutCosts).toList()));
    }

    @PostMapping("/stocktakes")
    public ApiResponse<StocktakeRecord> createStocktake(@RequestBody @jakarta.validation.Valid CreateStocktakeRequest request) {
        authorizationService.requirePermission("inventory.stocktake.create");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createStocktake(request));
    }

    @PostMapping("/stocktakes/{id}/variances")
    public ApiResponse<InventoryVarianceRecord> recordVariance(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid RecordVarianceRequest request
    ) {
        authorizationService.requirePermission("inventory.stocktake.variance_record");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskVarianceCostForUnauthorized(service.recordVariance(id, request)));
    }

    @PostMapping("/stocktakes/{id}/variances/{vid}/review")
    public ApiResponse<InventoryVarianceRecord> reviewVariance(
            @PathVariable String id,
            @PathVariable String vid,
            @RequestBody @jakarta.validation.Valid ReviewVarianceRequest request
    ) {
        authorizationService.requirePermission("inventory.stocktake.variance_review");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskVarianceCostForUnauthorized(service.reviewVariance(id, vid, request)));
    }

    /** 第十八批 BK 段修复项 F01：结束盘点（核建单权限；还有待复核的差异时 409）。 */
    @PostMapping("/stocktakes/{id}/close")
    public ApiResponse<StocktakeRecord> closeStocktake(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid CloseStocktakeRequest request
    ) {
        authorizationService.requirePermission("inventory.stocktake.create");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.closeStocktake(id, request));
    }

    @PostMapping("/stock-adjustments")
    public ApiResponse<StockAdjustmentRecord> createStockAdjustment(@RequestBody @jakarta.validation.Valid StockAdjustmentRequest request) {
        authorizationService.requirePermission("inventory.stock.adjust");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createStockAdjustment(request));
    }

    @GetMapping("/stock-balances")
    public ApiResponse<PageResponse<StockBalanceView>> listStockBalances() {
        authorizationService.requirePermission("inventory.stock.view");
        return ApiResponse.ok(service.listStockBalances());
    }

    @GetMapping("/stock-batches")
    public ApiResponse<PageResponse<InventoryStockBatchRecord>> listStockBatches() {
        authorizationService.requirePermission("inventory.stock.view");
        return ApiResponse.ok(service.listStockBatches());
    }

    @PostMapping("/stock-batches")
    public ApiResponse<InventoryStockBatchRecord> createStockBatch(@RequestBody @jakarta.validation.Valid InventoryStockBatchRequest request) {
        authorizationService.requirePermission("inventory.stock.batch.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createStockBatch(request));
    }

    @GetMapping("/risk-alerts")
    public ApiResponse<PageResponse<InventoryRiskAlertRecord>> listRiskAlerts() {
        authorizationService.requirePermission("inventory.risk_alert.view");
        return ApiResponse.ok(service.listRiskAlerts());
    }

    @PostMapping("/risk-alerts/scan")
    public ApiResponse<InventoryRiskScanResult> runInventoryRiskScan(@RequestBody @jakarta.validation.Valid InventoryRiskScanRequest request) {
        authorizationService.requirePermission("inventory.risk.scan");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.runInventoryRiskScan(request));
    }

    @GetMapping("/supplier-reconciliations")
    public ApiResponse<PageResponse<SupplierReconciliationRecord>> listSupplierReconciliations() {
        authorizationService.requirePermission("inventory.supplier.reconcile");
        return ApiResponse.ok(service.listSupplierReconciliations());
    }

    @PostMapping("/supplier-reconciliations")
    public ApiResponse<SupplierReconciliationRecord> createSupplierReconciliation(
            @RequestBody @jakarta.validation.Valid SupplierReconciliationRequest request
    ) {
        authorizationService.requirePermission("inventory.supplier.reconcile");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createSupplierReconciliation(request));
    }

    @PostMapping("/stock-in")
    public ApiResponse<StockMovementRecord> createStockIn(@RequestBody @jakarta.validation.Valid StockInRequest request) {
        authorizationService.requirePermission("inventory.stock.move");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskCostForUnauthorized(service.createStockIn(request)));
    }

    @GetMapping("/stock-movements")
    public ApiResponse<PageResponse<StockMovementRecord>> listStockMovements(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        authorizationService.requirePermission("inventory.stock.view");
        return ApiResponse.ok(maskCostsForUnauthorized(service.listStockMovements(page, size)));
    }

    @PostMapping("/stock-movements")
    public ApiResponse<StockMovementRecord> createStockMovement(@RequestBody @jakarta.validation.Valid StockMovementRequest request) {
        authorizationService.requirePermission("inventory.stock.move");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskCostForUnauthorized(service.createStockMovement(request)));
    }

    @PostMapping("/stock-movements/transfer")
    public ApiResponse<StockMovementRecord> transferStockMovement(@RequestBody @jakarta.validation.Valid StockMovementRequest request) {
        authorizationService.requirePermission("inventory.stock.move");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskCostForUnauthorized(service.transferStockMovement(request)));
    }

    // ── V296 成本台账：成本流水分页 + 期间出库成本汇总（分红引擎成本侧取数点）。 ──
    // I-2：成本=内部口径（2026-07-08 内部结算价拍板范式），两端点要求独立高危权限 inventory.cost.view。
    @GetMapping("/cost-ledger")
    public ApiResponse<PageResponse<StockMovementRecord>> listInventoryCostLedger(
            @RequestParam(value = "item_id", required = false) String itemId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        authorizationService.requirePermission("inventory.cost.view");
        return ApiResponse.ok(service.listCostLedger(itemId, page, size));
    }

    @GetMapping("/cost-summary")
    public ApiResponse<InventoryCostSummaryRecord> getInventoryCostSummary(
            @RequestParam("period_start") String periodStart,
            @RequestParam("period_end") String periodEnd,
            @RequestParam(value = "merchant_id", required = false) String merchantId) {
        authorizationService.requirePermission("inventory.cost.view");
        return ApiResponse.ok(service.getCostSummary(merchantId, periodStart, periodEnd));
    }

    // 第十八批 K 段 97-R3（BSM:1168「记录吧台售卖后的酒水消耗，支持按杯、按瓶、按套餐或其他形式统计」）：期间吧台消耗统计。
    @GetMapping("/bar-consumption-stats")
    public ApiResponse<java.util.List<BarConsumptionStatRecord>> listBarConsumptionStats(
            @RequestParam(value = "period_start", required = false) String periodStart,
            @RequestParam(value = "period_end", required = false) String periodEnd) {
        authorizationService.requirePermission("inventory.stock.view");
        return ApiResponse.ok(service.listBarConsumptionStats(periodStart, periodEnd));
    }

    // I-2(V296)：无 inventory.cost.view 权限的调用方，库存流水响应成本列脱敏置 null（店员端/终端不可见）。
    // ── P0-A/GAP-07 供应商联系人手机号展示脱敏（V339）。同上 cost 脱敏范式，放 controller 层。 ──
    private InventorySupplierRecord maskSupplierPhoneForUnauthorized(InventorySupplierRecord record) {
        if (record == null || viewPhonePlaintext(java.util.stream.Stream.of(record.contactPhone()))) {
            return record;
        }
        return record.withMaskedPhone();
    }

    private PageResponse<InventorySupplierRecord> maskSupplierPhonesForUnauthorized(
            PageResponse<InventorySupplierRecord> page) {
        if (viewPhonePlaintext(page.items().stream().map(InventorySupplierRecord::contactPhone))) {
            return page;
        }
        return new PageResponse<>(page.items().stream().map(InventorySupplierRecord::withMaskedPhone).toList(),
                page.page(), page.pageSize(), page.total());
    }

    // M723-F06（操作员 2026-10-03：敏感明文「算用掉，看一次扣一次」）：持有明文码、且这次响应里确有非空电话，才核验明文码并返回明文
    // ——单次来源在这里消耗，长期来源不产生消耗；否则返回掩码、不碰明文码。一次响应只核一次（列表按整页判断）。
    private boolean viewPhonePlaintext(java.util.stream.Stream<String> phones) {
        if (phones.noneMatch(phone -> phone != null && !phone.isBlank())
                || !authorizationService.currentActorHasPermission(PhoneMask.VIEW_PLAINTEXT_PERMISSION)) {
            return false;
        }
        authorizationService.requirePermission(PhoneMask.VIEW_PLAINTEXT_PERMISSION);
        // 本请求只是返回第一次的结果、新用掉的单次来源会被回滚（不算用掉）时不给明文
        return !com.complex.platform.common.idempotency.IdempotentReplayContext.replayDiscardsConsumption();
    }

    private StockMovementRecord maskCostForUnauthorized(StockMovementRecord record) {
        if (record == null || authorizationService.currentActorHasPermission("inventory.cost.view")) {
            return record;
        }
        return record.withoutCosts();
    }

    // 第十八批 BK 段复核修复（PGM:660「……没有相应价格权限的商户人员不得查看。系统自动使用某个价格完成计算，不代表当前操作人取得查看或修改权限。」；
    // ENUM:235；BSM:588）：盘点差异金额可由系统按当前平均进货价估算，不持 inventory.cost.view 的读者隐去（盘点单详情、登记差异、复核三处响应），
    // 估算、复核、过账仍按真实金额。
    private InventoryVarianceRecord maskVarianceCostForUnauthorized(InventoryVarianceRecord record) {
        if (record == null || authorizationService.currentActorHasPermission("inventory.cost.view")) {
            return record;
        }
        return record.withoutCosts();
    }

    private PageResponse<StockMovementRecord> maskCostsForUnauthorized(PageResponse<StockMovementRecord> page) {
        if (authorizationService.currentActorHasPermission("inventory.cost.view")) {
            return page;
        }
        return new PageResponse<>(
                page.items().stream().map(StockMovementRecord::withoutCosts).toList(),
                page.page(), page.pageSize(), page.total());
    }

    @PostMapping("/stock-movements/{movement_type}")
    public ApiResponse<?> createTypedStockMovement(
            @PathVariable("movement_type") String movementType,
            @RequestBody @jakarta.validation.Valid StockMovementRequest request
    ) {
        authorizationService.requirePermission("inventory.stock.move");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        // FS-018 R1：报损族（damage/loss/waste）统一进入既有高价值复核流程——与 /stock-adjustments 同一实现：
        // 命中高价值返回 pending_review 调整单 + 建复核单（需照片+视频双证据），主管批准后才扣减；非高价值即时调整并补流水。
        // BSM L1183/L1196/L2016、ENUM L164。
        if (InventoryStockMovementService.TYPED_DAMAGE_FAMILY.contains(movementType)) {
            return ApiResponse.ok(service.createStockAdjustment(StockAdjustmentRequest.fromTypedMovement(movementType, request), "inventory.stock.move"));
        }
        return ApiResponse.ok(maskCostForUnauthorized(service.createTypedStockMovement(movementType, request)));
    }

    @GetMapping("/suppliers")
    // M723-F06：明文联系电话看一次扣一次（操作员 2026-10-03）；业务读权限照旧不扣
    @com.complex.platform.access.ConsumesSingleUseGrant(PhoneMask.VIEW_PLAINTEXT_PERMISSION)
    public ApiResponse<PageResponse<InventorySupplierRecord>> listInventorySuppliers() {
        authorizationService.requirePermission("inventory.supplier.view");
        return ApiResponse.ok(maskSupplierPhonesForUnauthorized(service.listInventorySuppliers()));
    }

    @PostMapping("/suppliers")
    public ApiResponse<InventorySupplierRecord> createInventorySupplier(@RequestBody @jakarta.validation.Valid InventorySupplierRequest request) {
        authorizationService.requirePermission("inventory.supplier.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskSupplierPhoneForUnauthorized(service.createInventorySupplier(request)));
    }

    // ── V277 跨主体流转:供货主体 + 流转单 ──
    @GetMapping("/supply-entities")
    public ApiResponse<PageResponse<SupplyEntityRecord>> listSupplyEntities() {
        return ApiResponse.ok(service.listSupplyEntities());
    }

    @PostMapping("/supply-entities")
    public ApiResponse<SupplyEntityRecord> createSupplyEntity(@RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.SupplyEntityRequest request) {
        authorizationService.requirePermission("inventory.supply_entity.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createSupplyEntity(request));
    }

    @GetMapping("/transfer-orders")
    public ApiResponse<PageResponse<InventoryTransferOrderRecord>> listTransferOrders() {
        return ApiResponse.ok(service.listTransferOrders());
    }

    @GetMapping("/transfer-orders/{order_id}")
    public ApiResponse<InventoryTransferOrderRecord> getTransferOrder(@PathVariable("order_id") String orderId) {
        return ApiResponse.ok(service.getTransferOrder(orderId));
    }

    @PostMapping("/transfer-orders")
    public ApiResponse<InventoryTransferOrderRecord> createTransferOrder(@RequestBody @jakarta.validation.Valid com.complex.platform.inventory.dto.CreateTransferOrderRequest request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createTransferOrder(request));
    }

    @PostMapping("/transfer-orders/{order_id}/ship")
    @com.complex.platform.access.IdempotencyKeyFromPath("order_id") // M724-F06：服务层把单号当提交编号；重复提交返回第一次的结果并提示已完成
    public ApiResponse<InventoryTransferOrderRecord> shipTransferOrder(
            @PathVariable("order_id") String orderId,
            // FS-019：借用单发货＝借出方交货扫码（scanned_trace_codes），借出时间取此刻；其余单无请求体。
            @RequestBody(required = false) com.complex.platform.inventory.dto.ReceiveTransferRequest request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        return ApiResponse.ok(service.shipTransferOrder(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/receive")
    public ApiResponse<InventoryTransferOrderRecord> receiveTransferOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.ReceiveTransferRequest request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.receiveTransferOrder(orderId, request));
    }

    // ── FS-011 门店要货（供货调拨）九态：门店提交、草稿改单、供货主体审核、拣配、送达待签收（出库沿用 /ship，签收沿用 /receive）。 ──
    @PostMapping("/transfer-orders/{order_id}/submit")
    public ApiResponse<InventoryTransferOrderRecord> submitTransferOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.Step request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.submit(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/lines")
    public ApiResponse<InventoryTransferOrderRecord> editTransferOrderDraft(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.DraftLines request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.editDraft(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/supplier-review")
    public ApiResponse<InventoryTransferOrderRecord> supplierReviewTransferOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.SupplierReview request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.supplierReview(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/pick")
    public ApiResponse<InventoryTransferOrderRecord> pickTransferOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.Step request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.pick(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/deliver")
    public ApiResponse<InventoryTransferOrderRecord> deliverTransferOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.Step request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.deliver(orderId, request));
    }

    // ── FS-011 门店要货差异处理：签收结果与登记查询、凭交接证据登记（退回验收/损失/补发/货款调整）、财务复核。 ──
    @GetMapping("/transfer-orders/{order_id}/dispositions")
    public ApiResponse<java.util.Map<String, Object>> getTransferOrderFulfillment(@PathVariable("order_id") String orderId) {
        authorizationService.requirePermission("inventory.transfer_order.view");
        return ApiResponse.ok(transferFlow.fulfillment(orderId));
    }

    @PostMapping("/transfer-orders/{order_id}/dispositions")
    public ApiResponse<java.util.Map<String, Object>> registerTransferDisposition(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.Disposition request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.registerDisposition(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/dispositions/{disposition_id}/review")
    public ApiResponse<java.util.Map<String, Object>> reviewTransferDisposition(
            @PathVariable("order_id") String orderId,
            @PathVariable("disposition_id") String dispositionId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.SupplierReview request) {
        authorizationService.requirePermission(InventoryTransferFlowService.FINANCE_REVIEW);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.reviewDisposition(orderId, dispositionId, request));
    }

    // ── FS-019 借用归还 / 无法归还：借出方收货扫码按行登记归还；无法归还经双方确认、主管与财务复核，借出方登记实物处置完成。 ──
    @PostMapping("/transfer-orders/{order_id}/return")
    public ApiResponse<InventoryTransferOrderRecord> returnTransferOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.ReturnTransferRequest request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.returnTransferOrder(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/unreturnable")
    public ApiResponse<java.util.Map<String, Object>> registerTransferUnreturnable(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.Disposition request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.registerUnreturnable(orderId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/dispositions/{disposition_id}/confirm")
    public ApiResponse<java.util.Map<String, Object>> confirmTransferUnreturnable(
            @PathVariable("order_id") String orderId,
            @PathVariable("disposition_id") String dispositionId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.Step request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.confirmUnreturnable(orderId, dispositionId, request));
    }

    @PostMapping("/transfer-orders/{order_id}/dispositions/{disposition_id}/disposal-completed")
    public ApiResponse<java.util.Map<String, Object>> completeTransferDisposal(
            @PathVariable("order_id") String orderId,
            @PathVariable("disposition_id") String dispositionId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.TransferFlowRequests.Step request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(transferFlow.completeDisposal(orderId, dispositionId, request));
    }

    // ── V277 借调取消(AUD-002/003)：新建的借调单可取消，已发货不能直接取消（FS-011）。 ──

    @PostMapping("/transfer-orders/{order_id}/cancel")
    public ApiResponse<InventoryTransferOrderRecord> cancelTransferOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) com.complex.platform.inventory.dto.ReceiveTransferRequest request) {
        authorizationService.requirePermission("inventory.transfer_order.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.cancelTransferOrder(orderId, request));
    }

    // ── V128 / REQ-39：溯源码主数据 CRUD（贴码登记 → 出库打印 → 责任链查询/列表）。 ──
    @GetMapping("/trace-codes")
    public ApiResponse<PageResponse<InventoryTraceCodeRecord>> listTraceCodes() {
        authorizationService.requirePermission("inventory.trace_code.view");
        return ApiResponse.ok(service.listTraceCodes());
    }

    @GetMapping("/trace-codes/{id}")
    public ApiResponse<InventoryTraceCodeRecord> getTraceCode(@PathVariable String id) {
        authorizationService.requirePermission("inventory.trace_code.view");
        return ApiResponse.ok(service.getTraceCode(id));
    }

    @PostMapping("/trace-codes")
    public ApiResponse<InventoryTraceCodeRecord> registerTraceCode(@RequestBody @jakarta.validation.Valid RegisterTraceCodeRequest request) {
        authorizationService.requirePermission("inventory.trace_code.register");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.registerTraceCode(request));
    }

    @PostMapping("/trace-codes/{id}/print")
    public ApiResponse<InventoryTraceCodeRecord> printTraceCode(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid PrintTraceCodeRequest request
    ) {
        authorizationService.requirePermission("inventory.trace_code.print");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.printTraceCode(id, request));
    }

    @PostMapping("/trace-codes/scan-handover")
    public ApiResponse<TraceHandoverRecord> scanTraceCodeHandover(@RequestBody @jakarta.validation.Valid VerificationRequest request) {
        authorizationService.requirePermission("inventory.handover.scan");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.scanTraceCodeHandover(request));
    }

    @PostMapping("/trace-handovers")
    public ApiResponse<TraceHandoverChainView> createTraceHandover(@RequestBody @jakarta.validation.Valid TraceHandoverCreateRequest request) {
        authorizationService.requirePermission("inventory.handover.scan");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createTraceHandover(request));
    }

    @PostMapping("/trace-handovers/{id}/scan-segment")
    public ApiResponse<TraceHandoverChainView> scanTraceSegment(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid TraceScanSegmentRequest request
    ) {
        authorizationService.requirePermission("inventory.handover.scan");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.scanTraceSegment(id, request));
    }

    @PostMapping("/trace-handovers/{id}/robot-report")
    public ApiResponse<TraceHandoverChainView> reportRobotSegment(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid TraceRobotReportRequest request
    ) {
        authorizationService.requirePermission("inventory.handover.scan");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reportRobotSegment(id, request));
    }

    @PostMapping("/trace-handovers/exceptions/{id}/review")
    public ApiResponse<TraceHandoverExceptionRecord> reviewException(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid TraceExceptionReviewRequest request
    ) {
        authorizationService.requirePermission("inventory.handover.review");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reviewException(id, request));
    }

    // 第十八批 F 段第 14 条 14-R2（BSM:1201）：按溯源码查交接单、交接链视图（原扫码五段、异常、人工补录并列）、缺段人工补录。
    @GetMapping("/trace-handovers")
    public ApiResponse<java.util.List<TraceHandoverRecord>> listTraceHandovers(@RequestParam("trace_code") String traceCode) {
        authorizationService.requirePermission("inventory.handover.scan");
        return ApiResponse.ok(service.listTraceHandovers(traceCode));
    }

    @GetMapping("/trace-handovers/{id}")
    public ApiResponse<TraceHandoverChainView> getTraceHandover(@PathVariable String id) {
        authorizationService.requirePermission("inventory.handover.scan");
        return ApiResponse.ok(service.getTraceHandover(id));
    }

    /** 第十八批 K 段第 94 条 94-R1（BSM:1197「出库须同时核验订单和物品码」）：库管出库前按溯源码列可出库的酒吧订单。 */
    @GetMapping("/trace-codes/{id}/outbound-orders")
    public ApiResponse<java.util.List<TraceOutboundOrderRecord>> listTraceCodeOutboundOrders(@PathVariable String id) {
        authorizationService.requirePermission("inventory.handover.scan");
        return ApiResponse.ok(service.listTraceOutboundOrders(id));
    }

    @PostMapping("/trace-handovers/{id}/segments/{segment}/backfill")
    public ApiResponse<com.complex.platform.evidence.ManualBackfillService.Backfill> backfillTraceHandoverSegment(
            @PathVariable String id,
            @PathVariable String segment,
            @RequestBody com.complex.platform.evidence.ManualBackfillService.Request request
    ) {
        authorizationService.requirePermission("inventory.handover.scan");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.submitStepBackfill(id, segment, request));
    }

    // ── R5 T6：供应合同三模式 ──────────────────────────────────────────────────
    @GetMapping("/supply-contracts")
    public ApiResponse<PageResponse<SupplyContractRecord>> listSupplyContracts() {
        return ApiResponse.ok(supplyContractService.listSupplyContracts());
    }

    @PostMapping("/supply-contracts")
    public ApiResponse<SupplyContractRecord> createSupplyContract(@RequestBody @jakarta.validation.Valid SupplyContractCreateRequest request) {
        authorizationService.requirePermission("inventory.supply_contract.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(supplyContractService.createSupplyContract(request));
    }

    @PostMapping("/supply-contracts/{id}/approve")
    public ApiResponse<SupplyContractRecord> approveSupplyContract(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid SupplyContractApproveRequest request
    ) {
        authorizationService.requirePermission("inventory.supply_contract.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(supplyContractService.approveSupplyContract(id, request));
    }

    // ── R5 T6：结构化库房 ─────────────────────────────────────────────────────
    @GetMapping("/warehouses")
    public ApiResponse<PageResponse<WarehouseRecord>> listWarehouses() {
        authorizationService.requirePermission("inventory.warehouse.manage");
        return ApiResponse.ok(warehouseService.listWarehouses());
    }

    @PostMapping("/warehouses")
    public ApiResponse<WarehouseRecord> createWarehouse(@RequestBody @jakarta.validation.Valid WarehouseCreateRequest request) {
        authorizationService.requirePermission("inventory.warehouse.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(warehouseService.createWarehouse(request));
    }

    /** 第十八批 M 段第 119 条 119-R1（BSM:1936「……库房、库位……都要先在基础管理中定义清楚。」）：库位主数据，列表与新建同库房管理权限。 */
    @GetMapping("/warehouse-locations")
    public ApiResponse<PageResponse<WarehouseLocationRecord>> listWarehouseLocations() {
        authorizationService.requirePermission("inventory.warehouse.manage");
        return ApiResponse.ok(warehouseService.listLocations());
    }

    @PostMapping("/warehouse-locations")
    public ApiResponse<WarehouseLocationRecord> createWarehouseLocation(
            @RequestBody(required = false) com.complex.platform.inventory.dto.WarehouseLocationCreateRequest request) {
        authorizationService.requirePermission("inventory.warehouse.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(warehouseService.createLocation(request));
    }

    /** 第十八批 C 段第 17 条（BSM 第 1065 行）：登记吧台是否配有出酒量采集设备。 */
    @PutMapping("/warehouses/{id}/pour-device")
    public ApiResponse<WarehouseRecord> setWarehousePourDevice(@PathVariable String id,
            @RequestBody(required = false) com.complex.platform.inventory.dto.WarehousePourDeviceRequest request) {
        authorizationService.requirePermission("inventory.warehouse.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(warehouseService.setPourDevice(id, request));
    }

    // ── P1#18：供应商资质（进货查验） ─────────────────────────────────────────────
    @GetMapping("/supplier-qualifications")
    public ApiResponse<PageResponse<SupplierQualificationRecord>> listSupplierQualifications(
            @RequestParam(name = "supplier_id", required = false) String supplierId
    ) {
        authorizationService.requirePermission("inventory.supplier.qualification.manage");
        return ApiResponse.ok(supplierQualificationService.listQualifications(supplierId));
    }

    @PostMapping("/supplier-qualifications")
    public ApiResponse<SupplierQualificationRecord> createSupplierQualification(
            @RequestBody @jakarta.validation.Valid SupplierQualificationRequest request
    ) {
        authorizationService.requirePermission("inventory.supplier.qualification.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(supplierQualificationService.createQualification(request));
    }

    // ── P1#18：供应商结算多档/账期 ────────────────────────────────────────────────
    @GetMapping("/supplier-settlement-methods")
    public ApiResponse<PageResponse<SupplierSettlementMethodRecord>> listSupplierSettlementMethods(
            @RequestParam(name = "supplier_id", required = false) String supplierId
    ) {
        authorizationService.requirePermission("inventory.supplier.settlement.manage");
        return ApiResponse.ok(supplierQualificationService.listSettlementMethods(supplierId));
    }

    @PostMapping("/supplier-settlement-methods")
    public ApiResponse<SupplierSettlementMethodRecord> createSupplierSettlementMethod(
            @RequestBody @jakarta.validation.Valid SupplierSettlementMethodRequest request
    ) {
        authorizationService.requirePermission("inventory.supplier.settlement.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(supplierQualificationService.createSettlementMethod(request));
    }
}
