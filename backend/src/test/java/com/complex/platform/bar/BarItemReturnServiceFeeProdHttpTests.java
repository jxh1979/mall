package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.complex.platform.bar.BarRevenueSourceService.CollectionRevenue;
import com.complex.platform.bar.BarRevenueSourceService.GoodsRefund;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.voucher.VoucherDefinitionRecord;
import com.complex.platform.voucher.VoucherInstanceRecord;
import com.complex.platform.voucher.VoucherRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1191、1192 条（BSM:1077「服务费按每笔账单打折、扣券之前的消费额的固定比例收取」；BSM:1071「一律按订单最终保留收入重新计算并冲回差额……所有冲回都生成一笔
 * 反向结算记录，不覆盖原归属、原计算与原结算记录」；BSM:1065「不退款——该笔金额留在本台位账上」）：退品按剩下的消费重算服务费，驳回时加回，提成、收入与月结跟着对。
 * 包厢，出厂 10%，每瓶 100 元；「1000＋100」即 1000 元酒水加 100 元服务费。
 */
class BarItemReturnServiceFeeProdHttpTests extends BarDepositProdHttpSupport {

    @Autowired private BarRevenueSourceService revenues;
    @Autowired private VoucherRepository vouchers;

    @BeforeEach
    void chargeAndRefund() {
        chargeTenPercent();
        allowRefunds();
    }

    // ── 1191-R1 退品带上服务费 ───────────────────────────────────────────────────────

    /** 1000＋100 付清退 200：退 220，服务费多一条 −20、原来那条不动；驳回补收 220、回到 1100，同一次驳回重发不多写。 */
    @Test
    void aPaidReturnRefundsItsServiceFeeAndRejectingCollectsItBack() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        String request = voidLine(seat.order(), bill, 2);

        assertThat(refundDue()).as("退款应付").isEqualTo(22_000L);
        assertThat(payable(bill)).isEqualTo(88_000L);
        assertThat(feeLines()).as("服务费分项").containsExactlyInAnyOrder(10_000L, -2_000L);

        RequestPostProcessor reviewer = web.staff("usr_dep_rev_" + s, "staff", project, bar, "bar.order_item.void_decide");
        Map<String, Object> decision = Map.of("idempotency_key", key("decide"), "decision", "rejected", "reason", "核对过现场");
        for (int round = 0; round < 2; round++) {
            ok(send(reviewer, "/api/v1/bar/order-item-voids/" + request + "/decision", decision));
            assertThat(clawedBack()).as("补收").isEqualTo(22_000L);
            assertThat(payable(bill)).as("驳回后").isEqualTo(110_000L);
            assertThat(feeLines()).as("驳回后的服务费分项").containsExactlyInAnyOrder(10_000L, -2_000L, 2_000L);
        }
    }

    /** 没付清时退 200：应付 1100 变 880，不退钱；驳回后回到 1100。 */
    @Test
    void anUnpaidReturnTakesTheServiceFeeOffTheBill() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        String request = voidLine(seat.order(), bill, 2);

        assertThat(payable(bill)).isEqualTo(88_000L);
        assertThat(refundDue()).isZero();
        assertThat(fees()).containsExactlyEntriesOf(Map.of(bill, 8_000L));
        rejectVoid(request);
        assertThat(payable(bill)).as("驳回后").isEqualTo(110_000L);
        assertThat(fees()).containsExactlyEntriesOf(Map.of(bill, 10_000L));
    }

    /** 先审后退：申请时应付和服务费都不动，审批人没有退款权限 403、一分没动，有权限的批准后才减。 */
    @Test
    void theReviewedReturnTakesTheServiceFeeOnlyWhenApproved() throws Exception {
        grant("evidence.attachment.create");
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        String request = ok(requestReviewedVoid(seat.order(), bill, 2)).path("id").asText();
        assertThat(payable(bill)).as("申请时").isEqualTo(110_000L);

        String reviewerId = "usr_dep_rev_" + s;
        RequestPostProcessor reviewer = web.staff(reviewerId, "staff", project, bar, "bar.order_item.void_decide");
        String path = "/api/v1/bar/order-item-voids/" + request + "/decision";
        rejected(send(reviewer, path, Map.of("idempotency_key", key("decide"), "decision", "approved", "reason", "核对过现场")), 403, "PERMISSION_DENIED");
        assertThat(payable(bill)).as("没有退款权限").isEqualTo(110_000L);
        assertThat(feeLines()).containsExactly(10_000L);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'bar.bill.refund')", "role_" + reviewerId);
        ok(send(reviewer, path, Map.of("idempotency_key", key("decide"), "decision", "approved", "reason", "核对过现场")));
        assertThat(payable(bill)).as("批准后").isEqualTo(88_000L);
        assertThat(refundDue()).isEqualTo(22_000L);
        assertThat(fees()).containsExactlyEntriesOf(Map.of(bill, 8_000L));
    }

    /** 1000＋100 拆出 500 都付清，退 800：服务费的 80 全从收着它的原单退，剩 200＋20。 */
    @Test
    void theServiceFeeComesOffTheBillThatCollectedIt() throws Exception {
        Seat seat = seat(0, 8, 2);
        String original = bill(seat.order());
        String part = split(original, 50_000L);
        settle(original, 60_000L);
        settle(part, 50_000L);
        voidLine(seat.order(), original, 8);

        assertThat(List.of(payable(original), payable(part))).containsExactly(2_000L, 20_000L);
        assertThat(refundDue()).isEqualTo(88_000L);
        assertThat(fees()).containsExactlyEntriesOf(Map.of(original, 2_000L));
    }

    /** 拆单把商品全拆走、原单只剩服务费：退掉子单上的 200，原单也减 20。 */
    @Test
    void theOriginalBillStillGivesTheFeeBackAfterAllGoodsWereSplitOff() throws Exception {
        Seat seat = seat(0, 8, 2);
        String original = bill(seat.order());
        String part = split(original, 100_000L);
        voidLine(seat.order(), part, 2);

        assertThat(List.of(payable(original), payable(part))).containsExactly(8_000L, 80_000L);
        assertThat(fees()).containsExactlyEntriesOf(Map.of(original, 8_000L));
    }

    /** 1000＋100 拆出的 500 作废了、没重开，退 200：商品先拿没人收的抵，原单只减 20 服务费；驳回加回。重开时按剩下的收，合计 800＋80。 */
    @Test
    void theFeeIsRecalculatedEvenWhenNoBillCollectsTheReturnedGoods() throws Exception {
        Seat seat = seat(0, 8, 2);
        String original = bill(seat.order());
        voidAndReverse(split(original, 50_000L));
        String request = voidLine(seat.order(), original, 2);

        assertThat(payable(original)).isEqualTo(58_000L);
        rejectVoid(request);
        assertThat(payable(original)).as("驳回后").isEqualTo(60_000L);
        voidLine(seat.order(), original, 2);
        bill(seat.order());
        assertThat(collected()).as("重开剩下的").isEqualTo(88_000L);
    }

    /** 最低消费 1000，先退 200、再退 100，都留在台上：服务费不退；再点 300 全拿留款抵，不再收服务费。 */
    @Test
    void theRetainedPartKeepsItsServiceFeeAndIsNotChargedAgain() throws Exception {
        Seat seat = seat(100_000L, 7, 2, 1);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        voidLine(seat.order(), bill, 2);
        voidLine(seat.order(), bill, 1);
        assertThat(refundDue()).isZero();
        assertThat(retained()).containsExactlyEntriesOf(Map.of(bill, 30_000L));
        assertThat(fees()).containsExactlyEntriesOf(Map.of(bill, 10_000L));

        assertThat(payable(bill(order(seat.table(), 3)))).as("再点 300 元").isZero();
        assertThat(fees()).as("抵用的不再收").containsExactlyEntriesOf(Map.of(bill, 10_000L));
    }

    /** 最低消费 1000，退 200 留在台上，再点 300：只收 100＋10。 */
    @Test
    void onlyThePartBeyondTheRetainedMoneyBearsAServiceFee() throws Exception {
        Seat seat = seat(100_000L, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        voidLine(seat.order(), bill, 2);
        String next = bill(order(seat.table(), 3));

        assertThat(payable(next)).isEqualTo(11_000L);
        assertThat(fees()).containsExactlyInAnyOrderEntriesOf(Map.of(bill, 10_000L, next, 1_000L));
    }

    /** 最低消费 900，退 200：留 100，退 100＋10；驳回后留的那 100 不再重复收服务费，只补 110。 */
    @Test
    void onlyTheRefundedPartReturnsItsServiceFee() throws Exception {
        Seat seat = seat(90_000L, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        String request = voidLine(seat.order(), bill, 2);

        assertThat(refundDue()).isEqualTo(11_000L);
        assertThat(retained()).containsExactlyEntriesOf(Map.of(bill, 10_000L));
        assertThat(fees()).containsExactlyEntriesOf(Map.of(bill, 9_000L));
        rejectVoid(request);
        assertThat(clawedBack()).as("驳回后").isEqualTo(11_000L);
        assertThat(payable(bill)).as("驳回后").isEqualTo(110_000L);
        assertThat(fees()).as("驳回后").containsExactlyEntriesOf(Map.of(bill, 10_000L));
    }

    /** 散台、没有服务来源记录的吧台直点单没收过服务费：照退商品，不报错。 */
    @Test
    void billsWithoutAServiceFeeRefundOnlyTheGoods() throws Exception {
        Seat seat = seat(0, 8, 2);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id = ?", seat.table());
        String loose = bill(seat.order());
        settle(loose, 100_000L);
        voidLine(seat.order(), loose, 2);
        assertThat(refundDue()).as("散台").isEqualTo(20_000L);

        String counter = table(0);
        jdbc.update("UPDATE bar_tables SET table_type = 'bar_counter' WHERE id = ?", counter);
        String order = order(counter, 3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_order_service_sources WHERE order_id = ?", Integer.class, order)).as("前置").isZero();
        String direct = bill(order);
        settle(direct, 30_000L);
        voidLine(order, direct, 3);
        assertThat(refundDue()).as("再加吧台单").isEqualTo(50_000L);
        assertThat(feeLines()).isEmpty();
    }

    /** 在包厢收过服务费、后来换到散台坐的，照收的时候那个比例退。 */
    @Test
    void aFeeChargedBeforeMovingToALooseTableIsStillRefunded() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id = ?", seat.table());
        voidLine(seat.order(), bill, 2);

        assertThat(refundDue()).isEqualTo(22_000L);
    }

    /** 退赠品不动钱；应付免到 0 以后再退，没有服务费可退，分项不变。 */
    @Test
    void aGiftOrAFullyWaivedBillKeepsItsServiceFeeLines() throws Exception {
        String gift = "dep_gift_" + s;
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, internal_settlement_price_cent, created_at, updated_at)"
                + " VALUES (?, ?, ?, '赠饮', 'beverage', 8000, 'CNY', 'default', FALSE, 'active', 5000, now(), now())", gift, bar, bar);
        String table = table(0);
        String order = ok(send(clerk, "/api/v1/bar/table-sessions", Map.of("idempotency_key", key("open"), "bar_id", bar, "table_id", table,
                "guest_count", 2, "items", List.of(Map.of("product_id", wine, "quantity", 8), Map.of("product_id", wine, "quantity", 2),
                        Map.of("product_id", gift, "quantity", 1, "is_gift", true))))).path("first_order_id").asText();
        String bill = bill(order);
        voidLine(order, bill, 1);
        assertThat(payable(bill)).as("退赠品").isEqualTo(110_000L);
        waive(bill, 110_000L);
        voidLine(order, bill, 2);

        assertThat(payable(bill)).isZero();
        assertThat(feeLines()).containsExactly(10_000L);
    }

    /** 券抵 50 元、付 1050，退 200：服务费按抵券前的消费算，退 220。 */
    @Test
    void theVoucherDoesNotChangeTheServiceFeeOfTheReturn() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        String key = key("settle");
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", key, "payment_id", key, "settlement_amount_cent", 105_000,
                "payment_channel", "cash", "voucher_instance_id", voucher(5_000L))));
        voidLine(seat.order(), bill, 2);

        assertThat(refundDue()).isEqualTo(22_000L);
        assertThat(payable(bill)).isEqualTo(83_000L);
    }

    /** 整单退掉：1100 全退，服务费分项合计 0。 */
    @Test
    void returningEverythingRefundsTheWholeServiceFee() throws Exception {
        Seat seat = seat(0, 10);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        voidLine(seat.order(), bill, 10);

        assertThat(refundDue()).isEqualTo(110_000L);
        assertThat(payable(bill)).isZero();
        assertThat(fees()).containsExactlyEntriesOf(Map.of(bill, 0L));
    }

    /** 1000＋100 付清后账单上先退 200＋20：再把 800 的酒退光，80 服务费也退光；另一桌只再退 300，退 330、剩 500＋50。 */
    @Test
    void aReturnAfterABillRefundLeavesOnlyTheFeeOfWhatIsKept() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        refundWithFee(bill, 20_000L, 2_000L);
        assertThat(payable(bill)).as("前置").isEqualTo(88_000L);
        voidLine(seat.order(), bill, 8);
        assertThat(payable(bill)).as("退光").isZero();
        assertThat(refundDue()).as("退款应付：账单上 220＋退品 880").isEqualTo(110_000L);

        Seat other = seat(0, 7, 3);
        String part = bill(other.order());
        settle(part, 110_000L);
        refundWithFee(part, 20_000L, 2_000L);
        voidLine(other.order(), part, 3);
        assertThat(payable(part)).as("剩一半").isEqualTo(55_000L);
        assertThat(refundDue()).as("再加 220＋330").isEqualTo(165_000L);
    }

    /** 数据库：小费不能记负数，服务费不能记 0，只有服务费能记负数。 */
    @Test
    void onlyTheServiceFeeMayBeRecordedAsNegative() throws Exception {
        String bill = bill(seat(0, 10).order());
        String line = "UPDATE bar_payroll_bill_components SET component_type = ?, amount_cent = ? WHERE source_bill_id = ?";
        assertThatThrownBy(() -> jdbc.update(line, "tip", -1, bill)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(line, "service_fee", 0, bill)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update(line, "service_fee", -1, bill)).isEqualTo(1);
    }

    // ── 1191-R2 酒吧收入与提成只按商品算 ─────────────────────────────────────────────

    /** 1000＋100 付清退 200、款已退出：收的还是商品 1000、服务费 100，退的商品是 200；驳回并补回来后退款合计 0。 */
    @Test
    void revenueStillCountsGoodsAndServiceFeeApart() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        String request = voidLine(seat.order(), bill, 2);
        pay("payable");
        assertThat(collections()).extracting(CollectionRevenue::goodsRevenueCent, CollectionRevenue::serviceFeeCent)
                .containsExactly(tuple(100_000L, 10_000L));
        assertThat(goodsRefunds()).containsExactly(20_000L);

        rejectVoid(request);
        pay("receivable");
        assertThat(collections()).as("驳回后").extracting(CollectionRevenue::goodsRevenueCent, CollectionRevenue::serviceFeeCent)
                .containsExactly(tuple(100_000L, 10_000L));
        assertThat(goodsRefunds()).as("驳回后").containsExactlyInAnyOrder(20_000L, -20_000L);
    }

    /** 退完 200 再作废账单：留存的 220 里商品 200、服务费 20，和退掉的商品相抵为 0。 */
    @Test
    void aBillVoidedAfterAReturnLeavesNoRevenue() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        voidLine(seat.order(), bill, 2);
        pay("payable");
        voidAndReverse(bill);

        assertThat(collections()).extracting(CollectionRevenue::goodsRevenueCent, CollectionRevenue::serviceFeeCent)
                .containsExactly(tuple(20_000L, 2_000L));
        assertThat(goodsRefunds()).containsExactly(20_000L);
    }

    /** 提成基数：付清后退 200 从 1000 变 800，不是 780；驳回后回到 1000。 */
    @Test
    void theCommissionBaseLosesOnlyTheGoods() throws Exception {
        Seat seat = sold(8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        assertThat(commissionBase(bill)).as("前置").isEqualTo(100_000L);
        String request = voidLine(seat.order(), bill, 2);

        assertThat(commissionBase(bill)).isEqualTo(80_000L);
        rejectVoid(request);
        assertThat(commissionBase(bill)).as("驳回后").isEqualTo(100_000L);
    }

    /** 同上，没付清时退的：付清后基数 800，驳回后 1000。 */
    @Test
    void theCommissionBaseOfAnUnpaidReturnLosesOnlyTheGoods() throws Exception {
        Seat seat = sold(8, 2);
        String bill = bill(seat.order());
        String request = voidLine(seat.order(), bill, 2);
        settle(bill, 88_000L);

        assertThat(commissionBase(bill)).isEqualTo(80_000L);
        rejectVoid(request);
        assertThat(commissionBase(bill)).as("驳回后").isEqualTo(100_000L);
    }

    // ── 1191-R3 月结按剩下的发 ───────────────────────────────────────────────────────

    /** 付清后退 200、款还没退出去：月结发 80；驳回后再办一次补到 100。 */
    @Test
    void theMonthPaysTheServiceFeeThatIsLeft() throws Exception {
        shareAll();
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        String request = voidLine(seat.order(), bill, 2);
        ok(close(seat.session()));

        assertThat(paidOut()).as("退品后").containsExactlyEntriesOf(Map.of(bill, 8_000L));
        rejectVoid(request);
        assertThat(paidOut()).as("驳回后").containsExactlyEntriesOf(Map.of(bill, 10_000L));
        assertThat(allocated()).containsExactlyInAnyOrder(8_000L, 2_000L);
    }

    /** 先月结发了 100，再退 200：再办一次多一条 −20，合计 80。 */
    @Test
    void aReturnAfterTheMonthTakesTheDifferenceBack() throws Exception {
        shareAll();
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 110_000L);
        ok(close(seat.session()));
        assertThat(paidOut()).as("前置").containsExactlyEntriesOf(Map.of(bill, 10_000L));
        voidLine(seat.order(), bill, 2);

        assertThat(paidOut()).containsExactlyEntriesOf(Map.of(bill, 8_000L));
        assertThat(allocated()).containsExactlyInAnyOrder(10_000L, -2_000L);
    }

    /** 甲桌 1000、乙桌 600 合着付清，退乙桌 200：退 220，只减乙桌名下的服务费，月结甲桌照发。 */
    @Test
    void aReturnOfOneMergedTableOnlyTouchesItsOwnServiceFee() throws Exception {
        shareAll();
        Seat a = seat(0, 10);
        Seat b = seat(0, 4, 2);
        String primary = bill(a.order());
        String own = bill(b.order());
        mergeBills(primary, own);
        settle(primary, 176_000L);
        voidLine(b.order(), primary, 2);
        ok(close(a.session()));
        ok(close(b.session()));

        assertThat(refundDue()).isEqualTo(22_000L);
        assertThat(paidOut()).containsExactlyInAnyOrderEntriesOf(Map.of(primary, 10_000L, own, 4_000L));
    }

    // ── 1192-R1 开单前撤、付清后驳回的补收 ───────────────────────────────────────────

    /** 先撤 100，按 900＋90 付清，驳回：一笔补收 110，应付 1100，月结发 100；收入侧商品 900、追回商品 100。同一次驳回重发不多写。 */
    @Test
    void theItemRestoredAfterPayingIsCollectedWithItsServiceFee() throws Exception {
        shareAll();
        Seat seat = seat(0, 9, 1);
        String request = voidLine(seat.order(), null, 1);
        String bill = bill(seat.order());
        settle(bill, 99_000L);
        RequestPostProcessor reviewer = web.staff("usr_dep_rev_" + s, "staff", project, bar, "bar.order_item.void_decide");
        Map<String, Object> decision = Map.of("idempotency_key", key("decide"), "decision", "rejected", "reason", "核对过现场");
        for (int round = 0; round < 2; round++) {
            ok(send(reviewer, "/api/v1/bar/order-item-voids/" + request + "/decision", decision));
        }

        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE merchant_id = ? AND direction = 'receivable' AND source_type = 'refund'",
                Long.class, bar)).as("补收应收").containsExactly(11_000L);
        assertThat(payable(bill)).isEqualTo(110_000L);
        assertThat(feeLines()).containsExactlyInAnyOrder(9_000L, 1_000L);
        ok(close(seat.session()));
        assertThat(paidOut()).as("月结").containsExactlyEntriesOf(Map.of(bill, 10_000L));
        pay("receivable");
        assertThat(collections()).extracting(CollectionRevenue::goodsRevenueCent, CollectionRevenue::serviceFeeCent)
                .containsExactly(tuple(90_000L, 9_000L));
        assertThat(goodsRefunds()).containsExactly(-10_000L);
    }

    /** 撤 200 时一张单收 500、另 500 没人收，之后重开又付清，再驳回：原单加回它减掉的 20，重开那张只补 200 商品，服务费不重复补。 */
    @Test
    void aFeeAlreadyRestoredOnAnotherBillIsNotCollectedTwice() throws Exception {
        Seat seat = seat(0, 8, 2);
        String original = bill(seat.order());
        voidAndReverse(split(original, 50_000L));
        String request = voidLine(seat.order(), original, 2);
        String again = bill(seat.order());
        settle(original, 58_000L);
        settle(again, 30_000L);
        rejectVoid(request);

        assertThat(List.of(payable(original), payable(again))).containsExactly(60_000L, 50_000L);
        assertThat(clawedBack()).isEqualTo(22_000L);
        assertThat(fees()).containsExactlyEntriesOf(Map.of(original, 10_000L));
    }

    /** 同样情形还没付清：应付回到 1100，不重复补。 */
    @Test
    void theItemRestoredBeforePayingIsChargedOnce() throws Exception {
        Seat seat = seat(0, 9, 1);
        String request = voidLine(seat.order(), null, 1);
        String bill = bill(seat.order());
        rejectVoid(request);

        assertThat(payable(bill)).isEqualTo(110_000L);
        assertThat(fees()).containsExactlyEntriesOf(Map.of(bill, 10_000L));
    }

    /** 散台：付清后驳回只补商品的 100。 */
    @Test
    void aLooseTableOnlyPaysTheGoodsBack() throws Exception {
        Seat seat = seat(0, 9, 1);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id = ?", seat.table());
        String request = voidLine(seat.order(), null, 1);
        String bill = bill(seat.order());
        settle(bill, 90_000L);
        rejectVoid(request);

        assertThat(clawedBack()).isEqualTo(10_000L);
        assertThat(feeLines()).isEmpty();
    }

    // ---------- 造数 ----------

    /** 由一名销售现场带来的一桌客人，提成 15%。 */
    private Seat sold(int... bottles) throws Exception {
        grant("bar.table_commission.calculate");
        String sales = "usr_dep_sales_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", sales, sales, project, bar);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',true,now(),now())",
                "pro_sales_" + s, project, bar, sales, "销售员工" + s, company);
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,effective_from,status,is_draft)"
                + " VALUES(?,?,?,'sales',1500,DATE '2020-01-01','active',false)", "dep_rate_" + s, project, bar);
        String table = table(0);
        JsonNode opened = ok(send(clerk, "/api/v1/bar/table-sessions", Map.of("idempotency_key", key("open"), "bar_id", bar, "table_id", table,
                "guest_count", 2, "items", items(bottles), "sales_staff_id", sales, "customer_phone", "13600000000")));
        return new Seat(table, null, opened.path("id").asText(), opened.path("first_order_id").asText());
    }

    /** 服务费全部分给当班的这名店员，不扣留。 */
    private void shareAll() throws Exception {
        jdbc.update("INSERT INTO bar_payroll_rules(id,rule_kind,project_id,merchant_id,effective_from,version,rule_json,reason,status,platform_company_id,created_by)"
                + " VALUES(?,'allocation',?,?,'2020-01-01','V0.01',?::jsonb,'当班的都分','approved',?,'usr_dep')", "bpr_share_" + s, project, bar,
                json.writeValueAsString(new BarPayrollRequests.RuleValues(null, null, null, 0, 0, 5_000,
                        List.of(new BarPayrollRequests.Participant(clerkId, 1, "actual_shift_fraction", company)))), company);
        onDuty();
    }

    /** 本酒吧发的一张满减券。 */
    private String voucher(long faceCent) {
        Instant now = Instant.now();
        vouchers.insertDefinition(new VoucherDefinitionRecord("vdef_dep_" + s, "满减券" + s, "merchant_discount", "in_store_staff", "none", bar,
                faceCent, null, null, null, null, 30, null, "active", true, now, now));
        vouchers.insertInstance(new VoucherInstanceRecord("vi_dep_" + s, "vdef_dep_" + s, "cus_dep_" + s, "VCDEP" + s, "marketing_grant", "vgrant_dep_" + s,
                "issued", now, now.plusSeconds(86_400L), null, null, null, false, now, now));
        return "vi_dep_" + s;
    }

    // ---------- 动作 ----------

    /** 先审后退：酒已送到、整瓶没开，带现场照片和视频报退 bottles 瓶那一行。 */
    private MockHttpServletResponse requestReviewedVoid(String order, String bill, int bottles) throws Exception {
        String item = jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND quantity = ?", String.class, order, bottles);
        jdbc.update("UPDATE bar_order_items SET delivery_status = 'delivered', delivered_at = now() WHERE id = ?", item);
        return resent("/api/v1/bar/orders/" + order + "/void-item", "bar.order_item_void", Map.of("idempotency_key", key("void"),
                "order_item_id", item, "reason", "整瓶没开，客人不要了", "reason_code", "customer_change", "return_to_stock", false, "bill_id", bill,
                "evidence_attachment_ids", List.of(upload("现场照片.jpg", "image/jpeg"), upload("现场视频.mp4", "video/mp4"))));
    }

    /** 收银在账单上退款，商品和服务费分开填。 */
    private void refundWithFee(String bill, long goodsCent, long feeCent) throws Exception {
        reviewed("/api/v1/bar/bills/" + bill + "/adjustments", "bar.bill_waiver", Map.of("idempotency_key", key("refund"),
                "adjustment_type", "refund", "amount_cent", goodsCent + feeCent, "reason", "客人退款", "evidence_attachment_ids", List.of("att_" + s),
                "refund_lines", List.of(Map.of("source_bill_id", bill, "component_type", "goods", "amount_cent", goodsCent),
                        Map.of("source_bill_id", bill, "component_type", "service_fee", "amount_cent", feeCent))));
    }

    /** 财务把退给客人的应付（payable）或客人补回来的应收（receivable）全部办完。 */
    private void pay(String direction) throws Exception {
        for (Map<String, Object> item : jdbc.queryForList("SELECT id, amount_cent FROM ar_ap_items WHERE merchant_id = ? AND direction = ?"
                + " AND source_type = 'refund'", bar, direction)) {
            String id = (String) item.get("id");
            PaymentConfirmationFixture.approvedArAp(jdbc, id);
            Map<String, Object> body = new LinkedHashMap<>(item);
            body.remove("id");
            body.put("idempotency_key", key("payout"));
            body.put("operator_note", "原路退回");
            body.put("evidence_attachment_ids", List.of());
            body.put("payment_method", "aggregate_pay");
            body.put("payment_time", Instant.now().toString());
            body.put("bank_flow_ref", key("flow"));
            ok(send(clerk, "/api/v1/finance/ar-ap-items/" + id + "/payments", body));
        }
    }

    // ---------- 取数 ----------

    /** 每张原账单名下的服务费合计。 */
    private Map<String, Long> fees() {
        Map<String, Long> fees = new TreeMap<>();
        jdbc.query("SELECT source_bill_id, sum(amount_cent) AS amount FROM bar_payroll_bill_components WHERE merchant_id = ? AND component_type = 'service_fee'"
                + " GROUP BY source_bill_id", rs -> { fees.put(rs.getString("source_bill_id"), rs.getLong("amount")); }, bar);
        return fees;
    }

    private List<Long> feeLines() {
        return jdbc.queryForList("SELECT amount_cent FROM bar_payroll_bill_components WHERE merchant_id = ? AND component_type = 'service_fee'", Long.class, bar);
    }

    /** 退品被驳回后要客人补回来的应收合计。 */
    private long clawedBack() {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM ar_ap_items WHERE merchant_id = ? AND direction = 'receivable'"
                + " AND source_type = 'refund'", Long.class, bar);
    }

    private List<CollectionRevenue> collections() {
        return revenues.completedCollections(bar, Instant.EPOCH, Instant.now().plusSeconds(60));
    }

    private List<Long> goodsRefunds() {
        return revenues.completedGoodsRefunds(bar, Instant.EPOCH, Instant.now().plusSeconds(60)).stream().map(GoodsRefund::amountCent).toList();
    }

    private long commissionBase(String bill) throws Exception {
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/commissions/calculate", Map.of("idempotency_key", key("commission"))));
        return jdbc.queryForObject("SELECT commission_base_cent FROM bar_commission_current WHERE bill_id = ?", Long.class, bill);
    }

    /** 办一次月结：都没有待处理来源，返回每张原账单应发的服务费。 */
    private Map<String, Long> paidOut() throws Exception {
        Map<String, Long> paid = new TreeMap<>();
        for (JsonNode run : monthlyServicePay()) {
            assertThat(run.path("unresolved_sources")).as(run.toString()).isEmpty();
            String bill = jdbc.queryForObject("SELECT source_snapshot->>'source_bill_id' FROM bar_payroll_runs WHERE id = ?", String.class, run.path("id").asText());
            paid.put(bill, run.path("payable_service_fee_cent").asLong());
        }
        return paid;
    }

    /** 月结记给店员的每一笔。 */
    private List<Long> allocated() {
        return jdbc.queryForList("SELECT amount_cent FROM bar_payroll_allocations WHERE merchant_id = ?", Long.class, bar);
    }
}
