package com.complex.platform.bar;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1054 条（BSM:1080「将同一酒吧内另一张未支付、未结算账单合入主账单」；PGM:303「同一个操作被重复提交，系统只认一次」）：
 * 合单的主单收完钱又被「作废并冲正」后，副单那部分消费没有收到钱，再点「生成账单」不是重复提交。
 */
class BarMergedBillReissueProdHttpTests extends BarDepositProdHttpSupport {

    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void theMergedOrderGetsItsOwnBillBackAfterThePrimaryIsVoided() throws Exception {
        String primary = bill(seat(0, 3).order());
        String mergedOrder = seat(0, 2).order();
        String merged = bill(mergedOrder);
        mergeBills(primary, merged);
        settle(primary, 50_000L);
        voidAndReverse(primary);

        JsonNode again = reissue(mergedOrder);
        assertThat(again.path("payable_amount_cent").asLong()).as("副单重开的账单").isEqualTo(20_000L);
        assertThat(again.path("payment_status").asText()).isEqualTo("unpaid");
        assertThat(again.path("id").asText()).isNotEqualTo(merged);

        settle(again.path("id").asText(), 20_000L);
        assertThat(jdbc.queryForMap("SELECT payment_status, paid_amount_cent FROM bar_bills WHERE id = ?", again.path("id").asText()))
                .containsEntry("payment_status", "paid").containsEntry("paid_amount_cent", 20_000L);
    }

    /**
     * BSM:1065「以该笔留款抵付的部分不重复收款」：低消 100 元的台付清 1 瓶后退掉，100 元留在本台；再点 2 瓶抵用后只应付 100 元。
     * 这张账单先并给中间单、中间单再并给主单，主单收完钱又作废并冲正，重开仍先抵那 100 元，而且只抵一次。
     */
    @Test
    void theReissuedBillStillDeductsTheRetainedAmountItHadUsed() throws Exception {
        Seat seat = seat(10_000L, 1);
        String first = bill(seat.order());
        settle(first, 10_000L);
        voidOnlyItem(seat.order(), first);
        String sideOrder = order(seat.table(), 2);
        String side = bill(sideOrder);
        assertThat(payable(side)).as("前置：200 元抵掉 100 元留款").isEqualTo(10_000L);
        String middle = bill(seat(0, 1).order());
        String primary = bill(seat(0, 3).order());
        mergeBills(middle, side);
        mergeBills(primary, middle);
        settle(primary, 50_000L);
        voidAndReverse(primary);

        String again = reissue(sideOrder).path("id").asText();
        assertThat(payable(again)).as("副单重开仍抵 100 元留款").isEqualTo(10_000L);
        settle(again, 10_000L);
        assertThat(payable(bill(order(seat.table(), 1)))).as("留款只抵一次").isEqualTo(10_000L);
    }

    /** 同上：副单没付钱就退掉 1 瓶，100 元留在应付里随合单收走；主单作废时已连同退回，本台下一单不能再拿它抵。 */
    @Test
    void theRetainedAmountRefundedWithThePrimaryIsNotDeductedAgain() throws Exception {
        Seat seat = seat(10_000L, 1);
        String side = bill(seat.order());
        voidOnlyItem(seat.order(), side);
        assertThat(payable(side)).as("前置：退掉的 100 元留在应付里").isEqualTo(10_000L);
        String primary = bill(seat(0, 3).order());
        mergeBills(primary, side);
        settle(primary, 40_000L);
        voidAndReverse(primary);

        assertThat(payable(bill(order(seat.table(), 2)))).as("新点 2 瓶全额应付").isEqualTo(20_000L);
    }

    /**
     * BSM:1065「不足最低消费的要补足」：点了 900 元的台转到低消 1000 元的包厢，补足 100 元后并给主单；主单收完钱又作废并冲正，补的 100 元也退了。
     * 副单重开只有 900 元，仍差 100 元，补足才能结。
     */
    @Test
    void theToppedUpAmountRefundedWithThePrimaryHasToBeToppedUpAgain() throws Exception {
        Seat seat = seat(0, 9);
        String side = bill(seat.order());
        transfer(seat.session(), table(100_000L));
        topUp(side, 10_000L);
        assertThat(payable(side)).as("前置：900 元加补足 100 元").isEqualTo(100_000L);
        String primary = bill(seat(0, 3).order());
        mergeBills(primary, side);
        settle(primary, 130_000L);
        voidAndReverse(primary);

        String again = reissue(seat.order()).path("id").asText();
        assertThat(payable(again)).as("副单重开的账单").isEqualTo(90_000L);
        rejected(requestSettle(again, 90_000L), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
        topUp(again, 10_000L);
        settle(again, 100_000L);
        assertThat(jdbc.queryForObject("SELECT payment_status FROM bar_bills WHERE id = ?", String.class, again)).isEqualTo("paid");
    }

    // ── 第 1167 条（BSM:1065「不足最低消费的要补足」；BSM:1080「各结果台显示差额并按既有规则继续消费或结账补足」）：合着付的几桌各看各的低消，补的钱记在差额那桌。 ──

    /** A 桌低消、消费都是 1000 元；B 桌点了 900 元、换到低消 1000 元的包厢，并给 A 桌一起付：1900 元结不了，补 100 元、付 2000 元，B 桌才能关台。 */
    @Test
    void theMergedBillIsNotSettledUntilTheOtherTableReachesItsOwnMinimum() throws Exception {
        grant("bar.order.view");
        Seat a = seat(FLOOR, 10);
        Seat b = moved(9, FLOOR);
        String primary = merged(a, b);

        rejected(requestSettle(primary, 190_000L), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
        assertThat(listed(a.order()).path("min_spend_gap_cent").asLong()).as("订单列表里主单的差额").isEqualTo(10_000L);
        topUp(primary, 10_000L);
        assertThat(toppedUp()).as("记在 B 桌").containsExactlyEntriesOf(Map.of(billOf(b), 10_000L));
        assertThat(payable(primary)).as("主单应付").isEqualTo(200_000L);
        settle(primary, 200_000L);
        ok(close(b.session()));
    }

    /** 同一桌 500、400 元两张账单合着付，低消 1000 元：只差一个 100 元。 */
    @Test
    void twoBillsOfOneTableAreShortOnlyOnce() throws Exception {
        Seat seat = moved(5, FLOOR);
        String primary = bill(seat.order());
        mergeBills(primary, bill(order(seat.table(), 4)));
        topUp(primary, 10_000L);
        settle(primary, 100_000L);

        assertThat(collected()).isEqualTo(100_000L);
    }

    /** 两桌各点 900 元，A 桌差 100、B 桌差 400 元：只补一桌的数不行、什么都不写；一次补 500 元，两桌各记各的，应付 2300 元，同一编号重提不再加。 */
    @Test
    void bothTablesAreToppedUpInOneGoAndRecordedSeparately() throws Exception {
        Seat a = moved(9, FLOOR);
        Seat b = moved(9, 130_000L);
        String primary = merged(a, b);
        for (long wrong : List.of(10_000L, 40_000L)) {
            rejected(requestTopUp(primary, wrong, key("top-up")), 409, "BAR_MIN_SPEND_TOP_UP_AMOUNT_MISMATCH");
        }
        assertThat(toppedUp()).isEmpty();
        assertThat(payable(primary)).as("没补上").isEqualTo(180_000L);

        String key = key("top-up");
        String first = ok(requestTopUp(primary, 50_000L, key)).path("id").asText();
        assertThat(ok(requestTopUp(primary, 50_000L, key)).path("id").asText()).as("重提").isEqualTo(first);
        assertThat(toppedUp()).containsExactlyInAnyOrderEntriesOf(Map.of(primary, 10_000L, billOf(b), 40_000L));
        assertThat(payable(primary)).as("主单应付").isEqualTo(230_000L);
        settle(primary, 230_000L);
    }

    // ── 第 1213 条（BSM:1065「不足最低消费的要补足」；PGM:303「一律以“先处理成功”的那个为准」）：两名收银同时给同一桌补差额，只收一次。 ──

    /** 同一桌两张没付的账单 500、400 元，差 100 元：甲补第一张还没提交，乙补第二张——乙被拒，合计只补 100 元。 */
    @Test
    void twoCashiersToppingUpTwoBillsOfOneTableCollectTheGapOnce() throws Exception {
        Seat seat = moved(5, FLOOR);
        String first = bill(seat.order());
        String second = bill(order(seat.table(), 4));

        rejected(topUpWhileTheFirstIsCommitting(first, second), 409, "BAR_MIN_SPEND_TOP_UP_AMOUNT_MISMATCH");
        assertThat(toppedUp()).as("只补一次").containsExactlyEntriesOf(Map.of(first, 10_000L));
        assertThat(collected()).as("两张应付合计").isEqualTo(100_000L);
    }

    /** 第一张 500 元已付清、台还开着，第二张 400 元没付：甲在付清的那张上补（另开一张补足账单）还没提交，乙补没付的那张——也只补 100 元。 */
    @Test
    void theTopUpBillOfAPaidBillAndTheUnpaidBillCollectTheGapOnce() throws Exception {
        Seat seat = seat(0, 5);
        String paid = bill(seat.order());
        settle(paid, 50_000L);
        String target = table(FLOOR);
        transfer(seat.session(), target);
        String unpaid = bill(order(target, 4));

        rejected(topUpWhileTheFirstIsCommitting(paid, unpaid), 409, "BAR_MIN_SPEND_TOP_UP_AMOUNT_MISMATCH");
        assertThat(toppedUp().values()).as("只补一次").containsExactly(10_000L);
        assertThat(toppedUp()).doesNotContainKey(unpaid);
        assertThat(collected()).as("三张应付合计").isEqualTo(100_000L);
    }

    /** 甲补 100 元做完后过 1.5 秒才提交，乙在这之间补另一张 100 元；返回乙的结果。 */
    private MockHttpServletResponse topUpWhileTheFirstIsCommitting(String first, String second) throws Exception {
        RequestPostProcessor colleague = web.staff("usr_dep_clerk2_" + s, "staff", project, bar, "bar.bill.adjust");
        CountDownLatch done = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            try {
                topUp(first, 10_000L);
                done.countDown();
                Thread.sleep(1500);
            } catch (Exception error) {
                throw new IllegalStateException(error);
            } finally {
                done.countDown();
            }
        }));
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        MockHttpServletResponse late = send(colleague, "/api/v1/bar/bills/" + second + "/adjustments", Map.of("idempotency_key", key("top-up"),
                "adjustment_type", "min_spend_top_up", "amount_cent", 10_000L, "reason", "结账补足低消差额"));
        holder.join();
        return late;
    }

    /** B 桌补了 100 元、主单收了 2000 元又作废并冲正：A 桌重开 1000 元；B 桌重开 900 元，仍差 100 元，补足再付，共收 2000 元。 */
    @Test
    void theOtherTablesTopUpIsTakenBackWithTheVoidedPrimary() throws Exception {
        Seat a = seat(FLOOR, 10);
        Seat b = moved(9, FLOOR);
        String primary = merged(a, b);
        topUp(primary, 10_000L);
        settle(primary, 200_000L);
        voidAndReverse(primary);

        settle(bill(a.order()), 100_000L);
        String again = bill(b.order());
        assertThat(payable(again)).as("B 桌重开").isEqualTo(90_000L);
        rejected(requestSettle(again, 90_000L), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
        topUp(again, 10_000L);
        settle(again, 100_000L);
        assertThat(collected()).isEqualTo(200_000L);
    }

    /** B 桌 900 元、低消 1000 元，先拆 400 元并给 A 桌：A 桌那张补 100 元后收 1500 元，B 桌剩的 500 元不再差，共 2000 元。 */
    @Test
    void theTopUpPaidWithTheSplitPartLeavesNothingShortOnTheRest() throws Exception {
        Seat a = seat(FLOOR, 10);
        Seat b = moved(9, FLOOR);
        String rest = bill(b.order());
        String part = split(rest, 40_000L);
        String primary = bill(a.order());
        mergeBills(primary, part);
        topUp(primary, 10_000L);
        settle(primary, 150_000L);
        settle(rest, 50_000L);

        assertThat(toppedUp()).containsExactlyEntriesOf(Map.of(part, 10_000L));
        assertThat(collected()).isEqualTo(200_000L);
    }

    // ── 第 1107 条（BSM:1065「该笔金额留在本台位账上」「因退品形成的留款在原台位账单中分别记录留款金额」）：合单收款后退酒，留款与低消进度归退酒那桌。 ──

    /** A、B 两桌低消各 1000 元、各点 10 瓶合着付 2000 元，退 B 桌 1 瓶：钱留在 B 桌，B 桌再点 1 瓶不用付，A 桌照付。 */
    @Test
    void theRetainedMoneyOfAMergedBillStaysOnTheTableThatReturnedTheBottle() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 9, 1);
        String primary = merged(a, b);
        settle(primary, 200_000L);
        voidLine(b.order(), primary, 1);

        assertThat(payable(primary)).as("主单应付").isEqualTo(200_000L);
        assertThat(refundDue()).as("退款应付").isZero();
        assertThat(nextBottle(a)).as("A 桌再点 1 瓶").isEqualTo(10_000L);
        assertThat(nextBottle(b)).as("B 桌再点 1 瓶").isZero();
    }

    /** 退 A 桌自己的 1 瓶：钱留在 A 桌。 */
    @Test
    void theRetainedMoneyOfThePrimaryTableStaysThere() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 9, 1);
        Seat b = seat(FLOOR, 10);
        String primary = merged(a, b);
        settle(primary, 200_000L);
        voidLine(a.order(), primary, 1);

        assertThat(nextBottle(b)).as("B 桌再点 1 瓶").isEqualTo(10_000L);
        assertThat(nextBottle(a)).as("A 桌再点 1 瓶").isZero();
    }

    /** B 桌先并给中间一张、中间那张再并给 A 桌：钱仍留在 B 桌。 */
    @Test
    void theRetainedMoneyFindsItsTableThroughAMiddleBill() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 9, 1);
        String middle = bill(seat(0, 1).order());
        String primary = bill(a.order());
        mergeBills(middle, bill(b.order()));
        mergeBills(primary, middle);
        settle(primary, 210_000L);
        voidLine(b.order(), primary, 1);

        assertThat(nextBottle(a)).as("A 桌再点 1 瓶").isEqualTo(10_000L);
        assertThat(nextBottle(b)).as("B 桌再点 1 瓶").isZero();
    }

    /** 退品被驳回：B 桌的留款一起取消，下一瓶照付。 */
    @Test
    void rejectingTheReturnTakesBackTheRetainedMoneyOnTheOtherTable() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 9, 1);
        String primary = merged(a, b);
        settle(primary, 200_000L);
        String request = voidLine(b.order(), primary, 1);
        assertThat(retained()).as("前置：100 元记在 B 桌账单上").containsExactlyEntriesOf(Map.of(billOf(b), 10_000L));
        rejectVoid(request);

        assertThat(retained()).isEmpty();
        assertThat(payable(primary)).isEqualTo(200_000L);
        assertThat(nextBottle(b)).as("B 桌再点 1 瓶").isEqualTo(10_000L);
    }

    /** 主单作废并冲正，钱都退了：B 桌的留款一起撤，下一瓶照付。 */
    @Test
    void voidingThePrimaryTakesBackTheRetainedMoneyOnTheOtherTable() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 9, 1);
        String primary = merged(a, b);
        settle(primary, 200_000L);
        voidLine(b.order(), primary, 1);
        assertThat(retained()).as("前置：100 元记在 B 桌账单上").containsExactlyEntriesOf(Map.of(billOf(b), 10_000L));
        voidAndReverse(primary);

        assertThat(retained()).isEmpty();
        assertThat(nextBottle(b)).as("B 桌再点 1 瓶").isEqualTo(10_000L);
    }

    /** 合单后还没付钱就退 B 桌 1 瓶：主单仍收 2000 元，B 桌再点 1 瓶不用付。 */
    @Test
    void theRetainedMoneyStaysOnItsTableWhenTheBottleIsReturnedBeforePaying() throws Exception {
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 9, 1);
        String primary = merged(a, b);
        voidLine(b.order(), primary, 1);
        assertThat(payable(primary)).isEqualTo(200_000L);
        settle(primary, 200_000L);

        assertThat(nextBottle(a)).as("A 桌再点 1 瓶").isEqualTo(10_000L);
        assertThat(nextBottle(b)).as("B 桌再点 1 瓶").isZero();
    }

    /**
     * A 桌 1000 元、B 桌 1500 元合着付，退 B 桌 600 元商品：B 桌退 500、留 100，A 桌不受影响、能直接结账；
     * 剩余可退 1900 元，多了不行；B 桌再退 500 元已到低消，全留。
     */
    @Test
    void aRefundOfOneTableOnlyLooksAtThatTablesMinimum() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 15);
        String primary = merged(a, b);
        settle(primary, 250_000L);
        refund(primary, Map.of(billOf(b), 60_000L));

        assertThat(payable(primary)).as("主单应付").isEqualTo(200_000L);
        assertThat(refundDue()).as("实退").isEqualTo(50_000L);
        assertThat(retained()).as("留款").containsExactlyEntriesOf(Map.of(billOf(b), 10_000L));

        rejected(requestRefund(primary, Map.of(billOf(a), 95_000L, billOf(b), 100_000L)), 400, "BAR_PAYROLL_INVALID");
        refund(primary, Map.of(billOf(b), 50_000L));
        assertThat(refundDue()).as("B 桌正好到低消，不再退").isEqualTo(50_000L);
        assertThat(retained()).containsExactlyEntriesOf(Map.of(billOf(b), 60_000L));
    }

    /** 接上例：B 桌再点 1 瓶抵掉留的 100 元；A 桌再点 1 瓶照付 100 元，没有低消差额、能直接结。 */
    @Test
    void theOtherTableKeepsItsOwnProgressAfterThatRefund() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 15);
        String primary = merged(a, b);
        settle(primary, 250_000L);
        refund(primary, Map.of(billOf(b), 60_000L));

        String nextA = bill(order(a.table(), 1));
        assertThat(payable(nextA)).as("A 桌再点 1 瓶").isEqualTo(10_000L);
        settle(nextA, 10_000L);
        assertThat(nextBottle(b)).as("B 桌再点 1 瓶").isZero();
    }

    /** 一次退 A 桌 100 元、B 桌 600 元：两桌各看各的低消，A 桌全留、B 桌退 500 留 100。 */
    @Test
    void aRefundOfBothTablesIsJudgedTableByTable() throws Exception {
        allowRefunds();
        Seat a = seat(FLOOR, 10);
        Seat b = seat(FLOOR, 15);
        String primary = merged(a, b);
        settle(primary, 250_000L);
        refund(primary, Map.of(billOf(a), 10_000L, billOf(b), 60_000L));

        assertThat(refundDue()).as("实退").isEqualTo(50_000L);
        assertThat(retained()).containsExactlyInAnyOrderEntriesOf(Map.of(billOf(a), 10_000L, billOf(b), 10_000L));
    }

    /** 同一桌两张账单各 600 元合着付，低消 1000 元，两张各退 200 元：这一桌合计只能退 200 元。 */
    @Test
    void twoBillsOfOneTableShareOneMinimum() throws Exception {
        allowRefunds();
        Seat seat = seat(0, 6);
        String primary = bill(seat.order());
        String target = table(FLOOR);
        transfer(seat.session(), target);
        String other = bill(order(target, 6));
        mergeBills(primary, other);
        settle(primary, 120_000L);
        refund(primary, Map.of(primary, 20_000L, other, 20_000L));

        assertThat(refundDue()).as("实退").isEqualTo(20_000L);
        assertThat(retained().values().stream().mapToLong(Long::longValue).sum()).as("留款").isEqualTo(20_000L);
    }

    /** 1000 元拆出 400 元还没付，原单作废重开 600 元，再把那 400 元并回来一起付：同一张订单的两份各退 200 元，都到低消，400 元全留下。 */
    @Test
    void bothPartsOfOneOrderKeepTheirRetainedMoney() throws Exception {
        allowRefunds();
        String order = seat(FLOOR, 10).order();
        String original = bill(order);
        String part = split(original, 40_000L);
        settle(original, 60_000L);
        voidAndReverse(original);
        String again = bill(order);
        mergeBills(again, part);
        settle(again, 100_000L);
        long reversed = refundDue();
        refund(again, Map.of(original, 20_000L, again, 20_000L));

        assertThat(refundDue()).as("除了原单作废该退的，没有再退钱").isEqualTo(reversed);
        assertThat(retained()).as("留款").containsExactlyEntriesOf(Map.of(again, 40_000L));
    }

    /** 第 1171 条（BSM:1080「可按金额拆出子账单供客人分别付款」）：两次提交编号只差最后一位，900 元连拆两次 300 元，三张账单号各不相同、各付各的。 */
    @Test
    void splittingTwiceWithAlikeRequestKeysGivesDifferentBillNumbers() throws Exception {
        String original = bill(seat(0, 9).order());
        String key = key("split");
        String first = split(original, 30_000L, key + "1");
        String second = split(original, 30_000L, key + "2");
        for (String bill : List.of(original, first, second)) {
            settle(bill, 30_000L);
        }

        assertThat(split(original, 30_000L, key + "1")).as("第一次的编号重提").isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT bill_no) FROM bar_bills WHERE bar_id = ?", Integer.class, bar)).as("账单号").isEqualTo(3);
        assertThat(collected()).isEqualTo(90_000L);
    }

    // ── 第 1108 条（PGM:303「不会因为重试就重复扣款」）：拆合过的账单作废后，只重开还没有账单在收的那部分。每瓶 100 元，不收服务费。 ──

    /** 1000 元拆出 400 元付清，原单收了 600 元又作废：重开 600 元；再点一次还是这一张。 */
    @Test
    void onlyWhatTheSplitBillDoesNotCollectIsBilledAgain() throws Exception {
        String order = seat(0, 10).order();
        String original = bill(order);
        String part = split(original, 40_000L);
        settle(part, 40_000L);
        settle(original, 60_000L);
        voidAndReverse(original);

        String again = reissue(order).path("id").asText();
        assertThat(again).as("不是那张已付清的子单").isNotEqualTo(part);
        assertThat(payable(again)).as("重开的金额").isEqualTo(60_000L);
        assertThat(reissue(order).path("id").asText()).as("再点一次").isEqualTo(again);
        assertThat(collected()).as("子单加重开").isEqualTo(100_000L);
    }

    /** A 桌 1000 元并 B 桌 600 元，拆 700 元付清，主单剩的 900 元作废：A 桌补 300 元、B 桌重开 600 元。 */
    @Test
    void eachTableOfAMergedAndSplitBillIsBilledForItsOwnRest() throws Exception {
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        settle(split(primary, 70_000L), 70_000L);
        settle(primary, 90_000L);
        voidAndReverse(primary);

        assertThat(payable(bill(a.order()))).as("A 桌").isEqualTo(30_000L);
        assertThat(payable(bill(b.order()))).as("B 桌").isEqualTo(60_000L);
        assertThat(collected()).isEqualTo(160_000L);
    }

    /** 同上拆 1200 元：A 桌已收齐，再点回那张子单；B 桌只剩 400 元。 */
    @Test
    void aTableFullyPaidByTheSplitBillIsNotBilledAgain() throws Exception {
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        String part = split(primary, 120_000L);
        settle(part, 120_000L);
        settle(primary, 40_000L);
        voidAndReverse(primary);

        assertThat(bill(a.order())).as("A 桌").isEqualTo(part);
        assertThat(payable(bill(b.order()))).as("B 桌").isEqualTo(40_000L);
        assertThat(collected()).isEqualTo(160_000L);
    }

    /** 子单还没付也还能收：重开 600 元，子单照旧付 400 元。 */
    @Test
    void anUnpaidSplitBillStillCollectsItsPart() throws Exception {
        String order = seat(0, 10).order();
        String original = bill(order);
        String part = split(original, 40_000L);
        settle(original, 60_000L);
        voidAndReverse(original);

        assertThat(payable(bill(order))).isEqualTo(60_000L);
        settle(part, 40_000L);
        assertThat(collected()).isEqualTo(100_000L);
    }

    /** 作废的是子单、原单还在：只重开子单那 400 元。 */
    @Test
    void theVoidedSplitBillIsBilledAgainOnItsOwn() throws Exception {
        String order = seat(0, 10).order();
        String original = bill(order);
        String part = split(original, 40_000L);
        settle(original, 60_000L);
        settle(part, 40_000L);
        voidAndReverse(part);

        assertThat(payable(bill(order))).isEqualTo(40_000L);
        assertThat(collected()).isEqualTo(100_000L);
    }

    /** 作废前在原单上退过 1 瓶：10 瓶剩 9 瓶，子单收 400 元，重开 500 元。 */
    @Test
    void aBottleReturnedOnTheVoidedBillIsNotBilledAgain() throws Exception {
        String order = seat(0, 9, 1).order();
        String original = bill(order);
        split(original, 40_000L);
        voidLine(order, original, 1);
        settle(original, 50_000L);
        voidAndReverse(original);

        assertThat(payable(bill(order))).isEqualTo(50_000L);
        assertThat(collected()).isEqualTo(90_000L);
    }

    /** 那 1 瓶是在子单上退的：子单只收 300 元，重开 600 元。 */
    @Test
    void aBottleReturnedOnTheSplitBillLeavesMoreToBillAgain() throws Exception {
        String order = seat(0, 9, 1).order();
        String original = bill(order);
        String part = split(original, 40_000L);
        voidLine(order, part, 1);
        assertThat(payable(part)).as("前置：子单剩 300 元").isEqualTo(30_000L);
        settle(original, 60_000L);
        voidAndReverse(original);

        assertThat(payable(bill(order))).isEqualTo(60_000L);
        assertThat(collected()).isEqualTo(90_000L);
    }

    /** 免掉的 200 元是定下来不收的：再点生成账单还是原单，不另开。 */
    @Test
    void theWaivedAmountIsNotBilledAgain() throws Exception {
        String order = seat(0, 10).order();
        String original = bill(order);
        waive(original, 20_000L);
        settle(original, 80_000L);

        assertThat(bill(order)).isEqualTo(original);
        assertThat(collected()).isEqualTo(80_000L);
    }

    /** 开单前撤 1 瓶、按 900 元付清，撤单后来被驳回、那 100 元已另挂应收：再点还是原单，不再开 100 元。 */
    @Test
    void theRestoredBottleChargedOnThePaidBillIsNotBilledAgain() throws Exception {
        String order = seat(0, 9, 1).order();
        String request = reviewed("/api/v1/bar/orders/" + order + "/void-item", "bar.order_item_void", Map.of("idempotency_key", key("void"),
                "order_item_id", jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND quantity = 1", String.class, order),
                "reason", "客人退掉未上的酒", "return_to_stock", false)).path("id").asText();
        String original = bill(order);
        settle(original, 90_000L);
        rejectVoid(request);
        assertThat(payable(original)).as("前置：驳回后账单应付 1000 元").isEqualTo(100_000L);

        assertThat(bill(order)).isEqualTo(original);
        assertThat(collected()).isEqualTo(100_000L);
    }

    /** 本台还有 100 元留款没用：重开 600 元先抵掉，只应付 500 元，而且只抵一次。 */
    @Test
    void theRestBilledAgainStillUsesTheRetainedMoneyOnce() throws Exception {
        Seat seat = seat(10_000L, 1);
        String first = bill(seat.order());
        settle(first, 10_000L);
        voidOnlyItem(seat.order(), first);
        String order = order(seat.table(), 10);
        String original = bill(order);
        assertThat(payable(original)).as("前置：1000 元抵掉 100 元留款").isEqualTo(90_000L);
        settle(split(original, 40_000L), 40_000L);
        settle(original, 50_000L);
        voidAndReverse(original);

        assertThat(payable(bill(order))).as("重开").isEqualTo(50_000L);
        assertThat(nextBottle(seat)).as("留款只抵一次").isEqualTo(10_000L);
    }

    /** 子单加过小费，主单照样还在收 A 桌剩下的 600 元：再点生成账单还是主单，不多开。 */
    @Test
    void aTipOnTheSplitBillDoesNotBillThePrimaryPartAgain() throws Exception {
        grant("bar.bill.tip");
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        String part = split(primary, 40_000L);
        ok(send(clerk, "/api/v1/bar/bills/" + part + "/tip", Map.of("idempotency_key", key("tip"), "tip_amount_cent", 2_000)));

        assertThat(bill(a.order())).isEqualTo(primary);
        assertThat(collected()).isEqualTo(160_000L);
    }

    /** 合单拆出 700 元付清后，在主单退 A 桌 500 元的酒，主单再作废：各桌还剩 500、600 元，子单已收 700 元，只重开 400 元。 */
    @Test
    void aReturnBiggerThanTheTablesPartOnThePrimaryIsNotBilledAgain() throws Exception {
        allowRefunds();
        reopenedAfterABigReturn(seat(0, 5, 3, 2), 40_000L);
    }

    /** 同上，但 A 桌低消 1000 元，退的 500 元全留在台上、没有退钱：主单作废时留款一并撤回，照样只重开 400 元。 */
    @Test
    void aFullyRetainedReturnIsNotBilledAgainEither() throws Exception {
        allowRefunds();
        reopenedAfterABigReturn(seat(FLOOR, 5, 3, 2), 90_000L);
    }

    private void reopenedAfterABigReturn(Seat a, long primaryPayable) throws Exception {
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        String part = split(primary, 70_000L);
        settle(part, 70_000L);
        settle(primary, 90_000L);
        voidLine(a.order(), primary, 5);
        assertThat(payable(primary)).as("前置：退酒后主单应付").isEqualTo(primaryPayable);
        voidAndReverse(primary);

        assertThat(bill(a.order())).as("A 桌已由子单收齐").isEqualTo(part);
        assertThat(payable(bill(b.order()))).as("B 桌").isEqualTo(40_000L);
        assertThat(collected()).isEqualTo(110_000L);
    }

    /** 合单拆出的 1000 元全是 A 桌的，这张子单作废了、还没重开就退 A 桌 500 元的酒：主单里 B 桌的 600 元不动，重开只收 500 元；退品被驳回再补回 500 元。 */
    @Test
    void aReturnBeforeTheVoidedSplitBillIsBilledAgainLeavesTheOtherTableAlone() throws Exception {
        Seat a = seat(0, 5, 3, 2);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        String part = split(primary, 100_000L);
        voidAndReverse(part);
        String request = voidLine(a.order(), part, 5);

        assertThat(payable(primary)).as("主单应付").isEqualTo(60_000L);
        String again = bill(a.order());
        assertThat(payable(again)).as("A 桌重开").isEqualTo(50_000L);
        assertThat(collected()).isEqualTo(110_000L);
        rejectVoid(request);
        assertThat(payable(again)).as("驳回后 A 桌").isEqualTo(100_000L);
        assertThat(collected()).isEqualTo(160_000L);
    }

    /** 一桌 1000 元拆出 700 元，原单收了 300 元；子单作废、还没重开就退 500 元的酒：没有要退的钱，重开只收 200 元。 */
    @Test
    void aReturnCoveredByTheVoidedSplitBillRefundsNothing() throws Exception {
        allowRefunds();
        String order = seat(0, 5, 3, 2).order();
        String original = bill(order);
        String part = split(original, 70_000L);
        settle(original, 30_000L);
        voidAndReverse(part);
        voidLine(order, part, 5);

        assertThat(refundDue()).as("退款应付").isZero();
        assertThat(payable(bill(order))).as("重开").isEqualTo(20_000L);
        assertThat(collected()).isEqualTo(50_000L);
    }

    /** 先审后退的酒在主单上报退 500 元，批准前收着 A 桌 700 元的子单作废了：批准后主单 900 元不动，A 桌重开只差 200 元。 */
    @Test
    void anApprovedReturnTakesThePartNoBillCollectsFirst() throws Exception {
        grant("evidence.attachment.create");
        Seat a = seat(0, 5, 3, 2);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        String part = split(primary, 70_000L);
        String item = jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND quantity = 5", String.class, a.order());
        jdbc.update("UPDATE bar_order_items SET delivery_status = 'delivered', delivered_at = now() WHERE id = ?", item);
        JsonNode request = reviewed("/api/v1/bar/orders/" + a.order() + "/void-item", "bar.order_item_void", Map.of("idempotency_key", key("void"),
                "order_item_id", item, "reason", "整瓶没开，客人不要了", "reason_code", "customer_change", "return_to_stock", false, "bill_id", primary,
                "evidence_attachment_ids", List.of(upload("现场照片.jpg", "image/jpeg"), upload("现场视频.mp4", "video/mp4"))));
        assertThat(request.path("approval_mode").asText()).as("前置：先审后退").isEqualTo("approval_first");
        voidAndReverse(part);
        decideVoid(request.path("id").asText(), "approved");

        assertThat(payable(primary)).as("主单应付").isEqualTo(90_000L);
        assertThat(payable(bill(a.order()))).as("A 桌重开").isEqualTo(20_000L);
        assertThat(collected()).isEqualTo(110_000L);
    }

    /** 两个人同时点生成账单：只开出一张 600 元。 */
    @Test
    void twoRequestsAtOnceBillTheRestOnlyOnce() throws Exception {
        String order = seat(0, 10).order();
        String original = bill(order);
        settle(split(original, 40_000L), 40_000L);
        settle(original, 60_000L);
        voidAndReverse(original);

        List<CompletableFuture<String>> clicks = List.of(1, 2).stream().map(n -> CompletableFuture.supplyAsync(() -> {
            try {
                return reissue(order).path("id").asText();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        })).toList();
        assertThat(clicks.get(0).join()).as("两次点到同一张").isEqualTo(clicks.get(1).join());
        assertThat(payable(clicks.get(0).join())).isEqualTo(60_000L);
        assertThat(collected()).isEqualTo(100_000L);
    }

    /** 三桌层层合到一张（1000、600、500 元），拆 1200 元付清、又拆 300 元没付，主单作废：各桌重开加两张子单正好等于全部消费。 */
    @Test
    void theSplitBillsAndTheNewBillsAddUpToEverythingTheTablesOrdered() throws Exception {
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        Seat c = seat(0, 5);
        String middle = merged(b, c);
        String primary = bill(a.order());
        mergeBills(primary, middle);
        String paid = split(primary, 120_000L);
        settle(paid, 120_000L);
        split(primary, 30_000L);
        settle(primary, 60_000L);
        voidAndReverse(primary);

        assertThat(bill(a.order())).as("A 桌已由子单收齐").isEqualTo(paid);
        assertThat(payable(bill(b.order()))).as("B 桌").isEqualTo(10_000L);
        assertThat(payable(bill(c.order()))).as("C 桌").isEqualTo(50_000L);
        assertThat(collected()).isEqualTo(210_000L);
    }

    // ── 第 1108 条（BSM:1077「服务费按每笔账单打折、扣券之前的消费额的固定比例收取」）：重开时服务费正好补齐。包厢，出厂 10%。 ──

    /** 1000 元加服务费 100 元，拆 400 元付清，原单作废：子单那 400 元的服务费随原单退了，重开一起收，600 + 100。 */
    @Test
    void theServiceFeeOfTheSplitPartIsChargedWithTheNewBill() throws Exception {
        chargeTenPercent();
        String order = seat(0, 10).order();
        String original = bill(order);
        settle(split(original, 40_000L), 40_000L);
        settle(original, 70_000L);
        voidAndReverse(original);

        String again = bill(order);
        assertThat(payable(again)).isEqualTo(70_000L);
        assertThat(jdbc.queryForMap("SELECT amount_cent, original_base_cent FROM bar_payroll_bill_components WHERE source_bill_id = ?", again))
                .as("服务费与它的消费基数").containsEntry("amount_cent", 10_000L).containsEntry("original_base_cent", 100_000L);
        assertThat(collected()).isEqualTo(110_000L);
    }

    /** 作废的是子单：服务费本来就全在原单上收着，重开 400 元不再加收。 */
    @Test
    void theServiceFeeAlreadyOnTheOriginalBillIsNotChargedAgain() throws Exception {
        chargeTenPercent();
        String order = seat(0, 10).order();
        String original = bill(order);
        String part = split(original, 40_000L);
        settle(part, 40_000L);
        settle(original, 70_000L);
        voidAndReverse(part);

        assertThat(payable(bill(order))).isEqualTo(40_000L);
        assertThat(collected()).isEqualTo(110_000L);
    }

    /** A 桌 1000 元、B 桌 600 元合着付，拆 1200 元付清，主单作废：A 桌只差 100 元服务费，单开一张；B 桌 400 + 60。 */
    @Test
    void aTableWithOnlyTheServiceFeeLeftGetsABillForIt() throws Exception {
        chargeTenPercent();
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        settle(split(primary, 120_000L), 120_000L);
        settle(primary, 56_000L);
        voidAndReverse(primary);

        String fee = bill(a.order());
        assertThat(payable(fee)).as("A 桌").isEqualTo(10_000L);
        assertThat(payable(bill(b.order()))).as("B 桌").isEqualTo(46_000L);
        settle(fee, 10_000L);
        bill(a.order());
        assertThat(collected()).as("A 桌再点一次也不多开").isEqualTo(176_000L);
    }

    /** 同上拆 700 元：A 桌 300 + 100，B 桌 600 + 60。 */
    @Test
    void theServiceFeeIsChargedTableByTable() throws Exception {
        chargeTenPercent();
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        settle(split(primary, 70_000L), 70_000L);
        settle(primary, 106_000L);
        voidAndReverse(primary);

        assertThat(payable(bill(a.order()))).as("A 桌").isEqualTo(40_000L);
        assertThat(payable(bill(b.order()))).as("B 桌").isEqualTo(66_000L);
        assertThat(collected()).isEqualTo(176_000L);
    }

    /** 散台不收服务费：A 桌已由子单收齐，再点回那张子单，不多开。 */
    @Test
    void aLooseTableHasNoServiceFeeLeftToBill() throws Exception {
        chargeTenPercent();
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id IN (?, ?)", a.table(), b.table());
        String primary = merged(a, b);
        String part = split(primary, 120_000L);
        settle(part, 120_000L);
        settle(primary, 40_000L);
        voidAndReverse(primary);

        assertThat(bill(a.order())).as("A 桌").isEqualTo(part);
        assertThat(payable(bill(b.order()))).as("B 桌").isEqualTo(40_000L);
        assertThat(collected()).isEqualTo(160_000L);
    }

    /** 服务费已随原单收全：不能在拆出来的子单上、也不能在合并后的主单上再加一次。 */
    @Test
    void theServiceFeeCannotBeAddedTwiceOnSplitOrMergedBills() throws Exception {
        chargeTenPercent();
        String original = bill(seat(0, 10).order());
        rejected(addServiceFee(split(original, 40_000L), 4_000L), 409, "BAR_SERVICE_FEE_RULE_MISMATCH");
        String primary = merged(seat(0, 10), seat(0, 6));
        rejected(addServiceFee(primary, 6_000L), 409, "BAR_SERVICE_FEE_RULE_MISMATCH");
    }

    // ── 第 1172 条（BSM:1077「服务费按每笔账单打折、扣券之前的消费额的固定比例收取」）：退品被驳回，恢复的消费照样补服务费。包厢，出厂 10%。 ──

    /** 1000 元先撤 100 元再开账单，收 900 + 90，拆出 400 元；驳回后 100 元加回来，服务费也从 90 补到 100。 */
    @Test
    void theRestoredItemOfASplitBillBringsItsServiceFee() throws Exception {
        chargeTenPercent();
        String order = seat(0, 9, 1).order();
        String request = voidLine(order, null, 1);
        String original = bill(order);
        String part = split(original, 40_000L);
        assertThat(payable(original) + payable(part)).as("前置").isEqualTo(99_000L);
        rejectVoid(request);

        assertThat(collected()).as("1000 元加服务费 100 元").isEqualTo(110_000L);
    }

    /** 甲桌 1000 元、乙桌先撤 100 元只开 500 元，合着付：驳回后乙桌的 100 元和它的 10 元服务费都加在主单上，服务费记在乙桌名下。 */
    @Test
    void theRestoredItemOfAMergedTableBringsItsServiceFee() throws Exception {
        chargeTenPercent();
        Seat a = seat(0, 10);
        Seat b = seat(0, 5, 1);
        String request = voidLine(b.order(), null, 1);
        String primary = merged(a, b);
        assertThat(payable(primary)).as("前置").isEqualTo(165_000L);
        rejectVoid(request);

        assertThat(payable(primary)).isEqualTo(176_000L);
        assertThat(fees()).as("两桌的服务费").containsExactlyInAnyOrderEntriesOf(Map.of(billOf(a), 10_000L, billOf(b), 6_000L));
        assertThat(jdbc.queryForList("SELECT DISTINCT collection_bill_id FROM bar_payroll_bill_components WHERE merchant_id = ?", String.class, bar))
                .as("都在主单上收").containsExactly(primary);
    }

    /** 同上，付清、关台后办报酬月结：收到的 160 元服务费按各桌原账单发 100、60 元，不挂待结。 */
    @Test
    void theServiceFeeOfTheRestoredItemIsPaidOutWithTheMonth() throws Exception {
        chargeTenPercent();
        jdbc.update("INSERT INTO bar_payroll_rules(id,rule_kind,project_id,merchant_id,effective_from,version,rule_json,reason,status,platform_company_id,created_by)"
                + " VALUES(?,'allocation',?,?,'2020-01-01','V0.01',?::jsonb,'当班的都分','approved',?,'usr_dep')", "bpr_share_" + s, project, bar,
                json.writeValueAsString(new BarPayrollRequests.RuleValues(null, null, null, 0, 0, 5_000,
                        List.of(new BarPayrollRequests.Participant(clerkId, 1, "actual_shift_fraction", company)))), company);
        onDuty();
        Seat a = seat(0, 10);
        Seat b = seat(0, 5, 1);
        String request = voidLine(b.order(), null, 1);
        String primary = merged(a, b);
        rejectVoid(request);
        settle(primary, 176_000L);
        ok(close(a.session()));
        ok(close(b.session()));

        assertThat(monthlyServicePay()).allSatisfy(run -> assertThat(run.path("unresolved_sources")).isEmpty())
                .extracting(run -> run.path("payable_service_fee_cent").asLong()).as("甲桌、乙桌").containsExactlyInAnyOrder(10_000L, 6_000L);
    }

    /** 同上，甲桌是散台：散台不收服务费，只给乙桌补 10 元。 */
    @Test
    void onlyTheTableWithServiceFeeGetsMore() throws Exception {
        chargeTenPercent();
        Seat a = seat(0, 10);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id = ?", a.table());
        Seat b = seat(0, 5, 1);
        String request = voidLine(b.order(), null, 1);
        String primary = merged(a, b);
        rejectVoid(request);

        assertThat(payable(primary)).isEqualTo(166_000L);
        assertThat(fees()).containsExactlyEntriesOf(Map.of(billOf(b), 6_000L));
    }

    /** 散台的退品被驳回，不会冒出服务费。 */
    @Test
    void theRestoredItemOfALooseTableHasNoServiceFee() throws Exception {
        chargeTenPercent();
        Seat seat = seat(0, 9, 1);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id = ?", seat.table());
        String request = voidLine(seat.order(), null, 1);
        String original = bill(seat.order());
        split(original, 40_000L);
        rejectVoid(request);

        assertThat(collected()).isEqualTo(100_000L);
        assertThat(fees()).isEmpty();
    }

    /** 合单以后给乙桌加小费：小费记在乙桌名下、在主单上收，补服务费的改动不影响它。 */
    @Test
    void theTipOfAMergedTableStaysWithThatTable() throws Exception {
        grant("bar.bill.tip");
        Seat a = seat(0, 10);
        Seat b = seat(0, 6);
        String primary = merged(a, b);
        ok(send(clerk, "/api/v1/bar/bills/" + primary + "/tip", Map.of("idempotency_key", key("tip"), "tip_amount_cent", 5_000, "source_bill_id", billOf(b))));

        assertThat(jdbc.queryForMap("SELECT source_bill_id, collection_bill_id, amount_cent FROM bar_payroll_bill_components WHERE merchant_id = ?", bar))
                .containsEntry("source_bill_id", billOf(b)).containsEntry("collection_bill_id", primary).containsEntry("amount_cent", 5_000L);
        assertThat(jdbc.queryForList("SELECT collection_bill_id FROM bar_payroll_collection_links WHERE source_bill_id = ? AND active", String.class, billOf(b)))
                .as("乙桌仍只在主单上收").containsExactly(primary);
    }

    /** 每张客人原账单名下的服务费。 */
    private Map<String, Long> fees() {
        Map<String, Long> fees = new java.util.TreeMap<>();
        jdbc.query("SELECT source_bill_id, sum(amount_cent) AS amount FROM bar_payroll_bill_components WHERE merchant_id = ? AND component_type = 'service_fee'"
                + " GROUP BY source_bill_id", rs -> { fees.put(rs.getString("source_bill_id"), rs.getLong("amount")); }, bar);
        return fees;
    }

    private org.springframework.mock.web.MockHttpServletResponse addServiceFee(String bill, long amountCent) throws Exception {
        return resent("/api/v1/bar/bills/" + bill + "/adjustments", "bar.bill_waiver", Map.of("idempotency_key", key("fee"),
                "adjustment_type", "service_fee", "amount_cent", amountCent, "reason", "补收服务费", "evidence_attachment_ids", List.of("att_" + s)));
    }

    private JsonNode reissue(String order) throws Exception {
        return ok(send(clerk, "/api/v1/bar/orders/" + order + "/bill", Map.of("idempotency_key", key("bill"))));
    }

    /** 低消 1000 元。 */
    private static final long FLOOR = 100_000L;

    /** 开台点好首单，再换到低消 minCent 的包厢。 */
    private Seat moved(int bottles, long minCent) throws Exception {
        Seat seat = seat(0, bottles);
        String target = table(minCent);
        transfer(seat.session(), target);
        return new Seat(target, seat.reservation(), seat.session(), seat.order());
    }

    /** 两桌的账单并成一张，返回收款的那张（A 桌的）。 */
    private String merged(Seat a, Seat b) throws Exception {
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        return primary;
    }

    /** 这一桌再点 1 瓶，这张单要收多少。 */
    private long nextBottle(Seat seat) throws Exception {
        return payable(bill(order(seat.table(), 1)));
    }

    private String billOf(Seat seat) {
        return jdbc.queryForObject("SELECT id FROM bar_bills WHERE order_id = ?", String.class, seat.order());
    }

    /** 每张账单名下补足的低消差额。 */
    private Map<String, Long> toppedUp() {
        return applied("min_spend_top_up");
    }

    /** 退掉这张订单唯一的一条明细，钱算在 bill 上。 */
    private void voidOnlyItem(String order, String bill) throws Exception {
        reviewed("/api/v1/bar/orders/" + order + "/void-item", "bar.order_item_void", Map.of("idempotency_key", key("void"),
                "order_item_id", jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ?", String.class, order),
                "reason", "客人退掉未上的酒", "return_to_stock", false, "bill_id", bill));
    }
}
