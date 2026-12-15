package com.complex.platform.dividend;

// 文件版本：V0.05

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.money.MoneyRounding;
import java.math.BigDecimal;
import java.math.RoundingMode;
import org.junit.jupiter.api.Test;

/**
 * 纯算法单测：净利劈分/税额取整/恒等式。恒等式与 V299 dividend_statements 的 DB CHECK 一一对应。
 *
 * <p><b>混用取整口径</b>：平台分成与风险准备金留存走 {@link com.complex.platform.common.money.MoneyRounding} <b>四舍五入 HALF_UP</b>
 * （2026-07-28 用户拍板，R-7/D15.1）；<b>代扣个税按所用代扣税率版本所填的舍入方式</b>（第十八批 DS 段第 697 条；DEC-R8-92）。其余用例代扣舍入方式
 * 传 DOWN（直接舍去，即原整除截断的值），只验与舍入方式无关的劈分与恒等式。
 * <p>234-R2（BSM:1775、BSM:1757）：平台、主理人与各其他股东按持股比例各自四舍五入，尾差带符号单列，守恒式一律连尾差一起算。
 */
class DividendMathTests {

    @Test
    void typicalCaseDefaultRatioAndTax() {
        // 净利 10,000 元 → 平台 80% = 8,000 元；主理人 2,000 元；代扣 20% = 400 元；实发 1,600 元。
        DividendMath.Split split = DividendMath.split(1_000_000L, 8000, 2000, RoundingMode.DOWN);
        assertThat(split.distributableCent()).isEqualTo(1_000_000L);
        assertThat(split.platformShareCent()).isEqualTo(800_000L);
        assertThat(split.principalGrossCent()).isEqualTo(200_000L);
        assertThat(split.taxCent()).isEqualTo(40_000L);
        assertThat(split.principalNetCent()).isEqualTo(160_000L);
    }

    @Test
    void oddCentsTruncateAndRemainderGoesToPrincipal() {
        // 999 分 × 80% = 799.2 → 四舍五入 799（本例与旧截断同值）；主理人取补数：999 − 799 = 200。
        DividendMath.Split split = DividendMath.split(999L, 8000, 2000, RoundingMode.DOWN);
        assertThat(split.platformShareCent()).isEqualTo(799L);
        assertThat(split.principalGrossCent()).isEqualTo(200L);
        // 税 200 × 20% = 40（整除无余）。
        assertThat(split.taxCent()).isEqualTo(40L);
        assertThat(split.principalNetCent()).isEqualTo(160L);
    }

    @Test
    void taxFollowsVersionRoundingMode() {
        // 第 697 条：代扣个税按版本所填舍入方式，999 × 20% = 199.8 → 直接舍去 199、四舍五入 200、见分进一 200；税后应得取补数。
        DividendMath.Split split = DividendMath.split(999L, 0, 2000, RoundingMode.DOWN);
        assertThat(split.principalGrossCent()).isEqualTo(999L);
        assertThat(split.taxCent()).isEqualTo(199L);
        assertThat(split.principalNetCent()).isEqualTo(800L);
        assertThat(DividendMath.split(999L, 0, 2000, RoundingMode.HALF_UP).taxCent()).isEqualTo(200L);
        assertThat(DividendMath.split(999L, 0, 2000, RoundingMode.UP).taxCent()).isEqualTo(200L);
    }

    @Test
    void splitIdentityHoldsForArbitraryAmounts() {
        // 恒等式（234-R2 各方各自四舍五入）：platform + gross + 尾差 = distributable；net = gross − tax（抽样多组奇异值，含 5000 与奇数分）。
        long[] samples = {1L, 3L, 7L, 99L, 101L, 12_345L, 999_999L, 1_000_001L, 987_654_321L};
        int[] shares = {1, 3333, 5000, 8000, 9999};
        int[] taxes = {0, 1, 2000, 4567, 9999};
        for (long net : samples) {
            for (int share : shares) {
                for (int tax : taxes) {
                    DividendMath.Split split = DividendMath.split(net, share, tax, RoundingMode.DOWN);
                    assertThat(split.platformShareCent() + split.principalGrossCent() + split.roundingResidualCent())
                            .as("split identity net=%d share=%d", net, share)
                            .isEqualTo(split.distributableCent());
                    assertThat(split.principalNetCent())
                            .as("net pay identity net=%d tax=%d", net, tax)
                            .isEqualTo(split.principalGrossCent() - split.taxCent());
                    assertThat(split.taxCent()).isBetween(0L, split.principalGrossCent());
                }
            }
        }
    }

    @Test
    void negativeNetProfitYieldsZeroDistribution() {
        // 亏损期可分配额为 0，不倒扣主理人现金。
        DividendMath.Split split = DividendMath.split(-500_000L, 8000, 2000, RoundingMode.DOWN);
        assertThat(split.distributableCent()).isZero();
        assertThat(split.platformShareCent()).isZero();
        assertThat(split.principalGrossCent()).isZero();
        assertThat(split.taxCent()).isZero();
        assertThat(split.principalNetCent()).isZero();
    }

    @Test
    void zeroNetProfitYieldsZeroDistribution() {
        DividendMath.Split split = DividendMath.split(0L, 8000, 2000, RoundingMode.DOWN);
        assertThat(split.distributableCent()).isZero();
        assertThat(split.principalNetCent()).isZero();
    }

    @Test
    void oneCentPlatformShareCarriesUpUnderHalfUp() {
        // 1 分 × 80% = 0.8 分 → 平台分成【四舍五入】进位到 1（旧整除截断给 0，差额白送主理人）；
        // 主理人毛额取补数 = 0，税 0，实发 0。总额仍恒等 1 分，不丢分。
        DividendMath.Split split = DividendMath.split(1L, 8000, 2000, RoundingMode.DOWN);
        assertThat(1L * 8000L / 10000L).isZero();               // 证伪:旧整除截断给 0
        assertThat(split.platformShareCent()).isEqualTo(1L);    // 新:四舍五入给 1
        assertThat(split.principalGrossCent()).isZero();
        assertThat(split.taxCent()).isZero();
        assertThat(split.principalNetCent()).isZero();
        assertThat(split.platformShareCent() + split.principalGrossCent() + split.roundingResidualCent())
                .isEqualTo(split.distributableCent());
    }

    @Test
    void boundaryBpsZeroAndFull() {
        // 平台 0%：全归主理人；平台 100%：主理人 0、税 0。
        DividendMath.Split allPrincipal = DividendMath.split(10_000L, 0, 2000, RoundingMode.DOWN);
        assertThat(allPrincipal.platformShareCent()).isZero();
        assertThat(allPrincipal.principalGrossCent()).isEqualTo(10_000L);
        DividendMath.Split allPlatform = DividendMath.split(10_000L, 10000, 2000, RoundingMode.DOWN);
        assertThat(allPlatform.platformShareCent()).isEqualTo(10_000L);
        assertThat(allPlatform.principalGrossCent()).isZero();
        assertThat(allPlatform.taxCent()).isZero();
    }

    @Test
    void zeroTaxRateMeansNetEqualsGross() {
        DividendMath.Split split = DividendMath.split(123_456L, 8000, 0, RoundingMode.DOWN);
        assertThat(split.taxCent()).isZero();
        assertThat(split.principalNetCent()).isEqualTo(split.principalGrossCent());
    }

    @Test
    void invalidBpsRejected() {
        assertThatThrownBy(() -> DividendMath.split(100L, -1, 2000, RoundingMode.DOWN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DividendMath.split(100L, 10001, 2000, RoundingMode.DOWN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DividendMath.split(100L, 8000, 10001, RoundingMode.DOWN))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── V303 扣除项三开关 ──────────────────────────────────────────

    /** compute 全关且无往期累计（carryIn=0）逐分等于 split（回归保证：默认口径不变）。 */
    @Test
    void computeAllTogglesOffEqualsLegacySplit() {
        long[] samples = {-500_000L, 0L, 1L, 999L, 1_000_000L, 987_654_321L};
        int[] shares = {0, 3333, 8000, 10000};
        int[] taxes = {0, 2000, 9999};
        for (long net : samples) {
            for (int share : shares) {
                for (int tax : taxes) {
                    DividendMath.Split legacy = DividendMath.split(net, share, tax, RoundingMode.DOWN);
                    DividendMath.Distribution d = DividendMath.compute(net, share, tax, RoundingMode.DOWN,
                            false, 0L, false, 999_999L, false, 5000, 999_999L);
                    assertThat(d.distributableCent()).as("dist net=%d", net).isEqualTo(legacy.distributableCent());
                    assertThat(d.platformShareCent()).isEqualTo(legacy.platformShareCent());
                    assertThat(d.principalGrossCent()).isEqualTo(legacy.principalGrossCent());
                    assertThat(d.taxCent()).isEqualTo(legacy.taxCent());
                    assertThat(d.principalNetCent()).isEqualTo(legacy.principalNetCent());
                    // 关闭亏损结转：不扣减（applied=0）；欠款抵扣/留存关=0；实发 = 税后应得。
                    assertThat(d.carryInCent()).isZero();
                    assertThat(d.carryAppliedCent()).isZero();
                    assertThat(d.arrearsOffsetCent()).isZero();
                    assertThat(d.reserveWithheldCent()).isZero();
                    assertThat(d.payoutCent()).isEqualTo(legacy.principalNetCent());
                }
            }
        }
    }

    @Test
    void lossCarryforwardFirstLossAccumulatesAndDistributesZero() {
        // 首个亏损期：期初累计 0，净利 −500 → 可分配 0、弥补 0、结转至下期 500。
        DividendMath.Distribution d = DividendMath.compute(-500L, 8000, 2000, RoundingMode.DOWN, true, 0L, false, 0L, false, 0, 0L);
        assertThat(d.distributableCent()).isZero();
        assertThat(d.carryAppliedCent()).isZero();
        assertThat(d.carryAfterCent()).isEqualTo(500L);
        assertThat(d.payoutCent()).isZero();
    }

    @Test
    void lossCarryforwardProfitPartiallyRecoversPriorLoss() {
        // 净利 300 < 期初累计 1000 → 全额弥补 300、可分配 0、结转 700。
        DividendMath.Distribution d = DividendMath.compute(300L, 8000, 2000, RoundingMode.DOWN, true, 1000L, false, 0L, false, 0, 0L);
        assertThat(d.distributableCent()).isZero();
        assertThat(d.carryAppliedCent()).isEqualTo(300L);
        assertThat(d.carryAfterCent()).isEqualTo(700L);
    }

    @Test
    void lossCarryforwardProfitExceedsPriorLoss() {
        // 净利 1500 > 期初累计 1000 → 弥补 1000、可分配 500、结转 0。
        DividendMath.Distribution d = DividendMath.compute(1500L, 10000, 0, RoundingMode.DOWN, true, 1000L, false, 0L, false, 0, 0L);
        assertThat(d.carryAppliedCent()).isEqualTo(1000L);
        assertThat(d.carryAfterCent()).isZero();
        assertThat(d.distributableCent()).isEqualTo(500L);
        assertThat(d.platformShareCent()).isEqualTo(500L);
    }

    @Test
    void lossCarryforwardDisabledCarriesButDoesNotDeduct() {
        // 用户 2026-07-19 拍板：关闭期不扣减可分配额，但累计不清零、恒结转。
        // 关闭 + 盈利 1500 + 期初累计 1000：不弥补（applied=0）、可分配 1500（不扣）、累计 1000 原样带下去。
        DividendMath.Distribution d = DividendMath.compute(1500L, 0, 0, RoundingMode.DOWN, false, 1000L, false, 0L, false, 0, 0L);
        assertThat(d.carryInCent()).isEqualTo(1000L);
        assertThat(d.carryAppliedCent()).isZero();
        assertThat(d.distributableCent()).isEqualTo(1500L);
        assertThat(d.carryAfterCent()).isEqualTo(1000L);
        // 关闭 + 亏损 500 + 期初累计 1000：累计继续叠加到 1500（关闭期照样累计新亏损）。
        DividendMath.Distribution loss = DividendMath.compute(-500L, 8000, 2000, RoundingMode.DOWN, false, 1000L, false, 0L, false, 0, 0L);
        assertThat(loss.carryAppliedCent()).isZero();
        assertThat(loss.distributableCent()).isZero();
        assertThat(loss.carryAfterCent()).isEqualTo(1500L);
    }

    @Test
    void arrearsOffsetPartialReducesPayout() {
        // 税后应得 1600（net 10000, 平台 80%, 税 20%）；欠款 1000 < 应得 → 抵扣 1000，实发 600。
        DividendMath.Distribution d = DividendMath.compute(1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, true, 1000L, false, 0, 0L);
        assertThat(d.principalNetCent()).isEqualTo(160_000L);
        assertThat(d.arrearsOffsetCent()).isEqualTo(1000L);
        assertThat(d.payoutCent()).isEqualTo(159_000L);
    }

    @Test
    void arrearsOffsetClampsToPrincipalNetAndPayoutZero() {
        // 欠款 999999 > 税后应得 160000 → 抵扣钳到 160000，实发 0（不倒欠主理人）。
        DividendMath.Distribution d = DividendMath.compute(1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, true, 999_999L, false, 0, 0L);
        assertThat(d.arrearsOffsetCent()).isEqualTo(160_000L);
        assertThat(d.payoutCent()).isZero();
    }

    @Test
    void arrearsOffsetDisabledIgnored() {
        DividendMath.Distribution d = DividendMath.compute(1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 999_999L, false, 0, 0L);
        assertThat(d.arrearsOffsetCent()).isZero();
        assertThat(d.payoutCent()).isEqualTo(160_000L);
    }

    @Test
    void payoutFloorByPercentageWithholdsReserve() {
        // 税后应得 160000，留 10%（1000 万分比）→ 留存 16000，实发 144000。
        DividendMath.Distribution d = DividendMath.compute(1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 0L, true, 1000, 0L);
        assertThat(d.reserveWithheldCent()).isEqualTo(16_000L);
        assertThat(d.payoutCent()).isEqualTo(144_000L);
    }

    @Test
    void payoutFloorTakesMaxOfPctAndFixedThenCapsAtAvailable() {
        // 应得 160000；比例 10%=16000，固定 20000 → 取大 20000，实发 140000。
        DividendMath.Distribution d1 = DividendMath.compute(1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 0L, true, 1000, 20_000L);
        assertThat(d1.reserveWithheldCent()).isEqualTo(20_000L);
        assertThat(d1.payoutCent()).isEqualTo(140_000L);
        // 固定额 999999 > 可发额 → 留存钳到 160000，实发 0（不为负）。
        DividendMath.Distribution d2 = DividendMath.compute(1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 0L, true, 0, 999_999L);
        assertThat(d2.reserveWithheldCent()).isEqualTo(160_000L);
        assertThat(d2.payoutCent()).isZero();
    }

    @Test
    void allThreeDeductionsComposeInOrderLossThenArrearsThenReserve() {
        // 净利 1000000，期初亏损累计 200000 → 可分配 800000；平台 80% → 应得毛 160000，税 20% → 税后 128000；
        // 欠款抵扣 28000 → 余 100000；留存 10% → 10000；实发 90000。
        DividendMath.Distribution d = DividendMath.compute(
                1_000_000L, 8000, 2000, RoundingMode.DOWN, true, 200_000L, true, 28_000L, true, 1000, 0L);
        assertThat(d.distributableCent()).isEqualTo(800_000L);
        assertThat(d.carryAppliedCent()).isEqualTo(200_000L);
        assertThat(d.carryAfterCent()).isZero();
        assertThat(d.principalNetCent()).isEqualTo(128_000L);
        assertThat(d.arrearsOffsetCent()).isEqualTo(28_000L);
        assertThat(d.reserveWithheldCent()).isEqualTo(10_000L);
        assertThat(d.payoutCent()).isEqualTo(90_000L);
        // 发放恒等：税后应得 − 抵扣 − 留存 = 实发。
        assertThat(d.payoutCent())
                .isEqualTo(d.principalNetCent() - d.arrearsOffsetCent() - d.reserveWithheldCent());
    }

    @Test
    void reserveBpsValidated() {
        assertThatThrownBy(() -> DividendMath.compute(100L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 0L, true, 10001, 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── V309 自定义扣除项（#35）纯算式 ─────────────────────────────────

    @Test
    void clampDeductionsSequentiallyCapsAtBudgetNeverNegative() {
        // 预算 100；三项 40/50/30 → 40（余 60）、50（余 10）、10（余 0，第三项原 30 只扣 10）。
        long[] applied = DividendMath.clampDeductions(100L, new long[] {40L, 50L, 30L});
        assertThat(applied).containsExactly(40L, 50L, 10L);
        // 合计不超预算；负预算/负原始额按 0。
        assertThat(DividendMath.clampDeductions(-5L, new long[] {10L})).containsExactly(0L);
        assertThat(DividendMath.clampDeductions(100L, new long[] {-10L, 20L})).containsExactly(0L, 20L);
        assertThat(DividendMath.clampDeductions(100L, null)).isEmpty();
    }

    @Test
    void emptyCustomDeductionsEqualsLegacyDistribution() {
        // 无自定义扣除时，11 参 compute 逐分等于 10 参（V303）现状。
        DividendMath.Distribution legacy = DividendMath.compute(
                1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, true, 1000L, true, 1000, 0L);
        DividendMath.Distribution withEmpty = DividendMath.compute(
                1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, true, 1000L, new long[0], true, 1000, 0L);
        assertThat(withEmpty).isEqualTo(legacy);
        assertThat(legacy.customDeductionCent()).isZero();
    }

    @Test
    void customDeductionsReducePayoutAfterArrearsBeforeReserve() {
        // 净利 100 万 → 毛 20 万、税 4 万 → 税后 16 万；无欠款；自定义扣 3 万 + 10 万 = 13 万 → 余 3 万；
        // 留存 10% 作用于自定义扣后余额 3 万 = 3000，实发 27000。
        DividendMath.Distribution d = DividendMath.compute(
                1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 0L,
                new long[] {30_000L, 100_000L}, true, 1000, 0L);
        assertThat(d.principalNetCent()).isEqualTo(160_000L);
        assertThat(d.customDeductionCent()).isEqualTo(130_000L);
        assertThat(d.reserveWithheldCent()).isEqualTo(3_000L);   // 30000×10%
        assertThat(d.payoutCent()).isEqualTo(27_000L);
        // 发放额恒等：payout = principal_net − arrears − custom − reserve。
        assertThat(d.payoutCent()).isEqualTo(
                d.principalNetCent() - d.arrearsOffsetCent() - d.customDeductionCent() - d.reserveWithheldCent());
    }

    @Test
    void customDeductionsClampToAfterArrearsBudget() {
        // 税后 16 万；欠款抵扣 6 万 → 余 10 万；自定义扣 8 万 + 5 万，合计封顶 10 万 → 实发 0。
        DividendMath.Distribution d = DividendMath.compute(
                1_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, true, 60_000L,
                new long[] {80_000L, 50_000L}, false, 0, 0L);
        assertThat(d.arrearsOffsetCent()).isEqualTo(60_000L);
        assertThat(d.customDeductionCent()).isEqualTo(100_000L);   // 封顶到 (160000−60000)
        assertThat(d.payoutCent()).isZero();
    }

    // ── R-7 混用取整口径（2026-07-28 用户拍板：分红改 HALF_UP；个税按代扣税率版本舍入方式——第 697 条）───────────

    /** 平台分成改四舍五入：给出旧整除截断值证伪，确认新值进位。 */
    @Test
    void platformShareRoundsHalfUpNotTruncated() {
        // ① 0.8 分 → 1（旧 0）
        assertThat(DividendMath.split(1L, 8000, 0, RoundingMode.DOWN).platformShareCent()).isEqualTo(1L);
        assertThat(1L * 8000L / 10000L).isZero();
        // ② 12.55 分 → 13（旧 12）
        assertThat(DividendMath.split(100L, 1255, 0, RoundingMode.DOWN).platformShareCent()).isEqualTo(13L);
        assertThat(100L * 1255L / 10000L).isEqualTo(12L);
        // ③ 恰好 .5 → 进位（HALF_UP 非 HALF_EVEN）：1.5 分 → 2（旧 1）
        assertThat(DividendMath.split(3L, 5000, 0, RoundingMode.DOWN).platformShareCent()).isEqualTo(2L);
        assertThat(3L * 5000L / 10000L).isEqualTo(1L);
        // ④ 不足 .5 不进位：0.4 分 → 0
        assertThat(DividendMath.split(1L, 4000, 0, RoundingMode.DOWN).platformShareCent()).isZero();
    }

    /** 第 697 条（DEC-R8-92「不得把本场景硬编码为统一向下截断，也不得以无条件 HALF_UP 替代」）：代扣个税按版本所填舍入方式到分。 */
    @Test
    void withholdingTaxRoundsPerVersionMode() {
        // 平台 0% → 主理人毛额 = 可分配额，隔离出税这一步单独验。
        // ① 125.5 恰好 .5：直接舍去 125、四舍五入 126、见分进一 126
        assertThat(DividendMath.split(1000L, 0, 1255, RoundingMode.DOWN).taxCent()).isEqualTo(125L);
        assertThat(DividendMath.split(1000L, 0, 1255, RoundingMode.HALF_UP).taxCent()).isEqualTo(126L);
        assertThat(DividendMath.split(1000L, 0, 1255, RoundingMode.UP).taxCent()).isEqualTo(126L);
        // ② 0.8：直接舍去 0、四舍五入 1、见分进一 1
        assertThat(DividendMath.split(1L, 0, 8000, RoundingMode.DOWN).taxCent()).isZero();
        assertThat(DividendMath.split(1L, 0, 8000, RoundingMode.HALF_UP).taxCent()).isEqualTo(1L);
        assertThat(DividendMath.split(1L, 0, 8000, RoundingMode.UP).taxCent()).isEqualTo(1L);
        // 税后应得恒取补数
        for (RoundingMode mode : new RoundingMode[] {RoundingMode.DOWN, RoundingMode.HALF_UP, RoundingMode.UP}) {
            DividendMath.Split s = DividendMath.split(1000L, 0, 1255, mode);
            assertThat(s.principalNetCent()).isEqualTo(s.principalGrossCent() - s.taxCent());
        }
    }

    /** 风险准备金留存（发放保护线比例额）改四舍五入。 */
    @Test
    void reserveWithheldRoundsHalfUp() {
        // 可分配 100 分,平台 0%、税 0% → 自定义扣后余额 100;留存比例 12.55% = 12.55 分。
        DividendMath.Distribution d = DividendMath.compute(
                100L, 0, 0, RoundingMode.DOWN, false, 0L, false, 0L, true, 1255, 0L);
        assertThat(100L * 1255L / 10000L).isEqualTo(12L);       // 证伪:旧整除截断给 12
        assertThat(d.reserveWithheldCent()).isEqualTo(13L);      // 新:四舍五入给 13
        assertThat(d.payoutCent()).isEqualTo(87L);               // 取补数
        assertThat(d.reserveWithheldCent() + d.payoutCent()).isEqualTo(100L);
    }

    /**
     * <b>混用口径下的资金守恒（核心）</b>：平台分成(HALF_UP) + 代扣个税(按版本舍入，本例直接舍去) + 欠款抵扣 +
     * 自定义扣除 + 风险准备金(HALF_UP) + 主理人实得 + 尾差 ≡ 分红基数(可分配额)，逐分严格相等。
     *
     * <p>成立原因：234-R2 起平台与主理人按持股比例各自四舍五入，差额单列为尾差（带符号）；主理人应得之后每一步的另一半都取<b>补数</b>定义
     * （principalNet := principalGross − tax、payout := afterCustom − reserve …），故各步用什么取整口径都不影响总额恒等。
     */
    @Test
    void mixedRoundingConservesTotalAcrossAllParties() {
        long[] nets = {0L, 1L, 3L, 7L, 99L, 100L, 999L, 1000L, 12_345L, 987_654_321L};
        int[] shares = {0, 1, 1255, 3333, 5000, 8000, 9999, 10000};
        int[] taxes = {0, 1255, 2000, 9999};
        int[] reserves = {0, 1255, 5000, 10000};
        for (long net : nets) {
            for (int share : shares) {
                for (int tax : taxes) {
                    for (int reserve : reserves) {
                        DividendMath.Distribution d = DividendMath.compute(
                                net, share, tax, RoundingMode.DOWN, false, 0L, true, 37L,
                                new long[] {13L}, true, reserve, 0L);
                        long sum = d.platformShareCent() + d.taxCent() + d.arrearsOffsetCent()
                                + d.customDeductionCent() + d.reserveWithheldCent() + d.payoutCent() + d.roundingResidualCent();
                        assertThat(sum)
                                .as("守恒 net=%d share=%d tax=%d reserve=%d", net, share, tax, reserve)
                                .isEqualTo(d.distributableCent());
                        // 各方非负、税不超毛额(V299 DB CHECK 对应项)
                        assertThat(d.platformShareCent()).isGreaterThanOrEqualTo(0L);
                        assertThat(d.taxCent()).isBetween(0L, d.principalGrossCent());
                        assertThat(d.reserveWithheldCent()).isGreaterThanOrEqualTo(0L);
                        assertThat(d.payoutCent()).isGreaterThanOrEqualTo(0L);
                        // 劈分恒等式连尾差（V643 chk_ds_split_identity）与税后恒等式
                        assertThat(d.platformShareCent() + d.principalGrossCent() + d.roundingResidualCent())
                                .isEqualTo(d.distributableCent());
                        assertThat(d.principalNetCent())
                                .isEqualTo(d.principalGrossCent() - d.taxCent());
                    }
                }
            }
        }
    }

    /**
     * 234-R2（BSM:1757「多方分配产生的非涉税尾差单独留痕，并由该笔业务实际承担结算责任的主体承担」）：按通票分账同范式实算，平台、主理人与各其他股东
     * 各自四舍五入后的尾差单列（与 MoneyRounding.residual 同值），四方加尾差恒等于可分配额。
     */
    @Test
    void dividendChainRecordsRoundingResidualSeparately() {
        long[] nets = {1L, 3L, 99L, 100L, 999L, 1000L, 123_457L};
        int[] shares = {1255, 3333, 5000, 6000};
        for (long net : nets) {
            for (int share : shares) {
                DividendMath.Distribution d = DividendMath.compute(net, share, 2000, RoundingMode.DOWN, false, 0L, false, 0L, new long[0],
                        true, 1255, 0L, null, new int[] {1000, 555}, new boolean[] {false, true}, 2000);
                long residual = MoneyRounding.residual(BigDecimal.valueOf(d.distributableCent()),
                        d.platformShareCent(), d.principalGrossCent(), d.otherGrossCents().get(0), d.otherGrossCents().get(1));
                assertThat(d.roundingResidualCent()).as("尾差单列 net=%d share=%d", net, share).isEqualTo(residual);
                assertThat(d.platformShareCent() + d.principalGrossCent() + d.otherGrossCents().get(0) + d.otherGrossCents().get(1)
                        + d.roundingResidualCent()).isEqualTo(d.distributableCent());
            }
        }
    }

    // ── V507 FS-014 依法可分配金额（BSM L1785「本次分配不得超出该金额」；裁决 2026-10-19 第 1 条「取小、不补」）──

    private static DividendMath.Distribution withLegalCap(long net, boolean lcf, long carryIn, Long cap) {
        return DividendMath.compute(net, 8000, 2000, RoundingMode.DOWN, lcf, carryIn, false, 0L, new long[0], false, 0, 0L, cap);
    }

    @Test
    void legalCapLowersDistributableAndKeepsConservation() {
        DividendMath.Distribution d = withLegalCap(1_000_000L, false, 0L, 900_000L);
        assertThat(d.distributableCent()).isEqualTo(900_000L);
        assertThat(d.platformShareCent() + d.principalGrossCent() + d.roundingResidualCent()).isEqualTo(900_000L);
        // 核定额高于经营候选额：仍按经营候选额（取小）。
        assertThat(withLegalCap(1_000_000L, false, 0L, 1_200_000L).distributableCent()).isEqualTo(1_000_000L);
    }

    @Test
    void legalCapAppliesEvenWhenLossCarryforwardSwitchOff() {
        // 经营开关关闭（往期亏损不扣），法定弥亏已在核定额中体现 → 仍按核定额 700_000。
        DividendMath.Distribution d = withLegalCap(1_000_000L, false, 300_000L, 700_000L);
        assertThat(d.carryAppliedCent()).isZero();
        assertThat(d.distributableCent()).isEqualTo(700_000L);
    }

    @Test
    void legalCapDoesNotStackWithLossCarryforward() {
        // 开关开：经营候选 = 1_000_000 − 300_000 = 700_000；核定 700_000 → 取小 700_000，不再叠扣成 400_000。
        DividendMath.Distribution d = withLegalCap(1_000_000L, true, 300_000L, 700_000L);
        assertThat(d.distributableCent()).isEqualTo(700_000L);
        assertThat(d.carryAfterCent()).isZero();
    }

    /** 平台分成 HALF_UP 后不会超过可分配额（bps≤10000 上界），主理人毛额不会为负。 */
    @Test
    void platformShareNeverExceedsDistributableUnderHalfUp() {
        long[] nets = {1L, 2L, 3L, 7L, 99L, 100L, 12_345L};
        for (long net : nets) {
            for (int bps = 0; bps <= 10000; bps += 137) {
                DividendMath.Split s = DividendMath.split(net, bps, 0, RoundingMode.DOWN);
                assertThat(s.platformShareCent()).isBetween(0L, s.distributableCent());
                assertThat(s.principalGrossCent()).isGreaterThanOrEqualTo(0L);
            }
            assertThat(DividendMath.split(net, 10000, 0, RoundingMode.DOWN).platformShareCent()).isEqualTo(net);
        }
    }

    // ── 234-R2 其他股东（BSM:1775 按工商登记比例分配；BSM:1757 尾差单列；BSM:1776 个人代扣、公司不代扣）──────────

    private static DividendMath.Distribution withOthers(long net, int platformBps, int principalTaxBps, int[] otherBps,
            boolean[] company, int otherTaxBps) {
        return DividendMath.compute(net, platformBps, principalTaxBps, RoundingMode.DOWN, false, 0L, false, 0L, new long[0], false, 0, 0L, null,
                otherBps, company, otherTaxBps);
    }

    /** 多方守恒：平台 + 主理人 + 各其他股东 + 尾差 ≡ 可分配额，各方按自己的比例四舍五入；尾差绝对值不超过方数一半向下取整；合计超过 100% 拒绝。 */
    @Test
    void multiPartySplitConservesWithResidualBoundedByHalfThePartyCount() {
        long[] nets = {1L, 3L, 5L, 7L, 99L, 101L, 12_345L, 1_000_006L, 987_654_321L};
        int[][] others = {{}, {1000}, {1000, 500}, {1, 3333, 1255}, {2500, 2500, 2500}};
        int[] platforms = {0, 1255, 2500, 5000, 6000};
        for (long net : nets) {
            for (int[] other : others) {
                for (int platform : platforms) {
                    if (platform + java.util.Arrays.stream(other).sum() > 10000) {
                        continue;
                    }
                    DividendMath.Distribution d = withOthers(net, platform, 2000, other, new boolean[other.length], 2000);
                    long othersSum = d.otherGrossCents().stream().mapToLong(Long::longValue).sum();
                    assertThat(d.otherGrossCents()).as("各股东按比例 net=%d others=%s", net, java.util.Arrays.toString(other))
                            .containsExactlyElementsOf(java.util.Arrays.stream(other)
                                    .mapToObj(bps -> MoneyRounding.bpsOf(d.distributableCent(), bps)).toList());
                    assertThat(d.platformShareCent() + d.principalGrossCent() + othersSum + d.roundingResidualCent())
                            .as("多方守恒 net=%d platform=%d others=%s", net, platform, java.util.Arrays.toString(other))
                            .isEqualTo(d.distributableCent());
                    assertThat(Math.abs(d.roundingResidualCent())).isLessThanOrEqualTo((2L + other.length) / 2);
                    assertThat(d.principalGrossCent()).isGreaterThanOrEqualTo(0L);
                }
            }
        }
        assertThatThrownBy(() -> withOthers(100L, 9000, 2000, new int[] {1001}, new boolean[] {false}, 2000))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 负尾差：D=5 分，平台 60%、个人其他股东 10%、主理人 30% → 3、1、2 分，合计多 1 分，尾差 −1（由酒吧公司承担）。 */
    @Test
    void roundedSharesExceedingDistributableLeaveNegativeResidual() {
        DividendMath.Distribution d = withOthers(5L, 6000, 2000, new int[] {1000}, new boolean[] {false}, 2000);
        assertThat(d.platformShareCent()).isEqualTo(3L);
        assertThat(d.otherGrossCents()).containsExactly(1L);
        assertThat(d.principalGrossCent()).isEqualTo(2L);
        assertThat(d.roundingResidualCent()).isEqualTo(-1L);
    }

    /** 公司股东不代扣（BSM:1776「股东为公司股东的，不代扣个人所得税，按约定全额发放」）；个人股东按代扣税率版本的税率与舍入方式（本例直接舍去：100,001 × 20% = 20,000.2 → 20,000）。 */
    @Test
    void companyShareholderIsNotWithheldAndIndividualIsTruncated() {
        DividendMath.Distribution d = withOthers(1_000_006L, 6000, 2000, new int[] {1000, 500}, new boolean[] {false, true}, 2000);
        assertThat(d.otherGrossCents()).containsExactly(100_001L, 50_000L);
        assertThat(d.otherTaxCents()).containsExactly(20_000L, 0L);
    }

    /** 主理人为公司股东（服务层传主理人生效税率 0）时，个人其他股东仍按方案税率代扣。 */
    @Test
    void companyPrincipalStillWithholdsIndividualShareholderAtPlanRate() {
        DividendMath.Distribution d = withOthers(1_000_006L, 6000, 0, new int[] {1000}, new boolean[] {false}, 2000);
        assertThat(d.taxCent()).isZero();
        assertThat(d.otherTaxCents()).containsExactly(20_000L);
    }

    /** 无其他股东时也各自四舍五入：D=5 分、平台 70% → 平台 4、主理人 2，尾差 −1（旧补数口径主理人取 1、无尾差）。 */
    @Test
    void halfCentWithoutOtherShareholdersLeavesNegativeResidual() {
        DividendMath.Distribution d = DividendMath.compute(5L, 7000, 0, RoundingMode.DOWN, false, 0L, false, 0L, false, 0, 0L);
        assertThat(d.platformShareCent()).isEqualTo(4L);
        assertThat(d.principalGrossCent()).isEqualTo(2L);
        assertThat(d.roundingResidualCent()).isEqualTo(-1L);
        assertThat(d.otherGrossCents()).isEmpty();
    }

    /**
     * 第十八批 AX 段 273-R2（BSM:1785「当期可分配利润必须先偿还全部到期借款本息，剩余部分才可用于分红」；BSM:1778「再按比例分配」）：到期未还 10,300 元在依法
     * 核定额 45,000 元取小之后先偿，余 34,700 元再按 80%／20% 劈分。
     */
    @Test
    void loanRepaymentReducesDistributableBeforeSplit() {
        DividendMath.Distribution d = DividendMath.compute(5_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 0L, new long[0], false, 0, 0L, 4_500_000L,
                new int[0], new boolean[0], 2000, 1_030_000L);
        assertThat(d.loanRepaymentCent()).isEqualTo(1_030_000L);
        assertThat(d.distributableCent()).isEqualTo(3_470_000L);
        assertThat(d.platformShareCent()).isEqualTo(2_776_000L);
        assertThat(d.principalGrossCent()).isEqualTo(694_000L);
        assertThat(d.payoutCent()).isEqualTo(694_000L - 138_800L);
    }

    /** 273-R2：到期本息超过可分配额只偿到可分配额为止，不透支，各方与实发都为 0。 */
    @Test
    void loanRepaymentCappedAtDistributable() {
        DividendMath.Distribution d = DividendMath.compute(5_000_000L, 8000, 2000, RoundingMode.DOWN, false, 0L, false, 0L, new long[0], false, 0, 0L, null,
                new int[0], new boolean[0], 2000, 6_000_000L);
        assertThat(d.loanRepaymentCent()).isEqualTo(5_000_000L);
        assertThat(d.distributableCent()).isZero();
        assertThat(d.platformShareCent()).isZero();
        assertThat(d.payoutCent()).isZero();
    }
}
