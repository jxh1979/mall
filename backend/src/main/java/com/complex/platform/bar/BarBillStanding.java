package com.complex.platform.bar;

// 文件版本：V0.01

import static com.complex.platform.bar.BarBillRecords.billWithAmounts;

import com.complex.platform.common.money.MoneyRounding;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 第 1122 条（BSM:1070）：一张收款账单（或合进来的其中一桌）此刻的商品额与优惠；打折、用券核下限、退品、退款、拆单、算积分成长值同一口径。
 * net 是应付里的商品钱（不含服务费与小费），其余都按打折前的价：credit 用留款抵掉的，left 还没随退货带走的优惠，
 * borrowed 抵用进来的留款在来源账单上已经打掉的，lent 留款被别的账单抵走后在那边又打掉的，kept 自己名下留在台位账上的；
 * seated 是有卡座、包厢或散台（受综合体折扣下限管）。
 */
record BarBillStanding(long net, long credit, long left, long borrowed, long lent, long kept, boolean seated) {

    private static final Set<String> SEATED = Set.of("card_seat", "vip", "loose_table");

    /** 整张收款账单，合进来的各桌都在内。 */
    static BarBillStanding of(BarBillingService billing, BarBillRecord bill) {
        return read(billing, bill, null, true, Set.of());
    }

    /**
     * 收款账单里 table 那一桌：各桌打的折可以不一样，退货、留款、拆单按自己那桌的折算；都没打折的不用分。
     * 这桌的商品都拆给别张了的，折按收着它的那张算，留款仍是记在本单的。
     */
    static BarBillStanding of(BarBillingService billing, BarBillRecord bill, String table) {
        BarBillStanding whole = of(billing, bill);
        if (billing.payrollSources == null || billing.shares(bill).size() == 1) {
            return whole;
        }
        BarBillStanding at = read(billing, bill, table, false, Set.of());
        if (at.goods() > 0L) {
            return whole.given() == 0L ? whole : at;
        }
        String orderId = billing.repository.findBillById(table).orElse(bill).orderId();
        for (String id : billing.payrollSources.covered(orderId).keySet()) {
            BarBillRecord other = billing.repository.findBillById(id).orElseThrow();
            BarBillStanding there = read(billing, other, billing.sourceOf(billing.shares(other), orderId), false, Set.of());
            if (!id.equals(bill.id()) && there.goods() > 0L) {
                return new BarBillStanding(there.net, there.credit, there.left, there.borrowed, there.lent, at.kept, at.seated);
            }
        }
        return whole.given() == 0L ? whole : at;
    }

    /** 留在台位账上的，客人实付了多少。 */
    static long keptPaid(BarBillingService billing, BarBillRecord bill) {
        BarBillStanding whole = of(billing, bill);
        return whole.kept == 0L || whole.given() == 0L ? whole.kept
                : billing.shares(bill).keySet().stream().map(table -> of(billing, bill, table)).mapToLong(at -> at.paidPart(at.kept)).sum();
    }

    /** 折前商品额。 */
    long goods() {
        return net + credit + left;
    }

    /** 这些商品一共优惠了多少，连同留款里带来的。 */
    long given() {
        return left + borrowed;
    }

    /** 折前 goodsCent 的商品，客人实付了多少。 */
    long paidPart(long goodsCent) {
        return given() == 0L ? goodsCent : MoneyRounding.prorate(goods() - given(), goodsCent, goods());
    }

    /** 实付 paidCent 的商品，当初优惠了多少。 */
    long discountPart(long paidCent) {
        return given() == 0L || goods() == given() ? 0L : MoneyRounding.prorate(given(), paidCent, goods() - given());
    }

    /** 不破折扣下限最多还能再减多少；吧台位不设下限。 */
    long floorRoom(int floorBps) {
        return seated ? Math.max(0L, goods() - MoneyRounding.bpsOf(goods(), floorBps) - given() - lent) : Long.MAX_VALUE;
    }

    /** 整单付到 payableRatioBps，这张账单自己要减多少：留款那部分在别的账单上打过的不重复减。 */
    long discountAt(int payableRatioBps) {
        return Math.max(0L, goods() - MoneyRounding.bpsOf(goods(), payableRatioBps) - borrowed - lent);
    }

    /** 拆单只拆现金那部分，留款和它带来的优惠留在原单。 */
    private BarBillStanding cashOnly() {
        return credit == 0L || goods() == given() || MoneyRounding.prorate(given(), net, goods() - given()) < left ? this
                : new BarBillStanding(net, 0L, left, 0L, 0L, 0L, seated);
    }

    /**
     * 账单的优惠归在各桌名下的（原账单 → 分）。打过的折是哪桌的记在哪桌（合单、拆单、合单后整单打折时记），没记的是结账抵的券，按退款前的净额分（ENUM:83）。
     * shortcut: 用券以后又反结、再减免的，券按新的净额重新分摊；要按用券那刻分，用券时也记下来。
     */
    static Map<String, Long> discounts(BarBillingService billing, BarBillRecord bill) {
        return discounts(billing, bill, billing.netsBeforeDiscount(bill, true, new HashMap<>()));
    }

    /** nets 是各桌减优惠、减退款之前的净额。 */
    static Map<String, Long> discounts(BarBillingService billing, BarBillRecord bill, Map<String, Long> nets) {
        Map<String, Long> discounts = billing.payrollSources == null ? new LinkedHashMap<>() : billing.payrollSources.discounts(bill.id());
        Map<String, Long> weights = new LinkedHashMap<>(nets);
        discounts.forEach((table, cent) -> weights.merge(table, -cent, Long::sum));
        long rest = bill.discountAmountCent() - discounts.values().stream().mapToLong(Long::longValue).sum();
        BarBillingService.spread(rest, weights).forEach((table, cent) -> discounts.merge(table, cent, Long::sum));
        return discounts;
    }

    /** 按钱退的商品折回打折前是多少（原账单 → 分）；没有分项的旧退款都算这张账单的。 */
    static Map<String, Long> refunded(BarBillingService billing, BarBillRecord bill, List<BarBillAdjustmentRequest.RefundLine> lines, long amountCent) {
        Map<String, Long> goods = new LinkedHashMap<>();
        if (lines.isEmpty()) {
            goods.put(bill.id(), amountCent);
        }
        lines.stream().filter(line -> "goods".equals(line.componentType())).forEach(line -> goods.put(line.sourceBillId(), line.amountCent()));
        goods.replaceAll((table, cent) -> cent + of(billing, bill, table).discountPart(cent));
        return goods;
    }

    /**
     * 拆出 amount 的应付，各桌拿走多少折前商品（goods）、带走多少优惠（carried）。先拿自己那桌、再按开单先后拿别桌；每桌先拿还计着提成的
     * （扣掉减免和赠品成本），都不够再拿剩下的份额。
     */
    static void split(BarBillingService billing, BarBillRecord bill, long amount, Map<String, Long> goods, Map<String, Long> carried) {
        if (billing.payrollSources == null) {
            goods.put(bill.id(), amount + of(billing, bill).cashOnly().discountPart(amount));
            return;
        }
        billing.payrollSources.validateSplit(bill, amount, amount + of(billing, bill).cashOnly().discountPart(amount));
        Map<String, Long> shares = billing.shares(bill);
        Map<String, Long> bases = billing.commissionBases(bill);
        long rest = amount;
        String last = null;
        for (boolean counted : new boolean[] {true, false}) {
            for (Map.Entry<String, Long> share : shares.entrySet()) {
                BarBillStanding at = of(billing, bill, share.getKey()).cashOnly();
                long want = rest + at.discountPart(rest);
                long base = bases.get(share.getKey());
                long cut = Math.min(want, counted ? Math.min(share.getValue(), base + at.discountPart(base)) : share.getValue());
                if (cut <= 0L) {
                    continue;
                }
                long paid = cut == want ? rest : at.paidPart(cut);
                last = share.getKey();
                share.setValue(share.getValue() - cut);
                goods.merge(last, cut, Long::sum);
                carried.merge(last, cut - paid, Long::sum);
                rest -= paid;
            }
        }
        // 折算的尾差归最后拿的那桌，几桌的优惠合计才等于新单的。
        carried.merge(last, -rest, Long::sum);
    }

    /**
     * 第 1106、1108 条（BSM:1071「不计提成项含……退款」；PGM:303）：合单又拆以后，某桌退的（returned：原账单 → 退多少，折前）比它在本单剩的份额多，
     * 差额先拿本单别桌的份额，向还在收这桌的别张账单换过来。不换的话差额没处减，提成多发，本单再作废也会多开。
     * 换的两份折后一样多，两张应付不变；两桌折得不一样的，两张的折前小计和优惠一起变。对方算过的提成当即重算，本单的由调用方落账后重算。
     * 返回换过以后的本单。
     */
    static BarBillRecord swap(BarBillingService billing, BarBillRecord bill, Map<String, Long> returned) {
        if (billing.payrollSources == null) {
            return bill;
        }
        Map<String, Long> here = billing.shares(bill);
        Map<String, Long> discounts = discounts(billing, bill);
        Map<String, Long> spare = spare(billing, bill, here);
        returned.forEach((source, cent) -> spare.merge(source, -cent, Long::sum));
        List<String> tables = List.copyOf(spare.keySet());
        for (String lacking : tables) {
            if (spare.get(lacking) >= 0L) {
                continue;
            }
            String orderId = billing.repository.findBillById(lacking).orElse(bill).orderId();
            for (String id : billing.payrollSources.covered(orderId).keySet()) {
                if (id.equals(bill.id())) {
                    continue;
                }
                BarBillRecord other = billing.repository.findBillByIdForUpdate(id).orElseThrow();
                Map<String, Long> there = billing.shares(other);
                Map<String, Long> theirs = discounts(billing, other);
                String its = billing.sourceOf(there, orderId);
                BarBillStanding from = of(billing, other, its);
                long left = spare(billing, other, there).get(its);
                long more = 0L;
                for (String table : tables) {
                    long in = Math.min(left, -spare.get(lacking));
                    if (in <= 0L || spare.get(table) <= 0L) {
                        continue;
                    }
                    BarBillStanding at = of(billing, bill, table);
                    long paid = from.paidPart(in);
                    long out = paid + at.discountPart(paid);
                    if (out > spare.get(table)) {
                        out = spare.get(table);
                        paid = at.paidPart(out);
                        in = Math.min(in, paid + from.discountPart(paid));
                    }
                    trade(here, table, out, lacking, in);
                    trade(spare, table, out, lacking, in);
                    trade(discounts, table, out - paid, lacking, in - paid);
                    trade(there, its, in, table, out);
                    trade(theirs, its, in - paid, table, out - paid);
                    left -= in;
                    more += in - out;
                }
                billing.payrollSources.saveShares(bill.id(), here);
                billing.payrollSources.saveDiscounts(bill.id(), discounts);
                billing.payrollSources.saveShares(other.id(), there);
                billing.payrollSources.saveDiscounts(other.id(), theirs);
                bill = grown(billing, bill, more);
                billing.resettleCommission(grown(billing, other, -more));
            }
        }
        return bill;
    }

    /** 各张原账单还能换走多少（折前）：不超过它在这张账单里的份额，也不超过还计着提成的部分。 */
    private static Map<String, Long> spare(BarBillingService billing, BarBillRecord bill, Map<String, Long> shares) {
        Map<String, Long> spare = billing.commissionBases(bill);
        spare.replaceAll((source, base) -> Math.min(base + of(billing, bill, source).discountPart(base), shares.get(source)));
        return spare;
    }

    private static void trade(Map<String, Long> cents, String from, long out, String to, long in) {
        cents.merge(from, -out, Long::sum);
        cents.merge(to, in, Long::sum);
    }

    private static BarBillRecord grown(BarBillingService billing, BarBillRecord bill, long more) {
        return more == 0L ? bill : billing.repository.saveBill(billWithAmounts(bill, bill.subtotalAmountCent() + more, bill.discountAmountCent() + more,
                bill.depositDeductAmountCent(), bill.payableAmountCent(), bill.paidAmountCent(), bill.paymentStatus(), bill.settlementStatus(), Instant.now()));
    }

    /** 整单打折、改折以后各桌一样的折：按各桌还在收的商品额分好记下，退货带走的还算那一桌的。more 是这次多减的，bill 是改之前的。 */
    static void spread(BarBillingService billing, BarBillRecord bill, long more) {
        Map<String, Long> now = discounts(billing, bill);
        if (billing.payrollSources == null || now.size() == 1) {
            return;
        }
        Map<String, Long> goods = new LinkedHashMap<>();
        long total = more;
        for (String table : List.copyOf(now.keySet())) {
            BarBillStanding at = read(billing, bill, table, true, Set.of());
            goods.put(table, at.goods());
            now.merge(table, -at.left, Long::sum);
            total += at.left;
        }
        BarBillingService.spread(total, goods).forEach((table, cent) -> now.merge(table, cent, Long::sum));
        billing.payrollSources.saveDiscounts(bill.id(), now);
    }

    /** 这张收款账单抵用的留款，每一笔（调整记录编号）在来源账单上已经优惠了多少。 */
    static Map<String, Long> borrowedBy(BarBillingService billing, BarBillRecord bill) {
        Map<String, Long> borrowed = new HashMap<>();
        List<String> family = BarMinSpend.family(billing.repository, bill.id());
        for (Funding funding : fundings(billing, family)) {
            if (family.contains(funding.part().user())) {
                borrowed.merge(funding.part().adjustmentId(), funding.discount(billing, Set.of()), Long::sum);
            }
        }
        return borrowed;
    }

    /** 一笔抵用拿走的留款：from 那张收款账单里 table 那桌名下，从第 start 分起的 part.cent()。 */
    private record Funding(BarMinSpend.Funding part, BarBillRecord from, String table, long start) {
        long discount(BarBillingService billing, Set<String> seen) {
            BarBillStanding at = read(billing, from, table, false, seen);
            return part.cent() - at.paidPart(start + part.cent()) + at.paidPart(start);
        }
    }

    private static List<Funding> fundings(BarBillingService billing, Collection<String> bills) {
        Map<String, Long> used = new HashMap<>();
        List<Funding> fundings = new ArrayList<>();
        for (BarMinSpend.Funding part : BarMinSpend.fundings(billing.repository, bills)) {
            BarBillRecord from = collection(billing, part.keptOn());
            String table = tableOf(billing.shares(from), part.keptBill());
            fundings.add(new Funding(part, from, table, used.merge(from.id() + ":" + table, part.cent(), Long::sum) - part.cent()));
        }
        return fundings;
    }

    private static BarBillRecord collection(BarBillingService billing, String billId) {
        return billing.repository.findBillById(billId).flatMap(billing::mergedInto).orElseThrow();
    }

    private static String tableOf(Map<String, Long> shares, String billId) {
        return shares.containsKey(billId) ? billId : shares.keySet().iterator().next();
    }

    /** table 为空是整张。wholeBill＝抵用的留款就在同一张收款账单里的，应付里已经有那笔钱，不再算进商品额；seen 是正在算的账单，防两张互相抵用时兜圈子。 */
    private static BarBillStanding read(BarBillingService billing, BarBillRecord bill, String table, boolean wholeBill, Set<String> seen) {
        BarRepository repository = billing.repository;
        Map<String, Long> shares = billing.shares(bill);
        Predicate<String> mine = id -> table == null || table.equals(tableOf(shares, id));
        List<String> family = BarMinSpend.family(repository, bill.id());
        long credit = 0L;
        long gone = 0L;
        boolean seated = false;
        for (String id : family) {
            String at = id.equals(bill.id()) ? bill.tableId() : repository.findBillById(id).orElseThrow().tableId();
            seated |= at != null && repository.findTableById(at).filter(t -> SEATED.contains(t.tableType())).isPresent();
            for (BarBillAdjustmentRecord a : repository.listBillAdjustments(id)) {
                if (!"applied".equals(a.status()) || !mine.test(BarBillingService.goodsBySource(a, shares).keySet().iterator().next())) {
                    continue;
                }
                if ("min_spend_retained_applied".equals(a.adjustmentType())) {
                    credit += a.amountCent();
                } else if (a.id().startsWith(BarMinSpend.ITEM_VOID_ADJUSTMENT_PREFIX)) {
                    long discount = BarItemReturnBilling.goods(a) - (a.amountCent() - BarItemReturnBilling.cent(a, BarItemReturnBilling.SERVICE_FEE, 0L));
                    gone += a.adjustmentType().endsWith("_reversal") ? -discount : discount;
                }
            }
        }
        // 合进来的各张，加上它替着收钱的各张原账单。
        Set<String> members = new LinkedHashSet<>(family);
        members.addAll(shares.keySet());
        gone += members.stream().filter(mine).flatMap(id -> repository.listRefundGoods(id).stream())
                .filter(refund -> family.contains(refund.collectionBillId())).mapToLong(refund -> refund.goodsCent() - refund.amountCent()).sum();
        long borrowed = 0L;
        long lent = 0L;
        Set<String> reading = Stream.concat(seen.stream(), Stream.of(bill.id())).collect(Collectors.toSet());
        for (Funding funding : fundings(billing, members)) {
            long cent = funding.part().cent();
            boolean here = funding.from().id().equals(bill.id());
            boolean in = family.contains(funding.part().user()) && mine.test(funding.part().user());
            if (in && here && (wholeBill || mine.test(funding.table()))) {
                credit -= cent;
            } else if (in && !seen.contains(funding.from().id())) {
                borrowed += funding.discount(billing, reading);
            } else if (here && !in && mine.test(funding.table())) {
                BarBillRecord user = collection(billing, funding.part().user());
                if (!seen.contains(user.id())) {
                    BarBillStanding at = read(billing, user, tableOf(billing.shares(user), funding.part().user()), false, reading);
                    lent += at.left <= 0L ? 0L : MoneyRounding.prorate(at.left, cent, at.goods());
                }
            }
        }
        long discount = table == null ? bill.discountAmountCent() : discounts(billing, bill).getOrDefault(table, 0L);
        long net = table != null ? billing.sourceNets(bill, true).getOrDefault(table, 0L)
                : billing.payrollRefunds == null ? bill.payableAmountCent() : billing.payrollRefunds.netGoods(bill);
        long kept = billing.payrollRefunds == null ? 0L : billing.payrollRefunds.retained(bill.id()).entrySet().stream()
                .filter(e -> mine.test(e.getKey())).mapToLong(Map.Entry::getValue).sum();
        return new BarBillStanding(Math.max(0L, net), credit, Math.max(-borrowed, discount - gone), borrowed, lent, kept, seated);
    }
}
