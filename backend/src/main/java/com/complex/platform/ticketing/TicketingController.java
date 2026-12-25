package com.complex.platform.ticketing;

// 文件版本：V0.13

import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.complex.platform.ticketing.dto.ConfirmTicketOrderPaymentRequest;
import com.complex.platform.ticketing.dto.EntitlementTemplateRequest;
import com.complex.platform.ticketing.dto.EntitlementTemplateArchiveRequest;
import com.complex.platform.ticketing.dto.EntitlementTemplateDeleteRequest;
import com.complex.platform.ticketing.dto.EntitlementTemplateDeleteApprovalRequest;
import com.complex.platform.ticketing.dto.StatusChangeRequest;
import com.complex.platform.ticketing.dto.TicketIssueRequest;
import com.complex.platform.ticketing.dto.TicketOrderRequest;
import com.complex.platform.ticketing.dto.QrRefreshConfigRequest;
import com.complex.platform.ticketing.dto.TicketPriceRuleRequest;
import com.complex.platform.ticketing.dto.TicketRefundRequest;
import com.complex.platform.ticketing.dto.TicketTypeEntitlementRequest;
import com.complex.platform.ticketing.dto.TicketTypePublishRequest;
import com.complex.platform.ticketing.dto.TicketTypeRequest;
import com.complex.platform.ticketing.dto.VerificationAnomalyResolveRequest;
import com.complex.platform.ticketing.dto.VerificationRequest;
import com.complex.platform.ticketing.dto.VerificationReverseRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TicketingController {

    private final TicketingService service;
    private final AuthorizationService authorizationService;
    private final TicketTypeSaleService saleService;
    // 第十八批 BP 段 354-R1、354-R2：票种各写入口的商户与经营域范围闸（requirePermission 之后、幂等之前）。
    private final TicketTypeWriteScope writeScope;
    // 第十八批 DP 段第 512 条 512-R1：提交上架或改动后随响应带回待审版本的逐票超池明细。
    private final TicketTypeRuleVersionService ruleVersions;

    public TicketingController(TicketingService service, AuthorizationService authorizationService,
            TicketTypeSaleService saleService, TicketTypeWriteScope writeScope, TicketTypeRuleVersionService ruleVersions) {
        this.service = service;
        this.authorizationService = authorizationService;
        this.saleService = saleService;
        this.writeScope = writeScope;
        this.ruleVersions = ruleVersions;
    }

    /**
     * 第十八批 DP 段第 512 条 512-R1（2026-12-10 18DP 控制席判定第 1 点）：提交上架或改动的响应＝票种（键不变）另带逐票超池明细 pool_overflow，
     * 没有为空表；512-R4 另带待审版本编号 pending_rule_version_id（没有待审版本为空），页面凭它当场提交超池审批申请。
     */
    public record PublishedTicketType(@com.fasterxml.jackson.annotation.JsonUnwrapped TicketTypeRecord ticketType, String pendingRuleVersionId,
                                      java.util.List<PassPoolFloorPort.OverflowLine> poolOverflow) {
    }

    @GetMapping("/ticketing/ticket-types")
    public ApiResponse<PageResponse<TicketTypeRecord>> listTicketTypes(
            @RequestParam(name = "includeArchived", required = false, defaultValue = "false") boolean includeArchived) {
        authorizationService.requirePermission("ticket.product.view");
        return ApiResponse.ok(service.listTicketTypes(includeArchived));
    }

    @PostMapping("/ticketing/ticket-types/{id}/archive")
    public ApiResponse<TicketTypeRecord> archiveTicketType(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogArchiveRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.archiveTicketType(id, request));
    }

    @PostMapping("/ticketing/ticket-types/{id}/unarchive")
    public ApiResponse<TicketTypeRecord> unarchiveTicketType(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogArchiveRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.unarchiveTicketType(id, request));
    }

    @PostMapping("/ticketing/ticket-types/{id}/delete-request")
    public ApiResponse<TicketTypeRecord> requestDeleteTicketType(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogDeleteRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestDeleteTicketType(id, request));
    }

    @PostMapping("/ticketing/ticket-types/{id}/delete-approve")
    public ApiResponse<TicketTypeDeleteDecision> approveDeleteTicketType(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogDeleteApprovalRequest request) {
        authorizationService.requirePermission("ticket.type.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveDeleteTicketType(id, request));
    }

    @PostMapping("/ticketing/ticket-types")
    public ApiResponse<TicketTypeRecord> createTicketType(@RequestBody @jakarta.validation.Valid TicketTypeRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireCreate(request == null ? null : request.barId());
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createTicketType(request));
    }

    // #172(2026-07-19 拍板)：全场统一动态码刷新间隔（读/改），出示验证类二维码全场一套设置。
    @GetMapping("/ticketing/qr-refresh-config")
    public ApiResponse<QrRefreshConfigResponse> getQrRefreshConfig() {
        authorizationService.requirePermission("ticket.product.view");
        return ApiResponse.ok(service.getQrRefreshConfig());
    }

    @PutMapping("/ticketing/qr-refresh-config")
    public ApiResponse<QrRefreshConfigResponse> updateQrRefreshConfig(
            @RequestBody @jakarta.validation.Valid QrRefreshConfigRequest request) {
        authorizationService.requireConfigScope("ticket.product.manage", "二维码刷新间隔全国通用，要有全部项目范围的授权");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.updateQrRefreshConfig(request));
    }

    /**
     * 第十八批 AJ 段 236-R3：跨域组合通票首次发布提交项目之上的平台权限审批（带最终审批人），返回仍为草稿、获批即上架；第十八批 BP 段 300-R1
     * （第十八批裁决 74）起未挂酒吧的域内票同，最终审批人为对应域主管公司的人。
     */
    @PostMapping("/ticketing/ticket-types/{id}/publish")
    public ApiResponse<PublishedTicketType> publishTicketType(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid TicketTypePublishRequest request
    ) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        TicketTypeRecord saved = service.publishTicketType(id, request);
        return ApiResponse.ok(new PublishedTicketType(saved, ruleVersions.findOpen(id).filter(open -> "pending_review".equals(open.status()))
                .map(TicketTypeRuleVersionView::id).orElse(null), ruleVersions.pendingPoolOverflow(id)));
    }

    @GetMapping("/ticketing/price-rules")
    public ApiResponse<PageResponse<TicketPriceRuleRecord>> listTicketPriceRules(
            @RequestParam(name = "includeArchived", required = false, defaultValue = "false") boolean includeArchived) {
        authorizationService.requirePermission("ticket.price_variant.view");
        return ApiResponse.ok(service.listTicketPriceRules(includeArchived));
    }

    @PostMapping("/ticketing/price-rules/{id}/archive")
    public ApiResponse<TicketPriceRuleRecord> archivePriceRule(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogArchiveRequest request) {
        authorizationService.requirePermission("ticket.price_variant.manage");
        writeScope.requirePriceRule(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.archivePriceRule(id, request));
    }

    @PostMapping("/ticketing/price-rules/{id}/unarchive")
    public ApiResponse<TicketPriceRuleRecord> unarchivePriceRule(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogArchiveRequest request) {
        authorizationService.requirePermission("ticket.price_variant.manage");
        writeScope.requirePriceRule(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.unarchivePriceRule(id, request));
    }

    @PostMapping("/ticketing/price-rules/{id}/delete-request")
    public ApiResponse<TicketPriceRuleRecord> requestDeletePriceRule(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogDeleteRequest request) {
        authorizationService.requirePermission("ticket.price_variant.manage");
        writeScope.requirePriceRule(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestDeletePriceRule(id, request));
    }

    @PostMapping("/ticketing/price-rules/{id}/delete-approve")
    public ApiResponse<TicketPriceRuleDeleteDecision> approveDeletePriceRule(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogDeleteApprovalRequest request) {
        authorizationService.requirePermission("ticket.price_rule.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveDeletePriceRule(id, request));
    }

    @PostMapping("/ticketing/distribution-merchant-rates")
    public ApiResponse<TicketDistributionMerchantRateRecord> createDistributionMerchantRate(
            @RequestBody @jakarta.validation.Valid com.complex.platform.ticketing.dto.TicketDistributionMerchantRateRequest request) {
        authorizationService.requirePermission("ticket.price_variant.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createDistributionMerchantRate(request));
    }

    @PostMapping("/ticketing/price-rules")
    public ApiResponse<TicketPriceRuleRecord> createTicketPriceRule(@RequestBody @jakarta.validation.Valid TicketPriceRuleRequest request) {
        authorizationService.requirePermission("ticket.price_variant.manage");
        writeScope.requirePricing(request == null ? null : request.ticketTypeId());
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createTicketPriceRule(request));
    }


    @GetMapping("/ticketing/dynamic-pricing-rules")
    public ApiResponse<PageResponse<TicketDynamicPricingRuleRecord>> listDynamicPricingRules() {
        authorizationService.requirePermission("ticket.dynamic_pricing.view");
        return ApiResponse.ok(service.listDynamicPricingRules());
    }

    @PostMapping("/ticketing/dynamic-pricing-rules")
    public ApiResponse<TicketDynamicPricingRuleRecord> createDynamicPricingRule(
            @RequestBody @jakarta.validation.Valid TicketDynamicPricingRuleRequest request
    ) {
        authorizationService.requirePermission("ticket.dynamic_pricing.manage");
        writeScope.requirePricing(request == null ? null : request.ticketTypeId());
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createDynamicPricingRule(request));
    }

    @PostMapping("/ticketing/dynamic-pricing-rules/{id}/publish")
    public ApiResponse<TicketDynamicPricingRuleRecord> publishDynamicPricingRule(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.dynamic_pricing.publish");
        writeScope.requireDynamicRule(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.publishDynamicPricingRule(id, request));
    }

    @PostMapping("/ticketing/dynamic-pricing/simulations")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant // M723：价格仿真不扣单次授权（操作员 2026-10-04：价格仿真不算用掉）
    public ApiResponse<TicketDynamicPricingSimulationResponse> simulateDynamicPricing(
            @RequestBody @jakarta.validation.Valid TicketDynamicPricingSimulationRequest request
    ) {
        authorizationService.requirePermission("ticket.dynamic_pricing.simulate");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.simulateDynamicPricing(request));
    }

    @GetMapping("/ticketing/entitlement-templates")
    public ApiResponse<PageResponse<EntitlementTemplateRecord>> listEntitlementTemplates(
            @RequestParam(name = "includeArchived", required = false, defaultValue = "false") boolean includeArchived) {
        authorizationService.requirePermission("ticket.entitlement.view");
        return ApiResponse.ok(service.listEntitlementTemplates(includeArchived));
    }

    @PostMapping("/ticketing/entitlement-templates/{id}/archive")
    public ApiResponse<EntitlementTemplateRecord> archiveEntitlementTemplate(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid EntitlementTemplateArchiveRequest request) {
        authorizationService.requirePermission("ticket.entitlement.manage");
        writeScope.requireTemplate(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.archiveEntitlementTemplate(id, request));
    }

    @PostMapping("/ticketing/entitlement-templates/{id}/unarchive")
    public ApiResponse<EntitlementTemplateRecord> unarchiveEntitlementTemplate(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid EntitlementTemplateArchiveRequest request) {
        authorizationService.requirePermission("ticket.entitlement.manage");
        writeScope.requireTemplate(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.unarchiveEntitlementTemplate(id, request));
    }

    @PostMapping("/ticketing/entitlement-templates/{id}/delete-request")
    public ApiResponse<EntitlementTemplateRecord> requestDeleteEntitlementTemplate(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid EntitlementTemplateDeleteRequest request) {
        authorizationService.requirePermission("ticket.entitlement.manage");
        writeScope.requireTemplate(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestDeleteEntitlementTemplate(id, request));
    }

    @PostMapping("/ticketing/entitlement-templates/{id}/delete-approve")
    public ApiResponse<EntitlementTemplateDeleteDecision> approveDeleteEntitlementTemplate(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid EntitlementTemplateDeleteApprovalRequest request) {
        authorizationService.requirePermission("ticket.entitlement.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveDeleteEntitlementTemplate(id, request));
    }

    @PostMapping("/ticketing/entitlement-templates")
    public ApiResponse<EntitlementTemplateRecord> createEntitlementTemplate(@RequestBody @jakarta.validation.Valid EntitlementTemplateRequest request) {
        authorizationService.requirePermission("ticket.entitlement.manage");
        writeScope.requireTemplateMerchant(request == null ? null : request.merchantId());
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createEntitlementTemplate(request));
    }

    /**
     * V369 票种定价核算（业务 HTML:741）：各业态票面原价合计 × 票种折扣 = 系统算出售价，
     * 与运营填的售价差多少、后台允许差多少、超没超、凑整该填哪个数。建票/改票页据此实时提示。
     */
    @GetMapping("/ticketing/ticket-types/{id}/price-check")
    public ApiResponse<TicketTypePriceCheck> ticketTypePriceCheck(@PathVariable("id") String id) {
        authorizationService.requirePermission("ticket.product.view");
        return ApiResponse.ok(service.ticketTypePriceCheck(id));
    }

    /** 第十八批 DL 段 JDL-24（规矩 36）：当前账号能给哪些酒吧的单一酒吧门票定价（第 615 条定价闸同一判断），供页面预先变灰；只读、无副作用。 */
    @GetMapping("/ticketing/pricing-scope")
    public ApiResponse<TicketTypeWriteScope.PricingScope> getTicketPricingScope() {
        authorizationService.requirePermission("ticket.product.view");
        return ApiResponse.ok(writeScope.pricingScope());
    }

    /** V369 改票种售价／折扣：保存当场比对允许误差，超出即拒（不等到发布才报错）。 */
    @PutMapping("/ticketing/ticket-types/{id}/pricing")
    public ApiResponse<TicketTypeRecord> updateTicketTypePricing(
            @PathVariable("id") String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.ticketing.dto.TicketTypePricingRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requirePricing(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.updateTicketTypePricing(id, request));
    }

    /** S5 票面赠酒清单：该票种各酒吧分别赠几杯（售票时要写明票面，业务 HTML §通票赠酒按酒吧分配）。 */
    @GetMapping("/ticketing/ticket-types/{id}/gift-coverage")
    public ApiResponse<PageResponse<TicketTypeGiftCoverageRow>> listTicketTypeGiftCoverage(
            @PathVariable("id") String id) {
        authorizationService.requirePermission("ticket.product.view");
        return ApiResponse.ok(service.listGiftCoverage(id));
    }

    /** 第十八批 AJ 段 236-R3 票种规则版本（未挂酒吧的票，第十八批 BP 段 300-R1 起含域内票）：各版三档价、折扣、权益组成、凑整差额与各域分摊，新版在前。 */
    @GetMapping("/ticketing/ticket-types/{id}/rule-versions")
    public ApiResponse<PageResponse<TicketTypeRuleVersionView>> listTicketTypeRuleVersions(@PathVariable("id") String id) {
        authorizationService.requirePermission("ticket.product.view");
        return ApiResponse.ok(service.listTicketTypeRuleVersions(id));
    }

    /** 第十八批 AJ 段 236-R7（第十八批裁决 61）：撤回票种规则草稿版或待审提交（待审的同时作废复核单），现表不变、旧版照卖。 */
    @PostMapping("/ticketing/ticket-types/{id}/rule-versions/withdraw")
    public ApiResponse<TicketTypeRuleVersionView> withdrawTicketTypeRuleVersion(
            @PathVariable("id") String id, @RequestBody @jakarta.validation.Valid TicketCatalogArchiveRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.withdrawTicketTypeRuleVersion(id, request));
    }

    /** 第十八批 AW 段 295-R1（BSM:785「要让某一个票种可以退款，必须逐个票种单独开启，每次开启都须经高敏权限审批并留痕」）：申请开启该票种可退。 */
    @PostMapping("/ticketing/ticket-types/{id}/refundable-enable-requests")
    public ApiResponse<TicketRefundableEnableService.TicketRefundableEnableResult> requestTicketRefundableEnable(
            @PathVariable("id") String id, @RequestBody TicketRefundableEnableService.Request request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestTicketRefundableEnable(id, request));
    }

    /** 第十八批 AH 段 215-R2 票种最低赠酒杯数（ENUM:34「按票种可配，出厂默认 1 杯，须同时配置上下限」）。 */
    @GetMapping("/ticketing/ticket-types/{id}/min-gift-cups")
    public ApiResponse<TicketTypeGiftFloor> getTicketTypeMinGiftCups(@PathVariable("id") String id) {
        authorizationService.requirePermission("ticket.product.view");
        return ApiResponse.ok(service.getGiftFloor(id));
    }

    /** 215-R2 改票种最低赠酒杯数：杯数与下限、上限同时填写；已上架通票跌破即退回草稿。 */
    @PutMapping("/ticketing/ticket-types/{id}/min-gift-cups")
    public ApiResponse<TicketTypeGiftFloor> configureTicketTypeMinGiftCups(
            @PathVariable("id") String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.ticketing.dto.TicketTypeGiftFloorRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.configureGiftFloor(id, request));
    }

    /** 第十八批 AW 段 299-R1（ENUM:30「暂停售卖（临时停止售卖）」「待启用」「已结束」）：票种售卖设置（暂停售卖、开售与停售时间，整体替换）。 */
    @PutMapping("/ticketing/ticket-types/{id}/sale-settings")
    public ApiResponse<TicketTypeRecord> updateTicketTypeSaleSettings(
            @PathVariable("id") String id,
            @RequestBody com.complex.platform.ticketing.dto.TicketTypeSaleSettingsRequest request) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireWrite(id);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(saleService.updateSaleSettings(id, request));
    }

    // 批10/E：原「改虚拟权益签约价」端点(配置中心批5/PR#274)已下线——内部结算价唯一可编辑处收编为
    // 内部结算 SKU 目录(POST /api/v1/settlement/config/internal-price-item 落草案 → 他人复核转正 → 快照传播)。

    @PostMapping("/ticketing/ticket-types/{id}/entitlements")
    public ApiResponse<TicketTypeEntitlementRecord> bindTicketTypeEntitlement(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid TicketTypeEntitlementRequest request
    ) {
        authorizationService.requirePermission("ticket.product.manage");
        writeScope.requireBind(id, request == null ? null : request.entitlementTemplateId());
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.bindTicketTypeEntitlement(id, request));
    }

    // AUD-019：direct 出票端点（POST /ticketing/ticket-types/{id}/issue）已退役——对假订单必 FK 回滚、
    // 对真订单可绕过归属/票种/支付态校验错票占坑。统一走订单出票 POST /ticketing/orders/{order_id}/issue。

    @GetMapping("/ticketing/issued-entitlements")
    public ApiResponse<PageResponse<IssuedEntitlementRecord>> listIssuedEntitlements() {
        authorizationService.requirePermission("ticket.verify.view");
        return ApiResponse.ok(service.listIssuedEntitlements());
    }

    @GetMapping("/ticketing/ticket-instances")
    public ApiResponse<PageResponse<TicketInstanceRecord>> listTicketInstances() {
        authorizationService.requirePermission("ticket.verify.view");
        return ApiResponse.ok(service.listTicketInstances());
    }

    @GetMapping("/ticketing/ticket-transfers")
    public ApiResponse<PageResponse<TicketTransferResponse>> listTicketTransfers() {
        authorizationService.requirePermission("ticket.transfer.read");
        return ApiResponse.ok(service.listTicketTransfers());
    }

    @GetMapping("/ticketing/orders")
    public ApiResponse<PageResponse<TicketOrderRecord>> listTicketOrders(
            @RequestParam(name = "buyer_phone", required = false) String buyerPhone) {
        authorizationService.requirePermission("ticket.order.read");
        return ApiResponse.ok(maskBuyerPhones(service.listTicketOrders(buyerPhone)));
    }

    @PostMapping("/ticketing/orders")
    public ApiResponse<TicketOrderRecord> createTicketOrder(@RequestBody @jakarta.validation.Valid TicketOrderRequest request) {
        authorizationService.requirePermission("ticket.order.create");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskBuyerPhone(service.createTicketOrder(request)));
    }

    @PostMapping("/ticketing/orders/{order_id}/pay-intents")
    public ApiResponse<TicketPaymentIntentRecord> createTicketOrderPayIntent(
            @PathVariable("order_id") String orderId,
            @RequestBody @jakarta.validation.Valid PaymentIntentRequest request
    ) {
        authorizationService.requirePermission("finance.payment_intent.create");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createTicketOrderPayIntent(orderId, request));
    }

    @PostMapping("/ticketing/orders/{order_id}/confirm-payment")
    public ApiResponse<TicketOrderRecord> confirmTicketOrderPayment(
            @PathVariable("order_id") String orderId,
            @RequestBody @jakarta.validation.Valid ConfirmTicketOrderPaymentRequest request
    ) {
        authorizationService.requirePermission("finance.payment.register");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskBuyerPhone(service.confirmTicketOrderPaymentOnSite(orderId, request)));
    }

    @PostMapping("/ticketing/orders/{order_id}/cancel")
    public ApiResponse<TicketOrderRecord> cancelTicketOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.order.create");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(maskBuyerPhone(service.cancelTicketOrder(orderId, request)));
    }

    @PostMapping("/ticketing/orders/{order_id}/issue")
    public ApiResponse<IssuedTicketResponse> issueTicketOrder(
            @PathVariable("order_id") String orderId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.ticket.issue");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.issueTicketOrder(orderId, request));
    }

    @GetMapping("/ticketing/tickets/{ticket_id}/credential")
    public ApiResponse<TicketCredentialResponse> getTicketCredential(@PathVariable("ticket_id") String ticketId) {
        authorizationService.requirePermission("ticket.credential.view");
        return ApiResponse.ok(service.getTicketCredential(ticketId));
    }

    @PostMapping("/ticketing/refunds")
    public ApiResponse<TicketRefundRecord> requestTicketRefund(@RequestBody @jakarta.validation.Valid TicketRefundRequest request) {
        authorizationService.requirePermission("ticket.refund.request");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestTicketRefund(request));
    }

    @PostMapping("/ticketing/refunds/{refund_id}/approve")
    public ApiResponse<TicketRefundRecord> approveTicketRefund(
            @PathVariable("refund_id") String refundId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.refund.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveTicketRefund(refundId, request));
    }

    @PostMapping("/ticketing/refunds/{refund_id}/reject")
    public ApiResponse<TicketRefundRecord> rejectTicketRefund(
            @PathVariable("refund_id") String refundId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.refund.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.rejectTicketRefund(refundId, request));
    }

    @PostMapping("/ticketing/refunds/{refund_id}/confirm-payout")
    public ApiResponse<TicketRefundRecord> confirmTicketRefundPayout(
            @PathVariable("refund_id") String refundId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.refund.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.confirmTicketRefundPayout(refundId, request));
    }

    /** 第十八批 AM 段第 241 条 241-R5（BSM:1803；第十八批裁决 55、65、68）：已通过、待原路打款的门票退款发起付款确认。 */
    @PostMapping("/ticketing/refunds/{refund_id}/payment-confirmations")
    public ApiResponse<com.complex.platform.finance.PaymentConfirmationService.Confirmation> createTicketRefundPaymentConfirmation(
            @PathVariable("refund_id") String refundId,
            @RequestBody com.complex.platform.finance.dto.PaymentConfirmationRequest request
    ) {
        authorizationService.requirePermission("ticket.refund.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestTicketRefundPaymentConfirmation(refundId, request));
    }

    @GetMapping("/ticketing/refunds")
    public ApiResponse<PageResponse<TicketRefundRecord>> listTicketRefunds() {
        authorizationService.requirePermission("ticket.refund.view");
        return ApiResponse.ok(service.listTicketRefunds());
    }

    /** TK-05-R2/R3 登记通票安全事件（BSM:804 通票安全例外）。 */
    @PostMapping("/ticketing/safety-events")
    public ApiResponse<TicketSafetyEventRecord> requestTicketSafetyEvent(
            @RequestBody @jakarta.validation.Valid com.complex.platform.ticketing.dto.TicketSafetyEventRequest request) {
        authorizationService.requirePermission("ticket.refund.request");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestTicketSafetyEvent(request));
    }

    /** TK-05-R2/R3 夜班值班经理及以上批准通票安全事件。 */
    @PostMapping("/ticketing/safety-events/{safety_event_id}/approve")
    public ApiResponse<TicketSafetyEventRecord> approveTicketSafetyEvent(
            @PathVariable("safety_event_id") String safetyEventId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.refund.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveTicketSafetyEvent(safetyEventId, request));
    }

    /** 批准前驳回（PGM:528）：批准资格同上，reason 必填。 */
    @PostMapping("/ticketing/safety-events/{safety_event_id}/reject")
    public ApiResponse<TicketSafetyEventRecord> rejectTicketSafetyEvent(
            @PathVariable("safety_event_id") String safetyEventId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.refund.approve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.rejectTicketSafetyEvent(safetyEventId, request));
    }

    /** 批准前由登记人本人撤回（PGM:528）。 */
    @PostMapping("/ticketing/safety-events/{safety_event_id}/withdraw")
    public ApiResponse<TicketSafetyEventRecord> withdrawTicketSafetyEvent(
            @PathVariable("safety_event_id") String safetyEventId,
            @RequestBody @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("ticket.refund.request");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.withdrawTicketSafetyEvent(safetyEventId, request));
    }

    @GetMapping("/ticketing/safety-events")
    public ApiResponse<PageResponse<TicketSafetyEventRecord>> listTicketSafetyEvents() {
        authorizationService.requirePermission("ticket.refund.view");
        return ApiResponse.ok(service.listTicketSafetyEvents());
    }

    @GetMapping("/ticketing/refunds/{refund_id}/lines")
    public ApiResponse<PageResponse<TicketRefundLineRecord>> listTicketRefundLines(
            @PathVariable("refund_id") String refundId
    ) {
        authorizationService.requirePermission("ticket.refund.view");
        return ApiResponse.ok(service.listTicketRefundLines(refundId));
    }

    @PostMapping("/ticketing/verifications/preview")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant // M723：核销预览只看权益能否核销，真正核销才扣；预览不扣单次授权（操作员 2026-10-03）
    public ApiResponse<VerificationPreviewResponse> previewVerification(@RequestBody @jakarta.validation.Valid VerificationRequest request) {
        authorizationService.requirePermission("verification.execute");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.previewVerification(request));
    }

    @PostMapping("/ticketing/verifications")
    public ApiResponse<VerificationResponse> createVerification(@RequestBody @jakarta.validation.Valid VerificationRequest request) {
        authorizationService.requirePermission("verification.execute");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createVerification(request));
    }

    @GetMapping("/ticketing/verifications")
    public ApiResponse<PageResponse<VerificationRecord>> listVerifications() {
        authorizationService.requirePermission("verification.view");
        return ApiResponse.ok(service.listVerifications());
    }

    @PostMapping("/ticketing/verifications/{id}/reverse")
    public ApiResponse<VerificationResponse> reverseVerification(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid VerificationReverseRequest request
    ) {
        authorizationService.requirePermission("ticket.verify.reverse");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reverseVerification(service.verificationToReverse(id), request, resolveReversedBy()));
    }

    // TK-14：已成功扣次的核销提起异常复核（现场核销同权限），主管再二选一处置。
    @PostMapping("/ticketing/verifications/{id}/anomaly")
    public ApiResponse<VerificationRecord> raiseVerificationAnomaly(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid VerificationReverseRequest request
    ) {
        authorizationService.requirePermission("verification.execute");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.raiseVerificationAnomaly(id, request, resolveReversedBy()));
    }

    @PostMapping("/ticketing/verification-anomalies/{id}/resolve")
    public ApiResponse<VerificationRecord> resolveVerificationAnomaly(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid VerificationAnomalyResolveRequest request
    ) {
        authorizationService.requirePermission("ticket.verify.anomaly.resolve");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.resolveVerificationAnomaly(id, request, resolveReversedBy()));
    }

    private String resolveReversedBy() {
        try {
            return authorizationService.currentActor().id();
        } catch (RuntimeException exception) {
            return null;
        }
    }

    // ── XM-009（PGM-1.15.2.c2 / c3）：员工端订单读接口只出脱敏购票人手机号，不见明文、不设关闭开关（无 pii 明文权限分支）；
    // 要看客人只能走手机号专门通道（CustomerAccountAdminController /lookup：先鉴权、留痕、仍只显示脱敏）。
    // 脱敏放在 controller（service 外，服务层内部仍需明文回写密文），与 V339 多主体联系人展示脱敏同款范式。 ──
    private static TicketOrderRecord maskBuyerPhone(TicketOrderRecord record) {
        return record == null ? null : record.withMaskedPhone();
    }

    private static PageResponse<TicketOrderRecord> maskBuyerPhones(PageResponse<TicketOrderRecord> page) {
        if (page == null) {
            return null;
        }
        return new PageResponse<>(page.items().stream().map(TicketOrderRecord::withMaskedPhone).toList(),
                page.page(), page.pageSize(), page.total());
    }
}
