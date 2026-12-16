package com.complex.platform.dividend;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 第十八批 DS 段第 624 条 624-R1（看-14 操作员原话「允许任意日期改，系统需要出一张过渡期单补期。」；BSM:1778「分红周期一律取月及月的整数倍粒度（如月、季、半年、年），
 * 不使用周粒度；分红按所配周期一期一分配」）：过渡期标签解析与改分红周期留下的过渡期（纯函数）。修复前不认过渡期标签、算不出过渡期：断言红。
 */
class DividendTransitionPeriodsTests {

    /** 过渡期标签 yyyy-MM~yyyy-MM 按首末月展开（可跨年）。 */
    @Test
    void transitionLabelParsesToWholeMonths() {
        assertThat(DividendPeriod.periodTypeOf("2026-11~2027-01")).isEqualTo("transition");
        DividendPeriod period = DividendPeriod.parse("2026-11~2027-01");
        assertThat(period.start()).isEqualTo(LocalDate.of(2026, 11, 1));
        assertThat(period.end()).isEqualTo(LocalDate.of(2027, 1, 31));
        assertThat(period.months()).containsExactly("2026-11", "2026-12", "2027-01");
    }

    /** 过渡期标签首月晚于末月 400。 */
    @Test
    void transitionLabelWithFirstMonthAfterLastIsRejected() {
        assertThat(DividendPeriod.periodTypeOf("2026-03~2026-01")).isEqualTo("transition");
        assertThatThrownBy(() -> DividendPeriod.parse("2026-03~2026-01")).isInstanceOf(ApiException.class)
                .hasMessageContaining("首月不得晚于末月");
    }

    /** 季度改月度、2 月 15 日生效：过渡期 1 月。 */
    @Test
    void quarterlyToMonthlyMidSecondMonthLeavesJanuary() {
        assertThat(label(plan("v1", "quarterly", "2000-01-01"), plan("v2", "monthly", "2026-02-15"))).isEqualTo("2026-01~2026-01");
    }

    /** 季度改月度、3 月 15 日生效：过渡期 1～2 月。 */
    @Test
    void quarterlyToMonthlyMidThirdMonthLeavesJanuaryToFebruary() {
        assertThat(label(plan("v1", "quarterly", "2000-01-01"), plan("v2", "monthly", "2026-03-15"))).isEqualTo("2026-01~2026-02");
    }

    /** 月度改季度、2 月 15 日生效：过渡期 2～3 月，4 月起按季。 */
    @Test
    void monthlyToQuarterlyMidMonthLeavesRestOfQuarter() {
        assertThat(label(plan("v1", "monthly", "2000-01-01"), plan("v2", "quarterly", "2026-02-15"))).isEqualTo("2026-02~2026-03");
    }

    /** 季度改年度、7 月 1 日生效：过渡期 7～12 月，明年起按年。 */
    @Test
    void quarterlyToAnnualFromJulyLeavesJulyToDecember() {
        assertThat(label(plan("v1", "quarterly", "2000-01-01"), plan("v2", "annual", "2026-07-01"))).isEqualTo("2026-07~2026-12");
    }

    /** 季度改半年、7 月 1 日生效（两种周期共同的期初）：没有过渡期。 */
    @Test
    void changeOnCommonPeriodStartLeavesNoTransition() {
        assertThat(label(plan("v1", "quarterly", "2000-01-01"), plan("v2", "semiannual", "2026-07-01"))).isNull();
    }

    /** 与过渡期重叠的常规标签直接给出过渡期标签；不是过渡期的过渡期标签写明该商户的过渡期。 */
    @Test
    void officialLabelsAreCheckedAgainstTransition() {
        DividendPlanRecord v1 = plan("v1", "quarterly", "2000-01-01");
        DividendPlanRecord v2 = plan("v2", "monthly", "2026-02-15");
        assertThat(DividendTransitionPeriods.officialMismatch(DividendPeriod.parse("2026-Q1"), v2, List.of(v1, v2)))
                .isEqualTo("该期与改分红周期留下的过渡期 2026-01~2026-01 重叠，请按标签 2026-01~2026-01 出单，跳过");
        assertThat(DividendTransitionPeriods.officialMismatch(new DividendPeriod("2026-01~2026-02", LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 28), List.of("2026-01", "2026-02")), v2, List.of(v1, v2)))
                .isEqualTo("2026-01~2026-02 不是该商户改分红周期留下的过渡期（该商户的过渡期：2026-01~2026-01），跳过");
        assertThat(DividendTransitionPeriods.officialMismatch(DividendPeriod.parse("2026-03"), v2, List.of(v1, v2))).isNull();
    }

    private static String label(DividendPlanRecord... plans) {
        return Optional.ofNullable(DividendTransitionPeriods.windows(List.of(plans)).get(plans[plans.length - 1].id()))
                .map(DividendTransitionPeriods.Window::label).orElse(null);
    }

    private static DividendPlanRecord plan(String id, String periodType, String effectiveFrom) {
        return new DividendPlanRecord(id, "m_dtp", "usr_principal", null, 8000, periodType, List.of("bar"), true, List.of(),
                LocalDate.parse(effectiveFrom), "active", null, null, null, null, false, false, false, 0, 0L, "manual", 1);
    }
}
