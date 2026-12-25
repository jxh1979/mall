package com.complex.platform.bar;

// 文件版本：V0.05

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.BusinessDayResolver;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 第 1106 条（BSM:1080「合单时，销售提成归订台人员、小费归服务人员，依据各付款客人各自所属的台位分别确定」；BSM:1071「一张账单的提成只计一次、只归帮该客人预订的那个人」）：
 * 合单收款后，提成仍按各桌原账单的净额、销售和下单时锁定的费率各算各的。每瓶 100 元，销售岗 15%、非销售岗 10%。
 */
class BarMergedBillCommissionProdHttpTests extends BarDepositProdHttpSupport {

    @Autowired private BusinessDayResolver days;

    private String jia;
    private String yi;
    private String bing;

    @BeforeEach
    void seedSales() {
        grant("bar.table_commission.calculate", "bar.table_session.attribution_reassign", "bar.order.view");
        allowRefunds();
        rate("sales", 1500);
        rate("non_sales", 1000);
        jia = sales("jia", true);
        yi = sales("yi", true);
        bing = sales("bing", true);
    }

    // ── 1106-R1 计提按来源账单 ───────────────────────────────────────────────────────

    /** B 桌合单前退 1 瓶：甲按 1000 元、乙按 500 元各拿 15%；点副单与点主单一样，重复点不多出行。 */
    @Test
    void everyTablePaysItsOwnSalesAfterTheBillsAreMerged() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 5, 1);
        voidLine(b.order(), b.bill(), 1);
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 150_000L);

        assertThat(calculate(b.bill()).path("sales_staff_id").asText()).as("点副单回乙那行").isEqualTo(yi);
        assertThat(calculate(a.bill()).path("sales_staff_id").asText()).as("点主单回甲那行").isEqualTo(jia);
        calculate(b.bill());
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 7_500L));
        assertThat(rows()).isEqualTo(2);
    }

    /** B 桌下单时锁定 12%，合单前店里改回 15%：乙仍按 12%；订单列表里副单那行带出乙的提成与费率。 */
    @Test
    void theRateLockedByTheMergedOrderStays() throws Exception {
        Side a = side(jia, 0, 10);
        rate("sales", 1200);
        Side b = side(yi, 0, 6);
        rate("sales", 1500);
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 160_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 7_200L));
        assertThat(listed(b.order()).path("commission_rate_bp").asInt()).as("副单在订单列表里的费率").isEqualTo(1200);
        assertThat(listed(b.order()).path("commission_amount_cent").asLong()).isEqualTo(7_200L);
        assertThat(listed(a.order()).path("commission_amount_cent").asLong()).isEqualTo(15_000L);
    }

    /** B 桌这张单用本台留款抵了 200 元：抵掉的部分上一张已计过，乙按 400 元算。 */
    @Test
    void theAmountPaidWithRetainedMoneyIsLeftOutOfItsOwnTable() throws Exception {
        Side first = side(yi, 20_000L, 2);
        settle(first.bill(), 20_000L);
        voidLine(first.order(), first.bill(), 2);
        String next = bill(order(first.table(), 6));
        assertThat(payable(next)).as("前置：600 元抵掉 200 元留款").isEqualTo(40_000L);
        Side a = side(jia, 0, 10);
        mergeBills(a.bill(), next);
        settle(a.bill(), 140_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 6_000L));
    }

    /** B 桌是自来客：没有人拿这份提成，也不算到甲头上。 */
    @Test
    void theWalkInTableMakesNoCommission() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(null, 0, 6);
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 160_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L));
    }

    /** 第 1122 条（BSM:1070「不把被退明细已分摊的优惠转给其他商品」）：甲桌 1000 打了八折、乙桌 600 没打，合单付 1400：提成甲按 800、乙按 600；退乙 200 的酒退 200，退甲 200 的退 160。 */
    @Test
    void aDiscountedTableMergedWithAnotherPaysCommissionOnWhatWasPaid() throws Exception {
        Side a = side(jia, 0, 8, 2);
        Side b = side(yi, 0, 4, 2);
        ok(discount(manager(), a.bill(), 8000));
        mergeBills(a.bill(), b.bill());
        assertThat(amounts(a.bill())).isEqualTo(amounts(160_000L, 20_000L, 140_000L));
        settle(a.bill(), 140_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 12_000L, yi, 9_000L));

        voidLine(b.order(), null, 2);
        assertThat(refundDue()).as("退乙的").isEqualTo(20_000L);
        voidLine(a.order(), null, 2);
        assertThat(refundDue()).as("再退甲的").isEqualTo(36_000L);
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 9_600L, yi, 6_000L));
    }

    /** 第 1122 条：同上，合单后整单改成九折付 1440，甲 900、乙 540；没付就退乙 200 的酒，乙剩 360，甲还是 900。 */
    @Test
    void oneDiscountForTheWholeMergedBillReplacesWhatTheTablesHad() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 4, 2);
        ok(discount(manager(), a.bill(), 8000));
        mergeBills(a.bill(), b.bill());
        ok(discount(manager(), a.bill(), 9000));
        assertThat(amounts(a.bill())).isEqualTo(amounts(160_000L, 16_000L, 144_000L));
        voidLine(b.order(), null, 2);
        assertThat(payable(a.bill())).isEqualTo(126_000L);
        settle(a.bill(), 126_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 13_500L, yi, 5_400L));
    }

    /** 合单后付了 1440 元、剩下的 160 元免掉：按两桌净额比例摊，甲 900 元、乙 540 元。 */
    @Test
    void aWaiverOfTheWholeMergedBillIsSharedByNetAmount() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 144_000L);
        waive(a.bill());
        ok(requestSettle(a.bill(), 0L));
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 13_500L, yi, 8_100L));
    }

    /** 第 1167 条（BSM:1065「结账补足的差额按普通消费计入……销售提成基数」）：B 桌点了 900 元、低消 1000 元，合单后补的 100 元算乙的，两人各按 1000 元拿。 */
    @Test
    void theTopUpAfterTheMergeCountsForTheSalesOfTheTableThatWasShort() throws Exception {
        Side a = side(jia, 100_000L, 10);
        Side b = side(yi, 0, 9);
        transfer(b.session(), table(100_000L));
        mergeBills(a.bill(), b.bill());
        assertThat(topUp(a.bill(), 10_000L).path("bill_id").asText()).as("补足记在哪张账单").isEqualTo(b.bill());
        settle(a.bill(), 200_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 15_000L));
    }

    /** 同上，两桌各点 900 元、低消 1000 和 1300 元，一次补 500 元：甲按 1000 元、乙按 1300 元算。 */
    @Test
    void theTopUpOfTwoTablesIsSharedByWhatEachWasShort() throws Exception {
        Side a = side(jia, 0, 9);
        Side b = side(yi, 0, 9);
        transfer(a.session(), table(100_000L));
        transfer(b.session(), table(130_000L));
        mergeBills(a.bill(), b.bill());
        topUp(a.bill(), 50_000L);
        settle(a.bill(), 230_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 19_500L));
    }

    /** 赠品成本 50 元只扣一次：1000 元拆出 400 元分两张收，提成合计仍按 950 元算。 */
    @Test
    void theGiftCostIsTakenOnceWhenTheBillIsSplit() throws Exception {
        Side a = tenBottlesAndAGift();
        String part = split(a.bill(), 40_000L);
        settle(a.bill(), 60_000L);
        settle(part, 40_000L);
        calculate(a.bill());
        calculate(part);

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 14_250L));
    }

    /** 同一件赠品，合单后把 A 桌那 1000 元拆出去各付各的：50 元成本照样从甲那里扣，乙不动。 */
    @Test
    void theGiftCostIsStillTakenWhenTheWholeTableIsSplitOff() throws Exception {
        Side a = tenBottlesAndAGift();
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        String part = split(a.bill(), 100_000L);
        settle(part, 100_000L);
        settle(a.bill(), 60_000L);
        calculate(a.bill());
        calculate(part);

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 14_250L, yi, 9_000L));
    }

    /** 合单拆出 700 元先付清、算过提成，主单上 A 桌只剩 300 元，再在主单退 A 桌 500 元的酒：实收 1100 元，甲按 500 元、乙按 600 元算。 */
    @Test
    void returningMoreThanTheTableHasLeftOnThePrimaryStillCountsInFull() throws Exception {
        Side a = side(jia, 0, 5, 3, 2);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        String part = split(a.bill(), 70_000L);
        settle(part, 70_000L);
        calculate(part);
        voidLine(a.order(), a.bill(), 5);
        settle(a.bill(), 40_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 7_500L, yi, 9_000L));
    }

    /** 拆了两次：第一张把 A 桌 1000 元拿走，第二张 300 元全是 B 桌的。后台退品默认选最新一张，在第二张上退 A 桌 100 元，少拿的还是甲。 */
    @Test
    void returningOnASplitBillThatHoldsNoneOfTheTableStillHitsItsOwnSales() throws Exception {
        Side a = side(jia, 0, 9, 1);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        String first = split(a.bill(), 100_000L);
        String second = split(a.bill(), 30_000L);
        voidLine(a.order(), second, 1);
        settle(first, 100_000L);
        settle(second, 20_000L);
        settle(a.bill(), 30_000L);
        for (String bill : List.of(first, second, a.bill())) {
            calculate(bill);
        }

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 13_500L, yi, 9_000L));
    }

    /** 收完钱按明细退也一样：主单上 A、B、C 桌各剩 300、400、200 元，退 A 500、B 400 元，甲按 500 元、乙按 0 元、丙按 200 元算。 */
    @Test
    void refundingMoreThanTheTableHasLeftOnThePrimaryStillCountsInFull() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 4);
        Side c = side(bing, 0, 2);
        mergeBills(a.bill(), b.bill());
        mergeBills(a.bill(), c.bill());
        String part = split(a.bill(), 70_000L);
        settle(part, 70_000L);
        settle(a.bill(), 90_000L);
        calculate(part);
        calculate(a.bill());
        refund(a.bill(), Map.of(a.bill(), 50_000L, b.bill(), 40_000L));

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 7_500L, yi, 0L, bing, 3_000L));
    }

    /** 第 1122 条：上面几种都先整单打八折，退的、提成的都是折后：拆走甲 700 元的酒（付 560）后，在主单退甲 500 元的酒少收 400，甲按 400、乙按 480 算。 */
    @Test
    void theDiscountGoesWithTheTableWhenTheReturnTakesMoreThanIsLeft() throws Exception {
        Side a = side(jia, 0, 5, 3, 2);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        ok(discount(manager(), a.bill(), 8000));
        String part = split(a.bill(), 56_000L);
        settle(part, 56_000L);
        calculate(part);
        voidLine(a.order(), a.bill(), 5);
        assertThat(amounts(a.bill())).isEqualTo(amounts(90_000L, 18_000L, 32_000L));
        settle(a.bill(), 32_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 6_000L, yi, 7_200L));
    }

    /** 第 1122 条：同上，付清后在主单按钱退甲 400、乙 320：甲按 400、乙按 0、丙按 160 算，记下退掉的折前 500 和 400。 */
    @Test
    void theDiscountGoesWithTheTableWhenTheRefundTakesMoreThanIsLeft() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 4);
        Side c = side(bing, 0, 2);
        mergeBills(a.bill(), b.bill());
        mergeBills(a.bill(), c.bill());
        ok(discount(manager(), a.bill(), 8000));
        String part = split(a.bill(), 56_000L);
        settle(part, 56_000L);
        settle(a.bill(), 72_000L);
        calculate(part);
        calculate(a.bill());
        refund(a.bill(), Map.of(a.bill(), 40_000L, b.bill(), 32_000L));

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 6_000L, yi, 0L, bing, 2_400L));
        assertThat(refundedAtOriginalPrice()).isEqualTo(Map.of(a.bill(), 50_000L, b.bill(), 40_000L));
    }

    /**
     * 第 1122 条（BSM:1070「部分退品仅退对应明细尚未退回的原实付」）：甲桌 1000 打八折、乙桌 600 没打，合单后把甲的 800 拆走，主单只剩乙的。
     * 在主单退甲 200 的酒，退的还是甲付过的 160；换过来的酒带着优惠，主单折前小计、优惠都多 40，另一张少 40，两张应付不变。
     */
    @Test
    void returningOnTheBillOfTheOtherTableStillGoesByItsOwnDiscount() throws Exception {
        Side a = side(jia, 0, 8, 2);
        Side b = side(yi, 0, 6);
        String part = discountedTableSplitOff(a, b);
        voidLine(a.order(), a.bill(), 2);

        assertThat(refundDue()).isEqualTo(16_000L);
        assertThat(amounts(a.bill())).isEqualTo(amounts(64_000L, 4_000L, 44_000L));
        assertThat(amounts(part)).isEqualTo(amounts(96_000L, 16_000L, 80_000L));
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 9_600L, yi, 9_000L));
    }

    /** 第 1122 条：同上按钱退甲 160：算退掉折前 200，提成一样。 */
    @Test
    void refundingOnTheBillOfTheOtherTableStillGoesByItsOwnDiscount() throws Exception {
        Side a = side(jia, 0, 8, 2);
        Side b = side(yi, 0, 6);
        discountedTableSplitOff(a, b);
        refund(a.bill(), Map.of(a.bill(), 16_000L));

        assertThat(refundedAtOriginalPrice()).isEqualTo(Map.of(a.bill(), 20_000L));
        assertThat(amounts(a.bill())).isEqualTo(amounts(64_000L, 4_000L, 44_000L));
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 9_600L, yi, 9_000L));
    }

    /** 合单后再拆出 1200 元、两张都结清：两个人拿的与不拆一样。 */
    @Test
    void splittingTheMergedBillDoesNotChangeWhatEachSalesGets() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        String part = split(a.bill(), 120_000L);
        settle(a.bill(), 40_000L);
        settle(part, 120_000L);
        calculate(a.bill());
        calculate(part);

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 9_000L));
    }

    /** B 桌没结账时退 1 瓶，合进 A 后撤单被驳回：主单应付回到 1600 元，乙按 600 元算。 */
    @Test
    void aRejectedItemReturnGoesBackToTheTableItCameFrom() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 5, 1);
        String request = voidLine(b.order(), b.bill(), 1);
        mergeBills(a.bill(), b.bill());
        assertThat(payable(a.bill())).as("前置：退掉的 100 元不收").isEqualTo(150_000L);
        rejectVoid(request);
        assertThat(payable(a.bill())).isEqualTo(160_000L);
        settle(a.bill(), 160_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 9_000L));
    }

    /** C 并进 B，在 B 上退 C 桌 300 元的酒，B 再并进 A，退品被驳回：A 应付加回 2000 元，丙按 400 元、乙按 600 元算。 */
    @Test
    void aRejectedItemReturnFollowsTheMiddleBillToTheLastPrimary() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        Side c = side(bing, 0, 1, 3);
        mergeBills(b.bill(), c.bill());
        String request = voidLine(c.order(), b.bill(), 3);
        mergeBills(a.bill(), b.bill());
        assertThat(payable(a.bill())).as("前置：退掉的 300 元不收").isEqualTo(170_000L);
        rejectVoid(request);
        assertThat(payable(a.bill())).as("驳回后主单应付").isEqualTo(200_000L);
        settle(a.bill(), 200_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 9_000L, bing, 6_000L));
    }

    /** 三张单先后并成一张：三个销售各得各的。 */
    @Test
    void threeTablesMergedOneAfterAnotherStillPayThreeSales() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        Side c = side(bing, 0, 4);
        mergeBills(b.bill(), c.bill());
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 200_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 9_000L, bing, 6_000L));
    }

    // ── 1106-R2 退款、作废、月份与合单都跟着来源账单走 ─────────────────────────────────

    /** 退 B 桌 100 元商品：只有乙少拿 15 元，甲不动。 */
    @Test
    void refundingOneTableOnlyChangesItsOwnSales() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 160_000L);
        calculate(a.bill());
        refund(a.bill(), Map.of(b.bill(), 10_000L));

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 7_500L));
        assertThat(adjusted()).as("只有乙多一条差额").containsExactly(yi);
    }

    /** 收完钱退 B 桌 1 瓶：同样只有乙少拿 15 元。 */
    @Test
    void returningOneBottleOfOneTableOnlyChangesItsOwnSales() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 5, 1);
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 160_000L);
        calculate(a.bill());
        voidLine(b.order(), a.bill(), 1);

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 7_500L));
        assertThat(adjusted()).as("只有乙多一条差额").containsExactly(yi);
    }

    /** 合单的钱作废并冲正：两个人的提成都作废；乙已离职、那 90 元随工资发过，照追。 */
    @Test
    void voidingTheMergedBillTakesBackEverySalesCommission() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 160_000L);
        calculate(a.bill());
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 9_000L));
        paidAndLeft(yi, 9_000L);
        voidAndReverse(a.bill());

        assertThat(commissions()).isEmpty();
        assertThat(jdbc.queryForList("SELECT unpaid_amount_cent FROM ar_ap_items WHERE counterparty_id = ? AND source_type = 'staff_bar_recovery'",
                Long.class, yi)).containsExactly(9_000L);
    }

    /** 副单先算过提成再合单：乙那行跟到主单，合单、结清、再计提都不丢也不重算。 */
    @Test
    void theCommissionCalculatedBeforeTheMergeFollowsThePrimary() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        String kept = calculate(b.bill()).path("id").asText();
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 160_000L);
        calculate(a.bill());

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, yi, 9_000L));
        assertThat(rows()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT bill_id FROM bar_commission_calculations WHERE id = ?", String.class, kept)).isEqualTo(a.bill());
    }

    /** 拆出的 400 元先算过提成，再并回原单结清：甲只剩一行有效的 150 元，另一行作废。 */
    @Test
    void mergingTheSplitPartBackLeavesOneCommission() throws Exception {
        Side a = side(jia, 0, 10);
        String part = split(a.bill(), 40_000L);
        calculate(part);
        calculate(a.bill());
        mergeBills(a.bill(), part);
        settle(a.bill(), 100_000L);

        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L));
        assertThat(jdbc.queryForList("SELECT c.status FROM bar_commission_calculations c JOIN bar_bills b ON b.id = c.bill_id WHERE b.bar_id = ?"
                + " ORDER BY c.status", String.class, bar)).containsExactly("calculated", "void");
    }

    /** A 桌 5 月 31 日开台、B 桌 6 月 1 日开台，合在一起收：甲进 5 月工资、乙进 6 月工资。 */
    @Test
    void eachCommissionBelongsToTheMonthOfItsOwnTable() throws Exception {
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        jdbc.update("UPDATE bar_order_service_sources SET business_date = ? WHERE order_id = ?", Date.valueOf(LocalDate.of(2025, 5, 31)), a.order());
        jdbc.update("UPDATE bar_order_service_sources SET business_date = ? WHERE order_id = ?", Date.valueOf(LocalDate.of(2025, 6, 1)), b.order());
        mergeBills(a.bill(), b.bill());
        settle(a.bill(), 160_000L);
        calculate(a.bill());

        assertThat(days.barCommissionIdsInMonth(YearMonth.of(2025, 5), jia)).as("甲 5 月").hasSize(1);
        assertThat(days.barCommissionIdsInMonth(YearMonth.of(2025, 5), yi)).as("乙 5 月").isEmpty();
        assertThat(days.barCommissionIdsInMonth(YearMonth.of(2025, 6), yi)).as("乙 6 月").hasSize(1);
    }

    // ── 1106-R3 合单没结清前仍可改派 ───────────────────────────────────────────────

    /** 合单后还没收钱，B 桌改派给非销售岗的人、A 桌改派给另一名销售：各改各的；主单收完钱就不能再改。 */
    @Test
    void anUnpaidMergedTableCanStillBeReassigned() throws Exception {
        String waiter = sales("fu", false);
        Side a = side(jia, 0, 10);
        Side b = side(yi, 0, 6);
        mergeBills(a.bill(), b.bill());
        calculate(a.bill());

        ok(reassign(b, waiter));
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L, waiter, 6_000L));
        ok(reassign(a, bing));
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(bing, 15_000L, waiter, 6_000L));

        settle(a.bill(), 160_000L);
        rejected(reassign(b, yi), 409, "BAR_BILL_ALREADY_SETTLED");
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(bing, 15_000L, waiter, 6_000L));
    }

    // ── 1170-R1 一次退品减几张账单，提成跟着走 ─────────────────────────────────────────

    /** BSM:1071「对应的销售提成按订单最终保留收入重新计算并冲回差额」：1000 元拆两张都付清，甲拿 150 元；退 800 元后按剩下的 200 元拿 30 元，驳回后回到 150 元。 */
    @Test
    void theCommissionFollowsAReturnSpreadOverTwoBills() throws Exception {
        Side side = side(jia, 0, 8, 2);
        String part = split(side.bill(), 50_000L);
        settle(side.bill(), 50_000L);
        settle(part, 50_000L);
        calculate(side.bill());
        calculate(part);
        assertThat(commissions()).as("前置").containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L));
        String request = voidLine(side.order(), side.bill(), 8);

        assertThat(commissions()).as("退掉 800 元").containsExactlyInAnyOrderEntriesOf(Map.of(jia, 3_000L));
        rejectVoid(request);
        assertThat(commissions()).as("驳回后").containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L));
    }

    /** 拆两张没付就退 800 元，子单再并回原单、付清 200 元，这时退品被驳回：补成一条 800 元的应收，提成按 1000 元拿。 */
    @Test
    void theReductionsOfBillsMergedLaterAreRestoredTogether() throws Exception {
        Side side = side(jia, 0, 8, 2);
        String part = split(side.bill(), 50_000L);
        String request = voidLine(side.order(), side.bill(), 8);
        mergeBills(side.bill(), part);
        settle(side.bill(), 20_000L);
        calculate(side.bill());
        rejectVoid(request);

        assertThat(payable(side.bill())).isEqualTo(100_000L);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM bar_bill_adjustments WHERE bill_id = ? AND adjustment_type = 'refund_reversal'",
                Long.class, side.bill())).as("补回").containsExactly(80_000L);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE merchant_id = ? AND direction = 'receivable' AND source_type = 'refund'",
                Long.class, bar)).as("应收").containsExactly(80_000L);
        assertThat(commissions()).containsExactlyInAnyOrderEntriesOf(Map.of(jia, 15_000L));
    }

    // ---------- 造数 ----------

    /** 直接到店、现场选定销售开的一桌（sales 为空即自来客），首单每个数字一行，单子已开账单。 */
    private record Side(String table, String session, String order, String bill) {
    }

    private Side side(String sales, long minCent, int... lines) throws Exception {
        return side(sales, minCent, items(lines));
    }

    private Side side(String sales, long minCent, List<Map<String, Object>> items) throws Exception {
        String table = table(minCent);
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key("open"), "bar_id", bar, "table_id", table, "guest_count", 2,
                "items", items));
        if (sales != null) {
            body.put("sales_staff_id", sales);
            body.put("customer_phone", "13600000000");
        }
        JsonNode opened = ok(send(clerk, "/api/v1/bar/table-sessions", body));
        String order = opened.path("first_order_id").asText();
        return new Side(table, opened.path("id").asText(), order, bill(order));
    }

    /** 甲桌 1000 打八折，和没打折的乙桌 600 合单，再把甲的 800 拆出去，两张都付清、算过提成；返回拆出去的那张。 */
    private String discountedTableSplitOff(Side a, Side b) throws Exception {
        ok(discount(manager(), a.bill(), 8000));
        mergeBills(a.bill(), b.bill());
        String part = split(a.bill(), 80_000L);
        settle(part, 80_000L);
        settle(a.bill(), 60_000L);
        calculate(part);
        calculate(a.bill());
        return part;
    }

    /** 甲的一桌：1000 元酒水，外加一件内部价 50 元的赠品。 */
    private Side tenBottlesAndAGift() throws Exception {
        String gift = "dep_gift_" + s;
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, internal_settlement_price_cent, created_at, updated_at)"
                + " VALUES (?, ?, ?, '赠饮', 'beverage', 8000, 'CNY', 'default', FALSE, 'active', 5000, now(), now())", gift, bar, bar);
        return side(jia, 0, List.of(Map.of("product_id", wine, "quantity", 10), Map.of("product_id", gift, "quantity", 1, "is_gift", true)));
    }

    private String sales(String tag, boolean salesPosition) {
        String id = "usr_dep_" + tag + "_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", id, id, project, bar);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',?,now(),now())",
                "pro_" + tag + "_" + s, project, bar, id, "销售员工" + s, company, salesPosition);
        return id;
    }

    private void rate(String role, int bps) {
        jdbc.update("UPDATE bar_commission_rate_configs SET status = 'inactive' WHERE merchant_id = ? AND role_type = ? AND status = 'active'", bar, role);
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,effective_from,status,is_draft)"
                + " VALUES(?,?,?,?,?,DATE '2020-01-01','active',false)", "dep_rate_" + s + "_" + seq.incrementAndGet(), project, bar, role, bps);
    }

    /** 该员工这笔提成随离职工资发过，人已离职。 */
    private void paidAndLeft(String user, long amountCent) {
        String statement = "sps_dep_" + s;
        String month = YearMonth.now(com.complex.platform.common.LocalZone.ID).toString();
        jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, total_cent, payer_company_id, project_id, merchant_id, statement_kind)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'termination')", statement, user, month, amountCent, company, project, bar);
        jdbc.update("INSERT INTO staff_payroll_statement_lines (id, statement_id, component_code, component_type, description, gross_cent, amount_cent,"
                + " source_type, source_id, calculation_snapshot) SELECT ?, ?, 'commission', 'commission', '已确认酒吧提成', ?, ?, 'bar_commission', id,"
                + " '{}'::jsonb FROM bar_commission_calculations WHERE sales_staff_id = ?", "spl_dep_" + s, statement, amountCent, amountCent, user);
        jdbc.update("INSERT INTO supervisor_review_decisions(review_id,policy_code,action_type,object_type,object_id,blocked,review_status,required_level,"
                + "evaluated_at,initiated_by) VALUES(?,'fixture','fixture','fixture',?,false,'approved',1,now(),?)", "dep_left_" + s, "dep_left_" + s, clerkId);
        jdbc.update("INSERT INTO staff_employment_status_revisions(review_id,profile_id,user_id,before_status,after_status,reason,initiated_by,"
                + "effective_at,applied_at) SELECT ?,id,user_id,'employed','departed','批准离职',?,now(),now() FROM staff_profiles WHERE user_id = ?",
                "dep_left_" + s, clerkId, user);
        jdbc.update("UPDATE staff_profiles SET employment_status = 'departed' WHERE user_id = ?", user);
    }

    // ---------- 动作 ----------

    private JsonNode calculate(String bill) throws Exception {
        return ok(send(clerk, "/api/v1/bar/bills/" + bill + "/commissions/calculate", Map.of("idempotency_key", key("commission"))));
    }

    private MockHttpServletResponse reassign(Side side, String sales) throws Exception {
        return send(clerk, "/api/v1/bar/table-sessions/" + side.session() + "/attribution-reassign",
                Map.of("idempotency_key", key("reassign"), "guest_source", "marketing", "sales_staff_id", sales));
    }

    // ---------- 取数 ----------

    /** 每个人现在还有效的提成合计。 */
    private Map<String, Long> commissions() {
        Map<String, Long> totals = new TreeMap<>();
        jdbc.query("SELECT c.sales_staff_id, sum(c.commission_amount_cent) AS amount FROM bar_commission_current c JOIN bar_bills b ON b.id = c.bill_id"
                + " WHERE b.bar_id = ? AND c.status = 'calculated' GROUP BY c.sales_staff_id",
                rs -> { totals.put(rs.getString("sales_staff_id"), rs.getLong("amount")); }, bar);
        return totals;
    }

    /** 按钱退的商品折回打折前是多少（原账单 → 分）。 */
    private Map<String, Long> refundedAtOriginalPrice() {
        Map<String, Long> goods = new TreeMap<>();
        jdbc.query("SELECT r.source_bill_id, COALESCE(r.goods_cent, r.amount_cent) AS goods FROM bar_payroll_refund_lines r JOIN bar_bills b"
                + " ON b.id = r.source_bill_id WHERE b.bar_id = ? AND r.component_type = 'goods'",
                rs -> { goods.put(rs.getString("source_bill_id"), rs.getLong("goods")); }, bar);
        return goods;
    }

    private int rows() {
        return jdbc.queryForObject("SELECT count(*) FROM bar_commission_calculations c JOIN bar_bills b ON b.id = c.bill_id WHERE b.bar_id = ?",
                Integer.class, bar);
    }

    private List<String> adjusted() {
        return jdbc.queryForList("SELECT c.sales_staff_id FROM bar_bill_commission_adjustments a JOIN bar_commission_calculations c ON c.id = a.commission_id"
                + " JOIN bar_bills b ON b.id = c.bill_id WHERE b.bar_id = ?", String.class, bar);
    }
}
