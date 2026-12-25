package com.complex.platform.settlement;

// 文件版本：V0.09

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.EffectiveTiming;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.ReviewEffectiveDateSource;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.DatedRow;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 第十八批 BQ 段第 371 条 371-R1、371-R3（BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限
 * “转正”审批通过后按指定日期生效，不即改即生效。新版本只对生效日之后发生的业务适用，已发生的业务一律按当时生效的版本计算」；BSM:521「无法判断是否涉及钱的，
 * 一律按涉及钱处理。」；ENUM:187「全系统的钱账统一按「营业日」归集。」；第十八批裁决 72）：结算配置中心单行涉钱配置（{@link #DATED}）落草案必填生效起始日期
 * （不得早于该配置范围当前营业日），复核批准（高价值判定阈值为最高权限批准）时等于当天的批准即生效，晚于当天的批准后待生效、到日由 {@link #activateDue}
 * 逐条转正（同范围旧生效行软替换留库，同一生效日后批准的覆盖先批准的）。做法同 355-R1 内部结算价（{@link InternalPriceScheduledActivationService}），由
 * {@link InternalPriceScheduledActivationJob} 同一开关、同一周期调用；业务读侧不动（各取值处只认 status = active 且 is_draft = FALSE）。
 * 第十八批 DR 段第 622 条 622-R1（看-1、看-2「如果设置的日期是当天啊，那么当天就可以生效；如果不是当天，那么就是第二天生效」）：生效起始日期可填当天，
 * 自批准那一刻起对之后发生的单生效，当天批准前已发生的单不回算。
 * 622-R6：高价值判定阈值待审单在审批处写明生效时机的来源（{@link ReviewEffectiveDateSource}）。
 */
@Service
public class SettlementConfigScheduledActivationService implements ReviewEffectiveDateSource {

    private static final String PERM = "settlement.config.manage";
    /** 第十八批 DR 段第 622 条 622-R8：批准时生效起始日期已过的 409 说明（结算配置与内部结算价同文）。 */
    static final String PASSED = "生效起始日期已过（早于今天，按营业日），须由起草人改期后重新提交草案";
    /**
     * 371-R1 六类（分配方式、门票综合服务费、通票凑整参数、渠道费用、卡座提成费率、赠送权益预估成本）＋ 371-R3 高价值判定阈值
     * ＋ 第十八批 CB 段第 398 条 398-R1 通票分账通告期（全平台一行）与非积分商户账单异议期（按项目）＋ 第 1139 条结算规则生效日期范围（按综合体）
     * ＋ 第 1136 条在业务页维护的物业费单价、退款额度、会员等级、连续签到奖励、生日加倍规则 ＋ NEW4-R1 收入归属。
     */
    public static final Set<SingleRowConfig> DATED = EnumSet.of(SingleRowConfig.DISTRIBUTION_METHOD,
            SingleRowConfig.COMPREHENSIVE_SERVICE_FEE, SingleRowConfig.COMBO_DISCOUNT, SingleRowConfig.CHANNEL_FEE,
            SingleRowConfig.COMMISSION_RATE, SingleRowConfig.PASS_GIFT_COST, SingleRowConfig.HIGH_VALUE_THRESHOLD,
            SingleRowConfig.NOTICE_PERIOD, SingleRowConfig.OBJECTION_PERIOD, SingleRowConfig.COMMISSION_NOTICE_PERIOD,
            SingleRowConfig.EFFECTIVE_DATE_RANGE, SingleRowConfig.PROPERTY_FEE_RATE, SingleRowConfig.REFUND_AUTHORITY_LIMIT,
            SingleRowConfig.MEMBER_LEVEL, SingleRowConfig.CHECK_IN_TIER, SingleRowConfig.BIRTHDAY_RULE, SingleRowConfig.BAR_DISCOUNT_RULE,
            SingleRowConfig.REVENUE_STREAM_ATTRIBUTION);

    private final JdbcSettlementConfigWriteRepository repository;
    private final BusinessDayResolver businessDays;
    private final AuditEventService auditEventService;
    private final CommissionRateNotices commissionNotices;

    public SettlementConfigScheduledActivationService(JdbcSettlementConfigWriteRepository repository, BusinessDayResolver businessDays,
                                                      AuditEventService auditEventService, CommissionRateNotices commissionNotices) {
        this.repository = repository;
        this.businessDays = businessDays;
        this.auditEventService = auditEventService;
        this.commissionNotices = commissionNotices;
    }

    /** 配置范围的当前营业日：有商户按该商户（酒吧按该酒吧，否则按所属综合体）；没有商户按项目（项目也为空即平台默认营业日）。 */
    LocalDate scopeBusinessDate(String projectId, String merchantId, Instant at) {
        return merchantId != null ? businessDays.merchantBusinessDate(projectId, merchantId, at) : businessDays.businessDate(projectId, null, at);
    }

    /**
     * 第十八批 DR 段第 622 条 622-R5（规矩 36、19）：草案队列标注用的生效时机，按该草案范围当前营业日判，与 {@link #schedule} 批准时的 409 是同一判断；
     * 不是待复核草案（已转正、已下线或编号不存在）返回 null。
     */
    public EffectiveTiming timing(SingleRowConfig cfg, String id, Instant now) {
        DatedRow row = repository.findDatedDraft(cfg, id);
        return row == null ? null : EffectiveTiming.of(row.effectiveFrom(), scopeBusinessDate(row.projectId(), row.merchantId(), now));
    }

    /** 第十八批 DR 段第 622 条 622-R6：高价值判定阈值审批单（object_id 即草案行编号）。 */
    @Override
    public String objectType() {
        return SettlementConfigWriteService.HIGH_VALUE_THRESHOLD_OBJECT;
    }

    /** 622-R6：高价值判定阈值待审草案的生效时机（全平台一行，按平台默认营业日），与 {@link SettlementConfigWriteService#highValueThresholdDecided} 批准时下线同一判断。 */
    @Override
    public EffectiveTiming find(String objectId, Instant now) {
        return timing(SingleRowConfig.HIGH_VALUE_THRESHOLD, objectId, now);
    }

    /** 能填的生效起始日期两头（都含）；全国通用的配置取各综合体的共同部分，没有共同部分时最早晚于最晚。 */
    record AllowedDates(LocalDate earliest, LocalDate latest) {
    }

    /**
     * 第 1139 条 1139-R2：按该配置范围在用的「生效日期范围」算出能填的两头——有综合体的取它那份，只有商户的取商户所属综合体那份，都没有的（全国通用）
     * 取各综合体的共同部分；没配范围返回 null，不限。
     */
    AllowedDates allowedDates(String projectId, String merchantId, Instant at) {
        int[] days = repository.effectiveDateRange(projectId != null ? projectId : businessDays.projectOfMerchant(merchantId));
        if (days == null) {
            return null;
        }
        LocalDate today = scopeBusinessDate(projectId, merchantId, at);
        return new AllowedDates(today.plusDays(days[0]), today.plusDays(days[1]));
    }

    /**
     * 提交结算规则时核生效起始日期：不早于今天，且落在该范围的「生效日期范围」里（PGM:743「切换日期由后台配置（业务参数，按综合体统一可配，须同时配置上下限）」，最高权限也核）。
     * 只在提交时核，批准不重核。
     */
    public LocalDate requireEffectiveDate(String effectiveFrom, String projectId, String merchantId) {
        LocalDate date = requireNotBeforeToday(effectiveFrom, projectId, merchantId);
        AllowedDates allowed = allowedDates(trimToNull(projectId), trimToNull(merchantId), Instant.now());
        if (allowed != null && (date.isBefore(allowed.earliest()) || date.isAfter(allowed.latest()))) {
            throw ApiException.badRequest("VALIDATION_FAILED", allowed.earliest().isAfter(allowed.latest())
                    ? "各综合体的生效日期范围没有共同部分，全国通用的规则没有能填的生效起始日期，请先调整各综合体的范围"
                    : "生效起始日期只能填 " + allowed.earliest() + " 至 " + allowed.latest());
        }
        return date;
    }

    /** 落草案：生效起始日期必填、须为有效日期且不得早于该配置范围当前营业日（等于当天的批准即生效，晚于当天的批准后待生效、到日由系统转正；两句报错与 355-R1 内部结算价同文）。 */
    public LocalDate requireNotBeforeToday(String effectiveFrom, String projectId, String merchantId) {
        LocalDate date;
        try {
            date = LocalDate.parse(requireText(effectiveFrom, "effective_from"));
        } catch (DateTimeParseException error) {
            throw ApiException.badRequest("VALIDATION_FAILED", "生效起始日期须为有效日期");
        }
        if (date.isBefore(scopeBusinessDate(trimToNull(projectId), trimToNull(merchantId), Instant.now()))) {
            throw ApiException.badRequest("VALIDATION_FAILED", "生效起始日期不得早于今天（按营业日）");
        }
        return date;
    }

    /** 复核批准：生效起始日期已过 409（草案不动，起草人改日期重存即覆盖同一草案槽）；等于当天的批准即生效，晚于当天的批准后待生效、到日由系统转正；返回生效起始日期。 */
    public LocalDate schedule(SingleRowConfig cfg, String id, String actorId, Instant now) {
        LocalDate effectiveFrom = scheduleOrActivate(cfg, id, actorId, now);
        if (effectiveFrom == null) {
            throw ApiException.conflict("SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED", PASSED);
        }
        return effectiveFrom;
    }

    /** 第十八批 FS 段第 600 条（BSM:576；第十八批裁决 74）：最高权限本人提交的通告期、异议期草案在同一事务里批准，留痕同复核转正。 */
    void approveOwn(SingleRowConfig cfg, String draftId, String actorId) {
        LocalDate effectiveFrom = schedule(cfg, draftId, actorId, Instant.now());
        auditEventService.recordSuccess("settlement.config.draft.activated", PERM, cfg.configType(), draftId, null, null,
                Map.of("config_group", cfg.configType(), "effective_from", effectiveFrom.toString()));
    }

    /**
     * 批准（第十八批 DR 段第 622 条 622-R1、622-R5①）：生效起始日期早于该范围当前营业日（或为空）返回 null、草案不动；等于当天的置待生效后同一事务当场转正
     * （自批准那一刻起对之后发生的单生效）；晚于当天的置待生效、到日由 {@link #activateDue} 转正。后两种返回生效起始日期。
     */
    public LocalDate scheduleOrActivate(SingleRowConfig cfg, String id, String actorId, Instant now) {
        DatedRow draft = repository.findDatedDraft(cfg, id);
        if (draft == null) {
            throw ApiException.badRequest("DRAFT_NOT_ACTIVATABLE", "草案不存在或非草案态,无法转正");
        }
        EffectiveTiming timing = EffectiveTiming.of(draft.effectiveFrom(), scopeBusinessDate(draft.projectId(), draft.merchantId(), now));
        if (timing.passed()) {
            return null;
        }
        if (repository.scheduleSingleRowDraft(cfg, id, actorId, now) == 0) {
            throw ApiException.badRequest("DRAFT_NOT_ACTIVATABLE", "草案不存在或非草案态,无法转正");
        }
        // 提成审批与逐店通知同一事务。即使指定今天，仍须给每家受影响酒吧留足通告期。
        if (cfg == SingleRowConfig.COMMISSION_RATE && commissionNotices.announce(id, actorId, now, null)) {
            return draft.effectiveFrom();
        }
        if ("today".equals(timing.timing())) {
            activate(cfg, draft, now);
        }
        return draft.effectiveFrom();
    }

    /** 转正到日的待生效版本（按生效起始日期、批准先后），返回本轮转正条数。 */
    public int activateDue(Instant now) {
        int promoted = commissionNotices.releaseDue(now);
        for (SingleRowConfig cfg : DATED) {
            for (DatedRow row : repository.listScheduledSingleRows(cfg)) {
                if (cfg == SingleRowConfig.COMMISSION_RATE && commissionNotices.waiting(row.id())) continue;
                if (due(row, now) && activate(cfg, row, now)) {
                    promoted++;
                }
            }
        }
        return promoted;
    }

    /** 待生效版本转正（同范围旧生效行软替换留库）并落按日生效留痕；到日作业与当天批准共用。 */
    private boolean activate(SingleRowConfig cfg, DatedRow row, Instant now) {
        if (repository.promoteScheduledSingleRow(cfg, row.id(), now) == 0) {
            return false;
        }
        auditEventService.recordSuccess("settlement.config.version.effective", PERM, cfg.table(), row.id(), null, null,
                Map.of("config_group", cfg.name().toLowerCase(Locale.ROOT), "effective_from", String.valueOf(row.effectiveFrom())));
        return true;
    }

    /** 到日作业：生效起始日期为空（既有行，自始有效）或不晚于该范围当前营业日＝到日。 */
    private boolean due(DatedRow row, Instant now) {
        return row.effectiveFrom() == null || !row.effectiveFrom().isAfter(scopeBusinessDate(row.projectId(), row.merchantId(), now));
    }
}
