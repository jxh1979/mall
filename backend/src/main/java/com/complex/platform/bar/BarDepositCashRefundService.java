package com.complex.platform.bar;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.finance.BarDepositCashPayoutService;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.gate.SensitiveLocationGuard;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 ED 段第 641 条（操作员 2026-12-01 看-21「允许当班收银当场退现金，并进班结」；BSM:1750「现金现场退（双人或上级复核）」；BSM:1063「只有实际
 * 退款成功才记为已退」）：达标、抢台失败、免费时限内取消待退的现金定金，当班收银登记（不付钱、不改定金状态），登记人以外的人确认时才付、算进登记的那一班。
 * 加锁一律登记行 → 班次行 → 应付或退款行，登记、确认、班结不互等。
 */
@Service
public class BarDepositCashRefundService {

    /** 待退现金定金一行；unavailableReason 有值＝收银台不能办。登记的班次已交班的按未登记返回。 */
    public record CashRefund(String reservationId, String barId, String tableName, Instant reservedAt, long amountCent,
            String refundReason, String shiftId, String registeredBy, String registeredByName, Instant registeredAt,
            String confirmedBy, Instant confirmedAt, String unavailableReason) {
    }

    private static final String PENDING = """
            SELECT r.id, r.bar_id, t.table_name, r.reserved_at, p.amount_cent, p.refund_reason, c.shift_id, c.registered_by, c.registered_at,
                   CASE WHEN p.locked THEN '所属营业日已日结锁定，请由财务走补录'
                        WHEN EXISTS (SELECT 1 FROM payment_confirmations f WHERE f.object_type = p.object_type AND f.object_id = p.object_id
                                        AND f.status IN ('pending_review', 'approved')) THEN '财务已在办理付款确认' END AS unavailable_reason
              FROM (SELECT source_id AS reservation_id, 'ar_ap_item' AS object_type, id AS object_id, unpaid_amount_cent AS amount_cent,
                           '达到最低消费，定金退回' AS refund_reason, locked_day_close_id IS NOT NULL AS locked
                      FROM ar_ap_items
                     WHERE direction = 'payable' AND source_type = 'bar_deposit_refund' AND status = 'pending_payment'
                    UNION ALL
                    SELECT target_id, 'finance_refund', id, refund_amount_cent, reason, FALSE
                      FROM finance_refunds
                     WHERE source_type = 'bar_deposit_rejection' AND status = 'requested') p
              JOIN bar_reservations r ON r.id = p.reservation_id AND r.deposit_channel = 'cash'
              JOIN bar_tables t ON t.id = r.table_id
              LEFT JOIN (SELECT d.* FROM bar_deposit_cash_refunds d JOIN bar_shifts s ON s.id = d.shift_id AND s.status = 'open') c
                     ON c.reservation_id = r.id AND c.confirmed_at IS NULL
            """;

    private final JdbcTemplate jdbc;
    private final BarRepository repository;
    private final AuthorizationService authorizationService;
    private final BarOperationExecutor operations;
    private final SensitiveLocationGuard locationGuard;
    private final BarDepositCashPayoutService payouts;
    private final AuditDisplayNames names;

    public BarDepositCashRefundService(JdbcTemplate jdbc, BarRepository repository, AuthorizationService authorizationService,
            BarOperationExecutor operations, SensitiveLocationGuard locationGuard, BarDepositCashPayoutService payouts, AuditDisplayNames names) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.operations = operations;
        this.locationGuard = locationGuard;
        this.payouts = payouts;
        this.names = names;
    }

    @GuardedAction(capability = "bar.shift.manage")
    public PageResponse<CashRefund> list() {
        return operations.readPage(BarReadOperation.LIST_DEPOSIT_CASH_REFUNDS, () -> {
            Optional<String> bar = authorizationService.currentMerchantReadScope();
            return bar.isPresent() ? pending(" WHERE r.bar_id = ?", bar.get()) : pending("");
        });
    }

    /** 当班收银登记：金额＝待退全额；登记的班次还开着时谁都不能改写，已交班的由下一班接手。 */
    @GuardedAction(capability = "bar.shift.manage")
    @Transactional
    public CashRefund register(String reservationId, BarShiftActionRequest request) {
        String barId = requireBar(reservationId);
        Map<String, Object> audited = new LinkedHashMap<>();
        return operations.executeWriteFilling("registerBarReservationDepositCashRefund:" + reservationId,
                request == null ? null : request.idempotencyKey(), request, CashRefund.class,
                BarWriteOperation.REGISTER_DEPOSIT_CASH_REFUND, audited, () -> {
                    String actor = authorizationService.currentActor().id();
                    String shiftId = repository.findOpenShift(barId, actor).map(BarShiftRecord::id)
                            .orElseThrow(() -> ApiException.conflict("BAR_SHIFT_NOT_OPEN", "请先在本酒吧开班"));
                    int written = jdbc.update("""
                            INSERT INTO bar_deposit_cash_refunds AS d (reservation_id, shift_id, amount_cent, registered_by, registered_at)
                            VALUES (?, ?, ?, ?, ?)
                            ON CONFLICT (reservation_id) DO UPDATE SET shift_id = EXCLUDED.shift_id, amount_cent = EXCLUDED.amount_cent,
                                   registered_by = EXCLUDED.registered_by, registered_at = EXCLUDED.registered_at
                             WHERE d.confirmed_at IS NULL AND NOT EXISTS (SELECT 1 FROM bar_shifts s WHERE s.id = d.shift_id AND s.status = 'open')
                            """, reservationId, shiftId, requirePending(reservationId).amountCent(), actor, Timestamp.from(Instant.now()));
                    if (written == 0) {
                        throw ApiException.conflict("BAR_DEPOSIT_CASH_REFUND_PENDING", "该笔已登记，待另一人确认");
                    }
                    payouts.requirePending(reservationId);
                    CashRefund registered = requirePending(reservationId);
                    audited.put("amount_cent", registered.amountCent());
                    audited.put("shift_id", shiftId);
                    audited.put("registered_by", actor);
                    return registered;
                });
    }

    /** 登记人以外的人确认已把现金退给客人：付款、定金改已退、算进登记的班次在同一事务。 */
    @GuardedAction(capability = "bar.shift.manage")
    @Transactional
    public CashRefund confirm(String reservationId, BarShiftActionRequest request) {
        String barId = requireBar(reservationId);
        locationGuard.check("confirmBarReservationDepositCashRefund", () -> locationGuard.projectOfMerchant(barId));
        Map<String, Object> audited = new LinkedHashMap<>();
        return operations.executeWriteFilling("confirmBarReservationDepositCashRefund:" + reservationId,
                request == null ? null : request.idempotencyKey(), request, CashRefund.class,
                BarWriteOperation.CONFIRM_DEPOSIT_CASH_REFUND, audited, () -> {
                    Map<String, Object> registration = jdbc.queryForList("SELECT shift_id, registered_by FROM bar_deposit_cash_refunds"
                                    + " WHERE reservation_id = ? AND confirmed_at IS NULL FOR UPDATE", reservationId).stream().findFirst()
                            .orElseThrow(BarDepositCashRefundService::unavailable);
                    String shiftId = (String) registration.get("shift_id");
                    String registeredBy = (String) registration.get("registered_by");
                    AccessActor actor = authorizationService.currentActor();
                    if (actor.id().equals(registeredBy) && !authorizationService.isMasterAuthority(actor)) {
                        throw ApiException.conflict("SINGLE_HAND_CLOSE_FORBIDDEN", "须由另一人确认已把现金退给客人");
                    }
                    if (repository.findShiftByIdForUpdate(shiftId).filter(shift -> "open".equals(shift.status())).isEmpty()) {
                        throw ApiException.conflict("BAR_SHIFT_NOT_OPEN", "登记班次已交班，请由当班收银员重新登记");
                    }
                    CashRefund due = requirePending(reservationId);
                    long paid = payouts.payOut(reservationId, registeredBy, actor.id(), shiftId, request.idempotencyKey());
                    Instant now = Instant.now();
                    jdbc.update("UPDATE bar_deposit_cash_refunds SET amount_cent = ?, confirmed_by = ?, confirmed_at = ? WHERE reservation_id = ?",
                            paid, actor.id(), Timestamp.from(now), reservationId);
                    audited.put("amount_cent", paid);
                    audited.put("shift_id", shiftId);
                    audited.put("registered_by", registeredBy);
                    audited.put("confirmed_by", actor.id());
                    return new CashRefund(due.reservationId(), due.barId(), due.tableName(), due.reservedAt(), paid, due.refundReason(), shiftId,
                            registeredBy, due.registeredByName(), due.registeredAt(), actor.id(), now, null);
                });
    }

    /** 范围闸（在幂等之前）：最高权限不限；其余限本酒吧，派驻员工按派驻的酒吧。返回订台所属酒吧。 */
    private String requireBar(String reservationId) {
        String barId = repository.findReservationById(reservationId).map(BarReservationRecord::barId)
                .orElseThrow(() -> ApiException.notFound("BAR_RESERVATION_NOT_FOUND", "订台记录不存在或已被删除"));
        if (authorizationService.currentMerchantReadScope().filter(scope -> !scope.equals(barId)).isPresent()) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
        return barId;
    }

    private CashRefund requirePending(String reservationId) {
        return pending(" WHERE r.id = ?", reservationId).stream().findFirst().orElseThrow(BarDepositCashRefundService::unavailable);
    }

    private static ApiException unavailable() {
        return ApiException.conflict("BAR_DEPOSIT_CASH_REFUND_UNAVAILABLE", "没有可在收银台退的现金定金，或该笔尚未登记、已退");
    }

    private List<CashRefund> pending(String where, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(PENDING + where + " ORDER BY r.reserved_at, r.id", args);
        Map<String, String> staff = names.staffNames(rows.stream().map(row -> (String) row.get("registered_by"))
                .filter(Objects::nonNull).distinct().toList());
        return rows.stream().map(row -> new CashRefund((String) row.get("id"), (String) row.get("bar_id"), (String) row.get("table_name"),
                instant(row.get("reserved_at")), (Long) row.get("amount_cent"), (String) row.get("refund_reason"), (String) row.get("shift_id"),
                (String) row.get("registered_by"), staff.get(row.get("registered_by")), instant(row.get("registered_at")), null, null,
                (String) row.get("unavailable_reason"))).toList();
    }

    private static Instant instant(Object value) {
        return value == null ? null : ((Timestamp) value).toInstant();
    }
}
