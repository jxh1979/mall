package com.complex.platform.finance;

// 文件版本：V0.01

import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.bar.BarRevenueSourceService;
import com.complex.platform.bar.BarRevenueSourceService.CollectionRevenue;
import com.complex.platform.bar.BarRevenueSourceService.GoodsRefund;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.finance.FinanceRepository.TurnoverSourceRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 第十八批 DQ 段第 621 条（看-11「赠送金额，我理解应该是反算成折扣的。」「这个应该是逐笔打折。退款的时候则即为本金先扣，剩余赠金。」；看十一报告「只从商品款里减、
 * 减到 0 为止，服务费和小费不受影响」；规矩 15「只影响酒吧抽成基数」；ENUM:86；ENUM:257「在退款发生的当期生成冲正，不回改历史月份」；追-180「补按当月档」）：
 * 酒吧营业额抽成基数里，综合体通用卡付的款按赠送金折扣。分红、看板、通用卡结算款都不用本类，照旧全额。
 *
 * <p>621-R1 {@link #replay}：一张通用卡的流水按时点逐笔重放（StoredValueService 照旧先扣本金后扣赠送金，流水只记实扣数，折扣另算）。每笔消费按消费那一刻卡内
 * 赠送金占比折：d＝本笔额 × 虚拟赠送余额 ÷ 消费前余额（买票等非酒吧消费照算，用掉同一份赠送）；消费退款（含退品驳回的负向扣回）按那一笔当初的折扣比例冲回；
 * 退卡、拉黑或注销、放弃余额即关卡，此前因赠送金少算的基数（已记折扣−实际用掉的赠送金）按各笔当初的折扣分回各笔消费，记关卡当期；关卡后再充值从新一轮算。</p>
 *
 * <p>621-R2 {@link #load}：本店整单的抽成基数＝max(0, 商品款−本单仍有效的通用卡收款各自分得的折扣)，整单折扣全从商品款里减、减到 0 为止，服务费、小费照付员工；
 * 留存收款（第十八批裁决 45）按留存额分摊原折扣。之后的事件逐件改净额、出差额行：退款减所退商品款、折扣减退回卡上那部分的冲回（现金等其他渠道退的不带折扣）；
 * 退品驳回追回同口径加回；关卡补回减折扣（kind＝{@value #MAKEUP_KIND}，作当期普通行，不留快照、不跨期冲）。折到 0 的单之后退商品，净额停在 0、不出行，
 * 不冲当初没收的抽成。</p>
 */
final class GeneralCardBonusDiscountRows {

    static final String MAKEUP_KIND = "bar_bonus_discount_makeup";

    private GeneralCardBonusDiscountRows() {
    }

    /** 一笔通用卡储值流水：amountCent、bonusCent 带方向（消费为负），balanceAfterCent 为本笔后余额，originalId 为回冲所指的原消费。 */
    record Txn(String id, String type, long amountCent, long bonusCent, long balanceAfterCent, String key, String originalId, Instant at) {
    }

    /** 补回：txnId 那笔流水（关卡，或关卡后又有回冲）使消费 consumeId 的补回额变动 cent。 */
    record Makeup(String txnId, String consumeId, Instant at, long cent) {
    }

    /** 一张卡重放的结果：各消费的折扣、各回冲流水（按幂等键）冲回的折扣（驳回扣回为负）、补回事件。 */
    record Replay(Map<String, Long> discounts, Map<String, Long> reversalsByKey, List<Makeup> makeups) {
    }

    /** 账单上的一件事：goodsCent＝商品款减少额（驳回追回为负），discountCent＝折扣减少额（冲回、补回为正，驳回回加为负）。 */
    record BillEvent(String kind, String id, Instant at, long goodsCent, long discountCent) {
    }

    /** 一张账单的抽成基数：saleCent 为整单初始净额，eventCents 与按时点排好的事件一一对应，为各事件带来的净额变动。 */
    record BillNet(long saleCent, List<Long> eventCents) {
    }

    /** load 的结果：整单行与退款行按账单号、调整号换成折后金额，补回行另出；不涉通用卡折扣的照原值。 */
    record Rows(Map<String, Long> sales, Map<String, Long> refunds, List<TurnoverSourceRow> makeups) {
        long saleNet(CollectionRevenue row) {
            return sales.getOrDefault(row.billId(), row.goodsRevenueCent());
        }

        long refundRow(GoodsRefund row) {
            return refunds.getOrDefault(row.adjustmentId(), Math.negateExact(row.amountCent()));
        }
    }

    private record Link(String billId, long settlementCent, String consumeId, String accountId, long consumeCent) {
    }

    static Replay replay(List<Txn> txns) {
        Map<String, Long> discounts = new HashMap<>();
        Map<String, Long> spent = new HashMap<>();
        Map<String, Long> reversed = new HashMap<>();
        Map<String, Long> reversalsByKey = new HashMap<>();
        Map<String, Long> round = new LinkedHashMap<>();
        Map<String, Long> madeUp = new HashMap<>();
        List<Makeup> makeups = new ArrayList<>();
        long bonus = 0L;
        long sumDiscount = 0L;
        long usedBonus = 0L;
        boolean closed = false;
        for (Txn t : txns.stream().sorted(Comparator.comparing(Txn::at).thenComparing(Txn::id)).toList()) {
            switch (t.type()) {
                case "topup" -> {
                    if (closed) {
                        // 关卡后柜台再充值复开：从新一轮算，已出的补回不动。
                        bonus = 0L;
                        sumDiscount = 0L;
                        usedBonus = 0L;
                        round.clear();
                        closed = false;
                    }
                    bonus += t.bonusCent();
                }
                case "consume" -> {
                    long amount = -t.amountCent();
                    long discount = MoneyRounding.prorate(amount, bonus, t.balanceAfterCent() + amount);
                    bonus -= discount;
                    sumDiscount += discount;
                    usedBonus -= t.bonusCent();
                    discounts.put(t.id(), discount);
                    spent.put(t.id(), amount);
                    round.put(t.id(), discount);
                }
                case "consume_reversal" -> {
                    long delta = 0L;
                    Long discount = discounts.get(t.originalId());
                    if (discount != null) {
                        long before = reversed.getOrDefault(t.originalId(), 0L);
                        long after = before + t.amountCent();
                        reversed.put(t.originalId(), after);
                        long amount = spent.get(t.originalId());
                        delta = MoneyRounding.prorate(discount, after, amount) - MoneyRounding.prorate(discount, before, amount);
                        if (round.containsKey(t.originalId())) {
                            round.merge(t.originalId(), -delta, Long::sum);
                            sumDiscount -= delta;
                            usedBonus -= t.bonusCent();
                        }
                        if (!closed) {
                            bonus += delta;
                        }
                    }
                    if (t.key() != null) {
                        reversalsByKey.put(t.key(), delta);
                    }
                }
                // 三处「|bonus_void」（退卡、关卡后的消费退款、拉黑或默认注销）与放弃余额 svwaive_ 都是关卡；其余 adjust 是柜台充值撤销，赠送随之减。
                case "adjust" -> {
                    if (t.key() != null && (t.key().endsWith("|bonus_void") || t.key().startsWith("svwaive_"))) {
                        closed = true;
                        bonus = 0L;
                    } else {
                        bonus += t.bonusCent();
                    }
                }
                // 通用卡退卡一次退清本金、必关卡（操作员裁决 2026-10-20 第三轮第 7 条）。
                case "refund" -> {
                    closed = true;
                    bonus = 0L;
                }
                default -> {
                }
            }
            if (closed) {
                long total = sumDiscount - usedBonus;
                for (Map.Entry<String, Long> consume : round.entrySet()) {
                    long target = sumDiscount == 0L ? 0L : MoneyRounding.prorate(consume.getValue(), total, sumDiscount);
                    long diff = target - madeUp.getOrDefault(consume.getKey(), 0L);
                    if (diff != 0L) {
                        madeUp.put(consume.getKey(), target);
                        makeups.add(new Makeup(t.id(), consume.getKey(), t.at(), diff));
                    }
                }
            }
        }
        return new Replay(discounts, reversalsByKey, makeups);
    }

    static BillNet billNet(long goodsCent, long discountCent, List<BillEvent> events) {
        long goods = goodsCent;
        long discount = discountCent;
        long net = Math.max(0L, goods - discount);
        long sale = net;
        List<Long> cents = new ArrayList<>();
        for (BillEvent event : events) {
            goods -= event.goodsCent();
            discount -= event.discountCent();
            long next = Math.max(0L, goods - discount);
            cents.add(next - net);
            net = next;
        }
        return new BillNet(sale, cents);
    }

    static Rows load(NamedParameterJdbcTemplate jdbc, BarRevenueSourceService sources, String merchantId, Instant fromInclusive,
            Instant toExclusive, List<CollectionRevenue> collections, List<GoodsRefund> refunds) {
        // ponytail: 本店全部历史上仍有效的通用卡收款都取、相关卡全部重放；量大再按本窗涉及的账单与卡收窄。
        List<Link> links = jdbc.query(LINKS, new MapSqlParameterSource()
                .addValue("merchant_id", merchantId)
                .addValue("to_exclusive", timestampWithTimeZone(toExclusive)), (rs, n) -> new Link(rs.getString("bill_id"),
                rs.getLong("settlement_amount_cent"), rs.getString("consume_id"), rs.getString("account_id"), rs.getLong("consume_cent")));
        if (links.isEmpty()) {
            return new Rows(Map.of(), Map.of(), List.of());
        }
        Map<String, List<Txn>> cards = new HashMap<>();
        jdbc.query(TXNS, new MapSqlParameterSource()
                .addValue("accounts", links.stream().map(Link::accountId).distinct().toList())
                .addValue("to_exclusive", timestampWithTimeZone(toExclusive)), rs -> {
            cards.computeIfAbsent(rs.getString("account_id"), k -> new ArrayList<>()).add(new Txn(rs.getString("id"), rs.getString("txn_type"),
                    rs.getLong("amount_cent"), rs.getLong("bonus_cent"), rs.getLong("balance_after_cent"), rs.getString("idempotency_key"),
                    rs.getString("original_txn_id"), rs.getTimestamp("created_at").toInstant()));
        });
        Map<String, Long> discounts = new HashMap<>();
        Map<String, Long> reversalsByKey = new HashMap<>();
        Map<String, List<Makeup>> makeupsByConsume = new HashMap<>();
        for (List<Txn> txns : cards.values()) {
            Replay replay = replay(txns);
            discounts.putAll(replay.discounts());
            reversalsByKey.putAll(replay.reversalsByKey());
            replay.makeups().forEach(m -> makeupsByConsume.computeIfAbsent(m.consumeId(), k -> new ArrayList<>()).add(m));
        }
        Map<String, Long> billDiscounts = new HashMap<>();
        Map<String, Map<String, BillEvent>> billMakeups = new HashMap<>();
        for (Link link : links) {
            billDiscounts.merge(link.billId(), MoneyRounding.prorate(discounts.getOrDefault(link.consumeId(), 0L), link.settlementCent(),
                    link.consumeCent()), Long::sum);
            for (Makeup m : makeupsByConsume.getOrDefault(link.consumeId(), List.of())) {
                String id = link.accountId() + "|" + m.txnId() + "|" + link.billId();
                billMakeups.computeIfAbsent(link.billId(), k -> new LinkedHashMap<>()).merge(id, new BillEvent(MAKEUP_KIND, id, m.at(), 0L, m.cent()),
                        (a, b) -> new BillEvent(MAKEUP_KIND, id, a.at(), 0L, a.discountCent() + b.discountCent()));
            }
        }
        Map<String, Long> goods = new HashMap<>();
        for (CollectionRevenue row : collections) {
            if (row.goodsRevenueCent() != null && billDiscounts.containsKey(row.billId())) {
                goods.put(row.billId(), row.goodsRevenueCent());
            }
        }
        List<GoodsRefund> billRefunds = new ArrayList<>(refunds.stream().filter(r -> billDiscounts.containsKey(r.billId())).toList());
        // 本窗有退款或补回、原单在本窗之前结清的：取原单商品款与本窗之前的退款，只推进状态、不出行。
        Set<String> earlier = new HashSet<>();
        billRefunds.forEach(r -> earlier.add(r.billId()));
        billMakeups.forEach((bill, events) -> {
            if (events.values().stream().anyMatch(e -> !e.at().isBefore(fromInclusive))) {
                earlier.add(bill);
            }
        });
        earlier.removeAll(goods.keySet());
        if (!earlier.isEmpty()) {
            // ponytail: 本店历史整单与退款全取再按单筛，量大再按单号取。
            for (CollectionRevenue row : sources.completedCollections(merchantId, Instant.EPOCH, fromInclusive)) {
                if (row.goodsRevenueCent() != null && earlier.contains(row.billId())) {
                    goods.put(row.billId(), row.goodsRevenueCent());
                }
            }
            for (GoodsRefund row : sources.completedGoodsRefunds(merchantId, Instant.EPOCH, fromInclusive)) {
                if (row.amountCent() != null && earlier.contains(row.billId())) {
                    billRefunds.add(row);
                }
            }
        }
        List<String> rejects = billRefunds.stream().filter(r -> r.amountCent() < 0).map(GoodsRefund::adjustmentId).toList();
        Map<String, String> rejected = new HashMap<>();
        if (!rejects.isEmpty()) {
            jdbc.query(REJECTED_REFUNDS, new MapSqlParameterSource("ids", rejects),
                    rs -> {
                        rejected.put(rs.getString("id"), rs.getString("refund_id"));
                    });
        }
        Map<String, List<BillEvent>> events = new HashMap<>();
        billMakeups.forEach((bill, made) -> events.computeIfAbsent(bill, k -> new ArrayList<>()).addAll(made.values()));
        for (GoodsRefund r : billRefunds) {
            long discount = r.amountCent() >= 0 ? cardReversal(reversalsByKey, r.adjustmentId())
                    : -cardReversal(reversalsByKey, rejected.get(r.adjustmentId()));
            events.computeIfAbsent(r.billId(), k -> new ArrayList<>())
                    .add(new BillEvent("bar_goods_refund", r.adjustmentId(), r.completedAt(), r.amountCent(), discount));
        }
        Map<String, Long> sales = new HashMap<>();
        Map<String, Long> refundRows = new HashMap<>();
        List<TurnoverSourceRow> makeupRows = new ArrayList<>();
        for (Map.Entry<String, Long> bill : goods.entrySet()) {
            List<BillEvent> list = events.getOrDefault(bill.getKey(), List.of()).stream()
                    .sorted(Comparator.comparing(BillEvent::at).thenComparing(BillEvent::id)).toList();
            long discount = billDiscounts.get(bill.getKey());
            if (discount == 0L && list.stream().allMatch(e -> e.discountCent() == 0L)) {
                continue;
            }
            BillNet net = billNet(bill.getValue(), discount, list);
            sales.put(bill.getKey(), net.saleCent());
            for (int i = 0; i < list.size(); i++) {
                BillEvent e = list.get(i);
                long cent = net.eventCents().get(i);
                if (e.at().isBefore(fromInclusive)) {
                    continue;
                }
                if (MAKEUP_KIND.equals(e.kind())) {
                    if (cent != 0L) {
                        makeupRows.add(new TurnoverSourceRow(MAKEUP_KIND, e.id(), e.at(), null, cent, null, null));
                    }
                } else {
                    refundRows.put(e.id(), cent);
                }
            }
        }
        return new Rows(sales, refundRows, makeupRows);
    }

    /** 一次退款回到通用卡上那几笔（barsvrev_<调整号>_<序>，同 FinanceBarReceivableLedgerService）冲回的折扣合计。 */
    private static long cardReversal(Map<String, Long> reversalsByKey, String adjustmentId) {
        long sum = 0L;
        for (int seq = 0; adjustmentId != null && reversalsByKey.containsKey("barsvrev_" + adjustmentId + "_" + seq); seq++) {
            sum += reversalsByKey.get("barsvrev_" + adjustmentId + "_" + seq);
        }
        return sum;
    }

    /**
     * 本店账单上仍有效的通用卡收款（储值结算 settle_<键> 对消费 barsv_<键>；留存流水 settle_kept_ 按 md5 连回原结算，第十八批裁决 45），只取综合体通用卡
     * （商户级卡不折，规矩 15、判-7）。
     */
    private static final String LINKS = """
            SELECT s.bill_id, s.settlement_amount_cent, c.id consume_id, c.account_id, -c.amount_cent consume_cent
              FROM bar_bill_settlements s
              JOIN bar_bills b ON b.id = s.bill_id
              LEFT JOIN bar_bill_settlements o ON starts_with(s.id, 'settle_kept_') AND o.bill_id = s.bill_id AND s.id = 'settle_kept_' || md5(o.id)
              JOIN customer_stored_value_transactions c ON c.txn_type = 'consume' AND c.idempotency_key = 'barsv_' || substr(COALESCE(o.id, s.id), 8)
              JOIN customer_stored_value_accounts a ON a.id = c.account_id AND a.merchant_id IS NULL
             WHERE b.merchant_id = :merchant_id AND s.settle_channel = 'stored_value' AND NOT s.reversed AND s.settled_at < :to_exclusive
            """;

    private static final String TXNS = """
            SELECT id, account_id, txn_type, amount_cent, bonus_cent, balance_after_cent, idempotency_key, original_txn_id, created_at
              FROM customer_stored_value_transactions
             WHERE account_id IN (:accounts) AND created_at < :to_exclusive
            """;

    /** 退品驳回追回（refund_reversal，幂等键＝退品申请键＋':void_reject'）所撤的那笔退款（BarOrderService 驳回退品）。 */
    private static final String REJECTED_REFUNDS = """
            SELECT r.id, v.bill_adjustment_id refund_id
              FROM bar_bill_adjustments r
              JOIN bar_order_item_voids v ON r.idempotency_key = v.idempotency_key || ':void_reject'
              JOIN bar_bill_adjustments o ON o.id = v.bill_adjustment_id AND o.bill_id = r.bill_id
             WHERE r.id IN (:ids)
            """;
}
