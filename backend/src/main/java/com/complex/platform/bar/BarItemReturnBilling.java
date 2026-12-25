package com.complex.platform.bar;

// 文件版本：V0.04

import static com.complex.platform.bar.BarBillRecords.billAdjustmentSnapshot;
import static com.complex.platform.bar.BarBillRecords.billSlug;
import static com.complex.platform.bar.BarBillRecords.billWithAmounts;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 第 1170 条（BSM:1080「可按金额拆出子账单供客人分别付款」；BSM:1070「部分退品仅退对应明细尚未退回的原实付」「分次退款累计不超过原实付」）：
 * 一张订单的钱可以分在几张账单上收。退品先减收银选的那张，不够的接着减还在收这张订单的其余账单，没付的减应付、付清的退款；
 * 各张减项用同一个撤单键，驳回时按键找齐、原样加回。第 1191 条（BSM:1077「消费额的固定比例」）：减项含按剩下的消费退回的服务费，从收着它的那张账单减。
 */
final class BarItemReturnBilling {

    /** 减项快照里记的商品额：应付不够减的（券抵了、免掉了）按商品额算还收着多少，没写的就是减项金额。 */
    private static final String RETURNED_GOODS = "returned_goods_cent";
    /** 减项金额里的服务费，没动服务费的不写。 */
    static final String SERVICE_FEE = "service_fee_cent";

    private final BarBillingService billing;
    private final BarRepository repository;
    private final BarReceivableLedgerService receivableLedgerService;
    private final AuthorizationService authorizationService;

    BarItemReturnBilling(BarBillingService billing, BarRepository repository, BarReceivableLedgerService receivableLedgerService,
            AuthorizationService authorizationService) {
        this.billing = billing;
        this.repository = repository;
        this.receivableLedgerService = receivableLedgerService;
        this.authorizationService = authorizationService;
    }

    /** 减到的第一张账单和它的那条减项；没有账单要减的都为空。 */
    record Landed(String billId, String adjustmentId) {
    }

    /** 从一张账单减多少：cash 是少收或退给客人的商品钱，goods 是对应的商品额，retained 是不够最低消费、留在台位账上不退的，fee 是一起减的服务费。 */
    private record Cut(BarBillRecord bill, long cash, long goods, long retained, long fee) {
    }

    /** 先审后退的申请只看不动：要退已付的钱，申请人得有退款权限。返回会减到的第一张账单。 */
    String preview(BarOrderItemRecord item, String billId) {
        Optional<BarBillRecord> chosen = chosen(item.orderId(), billId);
        if (item.amountCent() <= 0) {
            return chosen.map(BarBillRecord::id).orElse(null);
        }
        List<Cut> cuts = cuts(item, chosen);
        requireRefundPermission(cuts);
        return cuts.isEmpty() ? null : cuts.getFirst().bill().id();
    }

    /** 退品落账，明细还没标成已撤时调。 */
    Landed reduce(BarOrderItemRecord item, String billId, String key, String reason, String actorId, List<String> evidence) {
        String orderId = item.orderId();
        Optional<BarBillRecord> chosen = lock(orderId, () -> chosen(orderId, billId));
        if (item.amountCent() <= 0) {
            return new Landed(chosen.map(BarBillRecord::id).orElse(null), null);
        }
        long billed = item.amountCent() - unbilled(orderId, covered(orderId, chosen));
        if (billed > 0) {
            // 按整件的金额换，留在台上不退的部分也算：主单作废时留款一并撤回，靠份额判各桌还差多少没人收（第 1108 条）。
            chosen.ifPresent(bill -> billing.swapShares(bill, orderId, billed));
        }
        List<Cut> cuts = cuts(item, chosen);
        requireRefundPermission(cuts);
        Landed first = new Landed(null, null);
        Instant now = Instant.now();
        int kept = 0;
        for (Cut cut : cuts) {
            BarBillRecord bill = cut.bill();
            String adjustmentId = null;
            if (cut.retained() > 0) {
                adjustmentId = adjustmentId(bill.id(), item.id(), key + ":retained");
                // 几张账单的留款可能记在同一张原账单名下，幂等键不能重。
                repository.saveBillAdjustment(new BarBillAdjustmentRecord(adjustmentId, billing.ownBillId(bill, orderId), "min_spend_retained",
                        cut.retained(), bill.payableAmountCent(), bill.payableAmountCent(), "void item retained (min spend): " + reason, actorId, true,
                        "applied", key + ":retained" + (kept++ == 0 ? "" : ":" + kept), evidence, null,
                        billAdjustmentSnapshot(bill, bill.payableAmountCent(), bill.paymentStatus(), bill.settlementStatus(), null), now, null));
            }
            if (cut.goods() > 0 || cut.fee() > 0) {
                adjustmentId = reduce(cut, item, key, reason, actorId, evidence, now);
            }
            billing.resettleCommission(bill);
            if (first.billId() == null) {
                first = new Landed(bill.id(), adjustmentId);
            }
        }
        return first;
    }

    private String reduce(Cut cut, BarOrderItemRecord item, String key, String reason, String actorId, List<String> evidence, Instant now) {
        BarBillRecord bill = cut.bill();
        boolean settled = "settled".equals(bill.settlementStatus());
        String id = adjustmentId(bill.id(), item.id(), key);
        long total = cut.cash() + cut.fee();
        // 已结账单的退款进财务应付台账（日结锁定由财务侧拦）。
        String arApItemId = settled && total > 0
                ? receivableLedgerService.createRefundPayable(bill, orderOf(bill), id, total, key, reason, evidence) : null;
        long after = bill.payableAmountCent() - total;
        save(bill, bill.subtotalAmountCent(), after, now);
        repository.saveBillAdjustment(new BarBillAdjustmentRecord(id, bill.id(), settled ? "refund" : "waiver", total, bill.payableAmountCent(), after,
                "void item: " + reason, actorId, true, "applied", key, evidence, arApItemId,
                snapshot(bill, item.orderId(), cut.cash(), cut.goods(), cut.fee(), after, arApItemId), now, settled ? now : null));
        if (cut.fee() > 0) {
            billing.payrollSources.moveServiceFee(item.orderId(), bill.id(), -cut.fee(), id);
        }
        return id;
    }

    /**
     * 退品被驳回：当时从哪几张账单减的就加回哪几张；减的时候还没有账单在收的那部分，补进撤单以后才开的账单（第 925 条），没开就等下次生成账单。
     * 返回加回去的账单（撤单行上记着的那张优先），没动账的返回空。
     */
    String restore(BarOrderItemVoidRecord voided, String reviewer) {
        String orderId = voided.orderId();
        if (voided.amountCent() <= 0) {
            return null;
        }
        Optional<BarBillRecord> recorded = lock(orderId, () -> live(voided.billId()));
        Instant now = Instant.now();
        long rest = voided.amountCent() - releaseRetained(voided);
        Map<String, List<BarBillAdjustmentRecord>> reductions = new LinkedHashMap<>();
        for (String bill : covered(orderId, recorded).keySet()) {
            List<BarBillAdjustmentRecord> found = reductions(bill, voided.idempotencyKey());
            if (!found.isEmpty()) {
                reductions.put(bill, found);
                rest -= found.stream().mapToLong(BarItemReturnBilling::goods).sum();
            }
        }
        String late = rest <= 0 ? null : earliest(orderId, b -> b.createdAt().isAfter(voided.createdAt())
                && !b.id().startsWith("bill_split_") && !b.id().startsWith("bill_topup_")).map(BarBillRecord::id).orElse(null);
        if (late != null) {
            reductions.putIfAbsent(late, List.of());
        }
        long lateFee = lateFee(late, rest, reductions, orderId);
        for (Map.Entry<String, List<BarBillAdjustmentRecord>> reduction : reductions.entrySet()) {
            BarBillRecord bill = repository.findBillById(reduction.getKey()).orElseThrow();
            long more = bill.id().equals(late) ? rest : 0L;
            if ("settled".equals(bill.settlementStatus())) {
                restoreSettled(bill, voided, reduction.getValue(), more, bill.id().equals(late) ? lateFee : 0L, reviewer, now);
            } else {
                restoreUnsettled(bill, voided, reduction.getValue(), more, reviewer, now);
            }
            billing.resettleCommission(bill);
        }
        if (lateFee > 0) {
            // 等减项里的服务费都加回去再记：记的时候要核对金额正好等于还差的。
            BarBillRecord bill = repository.findBillById(late).orElseThrow();
            billing.payrollSources.recordComponent(source(bill, orderId), bill, "service_fee", lateFee, "charge:" + serviceFeeKey(voided));
        }
        Stream.concat(Stream.ofNullable(late), reductions.keySet().stream()).map(id -> repository.findBillById(id).orElseThrow())
                .filter(bill -> !"settled".equals(bill.settlementStatus())).findFirst()
                .ifPresent(bill -> chargeServiceFee(bill, voided, reviewer, now));
        return reductions.keySet().stream().min(Comparator.comparing(id -> !id.equals(voided.billId()))).orElse(null);
    }

    /** 第 1192 条（BSM:1077）：撤单以后才开的账单也补进了商品、加回去的账单又都已付清时，还差多少服务费；有没付清的走 {@link #chargeServiceFee}。 */
    private long lateFee(String late, long rest, Map<String, List<BarBillAdjustmentRecord>> reductions, String orderId) {
        if (late == null || billing.payrollSources == null || !reductions.keySet().stream()
                .allMatch(id -> "settled".equals(repository.findBillById(id).orElseThrow().settlementStatus()))) {
            return 0L;
        }
        List<BarBillAdjustmentRecord> all = reductions.values().stream().flatMap(List::stream).toList();
        long goods = rest + all.stream().mapToLong(BarItemReturnBilling::goods).sum();
        return Math.max(0L, billing.payrollSources.requiredCharge(source(repository.findBillById(late).orElseThrow(), orderId), goods) - fees(all));
    }

    /** 已付清的：应付加回，客人要补的钱（lateFee 是其中另补的服务费）挂一笔对冲应收；一张账单只写一条，合单前记在几张账单上的减项合在一起。 */
    private void restoreSettled(BarBillRecord bill, BarOrderItemVoidRecord voided, List<BarBillAdjustmentRecord> reductions, long more, long lateFee,
            String reviewer, Instant now) {
        long restoredFee = fees(reductions);
        long fee = restoredFee + lateFee;
        long cash = reductions.stream().mapToLong(BarBillAdjustmentRecord::amountCent).sum() + more + lateFee;
        long goods = reductions.stream().mapToLong(BarItemReturnBilling::goods).sum() + more;
        String key = voided.idempotencyKey() + ":void_reject";
        String id = BarOrderService.boundedAdjustmentId("bill_adjustment_void_reject_", bill.id() + ":" + voided.orderItemId() + ":" + key);
        String reason = "void rejected: " + voided.reason();
        // TK-20-R2：退回储值卡的部分当场从卡上扣回，其余才挂应收。
        long owed = cash;
        for (BarBillAdjustmentRecord reduction : reductions) {
            owed -= receivableLedgerService.reverseStoredValueRefund(bill, orderOf(bill), reduction.id(), reduction.id() + ":void_reject", reason);
        }
        List<String> evidence = evidence(voided);
        String arApItemId = owed <= 0 ? null : receivableLedgerService.reverseRefundPayable(bill, orderOf(bill), id, owed, key, reason, evidence);
        long after = bill.payableAmountCent() + cash;
        save(bill, bill.subtotalAmountCent(), after, now);
        repository.saveBillAdjustment(new BarBillAdjustmentRecord(id, bill.id(), "refund_reversal", cash, bill.payableAmountCent(), after,
                "void rejected, restore bill: " + voided.reason(), reviewer, true, "applied", key, evidence, arApItemId,
                snapshot(bill, voided.orderId(), cash - fee, goods, fee, after, arApItemId), now, now));
        if (restoredFee > 0) {
            billing.payrollSources.moveServiceFee(voided.orderId(), bill.id(), restoredFee, id);
        }
    }

    /** 没付清的：减项一条一条冲回，记在当时那张账单名下（第 1106 条），应付加回现在收钱的这张；开单时没算的那部分连商品小计一起加。 */
    private void restoreUnsettled(BarBillRecord bill, BarOrderItemVoidRecord voided, List<BarBillAdjustmentRecord> reductions, long more, String reviewer,
            Instant now) {
        String key = voided.idempotencyKey() + ":void_reject";
        long payable = bill.payableAmountCent();
        for (BarBillAdjustmentRecord reduction : reductions) {
            long before = payable;
            long fee = cent(reduction, SERVICE_FEE, 0L);
            String id = BarOrderService.boundedAdjustmentId("bill_adjustment_void_reject_", reduction.billId() + ":" + voided.orderItemId() + ":" + key);
            payable += reduction.amountCent();
            repository.saveBillAdjustment(new BarBillAdjustmentRecord(id, reduction.billId(),
                    "waiver_reversal", reduction.amountCent(), before, payable, "void rejected, restore bill: " + voided.reason(), reviewer, true, "applied",
                    key, evidence(voided), null, snapshot(bill, voided.orderId(), reduction.amountCent() - fee, goods(reduction), fee, payable, null), now, null));
            if (fee > 0) {
                billing.payrollSources.moveServiceFee(voided.orderId(), bill.id(), fee, id);
            }
        }
        if (more > 0) {
            Map<String, Long> shares = billing.shares(bill);
            if (shares.size() > 1) {
                shares.merge(billing.sourceOf(shares, voided.orderId()), more, Long::sum);
                billing.payrollSources.saveShares(bill.id(), shares);
            }
        }
        save(bill, bill.subtotalAmountCent() + more, payable + more, now);
    }

    /** 第 1172 条（BSM:1077「按每笔账单打折、扣券之前的消费额的固定比例收取」）：恢复的消费补收服务费差额，加在收钱的账单上，记在这张订单自己的原账单名下。 */
    private void chargeServiceFee(BarBillRecord bill, BarOrderItemVoidRecord voided, String reviewer, Instant now) {
        if (billing.payrollSources == null) {
            return;
        }
        BarBillRecord source = source(bill, voided.orderId());
        long fee = billing.payrollSources.requiredCharge(source, 0L);
        if (fee <= 0) {
            return;
        }
        String key = serviceFeeKey(voided);
        long after = bill.payableAmountCent() + fee;
        save(bill, bill.subtotalAmountCent(), after, now);
        repository.saveBillAdjustment(new BarBillAdjustmentRecord("bill_adjustment_" + billSlug(source.id() + ":service_fee:" + key), source.id(), "service_fee",
                fee, bill.payableAmountCent(), after, "撤单被驳回，恢复这条消费", reviewer, true, "applied", key, List.of(), null,
                billAdjustmentSnapshot(bill, after, bill.paymentStatus(), bill.settlementStatus(), null), now, null));
        billing.payrollSources.recordComponent(source, bill, "service_fee", fee, "charge:" + key);
    }

    /** 这张订单自己的那张原账单。 */
    private BarBillRecord source(BarBillRecord bill, String orderId) {
        return repository.findBillById(billing.sourceOf(billing.shares(bill), orderId)).orElseThrow();
    }

    private static String serviceFeeKey(BarOrderItemVoidRecord voided) {
        return voided.idempotencyKey() + ":void_reject:service-fee";
    }

    /** 退品审完以后，动过的每张账单都重对一次消费奖励和退款状态。 */
    void decided(BarOrderItemVoidRecord voided) {
        Set<String> bills = new LinkedHashSet<>();
        Optional.ofNullable(voided.billId()).ifPresent(bills::add);
        covered(voided.orderId(), Optional.empty()).keySet().stream().filter(bill -> !reductions(bill, voided.idempotencyKey()).isEmpty()).forEach(bills::add);
        for (String bill : bills) {
            // 第十一批 TK-04-b（BSM:823）：已结账单的退品审批结束（通过即退款生效、驳回即确定不退），对本单商户消费奖励对账。
            if (billing.merchantRewards != null) billing.merchantRewards.reconcileBarBill(bill);
            // 第十六批第 16 条（ENUM:101）：退品审批结束后按已成功退款额回写账单部分退款／已退款。
            if (billing.refundStatus != null) billing.refundStatus.refresh(bill);
        }
    }

    /** 收银选的那张账单，合单的跟到主单；没选、找不到或已作废的当没选。 */
    private Optional<BarBillRecord> chosen(String orderId, String billId) {
        Optional<BarBillRecord> bill = live(billId);
        bill.ifPresent(b -> {
            Optional<String> scope = authorizationService.currentMerchantReadScope();
            if (scope.isPresent() && !scope.get().equals(b.merchantId())) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
            }
            boolean own = orderId.equals(b.orderId()) || covered(orderId, Optional.empty()).containsKey(b.id())
                    || repository.listBillsByOrderIds(List.of(orderId)).stream()
                            .anyMatch(o -> billing.mergedInto(o).filter(primary -> primary.id().equals(b.id())).isPresent());
            if (!own) {
                throw ApiException.conflict("BAR_BILL_ORDER_MISMATCH", "账单与被作废明细的订单不一致");
            }
        });
        return bill;
    }

    private Optional<BarBillRecord> live(String billId) {
        return Optional.ofNullable(billId).flatMap(repository::findBillById).flatMap(billing::mergedInto)
                .filter(bill -> !"void".equals(bill.settlementStatus()));
    }

    /** PGM:303「同时操作以先成功为准」：从小到大锁住还在收这张订单的账单，等锁时又开出、拆出的接着锁，结账先成功的按已结处理。 */
    private Optional<BarBillRecord> lock(String orderId, Supplier<Optional<BarBillRecord>> chosen) {
        Set<String> locked = new HashSet<>();
        while (true) {
            Optional<BarBillRecord> bill = chosen.get();
            List<String> more = Stream.concat(bill.stream().map(BarBillRecord::id), covered(orderId, bill).keySet().stream())
                    .filter(id -> !locked.contains(id)).distinct().sorted().toList();
            if (more.isEmpty()) {
                return bill;
            }
            more.forEach(repository::findBillByIdForUpdate);
            locked.addAll(more);
        }
    }

    /** 还在收这张订单的各张账单各收着多少；没接报酬来源（单测）时只认一张：选的那张，没选就是最早开的那张。 */
    private Map<String, Long> covered(String orderId, Optional<BarBillRecord> chosen) {
        return billing.payrollSources != null ? billing.payrollSources.covered(orderId)
                : chosen.or(() -> earliest(orderId, bill -> true)).map(bill -> Map.of(bill.id(), billing.orderedCent(orderId))).orElse(Map.of());
    }

    /** 这张订单最早开的、还在收钱的账单，合单的跟到主单。 */
    private Optional<BarBillRecord> earliest(String orderId, Predicate<BarBillRecord> filter) {
        return repository.listBillsByOrderIds(List.of(orderId)).stream().filter(filter.and(billing::collecting))
                .min(Comparator.comparing(BarBillRecord::createdAt)).flatMap(billing::mergedInto);
    }

    /** 这张订单还没有账单在收的商品额：先拿它抵，本来就没人收的不用减。 */
    private long unbilled(String orderId, Map<String, Long> covered) {
        return Math.max(0L, billing.orderedCent(orderId) - covered.values().stream().mapToLong(Long::longValue).sum());
    }

    /** 这一件从哪几张账单各减多少：先所选，再没付清的，最后付清的，同类按开单先后。 */
    private List<Cut> cuts(BarOrderItemRecord item, Optional<BarBillRecord> chosen) {
        String orderId = item.orderId();
        Map<String, Long> covered = covered(orderId, chosen);
        long unbilled = unbilled(orderId, covered);
        long rest = Math.max(0L, item.amountCent() - unbilled);
        // TK-25-R1（BSM:1065「退款后该台位累计消费将低于该台位适用的最低消费的，不退款——该笔金额留在本台位账上」）；没人收的那部分不算已消费。
        String session = repository.findSessionIdByOrderId(orderId).orElse(null);
        long retained = session == null ? 0L : rest - BarMinSpend.refundableCent(BarMinSpend.consumedCent(repository, session) - unbilled,
                BarMinSpend.thresholdCent(repository, session), rest);
        String first = chosen.map(BarBillRecord::id).orElse(null);
        // 本来就没人收的比这一件多时，多出来的照样算剩下的消费。
        long excess = billing.payrollSources == null ? 0L : billing.payrollSources.feeExcess(orderId, item.amountCent() - unbilled - retained);
        Map<String, Long> held = excess == 0 ? Map.of() : billing.payrollSources.feeHeld(orderId).stream()
                .collect(Collectors.toMap(BarPayrollSourceService.FeeHeld::collection, BarPayrollSourceService.FeeHeld::cent, Long::sum));
        List<Cut> cuts = new ArrayList<>();
        for (BarBillRecord bill : covered.keySet().stream().map(id -> repository.findBillById(id).orElseThrow())
                .sorted(Comparator.comparing((BarBillRecord b) -> !b.id().equals(first)).thenComparing(b -> "settled".equals(b.settlementStatus()))).toList()) {
            long here = Math.min(rest, covered.get(bill.id()));
            long keep = Math.min(retained, here);
            // 第 1007、1122 条（BSM:1070「部分退品仅退对应明细尚未退回的原实付」）：退多少＝按自己那桌的折后，留到这次为止的先扣；用累计的差算，全退完正好退到实付，没有尾差。
            BarBillStanding standing = BarBillStanding.of(billing, bill, billing.sourceOf(billing.shares(bill), orderId));
            long kept = keep + standing.kept();
            long keptPaid = standing.paidPart(kept);
            long cash = Math.min(standing.paidPart(kept + here - keep) - keptPaid, Math.max(0L, standing.net() - keptPaid));
            long fee = Math.min(excess, held.getOrDefault(bill.id(), 0L));
            if (fee > 0) {
                fee = Math.min(fee, Math.max(0L, bill.payableAmountCent() - BarBillStanding.keptPaid(billing, bill) - keptPaid
                        + standing.paidPart(standing.kept()) - cash));
            }
            if (here <= 0 && fee <= 0) {
                continue;
            }
            cuts.add(new Cut(bill, cash, here - keep, keep, fee));
            rest -= here;
            retained -= keep;
            excess -= fee;
        }
        return cuts;
    }

    /** C4/P1-3：退品要真退钱的，和账单直接退款一样须持退款权限。 */
    private void requireRefundPermission(List<Cut> cuts) {
        if (cuts.stream().anyMatch(cut -> cut.cash() + cut.fee() > 0 && "settled".equals(cut.bill().settlementStatus()))) {
            authorizationService.requirePermission("bar.bill.refund");
        }
    }

    /** 收款账单和一路合进它的账单上，这次撤单减的各条。 */
    private List<BarBillAdjustmentRecord> reductions(String billId, String key) {
        return BarMinSpend.family(repository, billId).stream().flatMap(id -> repository.listBillAdjustments(id).stream())
                .filter(a -> a.id().startsWith(BarMinSpend.ITEM_VOID_ADJUSTMENT_PREFIX) && key.equals(a.idempotencyKey()) && "applied".equals(a.status())).toList();
    }

    /** 第十批 TK-25：驳回退品时这次的留款一并作废，不再计入低消进度与留款余额；返回合计。 */
    private long releaseRetained(BarOrderItemVoidRecord voided) {
        long released = 0L;
        for (BarBillRecord bill : repository.listBillsByOrderIds(List.of(voided.orderId()))) {
            for (BarBillAdjustmentRecord a : repository.listBillAdjustments(bill.id())) {
                if ("min_spend_retained".equals(a.adjustmentType()) && "applied".equals(a.status())
                        && a.idempotencyKey().startsWith(voided.idempotencyKey() + ":retained")) {
                    released += a.amountCent();
                    repository.saveBillAdjustment(new BarBillAdjustmentRecord(a.id(), a.billId(), a.adjustmentType(), a.amountCent(), a.beforePayableAmountCent(),
                            a.afterPayableAmountCent(), a.reason(), a.requestedByUserId(), a.approvalRequired(), "reversed", a.idempotencyKey(),
                            a.evidenceAttachmentIds(), a.arApItemId(), a.snapshotJson(), a.createdAt(), a.refundedAt()));
                }
            }
        }
        return released;
    }

    static long goods(BarBillAdjustmentRecord reduction) {
        return cent(reduction, RETURNED_GOODS, reduction.amountCent());
    }

    private static long fees(List<BarBillAdjustmentRecord> reductions) {
        return reductions.stream().mapToLong(reduction -> cent(reduction, SERVICE_FEE, 0L)).sum();
    }

    static long cent(BarBillAdjustmentRecord reduction, String field, long absent) {
        return json(reduction).path(field).asLong(absent);
    }

    static JsonNode json(BarBillAdjustmentRecord reduction) {
        try {
            return BarBillingService.JSON.readTree(reduction.snapshotJson());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("bar bill adjustment snapshot is not json: " + reduction.id(), e);
        }
    }

    private String snapshot(BarBillRecord bill, String orderId, long cash, long goods, long fee, long after, String arApItemId) {
        String snapshot = billing.sourced(bill, orderId, cash, billAdjustmentSnapshot(bill, after, bill.paymentStatus(), bill.settlementStatus(), arApItemId));
        return goods == cash && fee == 0 ? snapshot : snapshot.substring(0, snapshot.length() - 1) + ",\"" + RETURNED_GOODS + "\":" + goods
                + (fee == 0 ? "" : ",\"" + SERVICE_FEE + "\":" + fee) + "}";
    }

    private void save(BarBillRecord bill, long subtotal, long payable, Instant now) {
        repository.saveBill(billWithAmounts(bill, subtotal, bill.discountAmountCent(), bill.depositDeductAmountCent(), payable, bill.paidAmountCent(),
                bill.paymentStatus(), bill.settlementStatus(), now));
    }

    private BarOrderRecord orderOf(BarBillRecord bill) {
        return repository.findOrderById(bill.orderId())
                .orElseThrow(() -> ApiException.notFound("BAR_ORDER_NOT_FOUND", "酒吧订单不存在或已被删除"));
    }

    private static List<String> evidence(BarOrderItemVoidRecord voided) {
        return voided.evidenceAttachmentIds() == null ? List.of() : voided.evidenceAttachmentIds();
    }

    private static String adjustmentId(String billId, String itemId, String key) {
        return BarOrderService.boundedAdjustmentId(BarMinSpend.ITEM_VOID_ADJUSTMENT_PREFIX, billId + ":" + itemId + ":" + key);
    }
}
