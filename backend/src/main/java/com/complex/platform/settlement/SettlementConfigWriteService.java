package com.complex.platform.settlement;

// 文件版本：V0.26

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.analytics.OperatingParamsService;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.bar.BarDiscountRules;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.ConfigDraftSaved;
import com.complex.platform.common.EffectiveTiming;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.ParameterBounds;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.contract.ContractScopeGuard;
import com.complex.platform.customer.MemberLevelMultipliers;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.PendingConfigDraft;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.TierRow;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ArchiveRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.HighValueThresholdRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ChannelFeeRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ComboDiscountRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.CommissionRateRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ComprehensiveServiceFeeRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.DistributionMethodRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.InternalPriceItemRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.MerchantRateRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.PassGiftCostRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RankTierInput;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RankTiersRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RevenueStreamAttributionRequest;
import com.complex.platform.ticketing.PassPoolFloorPort.OverflowLine;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import static com.complex.platform.common.Strings.trimToNull;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.requireText;

/**
 * 结算配置中心批1 写入面服务(§2/§3):校验 → 强制落草案(is_draft=TRUE) → 审计;以及草案复核转正/软删。
 *
 * <p>资金级:所有碰数据的参数从配置表来(零硬编码);编辑权限与转正权限均 {@code settlement.config.manage}(高敏),
 * 权限/平台 scope 由 {@link SettlementConfigController} 前置校验,本服务只收 actorId(照 batch0 写法)。
 * <p>治理:转正/软删走<b>差人复核</b>(执行人 ≠ 起草人 updated_by,否则 403)=HTML「审批通过后才生效」落地;第十八批 CB 段第 394 条
 * (BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」;第十八批裁决 71):最高权限本人起草或批准的可本人转正、下线。
 * <p>第十八批第 24 条:高价值判定阈值例外——ENUM:164「调整须最高权限审批并留痕」,提交即进统一审批的最高权限策略,批准才转正;
 * 394-R2:最高权限本人提交的提交即批准,不进最高权限复核单。
 * <p>第十八批 FS 段第 600 条(BSM:576 同句;第十八批裁决 74「最高权限本人提交即生效」):最高权限本人提交的草案落库后同一事务即转正({@link #activateOwn})。
 */
@Service
public class SettlementConfigWriteService {

    private static final String PERM = "settlement.config.manage";
    /** COALESCE 哨兵字面量:写面拒绝用户直接传入(否则与 NULL 种子同键但转正的 IS NOT DISTINCT FROM 删不掉致 500)。 */
    private static final Set<String> SCOPE_SENTINELS = Set.of("__DEFAULT__", "__ANY__", "__ALL__");
    /** V340 全局默认种子行 id(禁止软删;见 {@link #rejectDefaultSeedArchive})。V373:pgc_default(G 预扣全局默认)。 */
    private static final Set<String> DEFAULT_SEED_IDS =
            Set.of("bcrc_default_sales", "bcrc_default_non_sales", "pgc_default");
    /** 1135-R2：在别的页面保存、并进同一条草案队列的配置，撤回与 {@link #myDrafts} 按各自保存口的权限码；没列的都是 {@link #PERM}。 */
    private static final Map<String, String> DRAFT_PERMISSIONS = Map.of("property_fee_rate", "finance.property_fee.manage",
            "refund_authority_limit", "refund.authority.manage",
            "member_level", "customer.loyalty.manage", "check_in_tier", "customer.loyalty.manage", "birthday_rule", "customer.loyalty.manage",
            "turnover_rent_rule", "finance.turnover_rent.bill", "attribution_rule", "analytics.operating_params.manage");
    /** 第十八批第 24 条:高价值判定阈值调整的统一审批策略(SupervisorReviewService 同名策略,最高权限)。 */
    public static final String HIGH_VALUE_THRESHOLD_ACTION = "settlement.high_value_threshold.configure";
    public static final String HIGH_VALUE_THRESHOLD_OBJECT = "high_value_threshold";

    private final JdbcSettlementConfigWriteRepository writeRepository;
    private final RevenueStreamAttributionRepository attributionRepository;
    private final OperatingParamsService operatingParamsService;
    private final AuditEventService auditEventService;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final AuthorizationService auth;
    private final ObjectMapper json;
    private final InternalPriceScope internalPriceScope;
    private final BusinessDayResolver businessDays;
    private final SettlementConfigScheduledActivationService scheduledActivation;
    // 第十八批 DH 段第 395 条 E1-GC-R5：预估成本、渠道费两层、门票综合服务费、内部结算价改动先试算，会让可售通票最不利一份池变负的 409。
    private final PassPoolFloorGuard poolFloor;
    // 第十八批 DR 段第 622 条 622-R2：内部结算价生效起始日期等于提供方当天的，批准时当场转正。
    private final InternalPriceScheduledActivationService internalPriceActivation;
    private final CommissionRateNotices commissionNotices;
    private final MemberLevelMultipliers levelMultipliers;

    public SettlementConfigWriteService(JdbcSettlementConfigWriteRepository writeRepository,
                                        RevenueStreamAttributionRepository attributionRepository,
                                        OperatingParamsService operatingParamsService,
                                        AuditEventService auditEventService,
                                        IdempotencyService idempotency,
                                        SupervisorReviewService reviews,
                                        SupervisorReviewRepository reviewRepository,
                                        AuthorizationService auth,
                                        ObjectMapper json,
                                        InternalPriceScope internalPriceScope,
                                        BusinessDayResolver businessDays,
                                        SettlementConfigScheduledActivationService scheduledActivation,
                                        PassPoolFloorGuard poolFloor,
                                        InternalPriceScheduledActivationService internalPriceActivation,
                                        CommissionRateNotices commissionNotices,
                                        MemberLevelMultipliers levelMultipliers) {
        this.writeRepository = writeRepository;
        this.attributionRepository = attributionRepository;
        this.operatingParamsService = operatingParamsService;
        this.auditEventService = auditEventService;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.auth = auth;
        this.json = json;
        this.internalPriceScope = internalPriceScope;
        this.businessDays = businessDays;
        this.scheduledActivation = scheduledActivation;
        this.poolFloor = poolFloor;
        this.internalPriceActivation = internalPriceActivation;
        this.commissionNotices = commissionNotices;
        this.levelMultipliers = levelMultipliers;
    }

    /**
     * 第 1135 条 1135-R2（PGM:659「普通岗位没有跨项目查看权；只有项目之上的获授权岗位才可以跨项目汇总」）：按综合体核范围，没写综合体的
     * 按商户所属综合体，两样都没有的是全国通用的配置。返回操作人编号。
     */
    public String requireManage(String projectId, String merchantId) {
        return requireScope(PERM, projectId, merchantId);
    }

    /** 1135-R2：转正、下线按这一行所属的综合体核；取不到行的只核权限码与平台域，让原来的 400 照旧报。 */
    public String requireManageRow(String configType, String id) {
        return requireRowScope(PERM, configType, id);
    }

    /** 1135-R2：撤回按这一类草案保存口的权限码核，范围同样按行取。 */
    public String requireWithdrawRow(String configType, String id) {
        return requireRowScope(DRAFT_PERMISSIONS.getOrDefault(configType, PERM), configType, id);
    }

    /** 1152-R2（规矩 48「送审的申请没批的能撤回：申请人自己撤回」）：这一类里本人提交、还没批的草案，给提交页面列出来撤回。 */
    public List<PendingConfigDraft> myDrafts(String configType) {
        auth.requirePermission(DRAFT_PERMISSIONS.getOrDefault(configType, PERM));
        auth.requirePlatformScope();
        String me = auth.currentActor().id();
        return writeRepository.listPendingConfigDrafts().stream()
                .filter(draft -> draft.configGroup().equals(configType) && me.equals(draft.updatedBy())).toList();
    }

    private String requireRowScope(String permission, String configType, String id) {
        auth.requirePermission(permission);
        auth.requirePlatformScope();
        // 内部结算价由域主管公司的人审批（ENUM:54），公司人员不挂综合体，范围由 InternalPriceScope 核。
        var row = "internal_price_item".equals(configType) ? null : writeRepository.findConfigScope(configType, id);
        return row == null ? auth.currentActor().id() : requireScope(permission, row.projectId(), row.merchantId());
    }

    /** 写了综合体就只核它：商户可以在几个综合体经营（PGM:659），不能再要求够得着它的主项目。 */
    private String requireScope(String permission, String projectId, String merchantId) {
        String project = trimToNull(projectId);
        return auth.requireConfigScope(permission, "这份配置全国通用，要有全部项目范围的授权",
                project != null ? project : businessDays.projectOfMerchant(trimToNull(merchantId)));
    }

    /** 第 600 条：提交人就是已登录的最高权限本人。先比编号——直调服务时没有登录人。 */
    static boolean masterSelf(AuthorizationService auth, String actorId) {
        return SessionIssuer.MASTER_USER_ID.equals(actorId) && auth.isMasterAuthority(auth.currentActor());
    }

    /** 第 600 条：最高权限本人提交的草案走同一条转正路径即转正；其余人照旧留草案等他人复核。 */
    private void activateOwn(String configType, String landedId, String actorId) {
        if (masterSelf(auth, actorId)) {
            activateDraft(configType, landedId, actorId);
        }
    }

    /** 第 600 条、第 1136 条：在别的页面保存的草案（营业额抽成规则、物业费单价、退款额度），最高权限本人提交的在落草案的同一事务里转正。 */
    @EventListener
    @Transactional
    public void configDraftSaved(ConfigDraftSaved event) {
        activateOwn(event.configType(), event.draftId(), auth.currentActor().id());
    }

    // ================= §2 落草案(audit business_id 用仓储 RETURNING 的真实落地 id)=================

    @Transactional
    public void saveDistributionMethod(DistributionMethodRequest request, String actorId) {
        DistributionMethodRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        // S8 语义收窄(V374):method_type 仅指【第二段】的分配方式,只有 by_rank_tier 有意义;
        //   by_venue_per_guest / by_fixed_amount 已由商户级固定规则(每客单价/固定额,第一段)取代,写入口下线。
        String method = requireOneOf(req.methodType(), "method_type", "by_rank_tier");
        // 第 75 条（ENUM L52「初始有效期不超过后台配置的上限（业务参数，按项目可配，出厂默认三个月，须同时配置上下限）」）：
        //   短期经营激励单次有效期上限＝数值 + 单位（V368「也可以三天」），连同该参数的下限、上限（同一单位）四项同时必填，1 ≤ 下限 ≤ 数值 ≤ 上限。
        String termUnit = requireOneOf(req.specialApprovalTermUnit(), "special_approval_term_unit", "day", "month");
        Integer termValue = req.specialApprovalTermValue();
        Integer termMin = req.specialApprovalTermMinValue();
        Integer termMax = req.specialApprovalTermMaxValue();
        if (termValue == null || termMin == null || termMax == null || termMin < 1 || termValue < termMin || termValue > termMax) {
            throw ApiException.badRequest("VALIDATION_FAILED", "短期经营激励单次有效期上限须同时填写数值（special_approval_term_value）、"
                    + "单位、下限（special_approval_term_min_value）与上限（special_approval_term_max_value），下限不小于 1，数值须在上下限内");
        }
        // 第十八批 BQ 段第 371 条 371-R1（BSM:521「必须填写生效起始日期……按指定日期生效，不即改即生效」）：生效起始日期必填、不得早于该范围当前营业日（第十八批 DR 段第 622 条 622-R1：等于当天的批准即生效，晚于当天的批准后待生效、到日由系统转正）。
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), req.projectId(), null);
        String scopeKey = defaultScope(req.projectId());
        String landedId = writeRepository.upsertDistributionMethodDraft(draftId("tdc_d_", scopeKey, idem),
                req.projectId(), method, termValue, termUnit, termMin, termMax, effectiveFrom, actorId);
        String unitLabel = "day".equals(termUnit) ? " 天" : " 个月";
        audit("settlement.config.ticket_distribution_configs.updated", "ticket_distribution_configs", landedId, idem,
                Map.of("project_scope", scopeKey, "method_type", method,
                        "special_approval_term", termValue + unitLabel + "（下限 " + termMin + unitLabel + "，上限 " + termMax + unitLabel + "）",
                        "effective_from", effectiveFrom.toString()));
        activateOwn("distribution_method", landedId, actorId);
    }

    @Transactional
    public void saveMerchantRate(MerchantRateRequest request, String actorId) {
        MerchantRateRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        String merchantId = requireText(req.merchantId(), "merchant_id");
        rejectSentinel(merchantId, "merchant_id");
        requireSupervisingCompanyWhenOther(merchantId);
        Long perGuest = req.perGuestCent();
        Long fixed = req.fixedAmountCent();
        // S8/V374 二选一:同行双值无从消歧(两段化后没有项目级 method 兜底),落库前拦住并直说该怎么填。
        if ((perGuest == null) == (fixed == null)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "每客单价(per_guest_cent)与固定额(fixed_amount_cent)必须二选一:该酒吧按哪种固定规则拿第一段,只能配一种");
        }
        requireNonNegative(perGuest, "per_guest_cent");
        requireNonNegative(fixed, "fixed_amount_cent");
        String ruleType = perGuest != null ? "per_guest" : "fixed";
        String scopeKey = defaultScope(req.projectId()) + "|" + merchantId;
        String landedId = writeRepository.upsertMerchantRateDraft(draftId("tdmr_d_", scopeKey, idem),
                req.projectId(), merchantId, ruleType, perGuest, fixed, actorId);
        audit("settlement.config.ticket_distribution_merchant_rates.updated",
                "ticket_distribution_merchant_rates", landedId, idem,
                Map.of("project_scope", defaultScope(req.projectId()), "merchant_id", merchantId,
                        "rule_type", ruleType,
                        "per_guest_cent", perGuest == null ? "-" : String.valueOf(perGuest),
                        "fixed_amount_cent", fixed == null ? "-" : String.valueOf(fixed)));
        activateOwn("merchant_rate", landedId, actorId);
    }

    @Transactional
    public PoolOverflowResult saveComprehensiveServiceFee(ComprehensiveServiceFeeRequest request, String actorId) {
        ComprehensiveServiceFeeRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        rejectSentinel(req.merchantId(), "merchant_id");
        rejectSentinel(req.ticketTypeId(), "ticket_type_id");
        // S2:票种须真实存在。不校验的话坏 id 会撞 V365 的 fk_csfc_ticket_type 抛 500,
        //   业务人员只看到「系统错误」,不知道是票种填错了;这里先拦成中文 400。
        String ticketTypeId = trimToNull(req.ticketTypeId());
        if (ticketTypeId != null && !writeRepository.ticketTypeExists(ticketTypeId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "票种不存在,请从票种下拉中选择:" + ticketTypeId);
        }
        int feeBps = requireBps(req.feeBps(), "fee_bps");
        Long fixed = req.fixedAmountCent();
        // 二选一(对齐 V328 chk_csfc_fee_mode):配固定额则 fee_bps 必 0;固定额 ≥0。
        if (fixed != null) {
            requireNonNegative(fixed, "fixed_amount_cent");
            if (feeBps != 0) {
                throw ApiException.badRequest("VALIDATION_FAILED",
                        "比例费率（fee_bps）与固定金额（fixed_amount_cent）只能二选一：设置固定金额时比例必须为 0");
            }
        }
        // V336 月度封顶(可选·默认不封顶):非空则 ≥0(对齐 chk_csfc_monthly_cap);比例与固定额两模式共用。
        Long cap = req.monthlyCapAmountCent();
        if (cap != null) {
            requireNonNegative(cap, "monthly_cap_amount_cent");
        }
        ParameterBounds.require(fixed == null ? "综合服务费率（万分比）" : "综合服务费固定额（分）", 0, req.minFeeValue(),
                fixed == null ? feeBps : fixed, req.maxFeeValue(), fixed == null ? 10000 : null);
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), req.projectId(), req.merchantId());
        String scopeKey = defaultScope(req.projectId()) + "|" + anyScope(req.merchantId())
                + "|" + anyScope(ticketTypeId);
        String landedId = writeRepository.upsertComprehensiveServiceFeeDraft(draftId("csfc_d_", scopeKey, idem),
                req.projectId(), req.merchantId(), ticketTypeId, feeBps, fixed, cap, req.minFeeValue(), req.maxFeeValue(), effectiveFrom, actorId);
        // 第十八批 DP 段第 512 条 512-R1（2026-12-10 18DP 控制席判定第 1 点）：负池照拦；超池照存、照送审，明细随响应带回。
        // 第 600 条：最高权限本人提交即转正，在转正时试（负池照拦，超池直接生效并自动记批准）。
        List<OverflowLine> poolOverflow = masterSelf(auth, actorId) ? List.of() : poolFloor.requireDraft(SingleRowConfig.COMPREHENSIVE_SERVICE_FEE, landedId, actorId);
        audit("settlement.config.comprehensive_service_fee_configs.updated",
                "comprehensive_service_fee_configs", landedId, idem,
                Map.of("project_scope", defaultScope(req.projectId()),
                        "merchant_scope", anyScope(req.merchantId()),
                        "ticket_type_scope", anyScope(ticketTypeId),
                        "fee_bps", String.valueOf(feeBps),
                        "fixed_amount_cent", fixed == null ? "-" : String.valueOf(fixed),
                        "monthly_cap_amount_cent", cap == null ? "-" : String.valueOf(cap),
                        "min_fee_value", req.minFeeValue().toString(), "max_fee_value", req.maxFeeValue().toString(),
                        "effective_from", effectiveFrom.toString()));
        activateOwn("comprehensive_service_fee", landedId, actorId);
        return new PoolOverflowResult(landedId, poolOverflow);
    }

    @Transactional
    public void saveComboDiscount(ComboDiscountRequest request, String actorId) {
        ComboDiscountRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        // 第十八批 AW 段 339-R1（BSM:754「允许误差可配（业务参数，全平台统一可配，出厂默认 5 元，须同时配置上下限）」）：
        //   只配全平台一行；误差与上下限三者必填、0 ≤ 下限 ≤ 误差 ≤ 上限（单位：分）。293-R1 起不再有套票折扣归属。
        if (trimToNull(req.projectId()) != null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "通票凑整参数全平台统一配置，不按项目");
        }
        Long tolerance = req.roundingToleranceCent();
        Long toleranceMin = req.roundingToleranceMinCent();
        Long toleranceMax = req.roundingToleranceMaxCent();
        if (tolerance == null || toleranceMin == null || toleranceMax == null
                || toleranceMin < 0 || toleranceMin > tolerance || tolerance > toleranceMax) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "凑整允许误差须同时填写上下限，且 0 ≤ 下限 ≤ 允许误差 ≤ 上限（rounding_tolerance_cent、rounding_tolerance_min_cent、"
                            + "rounding_tolerance_max_cent，单位：分）");
        }
        // 第十八批 AT 段 292-R1（BSM:754「尾数落在后台配置的允许尾数集合内——业务参数，全平台统一可配，出厂默认 8、9、0」）：
        // 留空＝出厂 8、9、0；每项须为 0～9、至少一个；去重升序存成数字串。取值只认全平台默认行。
        String endings = com.complex.platform.ticketing.ComboPriceToleranceConfigPort.FACTORY_ALLOWED_ENDINGS;
        if (req.roundingAllowedEndings() != null) {
            java.util.TreeSet<Integer> digits = new java.util.TreeSet<>();
            for (Integer digit : req.roundingAllowedEndings()) {
                if (digit == null || digit < 0 || digit > 9) {
                    throw ApiException.badRequest("VALIDATION_FAILED", "rounding_allowed_endings 每项须为 0 到 9 的整数");
                }
                digits.add(digit);
            }
            if (digits.isEmpty()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "rounding_allowed_endings 至少选一个尾数");
            }
            endings = digits.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining());
        }
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), null, null);
        String scopeKey = defaultScope(null);
        String landedId = writeRepository.upsertComboDiscountDraft(draftId("tcdc_d_", scopeKey, idem),
                tolerance, toleranceMin, toleranceMax, endings, effectiveFrom, actorId);
        audit("settlement.config.ticket_combo_discount_configs.updated",
                "ticket_combo_discount_configs", landedId, idem,
                Map.of("project_scope", scopeKey, "rounding_tolerance_cent", String.valueOf(tolerance),
                        "rounding_tolerance_min_cent", String.valueOf(toleranceMin),
                        "rounding_tolerance_max_cent", String.valueOf(toleranceMax), "rounding_allowed_endings", endings,
                        "effective_from", effectiveFrom.toString()));
        activateOwn("combo_discount", landedId, actorId);
    }

    @Transactional
    public PoolOverflowResult saveChannelFee(ChannelFeeRequest request, String actorId) {
        ChannelFeeRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        rejectSentinel(req.channel(), "channel");
        // 第十八批第 3 条(BSM L749「渠道费用分两层、性质不同不可混用」):通路费按支付通路、只按比例(ENUM L52/L86 均以费率计);
        //   销售渠道费按第三方销售渠道,比例或每张票固定金额。
        String feeLayer = requireOneOf(req.feeLayer(), "fee_layer", "route", "sales");
        int feeBps = requireBps(req.feeBps(), "fee_bps");
        Long fixed = req.fixedAmountCent();
        if ("route".equals(feeLayer)) {
            requireText(req.channel(), "channel");
            if (fixed != null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "通路费只按比例(fee_bps)配置,不配每张票固定金额(fixed_amount_cent)");
            }
        }
        // V381 二选一(对齐 chk_cfc_fee_mode):配每张票固定金额则 fee_bps 必 0;固定金额 ≥0。
        if (fixed != null) {
            requireNonNegative(fixed, "fixed_amount_cent");
            if (feeBps != 0) {
                throw ApiException.badRequest("VALIDATION_FAILED",
                        "比例与每张票固定金额二选一:配了固定金额(fixed_amount_cent),抽成万分比(fee_bps)必须为 0");
            }
        }
        // 511-R8（BSM:749「不得减免」）：通路费或指明渠道的销售渠道费填 0 等于免收；第三方通用行照旧可为 0（出厂即 0），缺配由上线检查拦。
        boolean fallbackRow = "sales".equals(feeLayer) && trimToNull(req.channel()) == null;
        if (!fallbackRow && feeBps == 0 && (fixed == null || fixed == 0)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "route".equals(feeLayer)
                    ? "通路费比例(fee_bps)必须大于 0" : "指明渠道的销售渠道费,比例(fee_bps)与每张票固定金额(fixed_amount_cent)至少一个大于 0");
        }
        ParameterBounds.require(fixed != null ? "每张票固定金额（分）" : "route".equals(feeLayer) ? "通路费率（万分比）" : "销售渠道费率（万分比）",
                fallbackRow ? 0 : 1, req.minFeeValue(), fixed == null ? feeBps : fixed, req.maxFeeValue(), fixed == null ? 10000 : null);
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), req.projectId(), null);
        String scopeKey = defaultScope(req.projectId()) + "|" + feeLayer + "|" + channelScope(req.channel());
        String landedId = writeRepository.upsertChannelFeeDraft(draftId("cfc_d_", scopeKey, idem),
                req.projectId(), feeLayer, req.channel(), feeBps, fixed, req.minFeeValue(), req.maxFeeValue(), effectiveFrom, actorId);
        // 第十八批 DP 段第 512 条 512-R1（2026-12-10 18DP 控制席判定第 1 点）：负池照拦；超池照存、照送审，明细随响应带回。
        // 第 600 条：最高权限本人提交即转正，在转正时试（负池照拦，超池直接生效并自动记批准）。
        List<OverflowLine> poolOverflow = masterSelf(auth, actorId) ? List.of() : poolFloor.requireDraft(SingleRowConfig.CHANNEL_FEE, landedId, actorId);
        audit("settlement.config.channel_fee_configs.updated", "channel_fee_configs", landedId, idem,
                Map.of("project_scope", defaultScope(req.projectId()), "fee_layer", feeLayer,
                        "channel", channelScope(req.channel()), "fee_bps", String.valueOf(feeBps),
                        "fixed_amount_cent", fixed == null ? "-" : String.valueOf(fixed), "effective_from", effectiveFrom.toString(),
                        "min_fee_value", req.minFeeValue().toString(), "max_fee_value", req.maxFeeValue().toString()));
        activateOwn("channel_fee", landedId, actorId);
        return new PoolOverflowResult(landedId, poolOverflow);
    }

    @Transactional
    public void saveCommissionNoticePeriod(SettlementConfigWriteRequests.CommissionNoticePeriodRequest request, String actorId) {
        var req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        String bar = requireText(req.merchantId(), "merchant_id");
        LocalDate date = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), null, bar);
        String id = commissionNotices.savePeriod(draftId("bcnp_d_", bar, idem), bar, req, date, actorId);
        audit("settlement.config.bar_commission_notice_periods.updated", "bar_commission_notice_periods", id, idem,
                Map.of("merchant_id", bar, "notice_days", req.noticeDays().toString(), "min_days", req.minDays().toString(),
                        "max_days", req.maxDays().toString(), "effective_from", date.toString()));
        activateOwn("commission_notice_period", id, actorId);
    }

    /**
     * 第 1139 条 1139-R1（PGM:743「切换日期由后台配置（业务参数，按综合体统一可配，须同时配置上下限）」）：某综合体的生效日期范围落草案，换人转正后按生效起始日期
     * 生效。这份范围自己的生效起始日期只要求不早于今天，不套它自己。
     */
    @Transactional
    public void saveEffectiveDateRange(SettlementConfigWriteRequests.EffectiveDateRangeRequest request, String actorId) {
        var req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        String project = requireText(req.projectId(), "project_id");
        Integer earliest = req.earliestDays();
        Integer latest = req.latestDays();
        if (earliest == null || latest == null || earliest < 0 || earliest > latest) {
            throw ApiException.badRequest("VALIDATION_FAILED", "最早、最晚距今天数须同时填写，满足 0 ≤ 最早 ≤ 最晚");
        }
        if (!writeRepository.projectExists(project)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "综合体不存在，请从下拉中选择");
        }
        LocalDate effectiveFrom = scheduledActivation.requireNotBeforeToday(req.effectiveFrom(), project, null);
        String id = writeRepository.upsertEffectiveDateRangeDraft(draftId("sedr_d_", project, idem), project, earliest, latest, effectiveFrom, actorId);
        audit("settlement.config.effective_date_range.updated", "settlement_effective_date_ranges", id, idem,
                Map.of("project_scope", project, "earliest_days", earliest.toString(), "latest_days", latest.toString(),
                        "effective_from", effectiveFrom.toString()));
        activateOwn("effective_date_range", id, actorId);
    }

    /**
     * 第 1122 条 1122-R2（BSM:1070「最高折扣额度设下限……（安全阈值，按项目可配，调整须最高权限审批并留痕，出厂默认八折，须同时配置上下限）」
     * 「最高折扣额度可按岗位分档配置」「现场打折必须选择原因分类」）：某综合体的现场打折规则落草案。
     */
    @Transactional
    public void saveBarDiscountRule(SettlementConfigWriteRequests.BarDiscountRuleRequest request, String actorId) {
        var req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        String project = requireText(req.projectId(), "project_id");
        Integer floor = req.floorBps();
        Integer min = req.minFloorBps();
        Integer max = req.maxFloorBps();
        Map<String, Integer> positions = req.positionFloors();
        if (floor == null || min == null || max == null || min < 1 || min > floor || floor > max || max > 10000
                || positions == null || !positions.keySet().equals(Set.copyOf(BarDiscountRules.POSITIONS))
                || positions.values().stream().anyMatch(bps -> bps == null || bps < floor || bps > max)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "折扣下限、能填的最低与最高、六个岗位的最低折都要填（万分比，八折填 8000），"
                    + "且 1 ≤ 能填的最低 ≤ 折扣下限 ≤ 各岗位最低折 ≤ 能填的最高 ≤ 10000");
        }
        List<String> reasons = req.reasonCategories() == null ? List.of() : req.reasonCategories().stream().map(reason -> trimToNull(reason)).toList();
        if (reasons.isEmpty() || reasons.stream().anyMatch(Objects::isNull) || Set.copyOf(reasons).size() < reasons.size()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "原因分类至少填一项，不能留空或重复");
        }
        if (!writeRepository.projectExists(project)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "综合体不存在，请从下拉中选择");
        }
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), project, null);
        String id = writeRepository.upsertBarDiscountRuleDraft(draftId("bdr_d_", project, idem), project, floor, min, max, positions, reasons,
                effectiveFrom, actorId);
        audit("settlement.config.bar_discount_rule.updated", "bar_discount_rules", id, idem,
                Map.of("project_scope", project, "floor_bps", floor, "min_floor_bps", min, "max_floor_bps", max, "position_floors", positions,
                        "reason_categories", reasons, "effective_from", effectiveFrom.toString()));
        activateOwn("bar_discount_rule", id, actorId);
    }

    /**
     * V340(P0-D/CFG-01)卡座提成费率落草案:项目 × 商户 × 角色档,万分比。
     * 出厂种子 sales=1500 / non_sales=1000(= 改造前写死值);此处只写草案,复核批准后到生效起始日期引擎才读到(371-R1)。
     */
    @Transactional
    public void saveCommissionRate(CommissionRateRequest request, String actorId) {
        CommissionRateRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        rejectSentinel(req.merchantId(), "merchant_id");
        String roleType = requireOneOf(req.roleType(), "role_type", "sales", "non_sales");
        Integer rateBp = req.rateBp();
        Integer min = req.minRateBp();
        Integer max = req.maxRateBp();
        if (rateBp == null || min == null || max == null || min < 0 || min > rateBp || rateBp > max || max > 10000) {
            throw ApiException.badRequest("VALIDATION_FAILED", "提成率、下限、上限须同时填写，满足 0 ≤ 下限 ≤ 提成率 ≤ 上限 ≤ 10000（万分比）");
        }
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), req.projectId(), req.merchantId());
        String scopeKey = defaultScope(req.projectId()) + "|" + anyScope(req.merchantId()) + "|" + roleType;
        commissionNotices.validateDraft(req.projectId(), req.merchantId(), roleType, rateBp, effectiveFrom);
        String landedId = writeRepository.upsertCommissionRateDraft(draftId("bcrc_d_", scopeKey, idem),
                req.projectId(), req.merchantId(), roleType, rateBp, min, max, effectiveFrom, actorId);
        audit("settlement.config.bar_commission_rate_configs.updated",
                "bar_commission_rate_configs", landedId, idem,
                Map.of("project_scope", defaultScope(req.projectId()), "merchant_id", anyScope(req.merchantId()),
                        "role_type", roleType, "rate_bp", rateBp.toString(), "min_rate_bp", min.toString(), "max_rate_bp", max.toString(),
                        "effective_from", effectiveFrom.toString()));
        activateOwn("commission_rate", landedId, actorId);
    }

    /**
     * S6(V373)赠送权益预扣规则落草案:项目 × 票种。两模式二选一(镜像 chk_pgc_amount):
     * by_item 按件计=票面推导、不许带整额(带了也没人读=必然口径漂);by_ticket_amount 按票计=整额必填 ≥0
     * (0=预扣关闭态,合法)。差额处理规则三选一,留空=platform_absorb(S7 消费,本刀只落快照)。
     * 第十八批 DO 段第 521 条 521-R1（追-143「格子删掉」）：不再收、存、留痕每月封顶。
     */
    @Transactional
    public PoolOverflowResult savePassGiftCost(PassGiftCostRequest request, String actorId) {
        PassGiftCostRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        rejectSentinel(req.ticketTypeId(), "ticket_type_id");
        // 票种须真实存在(照 S2 综合服务费先例):坏 id 拦成中文 400,不落到 fk_pgc_ticket_type 抛 500。
        String ticketTypeId = trimToNull(req.ticketTypeId());
        if (ticketTypeId != null && !writeRepository.ticketTypeExists(ticketTypeId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "票种不存在,请从票种下拉中选择:" + ticketTypeId);
        }
        String mode = requireOneOf(req.predeductMode(), "prededuct_mode", "by_item", "by_ticket_amount");
        Long amount = req.ticketGiftAmountCent();
        Long amountMin = req.ticketGiftAmountMinCent();
        Long amountMax = req.ticketGiftAmountMaxCent();
        // 第十八批 DH 段第 395 条 E1-GC-R5（追-136「补上下限」；BSM:521「未填写上下限的参数不得上线」）：按票计整额、下限、上限三项同填，
        //   0 ≤ 下限 ≤ 整额 ≤ 上限（同凑整允许误差）；按件计由票面推导，三项都不收。
        if ("by_item".equals(mode)) {
            if (amount != null || amountMin != null || amountMax != null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "按件计由票面推导，不填整额与上下限");
            }
        } else if (amount == null || amountMin == null || amountMax == null || amountMin < 0 || amountMin > amount
                || amount > amountMax) {
            throw ApiException.badRequest("VALIDATION_FAILED", "按票计须同时填写赠送整额、下限、上限，满足 0 ≤ 下限 ≤ 整额 ≤ 上限");
        }
        // 18B 复核后裁决第 11 条「对，下线两个选项（推荐）」:差额一律留娱乐平台公司(ENUM L52),结转下期/回补当期池已下线。
        String variance = req.varianceHandling() == null || req.varianceHandling().isBlank()
                ? "platform_absorb"
                : requireOneOf(req.varianceHandling(), "variance_handling", "platform_absorb");
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), req.projectId(), null);
        String scopeKey = defaultScope(req.projectId()) + "|" + anyScope(ticketTypeId);
        String landedId = writeRepository.upsertPassGiftCostDraft(draftId("pgc_d_", scopeKey, idem),
                req.projectId(), ticketTypeId, mode, amount, amountMin, amountMax, variance, effectiveFrom, actorId);
        // 第十八批 DP 段第 512 条 512-R1（2026-12-10 18DP 控制席判定第 1 点）：负池照拦；超池照存、照送审，明细随响应带回。
        // 第 600 条：最高权限本人提交即转正，在转正时试（负池照拦，超池直接生效并自动记批准）。
        List<OverflowLine> poolOverflow = masterSelf(auth, actorId) ? List.of() : poolFloor.requireDraft(SingleRowConfig.PASS_GIFT_COST, landedId, actorId);
        audit("settlement.config.pass_gift_cost_configs.updated", "pass_gift_cost_configs", landedId, idem,
                Map.of("project_scope", defaultScope(req.projectId()),
                        "ticket_type_scope", anyScope(ticketTypeId),
                        "prededuct_mode", mode,
                        "ticket_gift_amount_cent", amount == null ? "-" : String.valueOf(amount),
                        "ticket_gift_amount_min_cent", amountMin == null ? "-" : String.valueOf(amountMin),
                        "ticket_gift_amount_max_cent", amountMax == null ? "-" : String.valueOf(amountMax),
                        "variance_handling", variance, "effective_from", effectiveFrom.toString()));
        activateOwn("pass_gift_cost", landedId, actorId);
        return new PoolOverflowResult(landedId, poolOverflow);
    }

    /**
     * 第十八批第 24 条 全平台高价值判定阈值（ENUM:164「与后台配置的固定金额阈值比较（安全阈值，全平台统一可配，调整须最高权限审批并留痕，
     * 出厂默认 5000 元，须同时配置上下限），大于或等于阈值即高价值」）：只落全平台一行草案（项目、商户为空），阈值与下限、上限同时必填
     * （0 ≤ 下限 ≤ 阈值 ≤ 上限）、理由必填；照酒吧营业日（BarBusinessDayService.submit）进最高权限审批，批准后按生效起始日期生效
     * （{@link #highValueThresholdDecided}），不走差人复核转正。已有一条在审草案时再提交 409。
     * 第十八批 BQ 段第 371 条 371-R3（BSM:521「必须填写生效起始日期……按指定日期生效」「无法判断是否涉及钱的，一律按涉及钱处理。」）：
     * 生效起始日期必填，不得早于平台默认当前营业日（第十八批 DR 段第 622 条 622-R1：等于当天的批准即生效，晚于当天的批准后待生效、到日由系统转正）。
     * 第十八批 CB 段第 394 条 394-R2（ENUM:164「调整须最高权限审批并留痕」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）：
     * 最高权限本人提交的不进最高权限复核单（发起人不能复核自己发起的单），同一事务批准（等于当天的当场生效，晚于当天的待生效、到日生效），留痕带 master_self_initiated。
     */
    @Transactional
    public void saveHighValueThreshold(HighValueThresholdRequest request, String actorId) {
        HighValueThresholdRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        Long threshold = req.highValueThresholdCent();
        Long min = req.highValueThresholdMinCent();
        Long max = req.highValueThresholdMaxCent();
        if (threshold == null || min == null || max == null || min < 0 || threshold < min || threshold > max) {
            throw ApiException.badRequest("VALIDATION_FAILED", "高价值判定阈值须同时填写阈值（high_value_threshold_cent）、"
                    + "下限（high_value_threshold_min_cent）与上限（high_value_threshold_max_cent），满足 0 ≤ 下限 ≤ 阈值 ≤ 上限");
        }
        String reason = requireText(req.reason(), "reason");
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), null, null);
        idempotency.execute("settlementHighValueThreshold", idem, req, () -> {
            String landedId = writeRepository.insertHighValueThresholdDraft(
                    draftId("hvt_d_", "__DEFAULT__|__ANY__", idem), threshold, min, max, effectiveFrom, actorId);
            if (landedId == null) {
                throw ApiException.conflict("HIGH_VALUE_THRESHOLD_REVIEW_PENDING",
                        "已有一条高价值判定阈值调整在最高权限审批中，审批结束后再提交");
            }
            if (auth.isMasterAuthority(auth.currentActor())) {
                scheduledActivation.schedule(SingleRowConfig.HIGH_VALUE_THRESHOLD, landedId, actorId, Instant.now());
                audit("settlement.config.high_value_thresholds.updated", "high_value_thresholds", landedId, idem,
                        Map.of("high_value_threshold_cent", String.valueOf(threshold),
                                "high_value_threshold_min_cent", String.valueOf(min),
                                "high_value_threshold_max_cent", String.valueOf(max),
                                "reason", reason, "effective_from", effectiveFrom.toString()));
                audit("settlement.config.draft.activated", "high_value_thresholds", landedId, null,
                        Map.<String, Object>of("config_group", "high_value_thresholds", "effective_from", effectiveFrom.toString(),
                                "master_self_initiated", true));
                return landedId;
            }
            String snapshot = reason + "\n" + encode(Map.of(
                    "previous_versions", writeRepository.listActiveHighValueThresholds(),
                    "proposed_config", Map.of("high_value_threshold_cent", threshold, "high_value_threshold_min_cent", min,
                            "high_value_threshold_max_cent", max, "reason", reason, "effective_from", effectiveFrom.toString())));
            var decision = reviews.evaluate(new SupervisorReviewEvaluateRequest(idem + ":review", snapshot, List.of(),
                    HIGH_VALUE_THRESHOLD_ACTION, HIGH_VALUE_THRESHOLD_OBJECT, landedId, 0L, snapshot, null, List.of()));
            if (!"pending_review".equals(decision.reviewStatus()) || !"top_authority".equals(decision.approvalLevel())) {
                throw ApiException.conflict("HIGH_VALUE_THRESHOLD_APPROVAL_REQUIRED", "高价值判定阈值调整必须进入最高权限审批");
            }
            writeRepository.setHighValueThresholdReviewId(landedId, decision.reviewId());
            audit("settlement.config.high_value_thresholds.updated", "high_value_thresholds", landedId, idem,
                    Map.of("high_value_threshold_cent", String.valueOf(threshold),
                            "high_value_threshold_min_cent", String.valueOf(min),
                            "high_value_threshold_max_cent", String.valueOf(max),
                            "reason", reason, "review_id", decision.reviewId(), "effective_from", effectiveFrom.toString()));
            return landedId;
        }, String.class);
    }

    /**
     * 第十八批第 24 条 最高权限审批结果回写（照 BarBusinessDayService.decided，核对象、动作、持久化状态与草案上的审批单号）：
     * 批准时生效起始日期等于当天的当场生效，晚于当天的待生效、到日由 {@link SettlementConfigScheduledActivationService#activateDue} 转正（旧生效行含出厂
     * hvt_default 软替换为 inactive；第十八批 DR 段第 622 条 622-R1）；批准时生效起始日期已过（早于当天；371-R3，照 BarBusinessDayService.decided 批准时已过点记 expired）草案下线、由提交人改期重报；驳回即草案下线、判定仍读原阈值。
     */
    @EventListener
    @Transactional
    public void highValueThresholdDecided(SupervisorReviewDecisionRecord decision) {
        if (!HIGH_VALUE_THRESHOLD_OBJECT.equals(decision.objectType()) || !HIGH_VALUE_THRESHOLD_ACTION.equals(decision.actionType())
                || !List.of("approved", "rejected").contains(decision.reviewStatus())) {
            return;
        }
        var persisted = reviewRepository.findSupervisorReviewById(decision.reviewId()).orElse(null);
        if (persisted == null || !Objects.equals(persisted.objectId(), decision.objectId())
                || !Objects.equals(persisted.reviewStatus(), decision.reviewStatus())
                || !Objects.equals(writeRepository.lockHighValueThresholdDraftReviewId(decision.objectId()), decision.reviewId())) {
            return;
        }
        String actor = auth.currentActor().id();
        Instant now = Instant.now();
        if ("approved".equals(decision.reviewStatus())) {
            LocalDate effectiveFrom = scheduledActivation.scheduleOrActivate(SingleRowConfig.HIGH_VALUE_THRESHOLD, decision.objectId(), actor, now);
            if (effectiveFrom == null) {
                writeRepository.softDeleteSingleRow(SingleRowConfig.HIGH_VALUE_THRESHOLD, decision.objectId(),
                        "审批通过时生效起始日期已过，未生效（" + decision.reviewId() + "）", actor, now);
            } else {
                audit("settlement.config.draft.activated", "high_value_thresholds", decision.objectId(), null,
                        Map.of("config_group", "high_value_thresholds", "effective_from", effectiveFrom.toString()));
            }
        } else {
            writeRepository.softDeleteSingleRow(SingleRowConfig.HIGH_VALUE_THRESHOLD, decision.objectId(),
                    "最高权限审批驳回（" + decision.reviewId() + "）", actor, now);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    @Transactional
    public void saveRankTiers(RankTiersRequest request, String actorId) {
        RankTiersRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        List<RankTierInput> tiers = req.tiers();
        if (tiers == null || tiers.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "档位列表不能为空");
        }
        String scopeKey = defaultScope(req.projectId());
        List<TierRow> rows = new ArrayList<>();
        for (RankTierInput t : tiers) {
            if (t.rankFrom() == null || t.rankTo() == null || t.shareBps() == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "档位必须填写 rank_from/rank_to/share_bps");
            }
            rows.add(new TierRow(draftId("trt_d_", scopeKey + ":" + t.rankFrom(), idem),
                    t.rankFrom(), t.rankTo(), t.shareBps()));
        }
        validateRankTierCoverage(rows);
        writeRepository.replaceRankTierDrafts(req.projectId(), rows, actorId);
        audit("settlement.config.ticket_distribution_rank_tiers.updated",
                "ticket_distribution_rank_tiers", scopeKey, idem,
                Map.of("project_scope", scopeKey, "tier_count", String.valueOf(rows.size())));
        if (masterSelf(auth, actorId)) {
            activateRankTiers(req.projectId(), actorId);
        }
    }

    @Transactional
    public void saveRevenueStreamAttribution(RevenueStreamAttributionRequest request, String actorId) {
        RevenueStreamAttributionRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        rejectSentinel(req.projectId(), "project_id");
        String stream = req.revenueStream();
        if (stream == null || !RevenueStreamAttributionRepository.REVENUE_STREAMS.contains(stream)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "收入流必须为以下之一：" + RevenueStreamAttributionRepository.REVENUE_STREAMS);
        }
        String kind = req.beneficiaryKind() == null || req.beneficiaryKind().isBlank()
                ? "entity" : req.beneficiaryKind().trim();
        if (!RevenueStreamAttributionRepository.BENEFICIARY_KINDS.contains(kind)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "受益方类型必须为以下之一：" + RevenueStreamAttributionRepository.BENEFICIARY_KINDS);
        }
        // 归「各商户自己」的收入流(订台低消/二次消费/额外酒水、非散台服务费)没有单一收款主体,主体列必须留空。
        String entityId = "entity".equals(kind) ? trimToNull(req.managementEntityId()) : null;
        // 1244-R1（看-6「保存和复核两处都拦」）。
        attributionRepository.requireOwner(stream, kind, entityId);
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), req.projectId(), null);
        String scopeKey = defaultScope(req.projectId()) + "|" + stream;
        String landedId = attributionRepository.upsertDraft(new RevenueStreamAttributionRecord(
                draftId("rsa_d_", scopeKey, idem), req.projectId(), stream, entityId, "active",
                actorId, Instant.now(), kind), effectiveFrom);
        audit("settlement.config.revenue_stream_attribution.updated", "revenue_stream_attribution", landedId, idem,
                Map.of("project_scope", defaultScope(req.projectId()), "revenue_stream", stream,
                        "beneficiary_kind", kind,
                        "management_entity_id", entityId == null ? "(归各商户自己)" : entityId,
                        "effective_from", effectiveFrom.toString()));
        activateOwn("revenue_stream_attribution", landedId, actorId);
    }

    // ================= 批10/E 内部结算 SKU 目录(V379/V380)=================

    /**
     * 目录条目落草案(新建与改价同一入口):itemCode 留空=新建(生成稳定码);非空=改既有条目。
     * 返回落地 itemCode —— 业务页「就地新建」拿它立刻建立引用(条目本身仍须他人复核转正后才有生效价)。
     *
     * <p>既有码的绑定商户不可改:业务表引用校验的根基是「条目商家=业务对象提供商家」,换商家等于把 A 家的成本
     * 价基整体划给 B 家,引用它的对象一夜之间全部跨商户 —— 要换提供方,请新建条目重新引用。
     */
    public String saveInternalPriceItem(InternalPriceItemRequest request, String actorId) {
        return saveInternalPriceItem(request, actorId, false).itemCode();
    }

    /**
     * 第十八批 DP 段第 512 条 512-R1（2026-12-10 18DP 控制席判定第 1 点）：保存配置草案的响应——逐票超池明细 pool_overflow，没有为空表；
     * 512-R4：另带落地草案编号 draft_id，页面凭它当场提交超池审批申请。
     */
    public record PoolOverflowResult(String draftId, List<OverflowLine> poolOverflow) {
    }

    /** 同上，内部结算价目录草案另带落地条目编码 item_code（业务页「就地新建」拿它立刻建立引用）。 */
    public record InternalPriceItemSaved(String itemCode, String draftId, List<OverflowLine> poolOverflow) {
    }

    /**
     * 第十八批 AW 段 291-R2（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批」）：提交人范围由
     * {@link InternalPriceScope#requireSubmitter} 前置校验；最高权限本人提交即生效——落草案后同一事务转正，0 价有券引用守卫照旧，
     * 只跳过他人复核，审计记 master_self_initiated。
     */
    @Transactional
    public InternalPriceItemSaved saveInternalPriceItem(InternalPriceItemRequest request, String actorId, boolean masterSelfInitiated) {
        InternalPriceItemRequest req = requireRequest(request);
        String idem = requireText(req.idempotencyKey(), "idempotency_key");
        // HP-P01：提供方可为经营主体（城市项目公司经营停车，BSM「内部结算价目录」「实际提供商品或服务的主体提交价格」），与商户二选一。
        String providerEntityId = trimToNull(req.providerEntityId());
        String merchantId = providerEntityId == null ? requireText(req.merchantId(), "merchant_id") : trimToNull(req.merchantId());
        if (merchantId != null && providerEntityId != null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "提供方须二选一：提供商家或提供主体");
        }
        String provider = merchantId != null ? merchantId : providerEntityId;
        rejectSentinel(provider, merchantId != null ? "merchant_id" : "provider_entity_id");
        String category = ContractScopeGuard.productTypeCode(requireText(req.category(), "category"));
        String itemName = requireText(req.itemName(), "item_name");
        String givenCode = trimToNull(req.itemCode());
        String itemCode = givenCode != null ? givenCode : "sku_" + Hashing.idempotencyCode(provider + "|" + itemName + "|" + idem);
        String draftId = draftId("ipc_d_", itemCode, idem);
        // PGM:303「同一次操作重复提交时，返回第一次的结果」：同一编号上次已存下并批准（最高权限提交即批准）的不再另存；放在日期校验之前，隔天再来也认得。
        if (writeRepository.catalogVersionApproved(draftId)) {
            return new InternalPriceItemSaved(itemCode, draftId, List.of());
        }
        Long price = req.priceCent();
        if (price == null || price < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "price_cent 必填且 ≥0(0=商户让利型合法价;没配价请不要建条目)");
        }
        if (merchantId != null) {
            if (!writeRepository.merchantExists(merchantId)) {
                throw ApiException.badRequest("VALIDATION_FAILED", "merchant_id 对应商户不存在:" + merchantId);
            }
            requireSupervisingCompanyWhenOther(merchantId);
        } else if (!writeRepository.businessEntityExists(providerEntityId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "provider_entity_id 对应经营主体不存在:" + providerEntityId);
        }
        // 第十八批 BA 段第 355 条 355-R1（BSM:521「必须填写生效起始日期……按指定日期生效，不即改即生效」；BSM:1671「指定生效时间并只影响后续业务」；
        // ENUM:187 按营业日）：生效起始日期必填，不得早于提供方当前营业日（照 234-R1 分红方案同句；
        // 第十八批 DR 段第 622 条 622-R2：等于当天的批准即生效，晚于当天的批准后待生效、到日由系统转正）。第 1139 条：另按商户所属综合体的生效日期范围核。
        LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(req.effectiveFrom(), null, merchantId);
        // 第十八批 DH 段第 395 条 E1P-R3（追-172、追-145）：每份件数填了须大于 0；批过的条目件数不能改（同绑定商户不可改），草案可改，不填＝沿用（新建为 1）。
        Integer pack = req.packQuantity();
        if (pack != null && pack <= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "每份件数须为大于 0 的整数");
        }
        if (givenCode != null) {
            String boundMerchant = writeRepository.catalogItemMerchant(itemCode);
            if (boundMerchant != null && !boundMerchant.equals(provider)) {
                throw ApiException.badRequest("CATALOG_ITEM_MERCHANT_IMMUTABLE",
                        "目录条目的绑定商户不可更改;要换提供方请新建条目并重新引用");
            }
            Integer approvedPack = writeRepository.catalogItemPack(itemCode);
            if (approvedPack != null) {
                if (pack != null && !pack.equals(approvedPack)) {
                    throw ApiException.badRequest("CATALOG_ITEM_PACK_IMMUTABLE", "该条目一份 " + approvedPack + " 件，不能改；件数不同请新建条目");
                }
                pack = approvedPack;
            }
        }
        String landedId = writeRepository.upsertInternalPriceItemDraft(
                draftId, itemCode, merchantId, providerEntityId, category, itemName, price, effectiveFrom, actorId, pack);
        // 第十八批 DP 段第 512 条 512-R1：他人提交负池照拦、超池照存并带回明细；最高权限本人提交即生效，在转正时按生效档试（超池直接生效并自动记批准）。
        List<OverflowLine> poolOverflow = masterSelfInitiated ? List.of() : poolFloor.requireCatalogDraft(landedId, actorId);
        auditEventService.recordSuccess("settlement.config.internal_price_catalog.updated", InternalPriceScope.SUBMIT,
                "internal_price_catalog", landedId, null, idem,
                Map.of("item_code", itemCode, merchantId != null ? "merchant_id" : "provider_entity_id", provider, "category", category,
                        "item_name", itemName, "price_cent", String.valueOf(price), "effective_from", effectiveFrom.toString()));
        if (masterSelfInitiated) {
            activateCatalogDraft(writeRepository.findCatalogDraftById(landedId), actorId, true);
        }
        return new InternalPriceItemSaved(itemCode, landedId, poolOverflow);
    }

    /**
     * 目录条目草案转正(activateDraft 专案分支):差人守卫 + Path 2 软替换 + <b>快照传播</b>。
     *
     * <p>🔴 资金级原子性:①旧生效行软替换/草案翻生效 与 ②四张业务表快照同步 必须同一事务 ——
     * 否则会出现"目录已是新价、业务表快照还是旧价"的窗口,核销/结算在窗口内按旧价固化,月底对不平。
     * 已发生的流水级固化(核销/结算记录)在传播里一个字节都不碰:已发生的不可改。
     *
     * <p>0 价守卫:券 internal_price 口径要求 >0(V301 chk_vd_internal_price)。有券引用时把价转正成 0,
     * 传播 UPDATE 会撞 DB 约束炸成 500;先验给复核人一句能看懂的话。
     */
    public void activateInternalPriceItem(String id, String actorId) {
        requireDifferentActor(writeRepository.singleRowDraftUpdatedBy(
                SingleRowConfig.INTERNAL_PRICE_ITEM, id), actorId);
        JdbcSettlementConfigWriteRepository.CatalogEntryRow draft = writeRepository.findCatalogDraftById(id);
        if (draft == null) {
            throw ApiException.badRequest("DRAFT_NOT_ACTIVATABLE", "草案不存在或非草案态,无法转正");
        }
        // 第十八批 AW 段 291-R1（ENUM:54「对应域主管公司审批」）：审批人须属该条目的域主管公司（提供主体自己提供的由该主体内部差人审批）。
        internalPriceScope.requireApprover(draft, actorId);
        activateCatalogDraft(draft, actorId, false);
    }

    /**
     * 目录草案批准主体：0 价有券引用守卫 → 生效起始日期守卫 → 置待生效（当天的当场转正）→ 审计（复核转正与最高权限本人提交共用）。
     * 第十八批 BA 段第 355 条 355-R1（BSM:521「经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」）：批准时生效起始日期早于提供方当前营业日的
     * 409 由提交人改期重报（草案不动）；第十八批 DR 段第 622 条 622-R2（看-1、看-2）：等于当天的批准即生效（{@link InternalPriceScheduledActivationService#promote}
     * 同一事务转正并同步业务快照），晚于当天的批准后待生效、到日由 {@link InternalPriceScheduledActivationService} 转正（最高权限免审批不免生效日期）。
     */
    private void activateCatalogDraft(JdbcSettlementConfigWriteRepository.CatalogEntryRow draft, String actorId,
                                      boolean masterSelfInitiated) {
        if (draft.priceCent() == 0 && writeRepository.countVoucherRefs(draft.itemCode()) > 0) {
            throw ApiException.badRequest("CATALOG_PRICE_ZERO_VOUCHER_REF",
                    "该条目已被实物券引用,内部结算价不可转正为 0(券口径要求内部价 >0);请先解除券引用或改为正价");
        }
        Instant now = Instant.now();
        EffectiveTiming timing = EffectiveTiming.of(draft.effectiveFrom(),
                InternalPriceScheduledActivationService.providerBusinessDate(businessDays, draft.merchantId(), now));
        if (timing.passed()) {
            throw ApiException.conflict("INTERNAL_PRICE_EFFECTIVE_DATE_PASSED", SettlementConfigScheduledActivationService.PASSED);
        }
        // 第十八批 DP 段第 512 条 512-R1：生效档——超池且超过批准额 409 PASS_POOL_OVERFLOW，最高权限本人直接生效并自动记一份已批准申请。
        poolFloor.approveCatalogDraft(draft.id(), actorId);
        requireActivated(writeRepository.scheduleInternalPriceItemDraft(draft.id(), actorId, now));
        if ("today".equals(timing.timing())) {
            internalPriceActivation.promote(draft, now);
        }
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("config_group", "internal_price_catalog");
        metadata.put("effective_from", draft.effectiveFrom().toString());
        if (masterSelfInitiated) {
            metadata.put("master_self_initiated", true);
        }
        audit("settlement.config.draft.activated", "internal_price_catalog", draft.itemCode(), null, metadata);
    }

    // ================= §3 复核转正(差人守卫 + Path 2 软替换)=================

    /**
     * 单行/归属/归因规则草案转正泛化(configType 白名单,不含 giveaway);差人守卫 + 资金级前态守卫。
     *
     * <p>V346(P0-E)新增 {@code turnover_rent_rule}(营业额抽成规则):写面在
     * {@code FinanceService.createTurnoverRentRule}(落草案),转正走本方法 default 分支——
     * 同 contract_id + merchant_id 的旧生效规则软替换为 inactive,草案翻为生效,起草人不得自审。
     *
     * <p>第十八批 DP 段第 512 条 512-R1：最高权限本人转正超池草案时守卫自动记的批准行与排期同一事务，生效起始日期已过 409 时一并回滚。
     */
    @Transactional
    public void activateDraft(String configType, String id, String actorId) {
        String type = requireText(configType, "config_type");
        String draftId = requireText(id, "id");
        Instant now = Instant.now();
        switch (type) {
            case "attribution_rule" -> // 差人守卫 + Path 2 转正在 batch0 OperatingParamsService 内;394-R1 最高权限本人起草的可本人转正。
                    operatingParamsService.activateRevenueAttributionRuleDraft(draftId, actorId, auth.isMasterAuthority(auth.currentActor()));
            // 批10/E:目录条目转正走专案分支(转正 + 快照传播同一事务,见方法注释)。
            case "internal_price_item" -> activateInternalPriceItem(draftId, actorId);
            // 第十八批第 24 条(ENUM:164「调整须最高权限审批并留痕」):高价值判定阈值只经最高权限审批生效,不在此差人转正。
            case "high_value_threshold" -> throw ApiException.forbidden("HIGH_VALUE_THRESHOLD_TOP_AUTHORITY_REQUIRED",
                    "高价值判定阈值调整须经最高权限审批，批准后自动生效，不能在此复核转正");
            default -> {
                SingleRowConfig cfg = SingleRowConfig.fromConfigType(type);
                requireDifferentActor(writeRepository.singleRowDraftUpdatedBy(cfg, draftId), actorId);
                if (cfg == SingleRowConfig.BAR_DISCOUNT_RULE && writeRepository.discountFloorChanged(draftId)
                        && !auth.isMasterAuthority(auth.currentActor())) {
                    throw ApiException.forbidden("MASTER_APPROVAL_REQUIRED", "折扣下限是安全阈值，调整须由最高权限批准");
                }
                if (cfg == SingleRowConfig.MEMBER_LEVEL) {
                    levelMultipliers.requireAscendingOnApproval(draftId);
                }
                if (cfg == SingleRowConfig.REVENUE_STREAM_ATTRIBUTION) {
                    attributionRepository.requireDraftOwner(draftId);
                }
                if (SettlementConfigScheduledActivationService.DATED.contains(cfg)) {
                    // 第十八批 BQ 段第 371 条 371-R1（BSM:521「经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」）：批准后待生效，
                    //   生效起始日期已过 409 SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED（改期重报）；第十八批 DR 段第 622 条 622-R1：等于当天的批准即生效，
                    //   晚于当天的到日由系统转正。
                    // 第十八批 DH 段第 395 条 E1-GC-R5：预估成本、渠道费、服务费以批准那一刻为准再试算（别的配置直接放过）。
                    // 第十八批 DP 段第 512 条 512-R1：生效档另试超池（超过批准额 409 PASS_POOL_OVERFLOW；最高权限本人直接生效并自动记批准）。
                    poolFloor.approveDraft(cfg, draftId, actorId);
                    LocalDate effectiveFrom = scheduledActivation.schedule(cfg, draftId, actorId, now);
                    audit("settlement.config.draft.activated", type, draftId, null,
                            Map.of("config_group", type, "effective_from", effectiveFrom.toString()));
                } else {
                    requireActivated(writeRepository.activateSingleRowDraft(cfg, draftId, actorId, now));
                    auditActivated(type, draftId);
                }
            }
        }
    }

    /**
     * 排名档位梯子整体转正(§3:换梯)。差人守卫 + 转正前区间覆盖复校(防并发双写两套草案梯被翻成重叠生效梯)。
     *
     * <p>🔴 资金级数据完整性:换梯 = "软替换旧生效梯 + 翻草案梯" 两步须<b>原子</b>。@Transactional 让仓储 REQUIRED 事务并入,
     * 若第②步翻 0 行致 {@code requireActivated} 抛错,第①步的停用一并回滚——否则旧生效梯被持久化 inactive、无草案可恢复,
     * 下月 by_rank_tier 会给全体商户 0 分账。<b>空草案</b>先守卫拒绝(DRAFT_NOT_ACTIVATABLE),根本不触发任何变更。
     */
    @Transactional
    public void activateRankTiers(String projectId, String actorId) {
        requireDifferentActor(writeRepository.rankTierDraftUpdatedBy(projectId), actorId);
        List<TierRow> draftTiers = writeRepository.listDraftRankTiers(projectId);
        if (draftTiers.isEmpty()) {
            throw ApiException.badRequest("DRAFT_NOT_ACTIVATABLE", "无待转正的排名档位草案");
        }
        validateRankTierCoverage(draftTiers);
        requireActivated(writeRepository.activateRankTierDrafts(projectId, actorId, Instant.now()));
        auditActivated("ticket_distribution_rank_tiers", defaultScope(projectId));
    }

    // ================= §2 软删(差人守卫)=================

    /**
     * 软删:status→inactive + archive_reason;差人守卫。
     * 白名单 = merchant_rate / revenue_stream_attribution(批1)+ commission_rate(V340;积分累计率第十八批 CB 段第 397 条已撤下)
     * + turnover_rent_rule(V346·P0-E 营业额抽成规则)。
     *
     * <p>V340 提成率必须可软删的理由:提成率一旦落了<b>商户级特例</b>行,该商户就永久被特例遮挡、
     * 再也回落不到项目/全局默认口径(改回同值只是又一条特例行)。软删 = 该特例下线、商户回落默认,且留档可追溯。
     *
     * <p>第十八批 DP 段第 512 条 512-R1：最高权限本人下线造成超池时守卫自动记的批准行与软删同一事务，0 行 400 时一并回滚。
     */
    @Transactional
    public void archive(String configType, String id, ArchiveRequest request, String actorId) {
        String type = requireText(configType, "config_type");
        String targetId = requireText(id, "id");
        ArchiveRequest req = requireRequest(request);
        String reason = requireText(req.archiveReason(), "archive_reason");
        Instant now = Instant.now();
        int rows;
        String table;
        switch (type) {
            case "merchant_rate" -> {
                table = "ticket_distribution_merchant_rates";
                requireDifferentActor(writeRepository.merchantRateActiveUpdatedBy(targetId), actorId);
                rows = writeRepository.softDeleteMerchantRate(targetId, reason, actorId, now);
            }
            // V340:提成费率的商户级特例条目可下线(回落项目/全局默认);全局默认种子受守卫保护。
            // 第十八批第 24 条:高价值判定阈值全平台只一行、只经最高权限审批调整,不再可软删。
            // V346(P0-E):营业额抽成规则可下线(合同终止/换规则),下线后该合同回落"无抽成规则"=不产生抽成应收。
            // S6(V373):赠送权益预扣规则的项目/票种特例条目可下线(回落上层默认);全局默认种子 pgc_default 受守卫保护
            //   (种子被删 → findPassGiftCostConfig 对全部核销结算 fail-loud)。
            // 批10/E:目录条目下线归档(软删留库):历史引用照旧可追溯;后续核销/结算解析不到生效价 → fail-closed。
            case "commission_rate", "turnover_rent_rule",
                    "pass_gift_cost", "internal_price_item", "revenue_stream_attribution" -> {
                SingleRowConfig cfg = SingleRowConfig.fromConfigType(type);
                table = cfg.table();
                rejectDefaultSeedArchive(targetId);
                requireDifferentActor(writeRepository.singleRowActiveUpdatedBy(cfg, targetId), actorId);
                if (cfg == SingleRowConfig.INTERNAL_PRICE_ITEM) {
                    // 1135-R2：内部结算价下线与转正是同一批人（对应域主管公司）。
                    var item = writeRepository.findActiveCatalogRow(targetId);
                    if (item != null) {
                        internalPriceScope.requireApprover(item, actorId);
                    }
                }
                // 1114-R1（看-6「你应该设想是如何不出现」）：换公司走改归属加复核，旧行与新行同一事务替换。
                if (cfg == SingleRowConfig.REVENUE_STREAM_ATTRIBUTION && attributionRepository.leavesRevenueUnattributed(targetId)) {
                    throw ApiException.conflict("REVENUE_ATTRIBUTION_REQUIRED", "下线后这类收入没有归属公司，要换公司请直接改归属");
                }
                // 第十八批 DH 段第 395 条 E1-GC-R5（追-136「配置时就拦」）：下线预估成本特例会回落到更粗的版本，先试算（别的配置直接放过）。
                // 第十八批 DP 段第 512 条 512-R1：下线即生效点，另试超池（改动类型 pass_gift_cost_archive）。
                poolFloor.archiveConfigRow(cfg, targetId, () -> writeRepository.softDeleteSingleRow(cfg, targetId, reason, actorId, now));
                boolean deferred = cfg == SingleRowConfig.COMMISSION_RATE && commissionNotices.announce(targetId, actorId, now, reason);
                rows = deferred ? 1 : writeRepository.softDeleteSingleRow(cfg, targetId, reason, actorId, now);
            }
            default -> throw ApiException.badRequest("UNSUPPORTED_ARCHIVE",
                    "该配置类型不支持软删:" + type);
        }
        if (rows == 0) {
            throw ApiException.badRequest("CONFIG_NOT_ARCHIVABLE", "配置不存在或已下线,无法软删");
        }
        audit("settlement.config.archived", table, targetId, req.idempotencyKey(),
                Map.of("config_type", type, "archive_reason", reason));
    }

    // ================= 校验/工具 =================

    /**
     * 排名档位区间覆盖守卫(§2):按 rankFrom 升序须【连续、首档 from=1、无重叠、无缺口】,
     * 且 Σ((rankTo-rankFrom+1)×shareBps)=10000(全池 100% 铺满)。任一违反 → 400。
     * 落草案与转正复校共用(转正复校防并发双写两套草案梯被一起翻成 Σ=20000/重叠的生效梯)。
     */
    private void validateRankTierCoverage(List<TierRow> tiers) {
        List<TierRow> sorted = new ArrayList<>(tiers);
        sorted.sort((a, b) -> Integer.compare(a.rankFrom(), b.rankFrom()));
        int expectedFrom = 1;
        long weightedSum = 0;
        for (TierRow t : sorted) {
            if (t.shareBps() < 0 || t.shareBps() > 10000) {
                throw ApiException.badRequest("VALIDATION_FAILED", "分账比例（share_bps）必须在 0 到 10000 基点之间");
            }
            if (t.rankTo() < t.rankFrom()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "每个档位的起始名次不能大于结束名次");
            }
            if (t.rankFrom() != expectedFrom) {
                throw ApiException.badRequest("VALIDATION_FAILED",
                        "排名档位必须连续且不重叠：期望起始名次为 " + expectedFrom + "，实际为 " + t.rankFrom());
            }
            weightedSum += (long) (t.rankTo() - t.rankFrom() + 1) * t.shareBps();
            expectedFrom = t.rankTo() + 1;
        }
        if (weightedSum != 10000L) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "排名档位加权分账比例合计必须恰为 10000 基点，当前为 " + weightedSum);
        }
    }

    /**
     * V340 兜底守卫:全局默认种子行(__DEFAULT__ 作用域)禁止软删。
     * 种子被删 → 读取侧 requireConfigured 会对<b>全部</b>账单/订单 fail-loud(提成算不了、票务积分发不了),
     * 属自伤操作。要改默认口径请「改」(落草案 → 复核转正),而不是把默认行下线。
     */
    private void rejectDefaultSeedArchive(String id) {
        if (DEFAULT_SEED_IDS.contains(id)) {
            throw ApiException.badRequest("DEFAULT_SEED_NOT_ARCHIVABLE",
                    "全局默认配置不可下线（下线后全平台将无默认口径可用）；如需调整请改其数值并复核转正");
        }
    }

    /**
     * 差人守卫:执行人 = 草案起草人 → 403(不能自行转正/软删自己的改动,须另一高权限人复核)。起草人 null 交给后续前态守卫。
     * 第十八批 CB 段第 394 条 394-R1（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 71）：
     * 最高权限本人起草或批准的可本人转正、下线（下线比的是该生效行最后更新人，即批准转正的人）。
     */
    private void requireDifferentActor(String drafter, String actor) {
        if (drafter != null && drafter.equals(actor) && !auth.isMasterAuthority(auth.currentActor())) {
            throw ApiException.forbidden("SELF_ACTIVATION_FORBIDDEN",
                    "不能自行转正/软删自己起草的改动,须另一高权限人复核批准");
        }
    }

    private void requireActivated(int rows) {
        if (rows == 0) {
            throw ApiException.badRequest("DRAFT_NOT_ACTIVATABLE", "草案不存在或非草案态,无法转正");
        }
    }

    private void auditActivated(String table, String businessId) {
        auditEventService.recordSuccess("settlement.config.draft.activated", PERM, table, businessId, null, null,
                Map.of("config_group", table));
    }

    private void audit(String eventName, String businessType, String businessId, String idempotencyKey,
                       Map<String, Object> metadata) {
        auditEventService.recordSuccess(eventName, PERM, businessType, businessId, null, idempotencyKey, metadata);
    }

    /**
     * 草案 id = {@code <prefix>} + SHA-256(scopeKey|idempotencyKey) 前 16 位(复用 {@link Hashing},落 VARCHAR(48) 内)。
     * 并入 idempotencyKey:同请求确定性/幂等,跨编辑轮 id 相异→不撞主键;草案槽唯一性由 (scope,is_draft) 部分索引保证。
     */
    private String draftId(String prefix, String scopeKey, String idempotencyKey) {
        return prefix + Hashing.idempotencyCode(scopeKey + "|" + idempotencyKey);
    }

    private static String defaultScope(String projectId) {
        return projectId == null || projectId.isBlank() ? "__DEFAULT__" : projectId;
    }

    private static String anyScope(String value) {
        return value == null || value.isBlank() ? "__ANY__" : value;
    }

    private static String channelScope(String channel) {
        return channel == null || channel.isBlank() ? "__ALL__" : channel;
    }

    /** §8:拒绝用户直接传 COALESCE 哨兵字面量(否则与 NULL 种子撞键、转正删不掉致 500)。null/空放行(=走默认口径)。 */
    /**
     * FS-024(ENUM L195「选“其他”的商户,必须在商户档案里指定一家主管公司并说明理由,未指定的不得开通任何结算与分账」):
     * 商户分账固定规则与内部结算价目录是商户开通分账/结算的写入口,「其他」业态且档案未指定主管公司的商户一律 409。
     */
    private void requireSupervisingCompanyWhenOther(String merchantId) {
        if (writeRepository.otherFormatWithoutSupervisingCompany(merchantId)) {
            throw ApiException.conflict("MERCHANT_SUPERVISING_COMPANY_MISSING",
                    "业态为「其他」的商户「" + merchantId + "」未在商户档案指定主管公司,未指定的不得开通任何结算与分账;请先补齐商户档案");
        }
    }

    private void rejectSentinel(String value, String field) {
        if (value != null && SCOPE_SENTINELS.contains(value.trim())) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    field + " 不能使用保留占位值（" + String.join("/", SCOPE_SENTINELS) + "）");
        }
    }

    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private int requireBps(Integer value, String field) {
        if (value == null || value < 0 || value > 10000) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " 必须在 0 到 10000 之间");
        }
        return value;
    }

    private void requireNonNegative(Long value, String field) {
        if (value != null && value < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " 必须大于等于 0");
        }
    }

    private String requireOneOf(String value, String field, String... allowed) {
        Set<String> set = Set.of(allowed);
        if (value == null || !set.contains(value)) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " 必须为以下之一：" + String.join(", ", allowed));
        }
        return value;
    }
}
