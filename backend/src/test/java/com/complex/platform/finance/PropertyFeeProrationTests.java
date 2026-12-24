package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.finance.PropertyFeeProration.Lease;
import com.complex.platform.finance.PropertyFeeProration.FeeSegment;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 第 1115 条 1115-R1（BSM:1689、ENUM:198「首期与末期按实际占用天数折算（当月天数为分母），经批准的面积变更按变更生效日拆分前后两段分别计算」）。单价 25 元每平方米。 */
class PropertyFeeProrationTests {

    private static final LocalDate START = LocalDate.of(2026, 1, 1);
    private static final LocalDate END = LocalDate.of(2027, 12, 31);

    @Test
    @DisplayName("月中进场：3 月 20 日起只收 12 天 967.74 元，4 月收整月")
    void firstMonthCountsFromTheStartDay() {
        Lease lease = lease("a", LocalDate.of(2026, 3, 20), END, "100");
        assertThat(amounts(3, lease)).containsExactly(96774L);
        assertThat(days(3, lease)).containsExactly(12);
        assertThat(amounts(4, lease)).containsExactly(250000L);
    }

    @Test
    @DisplayName("月中退租：6 月 15 日止收 15 天 1250.00 元；同月进场又退租按 11 天收")
    void lastMonthCountsToTheEndDay() {
        assertThat(amounts(6, lease("a", START, LocalDate.of(2026, 6, 15), "100"))).containsExactly(125000L);
        assertThat(amounts(4, lease("a", LocalDate.of(2026, 4, 10), LocalDate.of(2026, 4, 20), "100"))).containsExactly(91667L);
    }

    @Test
    @DisplayName("面积变更拆两段：5 月 11 日当天算新面积，10 天＋21 天＝31 天，合计 3516.13 元，6 月按新面积")
    void areaChangeSplitsTheMonth() {
        Lease before = lease("a", START, LocalDate.of(2026, 5, 10), "100");
        Lease after = lease("b", LocalDate.of(2026, 5, 11), END, "160");
        assertThat(PropertyFeeProration.segments(YearMonth.of(2026, 5), 2500L, List.of(before, after))).containsExactly(
                new FeeSegment("a", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 10), 10, new BigDecimal("100"), 80645L),
                new FeeSegment("b", LocalDate.of(2026, 5, 11), LocalDate.of(2026, 5, 31), 21, new BigDecimal("160"), 270968L));
        assertThat(amounts(6, before, after)).containsExactly(400000L);
    }

    @Test
    @DisplayName("整月在租不变；两份租约相加，其中一份 6 月 15 日退租只折那一份")
    void fullMonthAndTwoLeases() {
        assertThat(amounts(6, lease("a", START, END, "100"))).containsExactly(250000L);
        assertThat(amounts(6, lease("a", START, END, "100"), lease("b", START, END, "80"))).containsExactly(250000L, 200000L);
        assertThat(amounts(6, lease("a", START, LocalDate.of(2026, 6, 15), "100"), lease("b", START, END, "80"))).containsExactly(125000L, 200000L);
    }

    @Test
    @DisplayName("面积没登记、面积为 0、当月不在租都没有分段；名单用的分段不带金额")
    void nothingToBill() {
        assertThat(amounts(6, lease("a", START, END, null), lease("b", START, END, "0"), lease("c", START, LocalDate.of(2026, 5, 31), "100"),
                lease("d", LocalDate.of(2026, 7, 1), END, "100"))).isEmpty();
        assertThat(PropertyFeeProration.segments(YearMonth.of(2026, 6), null, List.of(lease("a", START, END, "100"))))
                .singleElement().satisfies(segment -> assertThat(segment.amountCent()).isNull());
    }

    private static List<Long> amounts(int month, Lease... leases) {
        return PropertyFeeProration.segments(YearMonth.of(2026, month), 2500L, List.of(leases)).stream().map(FeeSegment::amountCent).toList();
    }

    private static List<Integer> days(int month, Lease... leases) {
        return PropertyFeeProration.segments(YearMonth.of(2026, month), 2500L, List.of(leases)).stream().map(FeeSegment::days).toList();
    }

    private static Lease lease(String contract, LocalDate from, LocalDate to, String area) {
        return new Lease(contract, from, to, area == null ? null : new BigDecimal(area));
    }
}
