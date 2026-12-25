package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1122 条与第 1007 条（BSM:1070「部分退品仅退对应明细尚未退回的原实付，不把被退明细已分摊的优惠转给其他商品」「分次退款累计不超过原实付」，
 * BSM:1080 拆单合单）：打过折、用过券的账单，退品按折后退，拆单两边都带着自己那份折扣。包厢每瓶 100 元。
 */
class BarDiscountedReturnSplitProdHttpTests extends BarDepositProdHttpSupport {

    @Autowired private BarRevenueSourceService revenues;
    @Autowired private BarRepository repository;

    private RequestPostProcessor manager;

    @BeforeEach
    void storeManagerLogsIn() throws Exception {
        manager = manager();
        allowRefunds();
    }

    /** 1000 八折付清：退 200 的酒退 160、剩 640；再退完其余，总共正好退 800。 */
    @Test
    void aReturnPaysBackTheDiscountedPrice() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = eightyPercent(seat);
        settle(bill, 80_000L);
        voidLine(seat.order(), bill, 2);
        assertThat(refundDue()).isEqualTo(16_000L);
        assertThat(payable(bill)).isEqualTo(64_000L);

        voidLine(seat.order(), bill, 8);
        assertThat(refundDue()).as("合计").isEqualTo(80_000L);
        assertThat(payable(bill)).isZero();
    }

    /** 1000 用 100 的券付 900：退 500 的酒退 450。 */
    @Test
    void theCouponIsSharedByWhatIsReturned() throws Exception {
        Seat seat = seat(0, 5, 3, 2);
        String bill = bill(seat.order());
        ok(settleWith(bill, voucher(10_000L), 90_000L));
        voidLine(seat.order(), bill, 5);

        assertThat(refundDue()).isEqualTo(45_000L);
        assertThat(payable(bill)).isEqualTo(45_000L);
    }

    /** 低消 500、八折付 800 另加服务费 100，1000 的酒全退：退商品 400、服务费 50，台上照折前记留 500。 */
    @Test
    void whatStaysForTheMinimumSpendKeepsItsShareAndItsFee() throws Exception {
        chargeTenPercent();
        Seat seat = seat(50_000L, 10);
        String bill = eightyPercent(seat);
        settle(bill, 90_000L);
        voidLine(seat.order(), bill, 10);

        assertThat(refundDue()).isEqualTo(45_000L);
        assertThat(payable(bill)).isEqualTo(45_000L);
        assertThat(retained()).isEqualTo(Map.of(bill, 50_000L));
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM bar_payroll_bill_components WHERE source_bill_id = ? AND component_type = 'service_fee'",
                Long.class, bill)).as("留下的服务费").isEqualTo(5_000L);
    }

    /** 低消 500、1000 八折付 800，按钱退 800：和退酒一样退 400，台上按折前留 500；留下的不能再退。 */
    @Test
    void aRefundInMoneyKeepsTheMinimumSpendAtTheOriginalPrice() throws Exception {
        Seat seat = seat(50_000L, 10);
        String bill = eightyPercent(seat);
        settle(bill, 80_000L);
        refund(bill, Map.of(bill, 80_000L));

        assertThat(refundDue()).isEqualTo(40_000L);
        assertThat(payable(bill)).isEqualTo(40_000L);
        assertThat(retained()).isEqualTo(Map.of(bill, 50_000L));
        assertThat(BarMinSpend.consumedCent(repository, seat.session())).as("低消进度").isEqualTo(50_000L);
        rejected(requestRefund(bill, Map.of(bill, 1L)), 400, "BAR_PAYROLL_INVALID");
    }

    /** 同上分两次：先退 160（折前 200，低消还够）全退，再退剩下的 640 只退 240。 */
    @Test
    void refundsInMoneyAddUp() throws Exception {
        Seat seat = seat(50_000L, 10);
        String bill = eightyPercent(seat);
        settle(bill, 80_000L);
        refund(bill, Map.of(bill, 16_000L));
        assertThat(refundDue()).isEqualTo(16_000L);
        assertThat(BarMinSpend.consumedCent(repository, seat.session())).isEqualTo(80_000L);

        refund(bill, Map.of(bill, 64_000L));
        assertThat(refundDue()).as("合计").isEqualTo(40_000L);
        assertThat(retained()).isEqualTo(Map.of(bill, 50_000L));
    }

    /** 1000 八折付 800，按钱退过 160，再退 200 的酒还是退 160。 */
    @Test
    void aReturnAfterARefundInMoneyIsStillAtTheSameDiscount() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = eightyPercent(seat);
        settle(bill, 80_000L);
        refund(bill, Map.of(bill, 16_000L));
        voidLine(seat.order(), bill, 2);
        assertThat(refundDue()).isEqualTo(32_000L);
    }

    /** 低消 500，1000 八折付 800，退 700 的酒：退 400、折前留 200（实付 160）；没留下的 240 还能按钱退，多一分都不行。 */
    @Test
    void whatIsNotRetainedCanStillBeRefunded() throws Exception {
        Seat seat = seat(50_000L, 7, 3);
        String bill = eightyPercent(seat);
        settle(bill, 80_000L);
        voidLine(seat.order(), bill, 7);
        assertThat(refundDue()).isEqualTo(40_000L);
        assertThat(retained()).isEqualTo(Map.of(bill, 20_000L));

        rejected(requestRefund(bill, Map.of(bill, 24_001L)), 400, "BAR_PAYROLL_INVALID");
        assertThat(jdbc.update("UPDATE bar_table_sessions SET min_consumption_snapshot_cent = 0 WHERE id = ?", seat.session())).isEqualTo(1);
        refund(bill, Map.of(bill, 24_000L));
        assertThat(refundDue()).as("合计").isEqualTo(64_000L);
    }

    /** 八折付清退 200：这张订单都有账单在收，开不出第二张；提成按 640；驳回后应付、提成回到 800，客人补 160。 */
    @Test
    void aRejectedReturnRestoresTheDiscountedAmount() throws Exception {
        Seat seat = sold(8, 2);
        String bill = eightyPercent(seat);
        settle(bill, 80_000L);
        String request = voidLine(seat.order(), bill, 2);
        assertThat(bill(seat.order())).as("再点开单").isEqualTo(bill);
        assertThat(commissionBase(bill)).isEqualTo(64_000L);

        rejectVoid(request);
        assertThat(payable(bill)).isEqualTo(80_000L);
        assertThat(commissionBase(bill)).as("驳回后").isEqualTo(80_000L);
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM ar_ap_items WHERE merchant_id = ? AND direction = 'receivable' AND source_type = 'refund'",
                Long.class, bar)).as("客人补回").isEqualTo(16_000L);
        // 冲回的那份优惠也回到账单上：再退一次还是 160。
        voidLine(seat.order(), bill, 2);
        assertThat(payable(bill)).isEqualTo(64_000L);
    }

    /** 没付清就退：应付减 160，剩下的还是八折，再提交八折没有变化。 */
    @Test
    void anUnpaidReturnLeavesTheRestAtTheSameDiscount() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = eightyPercent(seat);
        voidLine(seat.order(), bill, 2);
        assertThat(payable(bill)).isEqualTo(64_000L);
        assertThat(refundDue()).isZero();
        rejected(discount(manager, bill, 8000), 400, "VALIDATION_FAILED");
        settle(bill, 64_000L);
    }

    /** 1000 八折拆出 400：两张都是 500 减 100 付 400；各自付清，提成基数、营业额合计还是 800。 */
    @Test
    void bothHalvesOfASplitKeepTheDiscount() throws Exception {
        String bill = eightyPercent(sold(10));
        String part = split(bill, 40_000L);
        assertThat(amounts(bill)).as("原单").isEqualTo(amounts(50_000L, 10_000L, 40_000L));
        assertThat(amounts(part)).as("新单").isEqualTo(amounts(50_000L, 10_000L, 40_000L));

        settle(bill, 40_000L);
        settle(part, 40_000L);
        assertThat(commissionBase(bill) + commissionBase(part)).as("提成基数").isEqualTo(80_000L);
        assertThat(revenues.completedCollections(bar, Instant.EPOCH, Instant.now().plusSeconds(60)))
                .extracting(BarRevenueSourceService.CollectionRevenue::goodsRevenueCent).containsExactlyInAnyOrderElementsOf(List.of(40_000L, 40_000L));
    }

    /** 八折退过 200（应付 640）再拆出 400：新单 500 减 100，原单应付 240。 */
    @Test
    void aSplitAfterAReturnUsesTheDiscountThatIsLeft() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = eightyPercent(seat);
        voidLine(seat.order(), bill, 2);
        String part = split(bill, 40_000L);

        assertThat(amounts(part)).isEqualTo(amounts(50_000L, 10_000L, 40_000L));
        assertThat(amounts(bill)).isEqualTo(amounts(50_000L, 10_000L, 24_000L));
    }

    private String eightyPercent(Seat seat) throws Exception {
        String bill = bill(seat.order());
        ok(discount(manager, bill, 8000));
        return bill;
    }
}
