package com.complex.platform.settlement;

// 文件版本：V0.21

import java.util.List;
import java.util.Map;

/**
 * 结算配置中心批1 写入面请求 DTO 族(§2)。JSON 全局 SNAKE_CASE:字段 idempotencyKey ↔ idempotency_key 等。
 * 所有写入落草案(服务层强制 is_draft=TRUE),需 idempotency_key,平台 scope + settlement.config.manage。
 *
 * <p>第十八批 BQ 段第 371 条 371-R1、371-R3（BSM:521「必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」）：
 * 分配方式、门票综合服务费、通票凑整参数、渠道费用、卡座提成费率、赠送权益预估成本与高价值判定阈值的请求收 effectiveFrom（生效起始日期，年-月-日，
 * 必填、不得早于该配置范围当前营业日）；批准时等于当天的即生效，晚于当天的批准后待生效、到日由 {@link SettlementConfigScheduledActivationService}
 * 转正（第十八批 DR 段第 622 条 622-R1），读侧 finder 仍只认生效行。
 * effective_to 不启用（旧版由新版到日替换）；收入流业态归因与商户每客单价不收该字段。
 */
public final class SettlementConfigWriteRequests {

    private SettlementConfigWriteRequests() {
    }

    /**
     * ticket_distribution_configs:分配方式(只收 by_rank_tier) + 短期经营激励单次有效期上限。
     *
     * <p>第 75 条(ENUM L52「初始有效期不超过后台配置的上限（业务参数，按项目可配，出厂默认三个月，须同时配置上下限）」):
     * 上限 = 数值 + 单位(specialApprovalTermUnit ∈{day,month},V368「也可以三天」),连同该参数的下限、上限(同一单位)四项同时必填,
     * 1 ≤ 下限 ≤ 数值 ≤ 上限。
     */
    public record DistributionMethodRequest(String idempotencyKey, String projectId, String methodType,
                                            Integer specialApprovalTermValue, String specialApprovalTermUnit,
                                            Integer specialApprovalTermMinValue, Integer specialApprovalTermMaxValue,
                                            String effectiveFrom) {
    }

    /** ticket_distribution_merchant_rates:某商户每客单价/固定额(分),两额至少配一、各≥0。 */
    public record MerchantRateRequest(String idempotencyKey, String projectId, String merchantId,
                                      Long perGuestCent, Long fixedAmountCent) {
    }

    /**
     * comprehensive_service_fee_configs:门票综合服务费。范围=项目 × 商户 × 票种(留空=该层通用)。
     * 二选一:配固定额则 feeBps 必 0(对齐 V328 chk_csfc_fee_mode);monthlyCapAmountCent 留空=不封顶。
     *
     * <p>S2(V365):第三维由 entitlementType(权益类型)换成 ticketTypeId(票种),对齐 HTML
     * 「可按（项目 × 商户 × 票种）范围另设每月封顶金额」——业务人员按票种谈费率、按票种对账。
     *
     * <p>第 1100 条 1100-R5（BSM:521；规矩 112）：minFeeValue、maxFeeValue 必填，单位跟计费方式（比例为万分比、固定额为分）。
     */
    public record ComprehensiveServiceFeeRequest(String idempotencyKey, String projectId, String merchantId,
                                                 String ticketTypeId, Integer feeBps, Long fixedAmountCent,
                                                 Long monthlyCapAmountCent, String effectiveFrom, Long minFeeValue, Long maxFeeValue) {
    }

    /**
     * ticket_combo_discount_configs:通票凑整参数,全平台一行(第十八批 AW 段 339-R1;projectId 须空,293-R1 起不再有套票折扣归属)。
     *
     * <p>V369 roundingToleranceCent:综合/联合通票「凑整允许误差」(分)——运营给通票填的近似售价与系统按各业态票面原价×折扣算出的售价,
     * 差额超过这个数就不许开卖。V661 roundingToleranceMinCent/MaxCent:误差取值上下限(分),三者同填、0 ≤ 下限 ≤ 误差 ≤ 上限
     * (BSM:754「全平台统一可配，出厂默认 5 元，须同时配置上下限」)。
     *
     * <p>第十八批 AT 段 292-R1 roundingAllowedEndings:通票凑整允许尾数(每项 0～9、至少一个,留空=出厂 8、9、0);
     * BSM:754「尾数落在后台配置的允许尾数集合内——业务参数,全平台统一可配」,取值只认全平台默认行(前端只在全平台默认里提交)。
     */
    public record ComboDiscountRequest(String idempotencyKey, String projectId, Long roundingToleranceCent,
                                       Long roundingToleranceMinCent, Long roundingToleranceMaxCent,
                                       List<Integer> roundingAllowedEndings, String effectiveFrom) {
    }

    /**
     * channel_fee_configs:渠道费用。第十八批第 3 条(V555,BSM L749 渠道费用分两层)起必填 feeLayer:
     * route=通路费(channel 必填支付通路码,只按比例);sales=销售渠道费(channel=第三方销售渠道码,留空=第三方通用),
     * 比例(feeBps∈[0,10000])或每张票固定金额(fixedAmountCent,分,≥0)二选一(V381 chk_cfc_fee_mode:配固定金额则 feeBps 必 0)。
     * 第 1100 条 1100-R4（BSM:521；规矩 111、112）：minFeeValue、maxFeeValue 必填，比例为万分比、每张票固定金额为分；通路费与指明渠道的下限须大于 0。
     */
    public record ChannelFeeRequest(String idempotencyKey, String projectId, String feeLayer, String channel, Integer feeBps,
                                    Long fixedAmountCent, String effectiveFrom, Long minFeeValue, Long maxFeeValue) {
    }

    /** ticket_distribution_rank_tiers:by_rank_tier 排名档位梯子(整套替换草案)。 */
    public record RankTiersRequest(String idempotencyKey, String projectId, List<RankTierInput> tiers) {
    }

    /** 单档:1≤rankFrom≤rankTo、shareBps∈[0,10000];money 守卫 Σ((rankTo-rankFrom+1)×shareBps)=10000 在服务层校验。 */
    public record RankTierInput(Integer rankFrom, Integer rankTo, Integer shareBps) {
    }

    /**
     * revenue_stream_attribution:业态收入流 → 收款方。
     * beneficiaryKind 留空视同 {@code entity}(归某个经营主体,managementEntityId 必填);
     * {@code per_merchant}=归产生该笔收入的各商户自己(订台低消/二次消费/额外酒水、非散台服务费),此时不得填主体。
     * NEW4-R1（BSM:521「必须填写生效起始日期」）：effectiveFrom 必填，不早于当天（按营业日）。
     */
    public record RevenueStreamAttributionRequest(String idempotencyKey, String projectId, String revenueStream,
                                                  String managementEntityId, String beneficiaryKind, String effectiveFrom) {
    }

    public record CommissionNoticePeriodRequest(String idempotencyKey, String merchantId, Integer noticeDays,
                                                Integer minDays, Integer maxDays, String effectiveFrom) {
    }

    /**
     * V340(P0-D/CFG-01)bar_commission_rate_configs:卡座销售提成率万分比。
     * roleType ∈{sales,non_sales};merchantId 留空=该项目通用;rateBp∈[0,10000](出厂默认 sales=1500/non_sales=1000)。
     * 1091-R8（BSM:1071、ENUM:108「须同时配置上下限」）：minRateBp、maxRateBp 必填，0 ≤ 下限 ≤ 费率 ≤ 上限 ≤ 10000。
     */
    public record CommissionRateRequest(String idempotencyKey, String projectId, String merchantId,
                                        String roleType, Integer rateBp, Integer minRateBp, Integer maxRateBp, String effectiveFrom) {
    }

    /** 第 1139 条 1139-R1：某综合体结算规则生效起始日期的可选范围，最早、最晚各距今天多少天（按营业日，两头都含）。 */
    public record EffectiveDateRangeRequest(String idempotencyKey, String projectId, Integer earliestDays, Integer latestDays, String effectiveFrom) {
    }

    /**
     * 第 1122 条 1122-R2（BSM:1070）：某综合体的现场打折规则。折数一律是最低付几成的万分比（八折＝8000）；positionFloors 六个岗位全填，键见
     * {@link com.complex.platform.bar.BarDiscountRules#POSITIONS}。
     */
    public record BarDiscountRuleRequest(String idempotencyKey, String projectId, Integer floorBps, Integer minFloorBps, Integer maxFloorBps,
                                         Map<String, Integer> positionFloors, List<String> reasonCategories, String effectiveFrom) {
    }

    /**
     * 第十八批第 24 条 high_value_thresholds：全平台统一「高价值物品」判定阈值（退酒/报损/盘点差异共用，ENUM:164）。
     * highValueThresholdCent＝物品最近一次实际到货价大于或等于本值即高价值，单位分；须同时配置下限与上限（0 ≤ 下限 ≤ 阈值 ≤ 上限）；
     * 出厂默认 500000（5000 元）；reason 必填，提交后进最高权限审批，批准后按生效起始日期（effectiveFrom，371-R3）生效。
     */
    public record HighValueThresholdRequest(String idempotencyKey, Long highValueThresholdCent,
                                          Long highValueThresholdMinCent, Long highValueThresholdMaxCent, String reason,
                                          String effectiveFrom) {
    }

    /**
     * S6(V373)pass_gift_cost_configs:赠送权益预估成本预扣规则。范围=项目 × 票种(留空=该层通用)。
     * predeductMode 二选一:by_item 按件计(票面各权益数量 × 可用次数 × 内部结算价之和,第 520 条;ticketGiftAmountCent 必须留空)/
     * by_ticket_amount 按票计(该票种赠送部分售价整额,ticketGiftAmountCent 必填 ≥0,0=预扣关闭态)。
     * varianceHandling 只收 platform_absorb(留空同义:差额留娱乐平台公司;
     * 18B 复核后裁决第 11 条下线结转下期与回补当期可分配池)。
     * 第十八批 DO 段第 521 条 521-R1（追-143「追溯不套，格子删掉，登记」；第十八批第 11 条「相关选项与说明一起删掉」）：不再有每月封顶，
     * 旧请求多带 monthly_cap_amount_cent 照默认忽略、不落库不留痕。
     * 第十八批 DH 段第 395 条 E1-GC-R5（追-136「补上下限」）：按票计另收赠送整额下限 ticketGiftAmountMinCent、上限 ticketGiftAmountMaxCent（分，
     * 三项同填、0 ≤ 下限 ≤ 整额 ≤ 上限）；按件计两项留空。
     */
    public record PassGiftCostRequest(String idempotencyKey, String projectId, String ticketTypeId,
                                      String predeductMode, Long ticketGiftAmountCent,
                                      String varianceHandling, String effectiveFrom,
                                      Long ticketGiftAmountMinCent, Long ticketGiftAmountMaxCent) {
        /** 不带上下限（按件计；测试夹具沿用）。 */
        public PassGiftCostRequest(String idempotencyKey, String projectId, String ticketTypeId, String predeductMode,
                                   Long ticketGiftAmountCent, String varianceHandling, String effectiveFrom) {
            this(idempotencyKey, projectId, ticketTypeId, predeductMode, ticketGiftAmountCent, varianceHandling,
                    effectiveFrom, null, null);
        }
    }

    /** 梯子整体转正 body(§3):projectId 可空=全局默认梯子。 */
    public record RankTiersActivateRequest(String projectId) {
    }

    /**
     * 第十八批第 2 条(V556,ENUM L52):通票分账方案整套草案——参与家数档位表(按第二段参与家数逐行,每格比例与上下限,万分比)
     * + 第一段名单(酒吧 × 固定金额或固定单价二选一,按每份票计)。projectId 留空=全平台。
     */
    public record DistributionSchemeRequest(String idempotencyKey, String projectId, List<ParticipantTierInput> tiers,
                                            List<FirstSegmentInput> firstSegment) {
    }

    public record ParticipantTierInput(Integer participantCount, Integer rankNo, Integer shareBps, Integer minBps,
                                       Integer maxBps) {
    }

    public record FirstSegmentInput(String merchantId, Long perGuestCent, Long fixedAmountCent) {
    }

    /** 第 75 条:短期经营激励申请(首次或到期重审)——理由与期限(termUnit ∈ {day, month})。 */
    public record IncentiveApplicationRequest(String idempotencyKey, String reason, Integer termValue, String termUnit) {
    }

    /** 第 75 条:短期经营激励审批意见(批准或驳回),第 713 条撤回复用。 */
    public record IncentiveDecisionRequest(String idempotencyKey, String note) {
    }

    /**
     * 第十八批第 2 条:档位表与第一段变更共用的通告期(periodUnit ∈ {day, month}),数值与上下限同时必填。
     * 第十八批 CB 段第 398 条 398-R1（BSM:521「必须填写生效起始日期」）：effectiveFrom 生效起始日期（年-月-日）必填、不得早于今天
     * （按营业日；第十八批 DR 段第 622 条 622-R1：等于当天的批准即生效）。
     */
    public record NoticePeriodRequest(String idempotencyKey, Integer periodValue, String periodUnit, Integer minValue,
                                      Integer maxValue, String effectiveFrom) {
    }

    /**
     * 批10/E internal_price_catalog:内部结算 SKU 目录条目(草案)。
     * itemCode 留空=新建条目(服务层生成稳定码,业务表引用它);非空=对既有条目改价/改名/改类。
     * merchantId 必填(HTML:每条必须绑定提供它的商家,业态随商家带出);category/itemName 必填;
     * priceCent 必填 ≥0(0=商户让利型合法价,S5 同一套 0/NULL 语义)。
     */
    /** 第十八批 BA 段第 355 条 355-R1：effectiveFrom＝生效起始日期（年-月-日，不得早于提供方当前营业日；
     * 第十八批 DR 段第 622 条 622-R2：等于当天的批准即生效）。 */
    public record InternalPriceItemRequest(String idempotencyKey, String itemCode, String merchantId,
                                           String category, String itemName, Long priceCent, String providerEntityId,
                                           String effectiveFrom, Integer packQuantity) {
        /**
         * HP-P01：提供方为经营主体（如城市项目公司经营的停车，品类 parking_credit「停车抵免（每小时）」）时填 providerEntityId、merchantId 留空，二者恰填其一。
         */
        public InternalPriceItemRequest(String idempotencyKey, String itemCode, String merchantId, String category, String itemName,
                                        Long priceCent) {
            this(idempotencyKey, itemCode, merchantId, category, itemName, priceCent, null, null, null);
        }

        /** 第十八批 DH 段第 395 条 E1P-R3（追-172）：packQuantity＝每份件数（接口字段 pack_quantity，可空）；不带件数的旧写法。 */
        public InternalPriceItemRequest(String idempotencyKey, String itemCode, String merchantId, String category, String itemName,
                                        Long priceCent, String providerEntityId, String effectiveFrom) {
            this(idempotencyKey, itemCode, merchantId, category, itemName, priceCent, providerEntityId, effectiveFrom, null);
        }
    }

    /**
     * 第十八批 CR 段第 395 条 395-R1、DH 段共用框架 E1-R1（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后
     * 才可执行」）：追溯适用申请（提交与改交共用）。configType＋configId 指一个曾经生效过的配置版本；retroFrom 必填；retroTo 可空（默认生效起始日期前一日，
     * 最晚填到生效起始日期当天，当天只收启用那一刻之前的单，追-34）；projectIds 只对全平台默认版本有用（不传＝全部启用综合体，追-35）；reasonCategory
     * 三选一（合同晚签、录错、漏配，追-10）；reason 必填；evidenceAttachmentIds 至少 1 个（已-14③）。
     */
    public record RetroApplicationRequest(String idempotencyKey, String configType, String configId, String retroFrom, String retroTo,
                                          List<String> projectIds, String reasonCategory, String reason,
                                          List<String> evidenceAttachmentIds) {
    }

    /** 撤回、执行、「不执行了」共用（E1-R1 三、2026-12-02 E1-Q2）：idempotency_key 必填，note 可空（进时间线）。 */
    public record RetroAbandonRequest(String idempotencyKey, String note) {
    }

    /**
     * 登记对方结清（E1-R21 一，追-94）：对方真退回 refundedCent、我们真补付 paidCent（分，至少一项大于 0）；对方已按此费率结过的 alreadyAtRate 为真、
     * 两项都填 0；settledOn 结清日期不晚于今天；evidenceAttachmentIds 对账单等凭证至少 1 个。
     */
    public record RetroCounterpartySettlementRequest(String idempotencyKey, Boolean alreadyAtRate, Long refundedCent, Long paidCent,
                                                     String settledOn, List<String> evidenceAttachmentIds, String note) {
    }

    /**
     * 追溯激励申请（第十八批 DH 段第 395 条 E1-RF5 二；2026-12-02「申请人填理由、列出多少张要贴多少」）：与要提的追溯申请同样的费种、版本、起止日、
     * 勾选综合体，加理由。
     */
    public record RetroIncentiveApplicationRequest(String idempotencyKey, String configType, String configId, String retroFrom,
                                                   String retroTo, List<String> projectIds, String reason) {
    }

    /** 追溯激励审批意见（批准或驳回），note 可空；第 713 条撤回复用。 */
    public record RetroIncentiveDecisionRequest(String idempotencyKey, String note) {
    }

    /** 软删 body(§2 软删铁律):archive_reason 必填。 */
    public record ArchiveRequest(String idempotencyKey, String archiveReason) {
    }

    /**
     * 第十八批 DP 段第 512 条 512-R2（规矩 62「会超池时可提申请，填理由、列出哪些票每份超多少」）：超池审批申请——改动类型与编号、理由；逐票超出额由系统试算，
     * 请求里没有金额。批准、驳回、撤回复用 {@link RetroIncentiveDecisionRequest}。
     */
    public record PoolOverflowApplicationRequest(String idempotencyKey, String changeType, String changeId, String reason) {
    }
}
