package com.complex.platform.bar;

// 文件版本：V0.03

import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/**
 * 第十批 TK-24-R3：订台定金处置引擎——达标并付清后各笔原路退回、关台未达没收。
 *
 * <p>依据 BSM L1062「尚未处置的定金随当前接待会话关联到操作后的台位或台组：转台按目标台的最低消费进度判断，并台按合并台的
 * 合计最低消费进度判断；达标时，各笔定金分别原路退回」「已成功退还或没收的定金保留原结果，不因转台、并台或拆台自动追回、
 * 重新收取或重复退款」「客人已到店但未满足该台位最低消费的，定金不退、予以没收」；ENUM L103「达标已原路退回」；裁决 Q27。
 *
 * <p>第十八批 EI 段第 741 条（操作员规矩：定金等付清了再退；转坏账的定金先冻结，由财务决定退还还是没收）：达标之外，台组全部应付款
 * 还须付清、且没有转坏账的账单才退。触发点：账单结清（BarBillingService.settleBill）、扫码点单付款成单（BarOrderService）、并台/转台/拆台
 * （BarTableSessionService）、关台（{@link #forfeitAtClose} 先判一次退回，撤单、作废等不经结账的付清由它兜住）；关台只没收没达低消的（含空台）。
 * 转坏账冻结的由 {@link BarFrozenDepositService} 处置。「原路」= 退款应付项带原付款渠道与意向，实付由既有 finance 收付款登记完成。
 *
 * <p>复核 money I2（BSM L1062「退款处理中的记录继续关联原付款，只有实际退款成功才记为已退」）：达标时只挂原路退款应付（退款处理中），
 * 定金仍为已支付；应付经 FinanceService.settleArApItem 实付结清后才置「达标已原路退回」。已挂退款应付的定金不再重判、不被没收。
 */
@Service
public class BarDepositSettlementService {

    private final BarRepository repository;
    private final BarReceivableLedgerService receivableLedgerService;
    private final AuditEventService auditEventService;

    public BarDepositSettlementService(BarRepository repository, BarReceivableLedgerService receivableLedgerService,
            AuditEventService auditEventService) {
        this.repository = repository;
        this.receivableLedgerService = receivableLedgerService;
        this.auditEventService = auditEventService;
    }

    // 第十四批 OBS-13-03 订台短信（BSM 第 1596 行「定金没收通知」）。手工构造的单测为空即不发。
    @org.springframework.beans.factory.annotation.Autowired
    BarReservationNotifier notifier;

    // 坏账判定（@Lazy 断环：挂单服务经订单、账单服务回到本服务）。手工构造的单测为空即没有坏账。
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    BarOrderSuspensionService suspensions;

    /** 台组进度达到合计阈值、应付款全部付清且没有转坏账的账单时，把链内（含整体转台前旧链）仍为已支付待判的定金逐笔原路退回；已处置的跳过。 */
    public void evaluate(String sessionId) {
        if (sessionId == null) {
            return;
        }
        List<BarReservationRecord> deposits = unsettledDeposits(sessionId);
        if (deposits.isEmpty()
                || BarMinSpend.consumedCent(repository, sessionId) < BarMinSpend.thresholdCent(repository, sessionId)
                || !allSettled(sessionId) || badDebt(sessionId)) {
            return;
        }
        for (BarReservationRecord reservation : deposits) {
            String arApItemId = receivableLedgerService.createDepositRefundPayable(reservation);
            auditEventService.recordSuccess("bar.reservation_deposit_refunded_on_threshold", "bar.reservation.manage",
                    "bar_reservation", reservation.id(), null, "deposit-threshold:" + reservation.id(),
                    Map.of("deposit_amount_cent", reservation.depositAmountCent(),
                            "deposit_channel", String.valueOf(reservation.depositChannel()),
                            "refund_status", "processing",
                            "session_id", sessionId,
                            "ar_ap_item_id", String.valueOf(arApItemId)));
        }
    }

    /** 账单结清后的触发入口：本单与一路并进它的副单，各自所在台组逐个重判（副单可能来自别的台）。 */
    void onBillSettled(String billId) {
        List<String> billIds = new ArrayList<>(List.of(billId));
        for (int i = 0; i < billIds.size(); i++) {
            String primary = billIds.get(i);
            repository.listBillOperations(primary).stream()
                    .filter(op -> "merge".equals(op.operationType()) && primary.equals(op.primaryBillId()))
                    .forEach(op -> billIds.add(op.secondaryBillId()));
        }
        billIds.stream().map(repository::findBillById).flatMap(Optional::stream)
                .map(BarBillRecord::orderId).filter(Objects::nonNull)
                .map(repository::findSessionIdByOrderId).flatMap(Optional::stream)
                .map(sessionId -> BarMinSpend.rootSessionId(repository, sessionId)).distinct()
                .forEach(this::evaluate);
    }

    /** 关台（TK-27 调用）：先按付清重判退回；转坏账冻结的、达了低消但账单并进别台主单还没付的留着不动，其余没达低消的（含空台）才没收。 */
    public void forfeitAtClose(String sessionId) {
        evaluate(sessionId);
        if (familyConsumedCent(sessionId) >= familyMinConsumptionCent(sessionId) || badDebt(sessionId)) {
            return;
        }
        for (BarReservationRecord reservation : unsettledDeposits(sessionId)) {
            forfeit(reservation, "deposit-close:" + reservation.id(), Map.of("session_id", sessionId));
        }
    }

    /** 没收一笔定金并发没收短信；detail 随留痕写入。 */
    void forfeit(BarReservationRecord reservation, String auditKey, Map<String, Object> detail) {
        Instant now = Instant.now();
        BarReservationRecord saved = repository.saveReservation(reservation.withDepositState(
                "settled", "forfeited", reservation.depositChannel(), reservation.depositPaidAt(), now, now));
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(detail);
        metadata.put("deposit_amount_cent", saved.depositAmountCent());
        metadata.put("deposit_settlement", "forfeited");
        auditEventService.recordSuccess("bar.reservation_deposit_forfeited", "bar.reservation.manage",
                "bar_reservation", saved.id(), null, auditKey, metadata);
        if (notifier != null) {
            notifier.notify(saved, "deposit_forfeited");
        }
    }

    /** 有未作废的消费，却一张账单都没开。 */
    boolean unbilled(String orderId) {
        return hasConsumption(orderId) && repository.listBillsByOrderIds(List.of(orderId)).isEmpty();
    }

    private boolean hasConsumption(String orderId) {
        return repository.listOrderItems(orderId).stream().anyMatch(item -> !item.voided() && item.amountCent() > 0);
    }

    /**
     * 台组全部应付款已付清：每张有消费的订单都开了账单，账单都已结清或作废；并单的看它最终并入的主单，挂账、挂单、只付一部分都不算。
     * 营业中账单作废、还没重开的算没付清；关台时会话已关，才按作废算清。
     */
    private boolean allSettled(String sessionId) {
        boolean open = repository.findTableSessionById(BarMinSpend.rootSessionId(repository, sessionId))
                .filter(root -> "open".equals(root.status())).isPresent();
        Predicate<String> uncollected = open
                ? id -> hasConsumption(id) && bills(List.of(id)).stream().noneMatch(bill -> "settled".equals(bill.settlementStatus()))
                : this::unbilled;
        return familyOrderIds(sessionId).stream().noneMatch(uncollected)
                && familyBills(sessionId).stream().allMatch(bill -> List.of("settled", "void", "merged").contains(bill.settlementStatus()));
    }

    /** 台组有账单（含并入的主单）已转坏账：组内还没处置的定金都冻结。 */
    boolean badDebt(String sessionId) {
        return !badDebtBills(sessionId).isEmpty();
    }

    List<BarBillRecord> badDebtBills(String sessionId) {
        return suspensions == null ? List.of() : familyBills(sessionId).stream().filter(suspensions::badDebtConfirmed).toList();
    }

    private List<String> familyOrderIds(String sessionId) {
        return repository.listOrderIdsBySessionIds(
                repository.familySessionIds(BarMinSpend.rootSessionId(repository, sessionId), true));
    }

    private List<BarBillRecord> familyBills(String sessionId) {
        return bills(familyOrderIds(sessionId));
    }

    /** 各单的账单；并单的连同它一路并入的主单（可能在别的台）。 */
    private List<BarBillRecord> bills(List<String> orderIds) {
        return repository.listBillsByOrderIds(orderIds).stream()
                .flatMap(bill -> Stream.iterate(bill, Objects::nonNull, this::mergedInto)).distinct().toList();
    }

    private BarBillRecord mergedInto(BarBillRecord bill) {
        return !"merged".equals(bill.settlementStatus()) ? null : repository.listBillOperations(bill.id()).stream()
                .filter(op -> "merge".equals(op.operationType()) && bill.id().equals(op.secondaryBillId()))
                .map(BarBillOperationRecord::primaryBillId).map(repository::findBillById).flatMap(Optional::stream)
                .findFirst().orElse(null);
    }

    /** 台组合计低消阈值（TK-27 关台/拆台调用）。 */
    public long familyMinConsumptionCent(String sessionId) {
        return BarMinSpend.thresholdCent(repository, sessionId);
    }

    /** 台组累计消费进度（TK-27 关台/拆台调用）。 */
    public long familyConsumedCent(String sessionId) {
        return BarMinSpend.consumedCent(repository, sessionId);
    }

    /** 台组内仍为已支付、还没挂退款的定金。 */
    List<BarReservationRecord> unsettledDeposits(String sessionId) {
        return repository.familySessionIds(BarMinSpend.rootSessionId(repository, sessionId), true).stream()
                .map(repository::findTableSessionById)
                .flatMap(Optional::stream)
                .map(BarTableSessionRecord::reservationId)
                .filter(id -> id != null && !id.isBlank())
                .map(repository::findReservationById)
                .flatMap(Optional::stream)
                .filter(r -> "paid".equals(r.depositStatus()) && r.depositAmountCent() > 0)
                .filter(r -> !receivableLedgerService.hasDepositRefundPayable(r.id()))
                .toList();
    }
}
