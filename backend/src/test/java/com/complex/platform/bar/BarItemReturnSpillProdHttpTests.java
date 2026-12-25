package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.complex.platform.bar.BarRevenueSourceService.GoodsRefund;
import com.complex.platform.finance.ArApRouteFeeSources.FeeReceipt;
import com.complex.platform.merchantexpense.RouteFeeExpenseRepository;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.voucher.VoucherDefinitionRecord;
import com.complex.platform.voucher.VoucherInstanceRecord;
import com.complex.platform.voucher.VoucherRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1170 条（BSM:1080「可按金额拆出子账单供客人分别付款」；BSM:1070「部分退品仅退对应明细尚未退回的原实付」；PGM:303「不会因为重试就重复扣款」）：
 * 一张订单的钱分在几张账单上收，退品先减所选那张，不够的接着减其余的；驳回后回到退品之前。每瓶 100 元，除注明外不收服务费、没有低消。
 */
class BarItemReturnSpillProdHttpTests extends BarDepositProdHttpSupport {

    @Autowired private BarRevenueSourceService revenues;
    @Autowired private VoucherRepository vouchers;
    @Autowired private RouteFeeExpenseRepository routeFees;

    // ── 1170-R1 先减所选，不够的接着减其余在收的 ───────────────────────────────────────

    /** 1000 元拆成两张各 500 元都没付，退 800 元：所选减到 0、另一张减 300，还收 200 元；驳回后各回 500 元。 */
    @Test
    void theRestOfAReturnComesOffTheOtherUnpaidBill() throws Exception {
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        String request = voidLine(order, original, 8);

        assertThat(due(original, part)).as("没退的 200 元").containsExactly(0L, 20_000L);
        assertThat(bill(order)).as("再点生成账单不多开").isEqualTo(original);
        assertThat(collected()).isEqualTo(20_000L);
        rejectVoid(request);
        assertThat(due(original, part)).as("驳回后").containsExactly(50_000L, 50_000L);
        assertThat(refundDue()).as("没付过钱，不退钱").isZero();
    }

    /** 两张都付清再退 800 元：退款 500、300 各挂一笔；驳回后两张各回 500 元，对冲应收合计 800 元。 */
    @Test
    void theRestOfAReturnIsRefundedOnTheOtherPaidBill() throws Exception {
        allowRefunds();
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        settle(original, 50_000L);
        settle(part, 50_000L);
        String request = voidLine(order, original, 8);

        assertThat(due(original, part)).as("没退的 200 元").containsExactly(0L, 20_000L);
        assertThat(refunds()).containsExactlyInAnyOrderEntriesOf(Map.of(original, 50_000L, part, 30_000L));
        assertThat(jdbc.queryForObject("SELECT bill_id FROM bar_order_item_voids WHERE id = ?", String.class, request)).as("撤单行记减到的第一张")
                .isEqualTo(original);
        rejectVoid(request);
        assertThat(due(original, part)).as("驳回后").containsExactly(50_000L, 50_000L);
        assertThat(clawedBack()).as("对冲应收").isEqualTo(80_000L);
    }

    /** 所选没付、另一张已付：所选减 500，另一张退 300。 */
    @Test
    void theUnpaidChosenBillIsReducedAndTheOtherPaidOneIsRefunded() throws Exception {
        allowRefunds();
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        settle(part, 50_000L);
        voidLine(order, original, 8);

        assertThat(due(original, part)).containsExactly(0L, 20_000L);
        assertThat(refunds()).containsExactlyEntriesOf(Map.of(part, 30_000L));
    }

    /** 所选是已付的那张：先退它的 500，再从没付的减 300。 */
    @Test
    void theChosenBillGoesFirstEvenWhenItIsPaid() throws Exception {
        allowRefunds();
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        settle(part, 50_000L);
        voidLine(order, part, 8);

        assertThat(due(original, part)).containsExactly(20_000L, 0L);
        assertThat(refunds()).containsExactlyEntriesOf(Map.of(part, 50_000L));
    }

    /** 收 10% 服务费：600（500＋服务费 100）与 500，退 800 元：两条减免合计 880（商品 800＋服务费 80，第 1191 条），商品应付只剩 200 元；驳回后回到 600、500。 */
    @Test
    void theServiceFeeIsReturnedInProportion() throws Exception {
        chargeTenPercent();
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        assertThat(due(original, part)).as("前置").containsExactly(60_000L, 50_000L);
        String request = voidLine(order, original, 8);

        assertThat(applied("waiver").values().stream().mapToLong(Long::longValue).sum()).as("减免合计").isEqualTo(88_000L);
        assertThat(collected() - serviceFees()).as("商品应付").isEqualTo(20_000L);
        rejectVoid(request);
        assertThat(due(original, part)).as("驳回后").containsExactly(60_000L, 50_000L);
    }

    /** A 桌 1000 元并 B 桌 600 元，拆出 500 元的子单作废了、还没重开就退 A 桌 800 元：没人收的 500 先抵，主单只减 300；驳回后主单回到 1100 元，A 桌再开 500 元。 */
    @Test
    void thePartNoBillCollectsAbsorbsTheReturnFirst() throws Exception {
        Seat a = seat(0, 8, 2);
        String primary = bill(a.order());
        mergeBills(primary, bill(seat(0, 6).order()));
        voidAndReverse(split(primary, 50_000L));
        String request = voidLine(a.order(), primary, 8);

        assertThat(payable(primary)).as("主单").isEqualTo(80_000L);
        assertThat(bill(a.order())).as("A 桌不用再开").isEqualTo(primary);
        assertThat(collected()).isEqualTo(80_000L);
        rejectVoid(request);
        assertThat(payable(primary)).as("驳回后主单").isEqualTo(110_000L);
        assertThat(payable(bill(a.order()))).as("A 桌重开").isEqualTo(50_000L);
        assertThat(collected()).isEqualTo(160_000L);
    }

    /** A 桌 1000 元并 B 桌 600 元，拆 1200 元，主单作废；拿作废的主单退 B 桌 500 元：没人收的 400 先抵，子单减 100。 */
    @Test
    void aReturnOnTheVoidedPrimaryComesOffTheSplitBill() throws Exception {
        String primary = bill(seat(0, 10).order());
        Seat b = seat(0, 5, 1);
        mergeBills(primary, bill(b.order()));
        String part = split(primary, 120_000L);
        voidAndReverse(primary);
        voidLine(b.order(), primary, 5);

        assertThat(payable(part)).as("子单").isEqualTo(110_000L);
        assertThat(collected()).isEqualTo(110_000L);
    }

    /** A 桌 1000 元并 B 桌 600 元，拆 1200 元：拿子单退 B 桌 200 元，只减子单，A 桌不动。 */
    @Test
    void theSplitBillTakesTheReturnOfTheMergedTable() throws Exception {
        Seat a = seat(0, 10);
        String primary = bill(a.order());
        Seat b = seat(0, 2, 4);
        mergeBills(primary, bill(b.order()));
        String part = split(primary, 120_000L);
        voidLine(b.order(), part, 2);

        assertThat(due(primary, part)).containsExactly(40_000L, 100_000L);
        assertThat(bill(a.order())).as("A 桌收齐了").isIn(primary, part);
        assertThat(collected()).isEqualTo(140_000L);
    }

    /** 1500 元拆三张各 500 元，退 800 元：0、200、500；第三张作废重开仍是 500 元。 */
    @Test
    void threeBillsAreReducedOneAfterAnother() throws Exception {
        String order = seat(0, 8, 7).order();
        String original = bill(order);
        String second = split(original, 50_000L);
        String third = split(original, 50_000L);
        voidLine(order, original, 8);

        assertThat(due(original, second, third)).containsExactly(0L, 20_000L, 50_000L);
        voidAndReverse(third);
        assertThat(payable(bill(order))).as("第三张重开").isEqualTo(50_000L);
        assertThat(collected()).isEqualTo(70_000L);
    }

    /** ENUM:83「券抵扣部分不折现」：200 元用券抵了 50、付 150，全退只退 150 元；驳回后回到 150 元。 */
    @Test
    void theVoucherPartIsNotPaidOutInCash() throws Exception {
        allowRefunds();
        String order = seat(0, 2).order();
        String bill = bill(order);
        String key = key("settle");
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", key, "payment_id", key, "settlement_amount_cent", 15_000,
                "payment_channel", "cash", "voucher_instance_id", voucher(5_000L))));
        String request = voidLine(order, bill, 2);

        assertThat(payable(bill)).isZero();
        assertThat(refundDue()).as("退款应付").isEqualTo(15_000L);
        rejectVoid(request);
        assertThat(payable(bill)).as("驳回后").isEqualTo(15_000L);
        assertThat(clawedBack()).isEqualTo(15_000L);
    }

    /** BSM:1065「该笔金额留在本台位账上」：低消 500 元，1000 元拆两张都付清，退 800 元：退 500、留 300；驳回后留款一起撤。 */
    @Test
    void theMinimumSpendIsKeptOnceAcrossTheBills() throws Exception {
        allowRefunds();
        Seat seat = seat(50_000L, 8, 2);
        String original = bill(seat.order());
        String part = split(original, 50_000L);
        settle(original, 50_000L);
        settle(part, 50_000L);
        String request = voidLine(seat.order(), original, 8);

        assertThat(due(original, part)).as("留 300 的那张和减 300 的那张").containsExactly(30_000L, 20_000L);
        assertThat(refundDue()).as("实退").isEqualTo(50_000L);
        assertThat(retained()).as("留款").containsExactlyEntriesOf(Map.of(original, 30_000L));
        assertThat(collected()).as("没退的 200 元加留款 300 元").isEqualTo(50_000L);
        rejectVoid(request);
        assertThat(due(original, part)).as("驳回后").containsExactly(50_000L, 50_000L);
        assertThat(retained()).isEmpty();
        assertThat(clawedBack()).isEqualTo(50_000L);
    }

    /** 低消 500 元，1000 元拆出的 500 元作废了、没重开，退 800 元：没人收的 500 先抵，剩下 300 全留，原单仍收 500 元。 */
    @Test
    void thePartNoBillCollectsDoesNotCountAsPaidMinimumSpend() throws Exception {
        String order = seat(50_000L, 8, 2).order();
        String original = bill(order);
        voidAndReverse(split(original, 50_000L));
        voidLine(order, original, 8);

        assertThat(payable(original)).isEqualTo(50_000L);
        assertThat(retained()).containsExactlyEntriesOf(Map.of(original, 30_000L));
        assertThat(bill(order)).as("不多开").isEqualTo(original);
        assertThat(collected()).isEqualTo(50_000L);
    }

    /** B 桌低消 600 元、点了 600 元，并到 A 桌、拆 1200 元，B 桌的钱在两张上收：退 500 元全留在台上，两张应付都不动，两笔留款都记在 B 桌自己那张；驳回后一起撤。 */
    @Test
    void theRetainedMoneyOfTwoBillsStaysOnTheTableThatReturned() throws Exception {
        Seat b = seat(60_000L, 5, 1);
        String primary = bill(seat(0, 10).order());
        String own = bill(b.order());
        mergeBills(primary, own);
        String part = split(primary, 120_000L);
        String request = voidLine(b.order(), primary, 5);

        assertThat(due(primary, part)).containsExactly(40_000L, 120_000L);
        assertThat(retained()).containsExactlyEntriesOf(Map.of(own, 50_000L));
        rejectVoid(request);
        assertThat(due(primary, part)).as("驳回后").containsExactly(40_000L, 120_000L);
        assertThat(retained()).isEmpty();
        assertThat(bill(b.order())).as("不多开").isEqualTo(own);
    }

    /** 1000 元全免了再退 800 元：没有钱要减，账单还是只收着没退的 200 元，不多开；驳回后也不会冒出 800 元。 */
    @Test
    void aReturnOnAFullyWaivedBillMovesNoMoney() throws Exception {
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        waive(original, 100_000L);
        String request = voidLine(order, original, 8);

        assertThat(payable(original)).isZero();
        assertThat(bill(order)).as("不多开").isEqualTo(original);
        rejectVoid(request);
        assertThat(payable(original)).as("驳回后").isZero();
        assertThat(bill(order)).isEqualTo(original);
    }

    /** 没选账单：系统自己找这张订单在收的账单减。 */
    @Test
    void aReturnWithoutAChosenBillStillReducesTheBill() throws Exception {
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        voidLine(order, null, 2);

        assertThat(payable(original)).isEqualTo(80_000L);
    }

    /** 先审后退：申请时两张都不动，批准后逐张减；要退已付那张的钱，申请人和审批人都得有退款权限，没有就 403、一张都不动。 */
    @Test
    void theReviewedReturnMovesNothingUntilItIsApproved() throws Exception {
        grant("evidence.attachment.create");
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        settle(part, 50_000L);
        rejected(requestReviewedVoid(order, original, 8), 403, "PERMISSION_DENIED");
        allowRefunds();
        JsonNode request = ok(requestReviewedVoid(order, original, 8));
        assertThat(request.path("approval_mode").asText()).as("前置：先审后退").isEqualTo("approval_first");
        assertThat(due(original, part)).as("申请时").containsExactly(50_000L, 50_000L);

        String reviewerId = "usr_dep_rev_" + s;
        RequestPostProcessor reviewer = web.staff(reviewerId, "staff", project, bar, "bar.order_item.void_decide");
        String path = "/api/v1/bar/order-item-voids/" + request.path("id").asText() + "/decision";
        rejected(send(reviewer, path, Map.of("idempotency_key", key("decide"), "decision", "approved", "reason", "核对过现场")), 403, "PERMISSION_DENIED");
        assertThat(due(original, part)).as("审批人没有退款权限").containsExactly(50_000L, 50_000L);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'bar.bill.refund')", "role_" + reviewerId);
        ok(send(reviewer, path, Map.of("idempotency_key", key("decide"), "decision", "approved", "reason", "核对过现场")));
        assertThat(due(original, part)).as("批准后").containsExactly(0L, 20_000L);
        assertThat(refunds()).containsExactlyEntriesOf(Map.of(part, 30_000L));
    }

    /**
     * BSM:1108「能回库的商品继续执行既有退菜、退酒和高价值退品证据审批链」：1000 元拆 400 元先付清，剩 600 元挂起后取消全部两项：
     * 要退已付的 400 元，批准的经理没有退款权限就 403、什么都不动；有权限的批准后挂起取消、只退一次 400 元、酒回库。
     */
    @Test
    void cancellingASuspendedOrderAlsoRefundsThePartAlreadyPaid() throws Exception {
        stocked(20);
        String order = seat(0, 6, 4).order();
        String original = bill(order);
        String part = split(original, 40_000L);
        settle(part, 40_000L);
        jdbc.update("UPDATE bar_order_items SET delivery_status = 'delivered', delivered_at = now() WHERE order_id = ?", order);
        suspend(order);
        ok(send(clerk, "/api/v1/bar/orders/" + order + "/suspension/cancel", Map.of("idempotency_key", key("hang-cancel"), "order_item_ids",
                jdbc.queryForList("SELECT id FROM bar_order_items WHERE order_id = ? ORDER BY quantity DESC", String.class, order),
                "reason", "酒都没开，客人不要了", "evidence_attachment_ids", List.of())));
        int stock = stock();

        String managerId = "usr_dep_hang_" + s;
        RequestPostProcessor manager = web.staff(managerId, "staff", project, bar, "bar.bill.hang_cancel");
        rejected(decideCancel(manager, order), 403, "PERMISSION_DENIED");
        assertThat(suspension(order)).as("没有退款权限").isEqualTo("cancel_pending_approval");
        assertThat(due(original, part)).containsExactly(60_000L, 40_000L);
        assertThat(stock()).isEqualTo(stock);

        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'bar.bill.refund')", "role_" + managerId);
        ok(decideCancel(manager, order));
        assertThat(suspension(order)).isEqualTo("cancelled");
        assertThat(payable(part)).isZero();
        assertThat(refundDue()).as("只退一次 400 元").isEqualTo(40_000L);
        assertThat(stock()).as("回库").isEqualTo(stock + 10);
    }

    // ── 1170-R2 读退品的几处按减项自己认 ──────────────────────────────────────────

    /** BSM:1063「只有实际退款成功才记为已退」：钱都退出去了、退品还待审，两张都还是已支付；批准后一张已退款、一张部分退款，商品退款 500＋300 都认得出来。 */
    @Test
    void bothRefundsCountOnceTheReturnIsApproved() throws Exception {
        allowRefunds();
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        settle(original, 50_000L);
        settle(part, 50_000L);
        String request = voidLine(order, original, 8);
        payRefunds();
        assertThat(paymentStatus(original, part)).as("待审").containsExactly("paid", "paid");

        decideVoid(request, "approved");
        assertThat(paymentStatus(original, part)).as("批准后").containsExactly("refunded", "partial_refunded");
        assertThat(revenues.completedGoodsRefunds(bar, Instant.EPOCH, Instant.now().plusSeconds(60))).extracting(GoodsRefund::billId, GoodsRefund::amountCent)
                .containsExactlyInAnyOrder(tuple(original, 50_000L), tuple(part, 30_000L));
    }

    /** 同上，驳回后两张都还是已支付。 */
    @Test
    void neitherRefundCountsOnceTheReturnIsRejected() throws Exception {
        allowRefunds();
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        settle(original, 50_000L);
        settle(part, 50_000L);
        String request = voidLine(order, original, 8);
        payRefunds();
        rejectVoid(request);

        assertThat(paymentStatus(original, part)).containsExactly("paid", "paid");
    }

    /** 第 1113 条：同上，退出去的 800 元被客人补回来以后，两张账单计手续费的金额都回到各 500 元。 */
    @Test
    void bothBillsBearTheFullRouteFeeAgainOnceTheRejectedReturnIsPaidBack() throws Exception {
        allowRefunds();
        String order = seat(0, 8, 2).order();
        String original = bill(order);
        String part = split(original, 50_000L);
        settle(original, 50_000L);
        settle(part, 50_000L);
        String request = voidLine(order, original, 8);
        payRefunds();
        assertThat(feeBases()).as("退出去以后").containsExactly(0L, 20_000L);

        rejectVoid(request);
        pay("receivable");
        assertThat(feeBases()).as("驳回并补回来以后").containsExactly(50_000L, 50_000L);
    }

    // ── 719-R2 结清后退品不拖住报酬月结 ───────────────────────────────────────────

    /** 1000 元拆两张、加小费 50 元都付清，退 800 元：那场的小费照常月结；退品被驳回后再结一次也通过，小费不多发。 */
    @Test
    void aReturnAfterPayingDoesNotHoldTheMonthlyServicePay() throws Exception {
        grant("bar.bill.tip");
        allowRefunds();
        onDuty();
        Seat seat = seat(0, 8, 2);
        String original = bill(seat.order());
        ok(send(clerk, "/api/v1/bar/bills/" + original + "/tip", Map.of("idempotency_key", key("tip"), "tip_amount_cent", 5_000)));
        String part = split(original, 50_000L);
        String key = key("settle");
        ok(send(clerk, "/api/v1/bar/bills/" + original + "/settle", Map.of("idempotency_key", key, "payment_id", key,
                "settlement_amount_cent", 55_000, "payment_channel", "aggregate_pay")));
        settle(part, 50_000L);
        String request = voidLine(seat.order(), original, 8);
        ok(close(seat.session()));

        assertThat(monthlyServicePay()).as("待审、退款没付").singleElement().satisfies(run -> {
            assertThat(run.path("unresolved_sources")).isEmpty();
            assertThat(run.path("status").asText()).isEqualTo("confirmed");
            assertThat(run.path("payable_tip_cent").asLong()).isEqualTo(5_000L);
        });
        rejectVoid(request);
        assertThat(monthlyServicePay()).as("驳回后").singleElement().satisfies(run -> assertThat(run.path("unresolved_sources")).isEmpty());
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM bar_payroll_allocations WHERE merchant_id = ?", Long.class, bar)).isEqualTo(5_000L);
    }

    // ---------- 造数 ----------

    /** 本酒吧发的一张满减券。 */
    private String voucher(long faceCent) {
        Instant now = Instant.now();
        vouchers.insertDefinition(new VoucherDefinitionRecord("vdef_dep_" + s, "满减券" + s, "merchant_discount", "in_store_staff", "none", bar,
                faceCent, null, null, null, null, 30, null, "active", true, now, now));
        vouchers.insertInstance(new VoucherInstanceRecord("vi_dep_" + s, "vdef_dep_" + s, "cus_dep_" + s, "VCDEP" + s, "marketing_grant", "vgrant_dep_" + s,
                "issued", now, now.plusSeconds(86_400L), null, null, null, false, now, now));
        return "vi_dep_" + s;
    }

    /** 干红改成扣库存的低价值商品（到货价 80 元，吧台 bottles 瓶），退掉的能回库、不用先审。 */
    private void stocked(int bottles) {
        String item = "dep_item_" + s;
        String location = "dep_loc_" + s;
        jdbc.update("INSERT INTO warehouses (id, project_id, merchant_id, warehouse_type, name) VALUES (?, ?, ?, 'bar_counter', '包厢吧台')",
                "dep_wh_" + s, project, bar);
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, '干红 750 毫升', '酒类', '瓶', 'active', ?, now(), now())", item, bar);
        jdbc.update("INSERT INTO inventory_stock_balances (id, item_id, location_id, quantity, reserved_quantity, available_quantity, updated_at, merchant_id,"
                + " warehouse_id, project_id) VALUES (?, ?, ?, ?, 0, ?, now(), ?, ?, ?)", "dep_bal_" + s, item, location, bottles, bottles, bar, "dep_wh_" + s,
                project);
        jdbc.update("INSERT INTO inventory_item_cost_state(item_id,merchant_id,on_hand_quantity,total_cost_cent,avg_unit_cost_cent,has_cost_basis)"
                + " VALUES(?,?,?,?,8000,TRUE)", item, bar, bottles, bottles * 8_000L);
        jdbc.update("INSERT INTO inventory_stock_movements (id, movement_type, item_id, target_location_id, quantity, business_type, status,"
                + " created_at, merchant_id, project_id, unit_cost_cent, total_cost_cent) VALUES (?, 'inbound', ?, ?, 1, 'purchase_request', 'completed',"
                + " now() - interval '1 day', ?, ?, 8000, 8000)", "dep_arr_" + s, item, location, bar, project);
        jdbc.update("UPDATE bar_products SET inventory_item_id = ?, stock_location_id = ?, stock_deduction_required = TRUE WHERE id = ?", item, location, wine);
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

    private MockHttpServletResponse decideCancel(RequestPostProcessor who, String order) throws Exception {
        return send(who, "/api/v1/bar/orders/" + order + "/suspension/cancel-decision",
                Map.of("idempotency_key", key("hang-decide"), "decision", "approve", "reason", "核对过现场"));
    }

    /** 财务把本店挂出的退款全部付成。 */
    private void payRefunds() throws Exception {
        pay("payable");
    }

    /** 退款的应付（退给客人）或对冲应收（客人补回来）全部结清。 */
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

    private List<Long> due(String... bills) {
        return Arrays.stream(bills).map(this::payable).toList();
    }

    private List<String> paymentStatus(String... bills) {
        return Arrays.stream(bills).map(bill -> jdbc.queryForObject("SELECT payment_status FROM bar_bills WHERE id = ?", String.class, bill)).toList();
    }

    /** 本店各笔现金结账收款减去已退部分，从小到大。 */
    private List<Long> feeBases() {
        return routeFees.receipts("cash", Set.of(project), Instant.EPOCH, Instant.now().plusSeconds(60)).stream().map(FeeReceipt::netCent).sorted().toList();
    }

    /** 每张账单名下挂出的退款应付。 */
    private Map<String, Long> refunds() {
        Map<String, Long> refunds = new TreeMap<>();
        jdbc.query("SELECT a.bill_id, sum(i.amount_cent) AS amount FROM ar_ap_items i JOIN bar_bill_adjustments a ON a.ar_ap_item_id = i.id"
                + " WHERE i.merchant_id = ? AND i.direction = 'payable' AND i.source_type = 'refund' GROUP BY a.bill_id",
                rs -> { refunds.put(rs.getString("bill_id"), rs.getLong("amount")); }, bar);
        return refunds;
    }

    /** 退品被驳回后要追回的应收合计。 */
    private long clawedBack() {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM ar_ap_items WHERE merchant_id = ? AND direction = 'receivable'"
                + " AND source_type = 'refund'", Long.class, bar);
    }

    private long serviceFees() {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM bar_payroll_bill_components WHERE merchant_id = ? AND component_type = 'service_fee'",
                Long.class, bar);
    }

    private String suspension(String order) {
        return jdbc.queryForObject("SELECT status FROM bar_order_suspensions WHERE order_id = ?", String.class, order);
    }

    private int stock() {
        return jdbc.queryForObject("SELECT quantity FROM inventory_stock_balances WHERE item_id = ?", Integer.class, "dep_item_" + s);
    }
}
