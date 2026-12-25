package com.complex.platform.bar;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.PaymentConfirmationFixture;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 EI 段第 741 条（BSM:1062「达标时，各笔定金分别原路退回」；操作员 2026-12-22 规矩：定金等付清了再退；没开账单的关不了台；转坏账的定金先冻结）：
 * 定金要在台组达到最低消费、全部应付款付清、且没有转坏账的账单时才挂原路退款；关台只没收没达低消的（含空台）；已凭订台开台的不能再取消。
 */
class BarDepositRefundAfterSettledProdHttpTests extends BarDepositProdHttpSupport {

    /** 741-R1①②③：首单达标但没付款不退；付一部分不退；付清最后一笔当场挂出一笔原路退款，收款对象与渠道不变。 */
    @Test
    void depositIsRefundedOnlyOnceTheBillIsFullyPaid() throws Exception {
        Seat seat = seat(MIN, 7);
        assertThat(refundPayables(seat.reservation())).as("首单达标、还没付款").isZero();
        depositStillPaid(seat.reservation());

        String bill = bill(seat.order());
        settle(bill, 30_000L);
        assertThat(refundPayables(seat.reservation())).as("只付了一部分").isZero();

        settle(bill, 40_000L);
        assertThat(refundPayables(seat.reservation())).as("付清").isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT direction, counterparty_id, amount_cent, merchant_id, status FROM ar_ap_items"
                + " WHERE source_type = 'bar_deposit_refund' AND source_id = ?", seat.reservation()))
                .containsEntry("direction", "payable").containsEntry("counterparty_id", seat.reservation())
                .containsEntry("amount_cent", DEPOSIT).containsEntry("merchant_id", bar);
        assertThat(deposit(seat.reservation())).containsEntry("deposit_status", "paid").containsEntry("deposit_channel", "wechat");
    }

    /** 741-R1⑥⑧：退款挂出后再点单、再付清，仍只有这一笔；这笔退款实付后定金才记「达标已原路退回」。 */
    @Test
    void laterPaymentsKeepTheSingleRefundAndThePayoutMarksItRefunded() throws Exception {
        Seat seat = seat(MIN, 7);
        settle(bill(seat.order()), 70_000L);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);

        settle(bill(order(seat.table(), 1)), 10_000L);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        assertThat(audits("bar.reservation_deposit_refunded_on_threshold", seat.reservation())).isEqualTo(1);

        String payable = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'bar_deposit_refund' AND source_id = ?",
                String.class, seat.reservation());
        PaymentConfirmationFixture.approvedArAp(jdbc, payable);
        Map<String, Object> payment = new LinkedHashMap<>();
        payment.put("idempotency_key", key("payout"));
        payment.put("operator_note", "原路退回定金");
        payment.put("evidence_attachment_ids", List.of());
        payment.put("amount_cent", DEPOSIT);
        payment.put("payment_method", "aggregate_pay");
        payment.put("payment_time", Instant.now().toString());
        payment.put("bank_flow_ref", key("flow"));
        ok(send(clerk, "/api/v1/finance/ar-ap-items/" + payable + "/payments", payment));
        assertThat(deposit(seat.reservation())).containsEntry("deposit_status", "settled")
                .containsEntry("deposit_settlement", "refunded_on_threshold");
    }

    /** 741-R1、第 641 条：现金定金付清才待退，收银台退一次即记已退；之后关台不再退、不没收。 */
    @Test
    void aCashDepositIsRefundedOnceAtTheCounterAfterTheBillIsPaid() throws Exception {
        Seat seat = seat(MIN, 7);
        paidInCash(seat.reservation());
        settle(bill(seat.order()), 70_000L);
        refundAtTheCounter(seat.reservation());
        ok(close(seat.session()));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        assertThat(audits("bar.reservation_deposit_forfeited", seat.reservation())).isZero();
        assertThat(deposit(seat.reservation())).containsEntry("deposit_status", "settled")
                .containsEntry("deposit_settlement", "refunded_on_threshold");
    }

    /** 741-R1、第 925 条：账单作废后重开的，付清重开的那张才退，还没重开时同台另一单付清也不退；开单前撤的一条被驳回后补进账单，付清补回后的全额才退。 */
    @Test
    void aReissuedBillAndARestoredItemMustBePaidBeforeTheRefund() throws Exception {
        RequestPostProcessor supervisor = web.staff("usr_dep_sup_" + s, "staff", project, bar,
                "bar.bill.adjust", "bar.bill.anomaly.resolve", "bar.order_item.void_decide");
        Seat seat = seat(MIN, 7);
        voidBill(supervisor, bill(seat.order()));
        assertThat(refundPayables(seat.reservation())).as("作废、还没重开").isZero();
        settle(bill(order(seat.table(), 1)), 10_000L);
        assertThat(refundPayables(seat.reservation())).as("作废的还没重开，另一单先付清").isZero();
        String again = bill(seat.order());
        settle(again, 30_000L);
        assertThat(refundPayables(seat.reservation())).as("重开的只付了一部分").isZero();
        settle(again, 40_000L);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);

        Seat restored = seat(MIN, 7);
        String extra = order(restored.table(), 1);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("void"));
        body.put("order_item_id", jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ?", String.class, restored.order()));
        body.put("reason", "客人说没点");
        body.put("return_to_stock", false);
        body.put("evidence_attachment_ids", List.of());
        String voidId = reviewed("/api/v1/bar/orders/" + restored.order() + "/void-item", "bar.order_item_void", body).path("id").asText();
        ok(send(supervisor, "/api/v1/bar/order-item-voids/" + voidId + "/decision",
                Map.of("idempotency_key", key("reject"), "decision", "rejected", "reason", "核实客人点过")));
        settle(bill(extra), 10_000L);
        assertThat(refundPayables(restored.reservation())).as("驳回恢复的一单还没开账单").isZero();
        settle(bill(restored.order()), 70_000L);
        assertThat(refundPayables(restored.reservation())).isEqualTo(1);
    }

    /** 741-R3：账单作废后没再重开就关台的，关台时按作废算清，定金照旧退回、不没收。 */
    @Test
    void closingWithAVoidedBillRefundsTheDeposit() throws Exception {
        RequestPostProcessor supervisor = web.staff("usr_dep_sup_" + s, "staff", project, bar, "bar.bill.adjust", "bar.bill.anomaly.resolve");
        Seat seat = seat(MIN, 7);
        voidBill(supervisor, bill(seat.order()));
        ok(close(seat.session()));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        assertThat(audits("bar.reservation_deposit_forfeited", seat.reservation())).isZero();
    }

    /** 741-R1③：挂单没付清不退，付清后退。 */
    @Test
    void aSuspendedOrderHoldsTheDepositUntilItIsPaid() throws Exception {
        Seat seat = seat(MIN, 7);
        String bill = bill(seat.order());
        suspend(seat.order());
        assertThat(refundPayables(seat.reservation())).as("挂单未付").isZero();
        settle(bill, 70_000L);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
    }

    /** 741-R1④：一张单拆成两张账单，只付一张不退，两张都付清才退。 */
    @Test
    void everySplitBillMustBePaid() throws Exception {
        Seat seat = seat(MIN, 7);
        String bill = bill(seat.order());
        String half = ok(send(clerk, "/api/v1/bar/bills/" + bill + "/split",
                Map.of("idempotency_key", key("split"), "split_amount_cent", 30_000L, "reason", "两位客人各付各的"))).path("generated_bill_id").asText();
        settle(bill, 40_000L);
        assertThat(refundPayables(seat.reservation())).as("还有一张没付").isZero();
        settle(half, 30_000L);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
    }

    /** 741-R1⑤：两台并台、账单合成一张，主单付清后两笔定金各退一笔。 */
    @Test
    void payingTheMergedBillRefundsBothDeposits() throws Exception {
        Seat a = seat(MIN, 7);
        Seat b = seat(MIN, 7);
        mergeTables(a, b);
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        assertThat(refundPayables(a.reservation()) + refundPayables(b.reservation())).as("合并后的账单没付").isZero();
        settle(primary, 140_000L);
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        assertThat(refundPayables(b.reservation())).isEqualTo(1);
        assertThat(deposit(b.reservation())).containsEntry("deposit_channel", "wechat");
    }

    /** 741-R1⑦：账单转坏账后定金冻结，不自动退；之后客人把钱付清了也不自动退，等财务决定。 */
    @Test
    void badDebtFreezesTheDepositEvenWhenPaidLater() throws Exception {
        Seat seat = seat(MIN, 7);
        String bill = bill(seat.order());
        suspend(seat.order());
        badDebt(clerk, seat.order());
        assertThat(refundPayables(seat.reservation())).isZero();
        settle(bill, 70_000L);
        assertThat(refundPayables(seat.reservation())).as("转坏账后付清").isZero();
        depositStillPaid(seat.reservation());
    }

    /** 741-R2①：事故免单后应付为 0，结账就是关单，也算付清。 */
    @Test
    void aBillWaivedToZeroCountsAsPaidWhenClosed() throws Exception {
        Seat seat = seat(MIN, 7);
        String bill = bill(seat.order());
        waive(bill);
        assertThat(refundPayables(seat.reservation())).as("免单还没关单").isZero();
        settle(bill, 0L);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
    }

    /** 741-R2③：付清已挂退款后换到低消更高的台，这笔退款保留、不追回也不没收。 */
    @Test
    void movingToADearerTableKeepsTheRefund() throws Exception {
        Seat seat = seat(MIN, 7);
        settle(bill(seat.order()), 70_000L);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        transfer(seat.session(), table(200_000L));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        depositStillPaid(seat.reservation());
    }

    /** 741-R2④：两台并台，一边付清、另一边没付都不退；全付清后各退一笔。 */
    @Test
    void mergedTablesRefundOnlyAfterBothSidesArePaid() throws Exception {
        Seat a = seat(MIN, 7);
        Seat b = seat(MIN, 7);
        mergeTables(a, b);
        settle(bill(a.order()), 70_000L);
        assertThat(refundPayables(a.reservation()) + refundPayables(b.reservation())).as("另一边没付").isZero();
        settle(bill(b.order()), 70_000L);
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        assertThat(refundPayables(b.reservation())).isEqualTo(1);
    }

    /** 741-R2⑤：拆台后各看各的台，付清的退，没付的不退。 */
    @Test
    void splitTablesAreJudgedSeparately() throws Exception {
        Seat a = seat(MIN, 7);
        Seat b = seat(MIN, 7);
        mergeTables(a, b);
        settle(bill(a.order()), 70_000L);
        assertThat(refundPayables(a.reservation())).as("并着台，另一边没付").isZero();
        ok(send(clerk, "/api/v1/bar/table-sessions/" + a.session() + "/split", Map.of("idempotency_key", key("table-split"),
                "mode", "all", "reason", "两桌分开坐", "primary_session_version", version(a.session()))));
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        assertThat(refundPayables(b.reservation())).isZero();
        depositStillPaid(b.reservation());
    }

    /** 741-R2⑥、R3⑥：两台没有并台、只把乙台账单并进甲台主单；乙台先关不没收，甲台主单付清后乙台的定金也退。 */
    @Test
    void aTableWhoseBillWasMergedElsewhereWaitsForThatBill() throws Exception {
        Seat a = seat(MIN, 7);
        Seat b = seat(MIN, 7);
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        ok(close(b.session()));
        assertThat(refundPayables(b.reservation())).as("主单没付").isZero();
        depositStillPaid(b.reservation());
        settle(primary, 140_000L);
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        assertThat(refundPayables(b.reservation())).isEqualTo(1);
    }

    /** 741-R3①：首单达标但没开账单就关台 → 409，定金不没收；开账单付清后可关，定金已退不没收。 */
    @Test
    void closingATableWithAnUnbilledOrderIsRejected() throws Exception {
        Seat seat = seat(MIN, 7);
        rejected(close(seat.session()), 409, "BAR_TABLE_SESSION_BILL_UNSETTLED");
        depositStillPaid(seat.reservation());
        assertThat(jdbc.queryForObject("SELECT status FROM bar_table_sessions WHERE id = ?", String.class, seat.session())).isEqualTo("open");

        settle(bill(seat.order()), 70_000L);
        ok(close(seat.session()));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        assertThat(audits("bar.reservation_deposit_forfeited", seat.reservation())).isZero();
        assertThat(audits("bar.reservation_deposit_refunded_on_threshold", seat.reservation())).as("关台不重复处置").isEqualTo(1);
    }

    /** 741-R3②：挂单转坏账后关台，定金冻结（仍是已支付），不没收，欠款不变。 */
    @Test
    void closingAfterBadDebtNeitherForfeitsNorRefunds() throws Exception {
        Seat seat = seat(MIN, 7);
        String bill = bill(seat.order());
        settle(bill, 10_000L);
        suspend(seat.order());
        badDebt(clerk, seat.order());
        ok(close(seat.session()));
        depositStillPaid(seat.reservation());
        assertThat(refundPayables(seat.reservation())).isZero();
        assertThat(audits("bar.reservation_deposit_forfeited", seat.reservation())).isZero();
        assertThat(jdbc.queryForMap("SELECT payable_amount_cent, paid_amount_cent, settlement_status FROM bar_bills WHERE id = ?", bill))
                .containsEntry("payable_amount_cent", 70_000L).containsEntry("paid_amount_cent", 10_000L)
                .containsEntry("settlement_status", "partial_settled");
    }

    /** 741-R3③：首单没付款就全撤掉的，与换到有低消的台后什么都没点的，关台都没收。 */
    @Test
    void anEmptyTableBelowTheMinimumForfeitsAtClose() throws Exception {
        Seat voided = seat(MIN, 7);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("void"));
        body.put("order_item_id", jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ?", String.class, voided.order()));
        body.put("reason", "客人退掉未上的酒");
        body.put("return_to_stock", false);
        body.put("evidence_attachment_ids", List.of());
        reviewed("/api/v1/bar/orders/" + voided.order() + "/void-item", "bar.order_item_void", body);
        ok(close(voided.session()));
        assertThat(deposit(voided.reservation())).containsEntry("deposit_status", "settled").containsEntry("deposit_settlement", "forfeited");
        assertThat(refundPayables(voided.reservation())).isZero();

        Seat empty = seat(0L, 0);
        transfer(empty.session(), table(MIN));
        ok(close(empty.session()));
        assertThat(deposit(empty.reservation())).containsEntry("deposit_status", "settled").containsEntry("deposit_settlement", "forfeited");
        assertThat(refundPayables(empty.reservation())).isZero();
    }

    /** 741-R3④：低消 0 却付过固定定金的台，没点东西就关台 → 没有未达标，也没有欠款，原路退回。 */
    @Test
    void anUnusedTableWithoutMinimumRefundsAtClose() throws Exception {
        Seat seat = seat(0L, 0);
        ok(close(seat.session()));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        assertThat(audits("bar.reservation_deposit_forfeited", seat.reservation())).isZero();
    }

    /** 741-R6①②③：已凭订台开台的，未付清、转坏账冻结、已挂退款三种情形都不能再取消，定金与退款不动。 */
    @Test
    void anOpenedReservationCannotBeCancelled() throws Exception {
        Seat unpaid = seat(MIN, 7);
        rejected(cancel(unpaid.reservation()), 409, "BAR_RESERVATION_ALREADY_OPENED");
        depositStillPaid(unpaid.reservation());

        Seat frozen = seat(MIN, 7);
        bill(frozen.order());
        suspend(frozen.order());
        badDebt(clerk, frozen.order());
        ok(close(frozen.session()));
        rejected(cancel(frozen.reservation()), 409, "BAR_RESERVATION_ALREADY_OPENED");
        depositStillPaid(frozen.reservation());

        Seat paid = seat(MIN, 7);
        settle(bill(paid.order()), 70_000L);
        rejected(cancel(paid.reservation()), 409, "BAR_RESERVATION_ALREADY_OPENED");
        assertThat(refundPayables(paid.reservation())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE source_type = 'bar_deposit_rejection' AND target_id IN (?,?,?)",
                Integer.class, unpaid.reservation(), frozen.reservation(), paid.reservation())).as("不生成取消退款").isZero();
    }

    /** 741-R6④：还没开台的照旧可以取消。 */
    @Test
    void aReservationNotYetOpenedCanStillBeCancelled() throws Exception {
        String reservation = reservation(table(MIN));
        assertThat(ok(cancel(reservation)).path("status").asText()).isEqualTo("cancelled");
    }

    // ── 第 1168 条（BSM:1025「酒水必须先完成付款才能出品上台」；BSM:1063「该台位优惠后的应付款已全部结清后」；BSM:1080 拆单、合单）：按这一桌的钱付没付清判 ──

    /** 散台 1000 元拆出 400 元，原单 600 元作废：子单付清时还有 600 元没人收，不出品、不退定金；重开的 600 元付清后放行，一共收 1000 元。 */
    @Test
    void theVoidedPartMustBeBilledAgainAndPaidFirst() throws Exception {
        Seat seat = looseTable(seat(MIN, 10));
        String original = bill(seat.order());
        String part = split(original, 40_000L);
        voidAndReverse(original);
        settle(part, 40_000L);
        assertThat(refundPayables(seat.reservation())).as("还有 600 元没人收").isZero();
        notPaid(seat.order());

        String again = bill(seat.order());
        assertThat(payable(again)).as("重开的").isEqualTo(60_000L);
        settle(again, 60_000L);
        ok(deliver(seat.order()));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
        assertThat(collected()).as("一共收的钱").isEqualTo(100_000L);
    }

    /** 甲、乙两个散台各 1000 元，乙的账单并给甲：主单 2000 元付清后两桌都能出品，定金各退一次。 */
    @Test
    void theTableMergedIntoAPaidBillGetsItsDrinks() throws Exception {
        Seat a = looseTable(seat(MIN, 10));
        Seat b = looseTable(seat(MIN, 10));
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        notPaid(b.order());
        settle(primary, 200_000L);
        ok(deliver(a.order()));
        ok(deliver(b.order()));
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        assertThat(refundPayables(b.reservation())).isEqualTo(1);
    }

    /** 甲 1000 元并乙 600 元，拆出 1200 元（甲 1000、乙 200）：主单 400 元先付清，乙还有 200 元在子单上，不出品、不退定金；子单付清后两桌都退。 */
    @Test
    void theMoneyOnAnotherTablesSplitBillHoldsTheTable() throws Exception {
        Seat a = looseTable(seat(MIN, 10));
        Seat b = looseTable(seat(60_000L, 6));
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        String part = split(primary, 120_000L);
        settle(primary, 40_000L);
        assertThat(refundPayables(b.reservation())).as("乙还有 200 元没付").isZero();
        notPaid(b.order());
        settle(part, 120_000L);
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        assertThat(refundPayables(b.reservation())).as("付的是挂在甲名下的子单").isEqualTo(1);
        ok(deliver(b.order()));
        assertThat(collected()).isEqualTo(160_000L);
    }

    /** 同上，乙先关台：主单付清时不退也不没收，子单付清后退。 */
    @Test
    void aClosedTableWaitsForTheOtherTablesSplitBill() throws Exception {
        Seat a = seat(MIN, 10);
        Seat b = seat(60_000L, 6);
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        String part = split(primary, 120_000L);
        ok(close(b.session()));
        settle(primary, 40_000L);
        assertThat(refundPayables(b.reservation())).as("乙还有 200 元没付").isZero();
        depositStillPaid(b.reservation());
        settle(part, 120_000L);
        assertThat(refundPayables(b.reservation())).isEqualTo(1);
        assertThat(audits("bar.reservation_deposit_forfeited", b.reservation())).isZero();
    }

    /** 卡座 1000 元加服务费 100 元，商品全拆出去付清了：服务费没付不出品；带服务费的原单作废了也一样，重开的 100 元付清才放行。 */
    @Test
    void theServiceFeeMustBePaidToo() throws Exception {
        chargeTenPercent();
        Seat seat = tableType(seat(MIN, 10), "card_seat");
        String original = bill(seat.order());
        assertThat(payable(original)).as("前置").isEqualTo(110_000L);
        settle(split(original, 100_000L), 100_000L);
        notPaid(seat.order());
        voidAndReverse(original);
        notPaid(seat.order());
        String again = bill(seat.order());
        assertThat(payable(again)).as("重开的服务费").isEqualTo(10_000L);
        assertThat(refundPayables(seat.reservation())).isZero();
        settle(again, 10_000L);
        ok(deliver(seat.order()));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
    }

    /** 散台甲 1000 元并乙 600 元，拆出甲的 1000 元付清：主单里只剩乙的钱，不挡甲；乙等主单付清。 */
    @Test
    void theMoneyLeftForAnotherTableDoesNotHoldThisOne() throws Exception {
        Seat a = looseTable(seat(MIN, 10));
        Seat b = looseTable(seat(60_000L, 6));
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        settle(split(primary, 100_000L), 100_000L);
        ok(deliver(a.order()));
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        notPaid(b.order());
        assertThat(refundPayables(b.reservation())).isZero();
        settle(primary, 60_000L);
        ok(deliver(b.order()));
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
        assertThat(refundPayables(b.reservation())).isEqualTo(1);
    }

    /** 第 1122 条：同上，合单后打八折付 1280，拆出 800 就是甲的 1000 八折：甲付清就能出品、退定金，乙等主单的 480。 */
    @Test
    void theDiscountedPartOfOneTableCoversThatTable() throws Exception {
        Seat a = looseTable(seat(MIN, 10));
        Seat b = looseTable(seat(60_000L, 6));
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        ok(discount(manager(), primary, 8000));
        String part = split(primary, 80_000L);
        assertThat(amounts(part)).as("甲的").isEqualTo(amounts(100_000L, 20_000L, 80_000L));
        assertThat(amounts(primary)).as("乙的").isEqualTo(amounts(60_000L, 12_000L, 48_000L));
        settle(part, 80_000L);
        assertThat(refundPayables(a.reservation())).as("甲的定金").isEqualTo(1);
        ok(deliver(a.order()));
        notPaid(b.order());
        assertThat(refundPayables(b.reservation())).isZero();
        settle(primary, 48_000L);
        ok(deliver(b.order()));
    }

    /** 同上，甲打了八折、乙没打再合单付 1400：先拆出的 800 还是甲的，乙的 600 没有优惠。 */
    @Test
    void theTableThatWasDiscountedTakesItsDiscountAlong() throws Exception {
        Seat a = looseTable(seat(MIN, 10));
        Seat b = looseTable(seat(60_000L, 6));
        String primary = bill(a.order());
        ok(discount(manager(), primary, 8000));
        mergeBills(primary, bill(b.order()));
        String part = split(primary, 80_000L);
        assertThat(amounts(part)).as("甲的").isEqualTo(amounts(100_000L, 20_000L, 80_000L));
        assertThat(amounts(primary)).as("乙的").isEqualTo(amounts(60_000L, 0L, 60_000L));
        settle(part, 80_000L);
        ok(deliver(a.order()));
        notPaid(b.order());
    }

    /** 同上，甲是卡座、100 元服务费留在主单上：甲也要等主单付清。 */
    @Test
    void theServiceFeeLeftOnThePrimaryHoldsTheCardSeat() throws Exception {
        chargeTenPercent();
        Seat a = tableType(seat(MIN, 10), "card_seat");
        Seat b = looseTable(seat(60_000L, 6));
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        settle(split(primary, 100_000L), 100_000L);
        assertThat(payable(primary)).as("乙 600＋甲的服务费 100").isEqualTo(70_000L);
        notPaid(a.order());
        assertThat(refundPayables(a.reservation())).isZero();
        settle(primary, 70_000L);
        ok(deliver(a.order()));
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
    }

    /** 甲补足的 100 元低消留在主单上没付：甲的 900 元拆出去付清了，定金也不退；主单付清后退。 */
    @Test
    void theTopUpLeftOnThePrimaryHoldsTheDeposit() throws Exception {
        Seat a = seat(MIN, 9);
        transfer(a.session(), table(100_000L));
        String primary = bill(a.order());
        mergeBills(primary, bill(seat(0L, 6).order()));
        topUp(primary, 10_000L);
        settle(split(primary, 90_000L), 90_000L);
        assertThat(payable(primary)).as("乙 600＋甲补足的 100").isEqualTo(70_000L);
        assertThat(refundPayables(a.reservation())).isZero();
        settle(primary, 70_000L);
        assertThat(refundPayables(a.reservation())).isEqualTo(1);
    }

    /** 1000 元没付就全退了，低消 680 元留在台上：再点的一单用留款抵完，留下的 680 元没付清，定金不退。 */
    @Test
    void theRetainedMoneyNotYetPaidHoldsTheDeposit() throws Exception {
        Seat seat = seat(MIN, 10);
        String first = bill(seat.order());
        voidLine(seat.order(), first, 10);
        assertThat(payable(first)).as("留在台上的").isEqualTo(MIN);
        String second = bill(order(seat.table(), 1));
        assertThat(payable(second)).as("用留款抵完").isZero();
        settle(second, 0L);
        assertThat(refundPayables(seat.reservation())).isZero();
        settle(first, MIN);
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
    }

    /** 接第 1170 条：1000 元拆成两张各 500 元，退 800 元后一张减到 0、一张剩 200 元：200 元付清，剩下的 2 瓶就能出品，不用再去结那张 0 元的。 */
    @Test
    void theBillAReturnBroughtToZeroDoesNotHoldTheRest() throws Exception {
        Seat seat = looseTable(seat(0L, 8, 2));
        String original = bill(seat.order());
        String part = split(original, 50_000L);
        voidLine(seat.order(), original, 8);
        assertThat(payable(original)).as("前置").isZero();
        notPaid(seat.order());
        settle(part, 20_000L);
        ok(deliver(seat.order()));
        assertThat(refundPayables(seat.reservation())).isEqualTo(1);
    }

    /** 底座开的都是包厢；散台、卡座才要先付款再出品。 */
    private Seat tableType(Seat seat, String type) {
        assertThat(jdbc.update("UPDATE bar_tables SET table_type = ? WHERE id = ?", type, seat.table())).isEqualTo(1);
        return seat;
    }

    private Seat looseTable(Seat seat) {
        return tableType(seat, "loose_table");
    }

    private void notPaid(String order) throws Exception {
        rejected(deliver(order), 409, "BAR_ORDER_PAYMENT_REQUIRED");
    }

    /** 后台订单页「标记送达」：没退的明细一次送达。 */
    private MockHttpServletResponse deliver(String order) throws Exception {
        return send(clerk, "/api/v1/bar/orders/" + order + "/deliver", Map.of("idempotency_key", key("deliver"), "operator_note", "已送达",
                "delivery_photo_attachment_ids", List.of(), "delivered_items", jdbc.query(
                        "SELECT id, quantity FROM bar_order_items WHERE order_id = ? AND NOT voided",
                        (rs, n) -> Map.<String, Object>of("order_item_id", rs.getString("id"), "quantity", rs.getInt("quantity")), order)));
    }

    /** 账单标异常后由主管「作废并冲正」。 */
    private void voidBill(RequestPostProcessor supervisor, String bill) throws Exception {
        ok(send(supervisor, "/api/v1/bar/bills/" + bill + "/anomaly", Map.of("idempotency_key", key("raise"), "reason", "客人对账单有争议")));
        ok(send(supervisor, "/api/v1/bar/bills/" + bill + "/anomaly/resolve",
                Map.of("idempotency_key", key("resolve"), "resolution", "voided_reversed", "reason", "核实有误，作废并冲正")));
    }
}
