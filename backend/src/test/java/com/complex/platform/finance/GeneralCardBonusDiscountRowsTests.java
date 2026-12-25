package com.complex.platform.finance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.finance.GeneralCardBonusDiscountRows.BillEvent;
import com.complex.platform.finance.GeneralCardBonusDiscountRows.Makeup;
import com.complex.platform.finance.GeneralCardBonusDiscountRows.Replay;
import com.complex.platform.finance.GeneralCardBonusDiscountRows.Txn;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 第十八批 DQ 段第 621 条 621-R1（看-11「这个应该是逐笔打折。退款的时候则即为本金先扣，剩余赠金。」；控制席已定细节「充 1000 送 200，花 300、500、400，进基数
 * 250、416.67、333.33」「按消费那一刻卡内本金与赠送金的占比折」「消费退款：按那一笔当初的折扣比例冲减基数」「没花出去的赠送金作废，此前因它少算的基数在退卡当期
 * 补回」；看十一报告「只从商品款里减、减到 0 为止，服务费和小费不受影响」）：通用卡流水重放与整单净额的纯函数验算（不起 Spring）。流水金额照 StoredValueService：
 * 先扣本金后扣赠送金，消费、退卡带负号，消费退款先回赠送金后回本金。
 */
class GeneralCardBonusDiscountRowsTests {

    private final List<Txn> txns = new ArrayList<>();

    /** 充 1000 送 200，花 300、500、400：折扣 50、83.33、66.67（基数 250、416.67、333.33）。 */
    @Test
    void eachSpendIsDiscountedAtTheBonusShareOfThatMoment() {
        topup(100_000L, 20_000L, 120_000L);
        String a = consume(-30_000L, 0L, 90_000L);
        String b = consume(-50_000L, 0L, 40_000L);
        String c = consume(-40_000L, -20_000L, 0L);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(List.of(replay.discounts().get(a), replay.discounts().get(b), replay.discounts().get(c))).containsExactly(5_000L, 8_333L, 6_667L);
        assertThat(replay.makeups()).isEmpty();
    }

    /** 看十一报告例 3：先买票 1000 再到酒吧花 200，酒吧那笔折 33.33、进基数 166.67。 */
    @Test
    void ticketSpendUsesUpTheSameBonus() {
        topup(100_000L, 20_000L, 120_000L);
        String ticket = consume(-100_000L, 0L, 20_000L);
        String bar = consume(-20_000L, -20_000L, 0L);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(List.of(replay.discounts().get(ticket), replay.discounts().get(bar))).containsExactly(16_667L, 3_333L);
    }

    /** 只花 800 就退卡（退清本金、赠送金作废）：折了 133.33、一分赠送金都没用，退卡当期补回 133.33。 */
    @Test
    void cardRefundMakesUpTheWholeDiscountWhenNoBonusWasUsed() {
        topup(100_000L, 20_000L, 120_000L);
        String spend = consume(-80_000L, 0L, 40_000L);
        String refund = closeByRefund(-20_000L, 20_000L, 20_000L);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(replay.discounts().get(spend)).isEqualTo(13_333L);
        assertThat(replay.makeups()).containsExactly(new Makeup(refund, spend, at(refund), 13_333L));
    }

    /** 酒吧 300＋买票 500 后退卡：补回总额 133.33，按各笔当初的折扣分，酒吧那笔分 50；再把这 300 退回已关的卡：冲回 50、补回差额 −50，净 0。 */
    @Test
    void makeupIsSplitByEachSpendsDiscountAndARefundToTheClosedCardNetsItOut() {
        topup(100_000L, 20_000L, 120_000L);
        String bar = consume(-30_000L, 0L, 90_000L);
        String ticket = consume(-50_000L, 0L, 40_000L);
        String refund = closeByRefund(-20_000L, 20_000L, 20_000L);
        String back = add("consume_reversal", 30_000L, 0L, 0L, "barsvrev_adj_0", bar);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(replay.makeups()).containsExactly(new Makeup(refund, bar, at(refund), 5_000L), new Makeup(refund, ticket, at(refund), 8_333L),
                new Makeup(back, bar, at(back), -5_000L));
        assertThat(replay.reversalsByKey()).containsEntry("barsvrev_adj_0", 5_000L);
    }

    /** 会员注销放弃余额（svwaive_）同样关卡：只花 800 的，补回 133.33。 */
    @Test
    void waiverOnDeregistrationAlsoClosesTheCard() {
        topup(100_000L, 20_000L, 120_000L);
        String spend = consume(-80_000L, 0L, 40_000L);
        String waive = add("adjust", -40_000L, -20_000L, 0L, "svwaive_acc", null);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(replay.makeups()).containsExactly(new Makeup(waive, spend, at(waive), 13_333L));
    }

    /** 关卡后柜台再充值复开再消费：从新充值起算（充 500 送 100，花 300 折 50），不再出补回。 */
    @Test
    void reopenedCardStartsANewRound() {
        topup(100_000L, 20_000L, 120_000L);
        consume(-80_000L, 0L, 40_000L);
        closeByRefund(-20_000L, 20_000L, 20_000L);
        topup(50_000L, 10_000L, 60_000L);
        String again = consume(-30_000L, 0L, 30_000L);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(replay.discounts().get(again)).isEqualTo(5_000L);
        assertThat(replay.makeups()).hasSize(1);
    }

    /** 第 1184 条（BSM:833 录错手机号更正）：退卡关卡后，更正转进来的正调整流水同柜台再充值一样另起一轮（转入 500 送 100，花 300 折 50），已出的补回不变。 */
    @Test
    void correctionMovedIntoAClosedCardStartsANewRound() {
        topup(100_000L, 20_000L, 120_000L);
        consume(-80_000L, 0L, 40_000L);
        closeByRefund(-20_000L, 20_000L, 20_000L);
        add("adjust", 60_000L, 10_000L, 60_000L, "svctr_1|in", null);
        String again = consume(-30_000L, 0L, 30_000L);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(replay.discounts().get(again)).isEqualTo(5_000L);
        assertThat(replay.makeups()).hasSize(1);
    }

    /** 退品回冲 60 后又被驳回扣回（负向 consume_reversal）：冲回先 +10 后 −10，已记折扣复原，之后退卡补回仍是整笔 50。 */
    @Test
    void rejectedRefundRestoresTheDiscount() {
        topup(100_000L, 20_000L, 120_000L);
        String spend = consume(-30_000L, 0L, 90_000L);
        add("consume_reversal", 6_000L, 0L, 96_000L, "barsvrev_adj_0", spend);
        add("consume_reversal", -6_000L, 0L, 90_000L, "barsvund_rej_0", spend);
        String refund = closeByRefund(-70_000L, 20_000L, 20_000L);
        Replay replay = GeneralCardBonusDiscountRows.replay(txns);
        assertThat(replay.reversalsByKey()).containsEntry("barsvrev_adj_0", 1_000L).containsEntry("barsvund_rej_0", -1_000L);
        assertThat(replay.makeups()).containsExactly(new Makeup(refund, spend, at(refund), 5_000L));
    }

    /** 整单净额：商品 100＋小费 100 全刷卡折 33.33，全压在商品上，商品记 66.67。 */
    @Test
    void wholeBillDiscountComesOutOfGoods() {
        assertThat(GeneralCardBonusDiscountRows.billNet(10_000L, 3_333L, List.of()).saleCent()).isEqualTo(6_667L);
    }

    /** 折扣超过商品款：商品 10、折 18.33，商品记 0；之后退这 10 元商品回卡（冲回折扣 1.67），净额停在 0，不出行。 */
    @Test
    void billDiscountedToZeroStaysZeroWhenItsGoodsAreRefunded() {
        var net = GeneralCardBonusDiscountRows.billNet(1_000L, 1_833L, List.of(event(1_000L, 167L)));
        assertThat(net.saleCent()).isZero();
        assertThat(net.eventCents()).containsExactly(0L);
    }

    /** 先刷卡 240（折 40）再补现金 60，退 120 时先退现金 60、再回卡 60（冲回 10）：基数 260 后减 110，余 150。 */
    @Test
    void refundTakesBackOnlyTheCardPartsDiscount() {
        var net = GeneralCardBonusDiscountRows.billNet(30_000L, 4_000L, List.of(event(12_000L, 1_000L)));
        assertThat(net.saleCent()).isEqualTo(26_000L);
        assertThat(net.eventCents()).containsExactly(-11_000L);
    }

    /** 刷卡 300（折 50），退品 60 回卡（冲回 10），之后驳回扣回：250 → 200 → 250。 */
    @Test
    void rejectedRefundAddsTheDiscountBack() {
        var net = GeneralCardBonusDiscountRows.billNet(30_000L, 5_000L, List.of(event(6_000L, 1_000L), event(-6_000L, -1_000L)));
        assertThat(net.saleCent()).isEqualTo(25_000L);
        assertThat(net.eventCents()).containsExactly(-5_000L, 5_000L);
    }

    private void topup(long principal, long bonus, long balanceAfter) {
        add("topup", principal + bonus, bonus, balanceAfter, "topup_" + txns.size(), null);
    }

    private String consume(long amount, long bonus, long balanceAfter) {
        return add("consume", amount, bonus, balanceAfter, "barsv_" + txns.size(), null);
    }

    /** 通用卡退卡：退清本金（流水余额含未作废的赠送金），随后一条 |bonus_void 赠送金作废。 */
    private String closeByRefund(long principal, long bonusLeft, long balanceAfter) {
        String refund = add("refund", principal, 0L, balanceAfter, "close", null);
        add("adjust", -bonusLeft, -bonusLeft, 0L, "close|bonus_void", null);
        return refund;
    }

    private String add(String type, long amount, long bonus, long balanceAfter, String key, String original) {
        String id = "t" + (100 + txns.size());
        txns.add(new Txn(id, type, amount, bonus, balanceAfter, key, original, Instant.parse("2026-11-01T00:00:00Z").plusSeconds(txns.size())));
        return id;
    }

    private Instant at(String id) {
        return txns.stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow().at();
    }

    private static BillEvent event(long goods, long discount) {
        return new BillEvent("bar_goods_refund", "adj" + goods, Instant.parse("2026-11-02T00:00:00Z").plusSeconds(goods), goods, discount);
    }
}
