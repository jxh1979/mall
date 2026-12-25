package com.complex.platform.settlement;

// 文件版本：V0.10

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.AuthorizationService.ProjectReach;
import com.complex.platform.bar.BarDiscountRules;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.EffectiveTiming;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.CatalogEntryRow;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.PendingConfigDraft;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 结算配置中心只读概览聚合 —— 把散落的结算配置「当前平台默认生效值」+「待复核草案队列」
 * 汇成一处「看全局」总览,供总控页展示(PRD settlement-rebuild §9)。
 *
 * <p>读侧统一经 {@link JdbcSettlementBillRepository} 各 finder(强制 {@code is_draft=FALSE}),
 * 故展示的一律是「正式生效口径」;待复核草案单列(批1 起聚合全部配置表,非仅归因规则),不混入生效值。project=null 取全局平台默认。
 */
@Service
public class SettlementConfigService {

    private final JdbcSettlementBillRepository configRepository;
    private final JdbcSettlementConfigWriteRepository writeRepository;
    private final JdbcCommissionPointsConfigRepository commissionPointsConfigRepository;
    private final JdbcHighValueThresholdRepository highValueThresholdRepository;
    private final SettlementConfigScheduledActivationService scheduledActivation;
    private final InternalPriceScheduledActivationService internalPriceActivation;
    private final JdbcTemplate jdbcTemplate;
    private final AuditDisplayNames displayNames;
    private final PiiCipher pii;
    private final AuthorizationService auth;
    private final BusinessDayResolver businessDays;
    private final InternalPriceScope internalPrices;
    private final BarDiscountRules barDiscounts;

    public SettlementConfigService(JdbcSettlementBillRepository configRepository,
                                   JdbcSettlementConfigWriteRepository writeRepository,
                                   JdbcCommissionPointsConfigRepository commissionPointsConfigRepository,
                                   JdbcHighValueThresholdRepository highValueThresholdRepository,
                                   SettlementConfigScheduledActivationService scheduledActivation,
                                   InternalPriceScheduledActivationService internalPriceActivation,
                                   JdbcTemplate jdbcTemplate, AuditDisplayNames displayNames, PiiCipher pii, AuthorizationService auth,
                                   BusinessDayResolver businessDays, InternalPriceScope internalPrices, BarDiscountRules barDiscounts) {
        this.configRepository = configRepository;
        this.writeRepository = writeRepository;
        this.commissionPointsConfigRepository = commissionPointsConfigRepository;
        this.highValueThresholdRepository = highValueThresholdRepository;
        this.scheduledActivation = scheduledActivation;
        this.internalPriceActivation = internalPriceActivation;
        this.jdbcTemplate = jdbcTemplate;
        this.displayNames = displayNames;
        this.pii = pii;
        this.auth = auth;
        this.businessDays = businessDays;
        this.internalPrices = internalPrices;
        this.barDiscounts = barDiscounts;
    }

    /** 平台默认口径概览 + 待复核草案队列(批1 起草案源=全部结算配置表 UNION,见 {@link JdbcSettlementConfigWriteRepository#listPendingConfigDrafts})。 */
    public SettlementConfigOverview overview() {
        List<ConfigItem> defaults = new ArrayList<>();
        // S4:原「项目公司留存比例」卡片已下线——与门票综合服务费为同一项、只扣一次(业务 HTML),
        //   费率统一看下面的「门票综合服务费」。
        defaults.add(new ConfigItem("通票分账", "distribution_method", "各酒吧分配方式",
                configRepository.findDistributionMethod(null)));
        // 第 75 条:短期经营激励单次有效期上限(按项目可配,出厂 3 个月);V368 带单位显示(3 天 / 3 个月)。
        defaults.add(new ConfigItem("通票分账", "special_approval_term", "短期经营激励单次有效期上限",
                configRepository.findSpecialApprovalTerm(null).label()));
        var svcFee = configRepository.findComprehensiveServiceFee(null, null, null);
        // 1100-R5（BSM:521；规矩 112）：连同上下限显示，单位跟计费方式。
        String feeUnit = svcFee.fixedAmountCent() != null ? " 分" : " 万分比";
        defaults.add(new ConfigItem("门票综合服务费", "comprehensive_service_fee", "综合服务费(比例或固定额)",
                (svcFee.fixedAmountCent() != null ? "固定额 " + svcFee.fixedAmountCent() : svcFee.feeBps()) + feeUnit
                        + jdbcTemplate.queryForObject("SELECT min_fee_value, max_fee_value FROM comprehensive_service_fee_configs WHERE id = ?",
                                (r, n) -> r.getObject(1) == null ? "（上下限未配置）"
                                        : "（下限 " + r.getLong(1) + feeUnit + "～上限 " + r.getLong(2) + feeUnit + "）", svcFee.id())));
        // S6:赠送权益预估成本预扣(池前扣、归娱乐平台公司)。平台默认生效值:两模式二选一。
        var giftCost = configRepository.findPassGiftCostConfig(null, null);
        defaults.add(new ConfigItem("赠送权益预估成本", "pass_gift_cost", "预扣模式(按件计/按票计)",
                "by_item".equals(giftCost.predeductMode())
                        ? "按件计(票面各权益数量 × 可用次数 × 内部结算价之和)"
                        : "按票计 整额 " + giftCost.ticketGiftAmountCent() + " 分"));
        JdbcSettlementBillRepository.ComboDiscountConfig combo = configRepository.findComboDiscountConfig();
        // V369:综合/联合通票「凑整允许误差」。运营给通票填的近似售价与系统算出售价差多少还算凑整、
        // 差多少就是填错了——超出这个数的票一律不许开卖。第十八批 AW 段 293-R1 起不再有套票折扣归属(折扣与凑整差额按份额由各域承担);
        // 339-R1（BSM:754「全平台统一可配，出厂默认 5 元，须同时配置上下限」）：全平台一行，连同上下限显示。
        defaults.add(new ConfigItem("通票分账", "rounding_tolerance_cent", "通票凑整允许误差",
                yuan(combo.roundingToleranceCent()) + " 元" + (combo.roundingToleranceMinCent() == null ? "（上下限未配置）"
                        : "（下限 " + yuan(combo.roundingToleranceMinCent()) + " 元～上限 " + yuan(combo.roundingToleranceMaxCent()) + " 元）")));
        // 第十八批 AT 段 292-R1（BSM:754「尾数落在后台配置的允许尾数集合内——业务参数，全平台统一可配，出厂默认 8、9、0」）。
        defaults.add(new ConfigItem("通票分账", "rounding_allowed_endings", "通票凑整允许尾数",
                String.join("、", combo.roundingAllowedEndings().split(""))));
        // V340(P0-D/CFG-01):卡座提成原写死口径纳入总览「当前生效值」,与其它配置同源(只读生效行)。
        // 第十八批 CB 段第 397 条（BSM:822「商户消费按商户所属业态的全国有效规则计算」）：积分累计率业务不读，总览不再展示；分组名改「卡座提成」。
        defaults.add(new ConfigItem("卡座提成", "commission_rate_sales", "卡座提成率·销售人员(万分比)",
                commissionPointsConfigRepository.describeDefaultCommissionRate("sales")));
        defaults.add(new ConfigItem("卡座提成", "commission_rate_non_sales", "卡座提成率·非销售人员(万分比)",
                commissionPointsConfigRepository.describeDefaultCommissionRate("non_sales")));
        // 第十八批第 24 条:全平台统一「高价值物品」判定阈值(退酒/报损/盘点差异共用一个值,比的是最近一次实际到货价)。
        // 未配置时不报错、如实显示「未配置」——判定侧此时一律按高价值拦下走审批(业务HTML 口径),
        // 概览页照常打开,运营看得见「现在是未配置状态、所有单子都在被拦」才知道要去补。
        Long highValueThresholdCent = highValueThresholdRepository.findHighValueThresholdCent();
        defaults.add(new ConfigItem("高价值判定", "high_value_threshold_cent",
                "高价值判定阈值(最近一次实际到货价大于或等于此值即高价值·分)",
                highValueThresholdCent == null
                        ? "未配置(一律按高价值拦下走审批)"
                        : String.valueOf(highValueThresholdCent)));

        List<DraftItem> drafts = new ArrayList<>();
        Instant now = Instant.now();
        RetroText names = new RetroText(jdbcTemplate, pii);
        ProjectReach reach = auth.projectReach(auth.currentActor(), "settlement.config.view");
        ProjectReach handling = auth.projectReach(auth.currentActor(), "settlement.config.manage");
        for (PendingConfigDraft d : writeRepository.listPendingConfigDrafts()) {
            DraftScope scope = draftScope(d, reach, handling);
            if (scope != null) {
                drafts.add(draftItem(withSubjectName(d, names), scope, now, names));
            }
        }
        List<CommissionNoticePeriod> periods = jdbcTemplate.query("""
                SELECT m.id,m.merchant_name,p.notice_days,p.min_days,p.max_days,m.project_id FROM merchants m
                  LEFT JOIN bar_commission_notice_periods p ON p.merchant_id=m.id AND p.status='active' AND NOT p.is_draft
                 WHERE m.merchant_type='bar' AND m.status='active' ORDER BY m.merchant_name,m.id
                """, (r,n) -> !reach.covers(r.getString(6)) ? null : new CommissionNoticePeriod(r.getString(1), r.getString(2),
                        r.getObject(3, Integer.class), r.getObject(4, Integer.class), r.getObject(5, Integer.class)))
                .stream().filter(Objects::nonNull).toList();
        // 1139-R1：各综合体在用的生效日期范围，只给本人看得到的综合体。
        List<EffectiveDateRange> ranges = jdbcTemplate.query("""
                SELECT r.project_id, p.name, r.earliest_days, r.latest_days, r.effective_from FROM settlement_effective_date_ranges r
                  JOIN projects p ON p.id = r.project_id WHERE r.status = 'active' AND NOT r.is_draft ORDER BY p.name, p.id
                """, (r, n) -> new EffectiveDateRange(r.getString(1), r.getString(2), r.getInt(3), r.getInt(4), r.getObject(5, LocalDate.class)))
                .stream().filter(range -> reach.covers(range.projectId())).toList();
        // 1122-R2：各综合体在用的现场打折规则，只给本人看得到的综合体；出厂那一份都给，没配过的照它带出。
        List<BarDiscountRules.Rule> discounts = barDiscounts.inUse().stream()
                .filter(rule -> rule.projectId() == null || reach.covers(rule.projectId())).toList();
        // 1205-R1：现在每类收入归谁（在用、待生效）；全平台的都给，带综合体的只给本人看得到的。
        List<RevenueAttribution> attributions = jdbcTemplate.query("""
                SELECT a.id, a.project_id, p.name, a.revenue_stream, a.beneficiary_kind, a.management_entity_id, e.entity_name, a.status,
                       a.effective_from, a.updated_by
                  FROM revenue_stream_attribution a LEFT JOIN projects p ON p.id = a.project_id
                  LEFT JOIN business_entities e ON e.id = a.management_entity_id
                 WHERE NOT a.is_draft AND a.status IN ('active', 'scheduled')
                 ORDER BY a.revenue_stream, a.project_id IS NOT NULL, p.name, a.project_id, a.status, a.effective_from, a.updated_at
                """, (r, n) -> new RevenueAttribution(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6),
                        r.getString(7), r.getString(8), r.getObject(9, LocalDate.class), r.getString(10),
                        r.getString(2) == null ? handling.allProjects() : handling.covers(r.getString(2))))
                .stream().filter(row -> row.projectId() == null || reach.covers(row.projectId())).toList();
        return new SettlementConfigOverview(defaults, drafts.size(), drafts, periods, ranges, discounts, attributions);
    }

    /** 一份草案所属的综合体（空＝全国通用）与本人能不能办。 */
    private record DraftScope(String projectId, boolean canHandle) {
    }

    /**
     * 第 1135 条 1135-R8（PGM:659「所有业务数据默认按项目隔离」）：全国通用的草案有查看权都看得到、有全部项目范围的才能办；带综合体的（没有综合体的按商户所属综合体）只给够得着的人。
     * 能不能办与转正、下线的闸（{@link SettlementConfigWriteService#requireManageRow}）同一判断。内部结算价由域主管公司的人办（ENUM:54），公司人员不挂综合体，
     * 能办就看得到。看不到的返回 null。
     */
    private DraftScope draftScope(PendingConfigDraft d, ProjectReach viewing, ProjectReach handling) {
        var row = writeRepository.findConfigScope(d.configGroup(), d.id());
        if (row == null) {
            return null;
        }
        String project = row.projectId() != null ? row.projectId() : businessDays.projectOfMerchant(row.merchantId());
        boolean canHandle = project == null ? handling.allProjects() : handling.covers(project);
        if (SingleRowConfig.INTERNAL_PRICE_ITEM.configType().equals(d.configGroup())) {
            CatalogEntryRow price = writeRepository.findCatalogDraftById(d.id());
            canHandle = auth.isMasterAuthority(auth.currentActor())
                    || price != null && !internalPrices.handledBy(auth.currentActor().id(), List.of(price)).isEmpty();
        }
        return canHandle || project == null || viewing.covers(project) ? new DraftScope(project, canHandle) : null;
    }

    /**
     * 第十八批 DR 段第 622 条 622-R5（规矩 36「事先知道必被拒的先变灰」、规矩 19；2026-12-15 18DR 控制席判定第 6 点）：带生效起始日期的九类与内部结算价，
     * 按该草案范围当前营业日给生效时机（与批准时的 409 同一判断）；已过的写明起草人（各草案表的最后修改人）账号与姓名。其余组都为空。
     */
    private DraftItem draftItem(PendingConfigDraft d, DraftScope scope, Instant now, RetroText names) {
        EffectiveTiming timing = null;
        String drafter = null;
        if (SingleRowConfig.INTERNAL_PRICE_ITEM.configType().equals(d.configGroup())) {
            CatalogEntryRow row = writeRepository.findCatalogDraftById(d.id());
            if (row != null) {
                timing = internalPriceActivation.timing(row, now);
                drafter = row.updatedBy();
            }
        } else {
            for (SingleRowConfig cfg : SettlementConfigScheduledActivationService.DATED) {
                if (cfg.configType().equals(d.configGroup())) {
                    timing = scheduledActivation.timing(cfg, d.id(), now);
                    drafter = timing != null && timing.passed() ? writeRepository.singleRowDraftUpdatedBy(cfg, d.id()) : null;
                }
            }
        }
        if (timing == null) {
            return new DraftItem(d.id(), d.configGroup(), d.summary(), null, null, null, null, d.updatedBy(), scope.projectId(), scope.canHandle());
        }
        String draftedBy = timing.passed() ? drafter : null;
        return new DraftItem(d.id(), d.configGroup(), d.summary(), timing.effectiveFrom(), timing.timing(), draftedBy,
                draftedBy == null ? null : names.person(draftedBy), d.updatedBy(), scope.projectId(), scope.canHandle());
    }

    /** 第 1136 条（规矩 40「姓名（账号）」）：退款额度草案的摘要前面补上是谁的额度；员工姓名是密文，合并查询里拼不出来。 */
    private PendingConfigDraft withSubjectName(PendingConfigDraft d, RetroText names) {
        if (!SingleRowConfig.REFUND_AUTHORITY_LIMIT.configType().equals(d.configGroup())) {
            return d;
        }
        String subject = jdbcTemplate.queryForObject("SELECT subject_id FROM refund_authority_limits WHERE id = ?", String.class, d.id());
        return new PendingConfigDraft(d.id(), d.configGroup(), names.person(subject) + "（" + subject + "） " + d.summary(), d.updatedBy());
    }

    public record CommissionNoticePeriod(String merchantId, String merchantName, Integer noticeDays, Integer minDays, Integer maxDays) {}

    /** 第 1139 条：某综合体结算规则生效起始日期的可选范围（最早、最晚距今天数，按营业日）。 */
    public record EffectiveDateRange(String projectId, String projectName, int earliestDays, int latestDays, LocalDate effectiveFrom) {}

    /**
     * 1205-R1（BSM:521「都必须能由有权限的运营/财务人员在后台自行配置和调整」；BSM:1710）：一类收入现在归谁，projectId 空＝全平台；status 为 active 在用或
     * scheduled 待生效，effectiveFrom 空＝自始有效；canHandle 本人能不能下线这一行。
     */
    public record RevenueAttribution(String id, String projectId, String projectName, String revenueStream, String beneficiaryKind,
                                     String managementEntityId, String managementEntityName, String status, LocalDate effectiveFrom,
                                     String updatedBy, boolean canHandle) {}

    /** 结算配置总览投影(批0)。 */
    public record SettlementConfigOverview(List<ConfigItem> platformDefaults, int pendingDraftCount,
                                           List<DraftItem> pendingDrafts, List<CommissionNoticePeriod> commissionNoticePeriods,
                                           List<EffectiveDateRange> effectiveDateRanges, List<BarDiscountRules.Rule> barDiscountRules,
                                           List<RevenueAttribution> revenueAttributions) {
    }

    /** 单个配置项当前生效值(展示用)。 */
    /**
     * 批10/E:内部结算 SKU 目录三维筛选列表(商家/业态/品类)。权限闸在 controller
     * (settlement.config.view 或 V279/V301 内部价读脱敏点任一;商户 scope 已被 controller 收窄为本商户)。
     */
    public List<JdbcSettlementConfigWriteRepository.CatalogEntryRow> listInternalPriceItems(
            String merchantId, String businessFormat, String category,
            boolean includeDrafts, boolean includeArchived) {
        // 第十八批 DR 段第 622 条 622-R5：待复核草案（is_draft、status=active）按提供方当前营业日带生效时机，其余行为空。
        Instant now = Instant.now();
        List<CatalogEntryRow> rows = writeRepository.listCatalogEntries(merchantId, businessFormat, category, includeDrafts, includeArchived);
        // 第十八批第 733 条（规矩 40）：待复核草案另带起草人姓名（档案姓名是密文，经 AuditDisplayNames 解密）。
        Predicate<CatalogEntryRow> pending = row -> row.isDraft() && "active".equals(row.status());
        Map<String, String> drafters = displayNames.staffNames(rows.stream().filter(pending).map(CatalogEntryRow::updatedBy)
                .filter(Objects::nonNull).toList());
        return rows.stream().map(row -> pending.test(row)
                ? row.forReview(internalPriceActivation.timing(row, now).timing(), drafters.get(row.updatedBy())) : row).toList();
    }

    public record ConfigItem(String group, String key, String label, String value) {
    }

    /**
     * 待复核草案条目(展示用)。第十八批 DR 段第 622 条 622-R5：effectiveFrom、effectiveTiming（passed／today／future）只有带生效起始日期的九类与内部结算价有；
     * draftedBy、draftedByName 只在已过时给（起草人改期后重新提交）。
     * 第十八批 DS 段第 729 条 729-R3：updatedBy 起草人账号，各类都给（撤回只限起草人本人或最高权限，队列据此置灰）。
     * 第 1135 条 1135-R8：projectId 所属综合体，空＝全国通用；canHandle 本人能不能转正、下线这份草案。
     */
    public record DraftItem(String id, String configGroup, String summary, LocalDate effectiveFrom, String effectiveTiming,
                            String draftedBy, String draftedByName, String updatedBy, String projectId, boolean canHandle) {
    }

    /** 分 → 元（去掉多余的零，如 500 → 5、350 → 3.5）。 */
    private static String yuan(long cent) {
        return java.math.BigDecimal.valueOf(cent).movePointLeft(2).stripTrailingZeros().toPlainString();
    }
}
