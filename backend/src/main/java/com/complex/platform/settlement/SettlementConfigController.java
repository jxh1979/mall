package com.complex.platform.settlement;

// 文件版本：V0.17

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ArchiveRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.HighValueThresholdRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ChannelFeeRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ComboDiscountRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.CommissionRateRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ComprehensiveServiceFeeRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.DistributionMethodRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.DistributionSchemeRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.IncentiveApplicationRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.IncentiveDecisionRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.MerchantRateRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.NoticePeriodRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.PassGiftCostRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RankTiersActivateRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RankTiersRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RevenueStreamAttributionRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 结算配置中心统一总控入口 —— settlement-rebuild-prd-v1.0 §9(配置中心 = 配置表族 + ADM-STL 页 + 权限点)。
 *
 * <p>批0:草案复核转正骨架 + overview。批1(本批):8 类配置写入面(落草案) + 转正泛化 + 软删。
 * <p>复核闸(照 batch0 轻量式):编辑(落草案)与转正均 {@code settlement.config.manage}(高敏·requires_approval)+ 平台 scope,
 * 与运营编辑权限 {@code analytics.operating_params.manage} 天然分离;写入侧强制 is_draft=TRUE,读侧只认 is_draft=FALSE。
 * (batch0 activate 未加显式 blockForAdmission；本批一致——设计钉死的资金级审批闸留待后续以 supervisor_review 强化。)
 */
@RestController
@RequestMapping("/api/v1/settlement/config")
public class SettlementConfigController {

    private final AuthorizationService authorizationService;
    private final SettlementConfigService settlementConfigService;
    private final SettlementConfigWriteService writeService;
    private final DistributionSchemeService schemeService;
    private final com.complex.platform.evidence.AuditEventService audit;
    private final InternalPriceScope internalPriceScope;
    private final SettlementConfigRetroService retroService;
    private final RetroIncentiveService retroIncentives;
    // 第十八批 DP 段第 512 条 512-R2：超池审批申请。
    private final PassPoolOverflowService poolOverflows;
    // 第十八批 DR 段第 622 条 622-R7：配置范围的当前营业日读口。
    private final ScopeBusinessDateService scopeBusinessDate;
    // 第十八批 DS 段第 729 条 729-R1、729-R3：草案撤回。
    private final ConfigDraftWithdrawService draftWithdrawals;
    private static final String INCENTIVE_APPROVE = "settlement.bill.special_approve";

    public SettlementConfigController(AuthorizationService authorizationService,
                                      SettlementConfigService settlementConfigService,
                                      SettlementConfigWriteService writeService,
                                      DistributionSchemeService schemeService,
                                      com.complex.platform.evidence.AuditEventService audit,
                                      InternalPriceScope internalPriceScope,
                                      SettlementConfigRetroService retroService,
                                      RetroIncentiveService retroIncentives,
                                      PassPoolOverflowService poolOverflows,
                                      ScopeBusinessDateService scopeBusinessDate,
                                      ConfigDraftWithdrawService draftWithdrawals) {
        this.authorizationService = authorizationService;
        this.settlementConfigService = settlementConfigService;
        this.writeService = writeService;
        this.schemeService = schemeService;
        this.audit = audit;
        this.internalPriceScope = internalPriceScope;
        this.retroService = retroService;
        this.retroIncentives = retroIncentives;
        this.poolOverflows = poolOverflows;
        this.scopeBusinessDate = scopeBusinessDate;
        this.draftWithdrawals = draftWithdrawals;
    }

    /**
     * 第十八批 DR 段第 622 条 622-R7（JDR-11 日期框最早今天；2026-12-15 18DR 控制席判定第 4 点，PGM:528 红线④）：配置范围的当前营业日，
     * 与各落草案接口的 400「生效起始日期不得早于今天（按营业日）」是同一判断；范围按保存口同一判法核，见 {@link ScopeBusinessDateService}。
     */
    @GetMapping("/business-date")
    public ApiResponse<ScopeBusinessDateService.ScopeBusinessDate> scopeBusinessDate(
            @RequestParam(name = "project_id", required = false) String projectId,
            @RequestParam(name = "merchant_id", required = false) String merchantId) {
        return ApiResponse.ok(scopeBusinessDate.read(authorizationService.currentActor(), projectId, merchantId));
    }

    /** 「看全局」总览:平台默认生效配置 + 待复核草案队列(须 settlement.config.view + 平台域)。 */
    @GetMapping("/overview")
    public ApiResponse<SettlementConfigService.SettlementConfigOverview> overview() {
        authorizationService.requirePermission("settlement.config.view");
        authorizationService.requirePlatformScope();
        return ApiResponse.ok(settlementConfigService.overview());
    }

    /** 1152-R2（规矩 48）：本人提交、还没批的某一类草案；权限码按该类草案保存口。 */
    @GetMapping("/my-drafts")
    public ApiResponse<java.util.List<JdbcSettlementConfigWriteRepository.PendingConfigDraft>> myDrafts(
            @RequestParam(name = "config_type") String configType) {
        return ApiResponse.ok(writeService.myDrafts(configType));
    }

    // ================= §2 写入面(落草案;settlement.config.manage + 平台域)=================
    // 第十八批 N 段第 124 条 124-R4（PGM L738「访问被拒绝也要留痕，便于排查是权限问题还是开关问题。」）：落草案、转正、软删写口
    // 一律经 auditFailure 落 OpenAPI 声明的 x-audit-event-failure（权限、范围、服务层校验失败均记）再原样抛出；成功事件照旧由服务层写。

    @PostMapping("/distribution-method")
    public ApiResponse<Void> saveDistributionMethod(@RequestBody DistributionMethodRequest request) {
        auditFailure("settlement.config.ticket_distribution_configs.update_failed", "settlement.config.manage", "ticket_distribution_configs",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveDistributionMethod(request, requireManage(request, DistributionMethodRequest::projectId, r -> null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    @PostMapping("/merchant-rate")
    public ApiResponse<Void> saveMerchantRate(@RequestBody MerchantRateRequest request) {
        auditFailure("settlement.config.ticket_distribution_merchant_rates.update_failed", "settlement.config.manage", "ticket_distribution_merchant_rates",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveMerchantRate(request, requireManage(request, MerchantRateRequest::projectId, MerchantRateRequest::merchantId));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /** 第十八批 DP 段第 512 条 512-R1：响应带逐票超池明细 pool_overflow（照存、照送审；没有为空表）；512-R4 另带草案编号 draft_id。 */
    @PostMapping("/comprehensive-service-fee")
    public ApiResponse<SettlementConfigWriteService.PoolOverflowResult> saveComprehensiveServiceFee(
            @RequestBody ComprehensiveServiceFeeRequest request) {
        return ApiResponse.ok(auditFailure(
                "settlement.config.comprehensive_service_fee_configs.update_failed", "settlement.config.manage", "comprehensive_service_fee_configs",
                null, request == null ? null : request.idempotencyKey(),
                () -> writeService.saveComprehensiveServiceFee(request,
                        requireManage(request, ComprehensiveServiceFeeRequest::projectId, ComprehensiveServiceFeeRequest::merchantId))));
    }

    @PostMapping("/combo-discount")
    public ApiResponse<Void> saveComboDiscount(@RequestBody ComboDiscountRequest request) {
        auditFailure("settlement.config.ticket_combo_discount_configs.update_failed", "settlement.config.manage", "ticket_combo_discount_configs",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveComboDiscount(request, requireManage(request, r -> null, r -> null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /** 第十八批 DP 段第 512 条 512-R1：响应带逐票超池明细 pool_overflow（照存、照送审；没有为空表）；512-R4 另带草案编号 draft_id。 */
    @PostMapping("/channel-fee")
    public ApiResponse<SettlementConfigWriteService.PoolOverflowResult> saveChannelFee(@RequestBody ChannelFeeRequest request) {
        return ApiResponse.ok(auditFailure(
                "settlement.config.channel_fee_configs.update_failed", "settlement.config.manage", "channel_fee_configs",
                null, request == null ? null : request.idempotencyKey(),
                () -> writeService.saveChannelFee(request, requireManage(request, ChannelFeeRequest::projectId, r -> null))));
    }

    /** V340(P0-D/CFG-01):卡座销售提成费率(项目 × 商户 × 角色档)落草案。 */
    @PostMapping("/commission-rate")
    public ApiResponse<Void> saveCommissionRate(@RequestBody CommissionRateRequest request) {
        auditFailure("settlement.config.bar_commission_rate_configs.update_failed", "settlement.config.manage", "bar_commission_rate_configs",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveCommissionRate(request, requireManage(request, CommissionRateRequest::projectId, CommissionRateRequest::merchantId));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 第十八批第 24 条：全平台统一高价值判定阈值（单位分；最近一次实际到货价大于或等于本值即高价值）连同上下限与理由提交最高权限审批；
     * 权限、范围与校验失败按 OpenAPI 声明的失败事件留痕。
     */
    @PostMapping("/high-value-threshold")
    public ApiResponse<Void> saveHighValueThreshold(@RequestBody HighValueThresholdRequest request) {
        auditFailure("settlement.config.high_value_thresholds.update_failed", "settlement.config.manage", "high_value_thresholds", null,
                request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveHighValueThreshold(request, requireManage(request, r -> null, r -> null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    @PostMapping("/commission-notice-period")
    public ApiResponse<Void> saveCommissionNoticePeriod(@RequestBody SettlementConfigWriteRequests.CommissionNoticePeriodRequest request) {
        auditFailure("settlement.config.bar_commission_notice_periods.update_failed", "settlement.config.manage",
                "bar_commission_notice_periods", null, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveCommissionNoticePeriod(request,
                            requireManage(request, r -> null, SettlementConfigWriteRequests.CommissionNoticePeriodRequest::merchantId));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 第 1139 条 1139-R1：某综合体结算规则生效日期范围落草案（最早、最晚距今天多少天）。没带综合体的由服务报 400，不当全国通用的配置。
     */
    @PostMapping("/effective-date-range")
    public ApiResponse<Void> saveEffectiveDateRange(@RequestBody SettlementConfigWriteRequests.EffectiveDateRangeRequest request) {
        auditFailure("settlement.config.effective_date_range.update_failed", "settlement.config.manage", "settlement_effective_date_ranges",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    boolean unscoped = request == null || com.complex.platform.common.Strings.trimToNull(request.projectId()) == null;
                    writeService.saveEffectiveDateRange(request, unscoped ? requireManageActor() : writeService.requireManage(request.projectId(), null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /** 第 1122 条 1122-R2：某综合体的现场打折规则（折扣下限、岗位分档、原因分类）落草案。没带综合体的由服务报 400，出厂那一份不在这里改。 */
    @PostMapping("/bar-discount-rule")
    public ApiResponse<Void> saveBarDiscountRule(@RequestBody SettlementConfigWriteRequests.BarDiscountRuleRequest request) {
        auditFailure("settlement.config.bar_discount_rule.update_failed", "settlement.config.manage", "bar_discount_rules",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    boolean unscoped = request == null || com.complex.platform.common.Strings.trimToNull(request.projectId()) == null;
                    writeService.saveBarDiscountRule(request, unscoped ? requireManageActor() : writeService.requireManage(request.projectId(), null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /** S6(V373)：赠送权益预估成本预扣规则（项目 × 票种，两模式二选一）落草案；第十八批 DP 段第 512 条 512-R1 响应带逐票超池明细 pool_overflow，512-R4 另带草案编号 draft_id。 */
    @PostMapping("/pass-gift-cost")
    public ApiResponse<SettlementConfigWriteService.PoolOverflowResult> savePassGiftCost(@RequestBody PassGiftCostRequest request) {
        return ApiResponse.ok(auditFailure(
                "settlement.config.pass_gift_cost_configs.update_failed", "settlement.config.manage", "pass_gift_cost_configs",
                null, request == null ? null : request.idempotencyKey(),
                () -> writeService.savePassGiftCost(request, requireManage(request, PassGiftCostRequest::projectId, r -> null))));
    }

    /**
     * 批10/E:内部结算 SKU 目录条目落草案(新建与改价同一入口)。返回落地 item_code ——
     * 业务页「就地新建」拿它立刻建立引用;条目须对应域主管公司的人复核转正后才有生效价(此前引用方解析 fail-closed)。
     * 第十八批 AW 段 291-R2（ENUM:54「实际提供商品或服务的主体提交」）：只能由实际提供方提交（settlement.internal_price.submit，
     * 商户账号只报本商户、经营主体人员只报本公司），最高权限本人提交即生效。
     * 第十八批 DP 段第 512 条 512-R1：返回 item_code 与逐票超池明细 pool_overflow（照存、照送审；没有为空表）；512-R4 另带草案编号 draft_id。
     */
    @PostMapping("/internal-price-item")
    public ApiResponse<SettlementConfigWriteService.InternalPriceItemSaved> saveInternalPriceItem(
            @RequestBody SettlementConfigWriteRequests.InternalPriceItemRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.internal_price_catalog.update_failed", InternalPriceScope.SUBMIT,
                "internal_price_catalog", null, request == null ? null : request.idempotencyKey(),
                () -> writeService.saveInternalPriceItem(request, authorizationService.currentActor().id(),
                        internalPriceScope.requireSubmitter(request))));
    }

    /**
     * 批10/E:目录三维筛选列表(商家/业态/品类;业态随商家带出)。内部结算价属敏感信息,仅授权后台可见:
     * 结算配置读 或 V279/V301 两个内部价读脱敏点任一。商户 scope 操作者强制只看本商户条目(租户隔离)。
     */
    @GetMapping("/internal-price-items")
    public ApiResponse<java.util.List<JdbcSettlementConfigWriteRepository.CatalogEntryRow>> listInternalPriceItems(
            @org.springframework.web.bind.annotation.RequestParam(value = "merchant_id", required = false) String merchantId,
            @org.springframework.web.bind.annotation.RequestParam(value = "business_format", required = false) String businessFormat,
            @org.springframework.web.bind.annotation.RequestParam(value = "category", required = false) String category,
            @org.springframework.web.bind.annotation.RequestParam(value = "include_drafts", required = false,
                    defaultValue = "false") boolean includeDrafts,
            @org.springframework.web.bind.annotation.RequestParam(value = "include_archived", required = false,
                    defaultValue = "false") boolean includeArchived) {
        internalPriceScope.requireViewCode();
        // 第十八批 BA 段第 355 条控制席并入（BSM:1671「实际提供商品或服务的主体提交价格，对应域主管公司审批」；第十八批裁决 71）：最高权限与平台管理员
        // 看全部，商户账号只看本商户；其余不挂商户的账号按 InternalPriceScope 同口径只看本公司可提交、可审批的条目。
        com.complex.platform.access.AccessActor actor = authorizationService.currentActor();
        String scopedMerchant;
        try {
            scopedMerchant = authorizationService.isMasterAuthority(actor) ? merchantId
                    : authorizationService.currentMerchantScope().orElse(merchantId);
        } catch (com.complex.platform.common.api.ApiException error) {
            if (!"MERCHANT_SCOPE_REQUIRED".equals(error.code())) {
                throw error;
            }
            return ApiResponse.ok(internalPriceScope.handledBy(actor.id(), settlementConfigService.listInternalPriceItems(
                    merchantId, businessFormat, category, includeDrafts, includeArchived)));
        }
        return ApiResponse.ok(settlementConfigService.listInternalPriceItems(
                scopedMerchant, businessFormat, category, includeDrafts, includeArchived));
    }

    @PostMapping("/rank-tiers")
    public ApiResponse<Void> saveRankTiers(@RequestBody RankTiersRequest request) {
        auditFailure("settlement.config.ticket_distribution_rank_tiers.update_failed", "settlement.config.manage", "ticket_distribution_rank_tiers",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveRankTiers(request, requireManage(request, RankTiersRequest::projectId, r -> null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 第十八批第 2 条（ENUM L52「档位表变更须提前向受影响的酒吧商户发出通告……经过通告期后方可生效」）：通票分账方案各版本
     * （状态、通告日、生效日、参与家数档位表与第一段名单）、通告期，以及「补配该家数档位行」待办。
     */
    @GetMapping("/distribution-scheme")
    public ApiResponse<DistributionSchemeService.SchemeOverview> distributionScheme() {
        authorizationService.requirePermission("settlement.config.view");
        authorizationService.requirePlatformScope();
        return ApiResponse.ok(schemeService.overview());
    }

    /** 通票分账方案整套落草案（参与家数档位表＋第一段名单）；每个家数行合计须 100%、每格须同时配置上下限。返回草案 id。 */
    @PostMapping("/distribution-scheme")
    public ApiResponse<String> saveDistributionScheme(@RequestBody DistributionSchemeRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.distribution_scheme.update_failed", null,
                request == null ? null : request.idempotencyKey(),
                () -> schemeService.saveDraft(request, requireManage(request, DistributionSchemeRequest::projectId, r -> null))));
    }

    /**
     * 差人复核转正：当日逐家向受影响酒吧发通告即视为送达，生效日＝转正日＋通告期（操作员裁决第十八批第 1 条）。
     * 第 75 条：转正前按最低可能可分配池金额逐票种试算第一段，不通过且没有已批准的首次短期经营激励申请 409 POOL_TRIAL_FAILED。
     */
    @PostMapping("/distribution-scheme/{id}/activate")
    public ApiResponse<DistributionSchemeService.SchemeVersion> activateDistributionScheme(@PathVariable("id") String id) {
        return ApiResponse.ok(auditFailure("settlement.config.draft.activate_failed", id, null,
                () -> schemeService.activate(id, writeService.requireManageRow("distribution_scheme", id))));
    }

    /** 档位表与第一段变更共用的通告期：数值、单位与上下限同时必填。 */
    @PostMapping("/distribution-scheme/notice-period")
    public ApiResponse<DistributionSchemeService.NoticePeriod> saveDistributionNoticePeriod(@RequestBody NoticePeriodRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.distribution_notice_period.update_failed", "default",
                request == null ? null : request.idempotencyKey(), () -> schemeService.saveNoticePeriod(request, requireManage(request, r -> null, r -> null))));
    }

    /**
     * 第 75 条短期经营激励申请（ENUM L52「须在配置生效前提交短期经营激励申请并经项目之上的平台权限审批」）：草案版本提交首次申请，
     * 已凭激励放行转正的版本提交到期重审。第十八批 DP 段第 619 条（改-14 按建议）：只许本项目通票收入归属的娱乐平台公司人员提交（不在派驻期，
     * 仍须 settlement.config.manage＋平台域），平台管理员、最高权限照旧；否则 403 INCENTIVE_SUBMITTER_SCOPE，先于幂等重放判。
     */
    @PostMapping("/distribution-scheme/{id}/incentive-applications")
    public ApiResponse<DistributionSchemeService.IncentiveApplication> submitIncentiveApplication(
            @PathVariable("id") String id, @RequestBody IncentiveApplicationRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pass_incentive.submit_failed", "settlement.config.manage",
                "pass_incentive_applications", id, request == null ? null : request.idempotencyKey(),
                () -> schemeService.submitIncentive(id, request, requireManageActor())));
    }

    /** 第 75 条审批：批准（项目之上的平台权限，DEC-R3-2026-08-04-13；审批人不得是提交人或方案起草人，最高权限除外）。 */
    @PostMapping("/incentive-applications/{id}/approve")
    public ApiResponse<DistributionSchemeService.IncentiveApplication> approveIncentiveApplication(
            @PathVariable("id") String id, @RequestBody IncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pass_incentive.approve_failed", INCENTIVE_APPROVE,
                "pass_incentive_applications", id, request == null ? null : request.idempotencyKey(),
                () -> schemeService.decideIncentive(id, true, request, requireIncentiveApprover())));
    }

    /** 第 75 条审批：驳回（同批准的权限与差人规则）。 */
    @PostMapping("/incentive-applications/{id}/reject")
    public ApiResponse<DistributionSchemeService.IncentiveApplication> rejectIncentiveApplication(
            @PathVariable("id") String id, @RequestBody IncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pass_incentive.reject_failed", INCENTIVE_APPROVE,
                "pass_incentive_applications", id, request == null ? null : request.idempotencyKey(),
                () -> schemeService.decideIncentive(id, false, request, requireIncentiveApprover())));
    }

    /** 第十八批 EN 段第 713 条（规矩 48）：撤回没批的短期经营激励申请（提交人本人或最高权限）。 */
    @PostMapping("/incentive-applications/{id}/withdraw")
    public ApiResponse<DistributionSchemeService.IncentiveApplication> withdrawIncentiveApplication(
            @PathVariable("id") String id, @RequestBody IncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pass_incentive.withdraw_failed", "settlement.config.manage",
                "pass_incentive_applications", id, request == null ? null : request.idempotencyKey(),
                () -> schemeService.withdrawIncentive(id, request)));
    }

    /** 分账方案三个写口按 OpenAPI 声明的失败事件留痕（权限、范围与校验失败一律记，再原样抛出）。 */
    private <T> T auditFailure(String failureEvent, String businessId, String idempotencyKey, java.util.function.Supplier<T> action) {
        return auditFailure(failureEvent, "settlement.config.manage", "ticket_distribution_scheme_versions", businessId,
                idempotencyKey, action);
    }

    private <T> T auditFailure(String failureEvent, String permission, String table, String businessId, String idempotencyKey,
                               java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (RuntimeException exception) {
            audit.recordFailure(failureEvent, permission, table, businessId, null,
                    idempotencyKey, exception instanceof com.complex.platform.common.api.ApiException api ? api.code() : "INTERNAL_ERROR");
            throw exception;
        }
    }

    @PostMapping("/revenue-stream-attribution")
    public ApiResponse<Void> saveRevenueStreamAttribution(@RequestBody RevenueStreamAttributionRequest request) {
        auditFailure("settlement.config.revenue_stream_attribution.update_failed", "settlement.config.manage", "revenue_stream_attribution",
                null, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.saveRevenueStreamAttribution(request, requireManage(request, RevenueStreamAttributionRequest::projectId, r -> null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 第十八批 CR 段第 395 条 395-R1、DH 段共用框架 E1-R1（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后
     * 才可执行，追溯的范围与影响金额逐笔留痕。」）：提交追溯适用申请，逐笔预览影响金额；最高权限本人提交的待其点执行，其余进最高权限审批。权限、范围与校验在服务里
     * （在幂等之前），失败一律按 OpenAPI 声明的失败事件留痕。
     */
    @PostMapping("/retro-applications")
    public ApiResponse<RetroApplicationViews.RetroApplication> submitRetroApplication(
            @RequestBody SettlementConfigWriteRequests.RetroApplicationRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_application.submit_failed", "settlement.config.manage",
                "settlement_config_retro_applications", null, request == null ? null : request.idempotencyKey(),
                () -> retroService.submit(request)));
    }

    /** 395-R1、E1-R6：可申请追溯的版本与最近的追溯适用申请（不带逐笔），须 settlement.config.view＋平台域，按范围过滤。 */
    @GetMapping("/retro-applications")
    public ApiResponse<RetroApplicationViews.RetroOverview> listRetroApplications() {
        return ApiResponse.ok(retroService.overview());
    }

    /** E1-R6：追溯申请详情（逐笔分页，page 从 1 起）；不在范围的按不存在。 */
    @GetMapping("/retro-applications/{id}")
    public ApiResponse<RetroApplicationViews.RetroApplication> getRetroApplication(@PathVariable("id") String id,
            @RequestParam(value = "page", required = false) Integer page, @RequestParam(value = "size", required = false) Integer size) {
        return ApiResponse.ok(retroService.detail(id, page, size));
    }

    /** 第十八批 DH 段第 395 条 SVC-R9（追-125）：门票综合服务费追溯申请某计费月的每张票（分页，page 从 1 起、size 默认 50）；不在范围、不是该申请的月按不存在。 */
    @GetMapping("/retro-applications/{id}/service-fee-months/{month_id}/tickets")
    public ApiResponse<SingleBarServiceFeeRetro.RetroServiceFeeTicketPage> listRetroServiceFeeTickets(@PathVariable("id") String id,
            @PathVariable("month_id") String monthId, @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size) {
        return ApiResponse.ok(retroService.serviceFeeTickets(id, monthId, page, size));
    }

    /**
     * 第十八批 DH 段第 395 条 E1-RF5 二（2026-12-02「给追溯开一种激励审批：申请人填理由、列出多少张要贴多少，有平台审批权限的人批了，这份追溯才能提；
     * 贴的钱由娱乐平台公司出」）：提交追溯激励申请；权限与范围闸在服务里（在幂等之前）。
     */
    @PostMapping("/retro-incentive-applications")
    public ApiResponse<RetroIncentiveService.RetroIncentiveApplication> submitRetroIncentive(
            @RequestBody SettlementConfigWriteRequests.RetroIncentiveApplicationRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_incentive.submit_failed", "settlement.config.manage",
                RetroIncentiveService.TABLE, null, request == null ? null : request.idempotencyKey(),
                () -> retroIncentives.submit(request)));
    }

    /** E1-RF5 二：追溯激励申请列表（settlement.config.view＋平台域，按范围过滤）。 */
    @GetMapping("/retro-incentive-applications")
    public ApiResponse<java.util.List<RetroIncentiveService.RetroIncentiveApplication>> listRetroIncentives() {
        return ApiResponse.ok(retroIncentives.list());
    }

    /** E1-RF5 二：批准追溯激励（审批人取第 75 条激励审批同一取法，DEC-R3-2026-08-04-13；不得自批，BSM:576）。 */
    @PostMapping("/retro-incentive-applications/{id}/approve")
    public ApiResponse<RetroIncentiveService.RetroIncentiveApplication> approveRetroIncentive(
            @PathVariable("id") String id, @RequestBody SettlementConfigWriteRequests.RetroIncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_incentive.approve_failed", INCENTIVE_APPROVE,
                RetroIncentiveService.TABLE, id, request == null ? null : request.idempotencyKey(),
                () -> retroIncentives.decide(id, true, request, requireIncentiveApprover())));
    }

    /** E1-RF5 二：驳回追溯激励。 */
    @PostMapping("/retro-incentive-applications/{id}/reject")
    public ApiResponse<RetroIncentiveService.RetroIncentiveApplication> rejectRetroIncentive(
            @PathVariable("id") String id, @RequestBody SettlementConfigWriteRequests.RetroIncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_incentive.reject_failed", INCENTIVE_APPROVE,
                RetroIncentiveService.TABLE, id, request == null ? null : request.idempotencyKey(),
                () -> retroIncentives.decide(id, false, request, requireIncentiveApprover())));
    }

    /** 第十八批 EN 段第 713 条（规矩 48）：撤回没批的追溯激励申请（提交人本人或最高权限）。 */
    @PostMapping("/retro-incentive-applications/{id}/withdraw")
    public ApiResponse<RetroIncentiveService.RetroIncentiveApplication> withdrawRetroIncentive(
            @PathVariable("id") String id, @RequestBody SettlementConfigWriteRequests.RetroIncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_incentive.withdraw_failed", "settlement.config.manage",
                RetroIncentiveService.TABLE, id, request == null ? null : request.idempotencyKey(), () -> retroIncentives.withdraw(id, request)));
    }

    /**
     * 第十八批 DP 段第 512 条 512-R2（规矩 62「照追溯激励开审批——……会超池时可提申请，填理由、列出哪些票每份超多少，有平台审批权限的人批了才生效」）：
     * 提交超池审批申请；谁能提与原改动发起或生效那一步同闸（在服务里，幂等之前），最高权限提交的直接批准。
     */
    @PostMapping("/pool-overflow-applications")
    public ApiResponse<PassPoolOverflowService.PoolOverflowApplication> submitPoolOverflowApplication(
            @RequestBody SettlementConfigWriteRequests.PoolOverflowApplicationRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pool_overflow.submit_failed", "settlement.config.manage",
                PassPoolFloorGuard.TABLE, null, request == null ? null : request.idempotencyKey(), () -> poolOverflows.submit(request)));
    }

    /** 512-R2：超池审批申请列表（持结算配置查看权限＋平台域的按范围列，不持的只列本人提交或发起的；可按改动过滤）。 */
    @GetMapping("/pool-overflow-applications")
    public ApiResponse<java.util.List<PassPoolOverflowService.PoolOverflowApplication>> listPoolOverflowApplications(
            @RequestParam(value = "change_type", required = false) String changeType,
            @RequestParam(value = "change_id", required = false) String changeId) {
        return ApiResponse.ok(poolOverflows.list(changeType, changeId));
    }

    /** 512-R2：批准超池审批申请（审批人同短期经营激励，DEC-R3-2026-08-04-13；提交人与改动发起人都不能批，最高权限除外）。 */
    @PostMapping("/pool-overflow-applications/{id}/approve")
    public ApiResponse<PassPoolOverflowService.PoolOverflowApplication> approvePoolOverflowApplication(
            @PathVariable("id") String id, @RequestBody SettlementConfigWriteRequests.RetroIncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pool_overflow.approve_failed", INCENTIVE_APPROVE, PassPoolFloorGuard.TABLE, id,
                request == null ? null : request.idempotencyKey(), () -> poolOverflows.decide(id, true, request, requireIncentiveApprover())));
    }

    /** 512-R2：驳回超池审批申请。 */
    @PostMapping("/pool-overflow-applications/{id}/reject")
    public ApiResponse<PassPoolOverflowService.PoolOverflowApplication> rejectPoolOverflowApplication(
            @PathVariable("id") String id, @RequestBody SettlementConfigWriteRequests.RetroIncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pool_overflow.reject_failed", INCENTIVE_APPROVE, PassPoolFloorGuard.TABLE, id,
                request == null ? null : request.idempotencyKey(), () -> poolOverflows.decide(id, false, request, requireIncentiveApprover())));
    }

    /** 512-R2（规矩 48）：撤回没批的超池审批申请（提交人本人或最高权限）。 */
    @PostMapping("/pool-overflow-applications/{id}/withdraw")
    public ApiResponse<PassPoolOverflowService.PoolOverflowApplication> withdrawPoolOverflowApplication(
            @PathVariable("id") String id, @RequestBody SettlementConfigWriteRequests.RetroIncentiveDecisionRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.pool_overflow.withdraw_failed", "settlement.config.manage", PassPoolFloorGuard.TABLE,
                id, request == null ? null : request.idempotencyKey(), () -> poolOverflows.withdraw(id, request)));
    }

    /** E1-R1 三 4：已退回的申请改后再交（提交人本人或最高权限）。 */
    @PostMapping("/retro-applications/{id}/resubmit")
    public ApiResponse<RetroApplicationViews.RetroApplication> resubmitRetroApplication(@PathVariable("id") String id,
            @RequestBody SettlementConfigWriteRequests.RetroApplicationRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_application.resubmit_failed", "settlement.config.manage",
                "settlement_config_retro_applications", id, request == null ? null : request.idempotencyKey(),
                () -> retroService.resubmit(id, request)));
    }

    /** E1-R1 三 3：撤回没批的申请（提交人本人或最高权限）。 */
    @PostMapping("/retro-applications/{id}/withdraw")
    public ApiResponse<RetroApplicationViews.RetroApplication> withdrawRetroApplication(@PathVariable("id") String id,
            @RequestBody SettlementConfigWriteRequests.RetroAbandonRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_application.withdraw_failed", "settlement.config.manage",
                "settlement_config_retro_applications", id, request == null ? null : request.idempotencyKey(),
                () -> retroService.withdraw(id, request)));
    }

    /** E1-R1 三 2、E1-R21 三：执行（最高权限本人提交的待执行）、登记后再执行、补分。 */
    @PostMapping("/retro-applications/{id}/execute")
    public ApiResponse<RetroApplicationViews.RetroApplication> executeRetroApplication(@PathVariable("id") String id,
            @RequestBody SettlementConfigWriteRequests.RetroAbandonRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_application.execute_failed", "settlement.config.manage",
                "settlement_config_retro_applications", id, request == null ? null : request.idempotencyKey(),
                () -> retroService.execute(id, request)));
    }

    /** E1-R21 一：财务登记对方结清（finance.ar_ap.manage），已批准的同一请求接着执行，已执行的补分。 */
    @PostMapping("/retro-applications/{id}/counterparty-settlements")
    public ApiResponse<RetroApplicationViews.RetroApplication> registerRetroCounterpartySettlement(@PathVariable("id") String id,
            @RequestBody SettlementConfigWriteRequests.RetroCounterpartySettlementRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_application.counterparty_settle_failed", "finance.ar_ap.manage",
                "settlement_config_retro_applications", id, request == null ? null : request.idempotencyKey(),
                () -> retroService.registerCounterparty(id, request)));
    }

    /** 2026-12-02 E1-Q2：「不执行了」，只有最高权限本人。 */
    @PostMapping("/retro-applications/{id}/abandon")
    public ApiResponse<RetroApplicationViews.RetroApplication> abandonRetroApplication(@PathVariable("id") String id,
            @RequestBody SettlementConfigWriteRequests.RetroAbandonRequest request) {
        return ApiResponse.ok(auditFailure("settlement.config.retro_application.abandon_failed", "settlement.config.manage",
                "settlement_config_retro_applications", id, request == null ? null : request.idempotencyKey(),
                () -> retroService.abandon(id, request)));
    }

    // ================= §3 复核转正 =================

    /** 排名档位梯子整体转正(与 {configType}/{id}/activate 分开,梯子按 project 换梯)。放在通配前声明。 */
    @PostMapping("/rank-tiers/activate")
    public ApiResponse<Void> activateRankTiers(@RequestBody(required = false) RankTiersActivateRequest request) {
        String projectId = request == null ? null : request.projectId();
        auditFailure("settlement.config.draft.activate_failed", "settlement.config.manage", "ticket_distribution_rank_tiers",
                projectId, null, () -> {
                    writeService.activateRankTiers(projectId, writeService.requireManage(projectId, null));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /** 转正泛化:单行/归属/归因规则草案转正(configType 下划线白名单,不含 giveaway)。 */
    @PostMapping("/{configType}/{id}/activate")
    public ApiResponse<Void> activateDraft(@PathVariable("configType") String configType,
                                           @PathVariable("id") String id) {
        auditFailure("settlement.config.draft.activate_failed", "settlement.config.manage", configType,
                id, null, () -> {
                    writeService.activateDraft(configType, id, writeService.requireManageRow(configType, id));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /** 软删(仅 merchant_rate / revenue_stream_attribution):status→inactive + archive_reason。 */
    @PostMapping("/{configType}/{id}/archive")
    public ApiResponse<Void> archiveConfig(@PathVariable("configType") String configType,
                                           @PathVariable("id") String id,
                                           @RequestBody ArchiveRequest request) {
        auditFailure("settlement.config.archive_failed", "settlement.config.manage", configType,
                id, request == null ? null : request.idempotencyKey(), () -> {
                    writeService.archive(configType, id, request, writeService.requireManageRow(configType, id));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 第十八批 DS 段第 729 条 729-R1、729-R3（规矩 48；2026-12-15 18DS 控制席判定第 3、4 点）：撤回没批的草案——起草人本人或最高权限，不填理由；
     * configType 同转正泛化，另收 distribution_scheme。内部结算价草案由提供方提交，按提交权限放行，其余按该类保存口的权限码＋该行所属综合体（1135-R2）；
     * 是否本人由撤回服务判。
     */
    @PostMapping("/{configType}/{id}/withdraw")
    public ApiResponse<Void> withdrawDraft(@PathVariable("configType") String configType,
                                           @PathVariable("id") String id,
                                           @RequestBody(required = false) ConfigDraftWithdrawService.WithdrawRequest request) {
        auditFailure("settlement.config.draft.withdraw_failed", "settlement.config.manage", configType,
                id, request == null ? null : request.idempotencyKey(), () -> {
                    draftWithdrawals.withdraw(configType, id, request, "internal_price_item".equals(configType)
                            ? requireInternalPriceSubmitter() : writeService.requireWithdrawRow(configType, id));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 弃用薄别名:保留 batch0 前端在用的归因规则转正入口,内部转调转正泛化(attribution_rule)。
     * @deprecated 用 {@code POST /{configType}/{id}/activate}(configType=attribution_rule)。
     */
    @Deprecated
    @PostMapping("/attribution-rules/{id}/activate")
    public ApiResponse<Void> activateAttributionRuleDraft(@PathVariable("id") String id) {
        auditFailure("settlement.config.draft.activate_failed", "settlement.config.manage", "attribution_rule",
                id, null, () -> {
                    writeService.activateDraft("attribution_rule", id, writeService.requireManageRow("attribution_rule", id));
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 第 75 条激励审批闸（DEC-R3-2026-08-04-13「项目之上的平台权限」）：settlement.bill.special_approve（高敏，只授平台负责人）
     * ＋平台域，且须能看全部项目（平台管理员或勾了「可以查看全部项目」的角色）；只管单个项目的人 403。
     */
    private String requireIncentiveApprover() {
        authorizationService.requirePermission(INCENTIVE_APPROVE);
        authorizationService.requirePlatformScope();
        if (!authorizationService.allowsPlatformScope(authorizationService.currentActor(), INCENTIVE_APPROVE)) {
            throw com.complex.platform.common.api.ApiException.forbidden("PLATFORM_SCOPE_REQUIRED",
                    "短期经营激励须由项目之上的平台权限审批");
        }
        return authorizationService.currentActor().id();
    }

    /** 第 729 条：内部结算价草案的起草人是提供方（商户或经营主体人员），撤回按提交权限放行。 */
    private String requireInternalPriceSubmitter() {
        authorizationService.requirePermission(InternalPriceScope.SUBMIT);
        return authorizationService.currentActor().id();
    }

    /**
     * 第 1135 条 1135-R2：各草案写口按请求里的综合体与商户核范围，都没填的按全国通用；请求体为空的只核权限码与平台域，由服务报 400。
     */
    private <R> String requireManage(R request, java.util.function.Function<R, String> project, java.util.function.Function<R, String> merchant) {
        return request == null ? requireManageActor() : writeService.requireManage(project.apply(request), merchant.apply(request));
    }

    /** 只核 settlement.config.manage(高敏)+ 平台 scope;返回操作者 id 供 updated_by/审计。 */
    private String requireManageActor() {
        authorizationService.requirePermission("settlement.config.manage");
        authorizationService.requirePlatformScope();
        return authorizationService.currentActor().id();
    }
}
