package com.complex.platform.dividend;

// 文件版本：V0.01

import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 第十八批 DS 段第 624 条 624-R1：改分红周期留下的过渡期（看-14 操作员原话「允许任意日期改，系统需要出一张过渡期单补期。」；BSM:1778「分红周期一律取月及月的整数倍
 * 粒度（如月、季、半年、年），不使用周粒度；分红按所配周期一期一分配」；BSM:521「已发生的业务一律按当时生效的版本计算」；第十八批裁决 44「只加「发放付账日」配置，
 * 期间切分与出单方式不变」）。
 *
 * <p>同一商户的已批准版本（active、ended）按生效起始日升序，相邻两版旧 O → 新 N 在 O 为 active、两者周期类型不同时留下过渡期：从旧周期里含 N 生效起始日那一期的
 * 期初 A，到新周期里第一个期初不早于 A、期末不早于 N 生效起始日的那一期的期初 P 的前一天，按整月切，标签 yyyy-MM~yyyy-MM；A＝P（生效日恰为两种周期共同的期初）
 * 没有过渡期。例：季度改月度 2 月 15 日生效，过渡期 1 月；季度改年度 7 月 1 日生效，过渡期 7～12 月。过渡期单整期按期末日当时生效的版本算（与常规期取版本同口径），
 * 由财务用过渡期标签照常手动出单，闸门、审批与发放与常规期相同。纯函数，不是 bean。</p>
 */
final class DividendTransitionPeriods {

    /** 正式单期间标签与方案周期不符时的跳过说明。 */
    private static final Map<String, String> OFFICIAL_LABEL_HINTS = Map.of(
            "monthly", "月度方案的正式单需按月份标签（如 2026-07）出单，跳过",
            "quarterly", "季度方案的正式单需按季度标签（如 2026-Q3）出单，跳过",
            "semiannual", "半年方案的正式单需按半年标签（如 2026-H1）出单，跳过",
            "annual", "年度方案的正式单需按年度标签（如 2026）出单，跳过");
    private static final Set<String> APPROVED = Set.of("active", "ended");

    private DividendTransitionPeriods() {
    }

    /** 一段过渡期：标签与首末日。 */
    record Window(String label, LocalDate start, LocalDate end) {
    }

    /** 各商户改分红周期留下的过渡期，键为接替版本 N 的编号。 */
    static Map<String, Window> windows(List<DividendPlanRecord> plans) {
        Map<String, Window> result = new HashMap<>();
        Map<String, List<DividendPlanRecord>> byMerchant = plans.stream()
                .filter(plan -> APPROVED.contains(plan.status()) && plan.effectiveFrom() != null)
                .sorted(Comparator.comparing(DividendPlanRecord::effectiveFrom))
                .collect(Collectors.groupingBy(DividendPlanRecord::merchantId));
        for (List<DividendPlanRecord> versions : byMerchant.values()) {
            for (int i = 1; i < versions.size(); i++) {
                DividendPlanRecord old = versions.get(i - 1);
                DividendPlanRecord next = versions.get(i);
                if (!"active".equals(old.status()) || old.periodType().equals(next.periodType())) {
                    continue;
                }
                LocalDate start = DividendPeriod.parse(DividendPeriod.labelOf(next.effectiveFrom(), old.periodType())).start();
                DividendPeriod first = DividendPeriod.parse(DividendPeriod.labelOf(start, next.periodType()));
                while (first.start().isBefore(start) || first.end().isBefore(next.effectiveFrom())) {
                    first = DividendPeriod.parse(DividendPeriod.labelOf(first.end().plusDays(1), next.periodType()));
                }
                if (start.isBefore(first.start())) {
                    LocalDate end = first.start().minusDays(1);
                    result.put(next.id(), new Window(YearMonth.from(start) + "~" + YearMonth.from(end), start, end));
                }
            }
        }
        return result;
    }

    /**
     * 正式单（及暂不分红、暂缓分红登记）的期间标签与该商户方案不符时返回以「，跳过」结尾的原因，相符返回 null：过渡期标签须正好是该商户的某段过渡期；常规标签先看与
     * 过渡期有没有交集，有就直接给出过渡期标签（免得季、半年、年改更短周期时在两种常规标签之间来回被指错），没有再比周期类型。
     */
    static String officialMismatch(DividendPeriod period, DividendPlanRecord plan, List<DividendPlanRecord> merchantPlans) {
        List<Window> windows = windows(merchantPlans).values().stream().sorted(Comparator.comparing(Window::start)).toList();
        if ("transition".equals(DividendPeriod.periodTypeOf(period.label()))) {
            return windows.stream().anyMatch(window -> window.label().equals(period.label())) ? null
                    : period.label() + " 不是该商户改分红周期留下的过渡期（该商户的过渡期："
                            + (windows.isEmpty() ? "无" : windows.stream().map(Window::label).collect(Collectors.joining("、"))) + "），跳过";
        }
        for (Window window : windows) {
            if (!window.start().isAfter(period.end()) && !period.start().isAfter(window.end())) {
                return "该期与改分红周期留下的过渡期 " + window.label() + " 重叠，请按标签 " + window.label() + " 出单，跳过";
            }
        }
        return plan.periodType().equals(DividendPeriod.periodTypeOf(period.label())) ? null : OFFICIAL_LABEL_HINTS.get(plan.periodType());
    }
}
