package com.complex.platform.finance;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 ED 段第 641 条：收银台当场退现金定金的财务落账，只给 BarDepositCashRefundService 用（范围、登记与第二人确认由它判，调用方提供事务）。
 * 看-21 操作员准当场退，所以不等付款确认、不看退款额度；财务已发起付款确认或营业日已日结锁定的仍归财务办。
 */
@Service
public class BarDepositCashPayoutService {

    private record Pending(boolean refund, String id, long amountCent) {
    }

    private final JdbcTemplate jdbc;
    private final FinanceRepository repository;
    private final FinanceService financeService;

    public BarDepositCashPayoutService(JdbcTemplate jdbc, FinanceRepository repository, FinanceService financeService) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.financeService = financeService;
    }

    /** 锁住并核对这笔现金定金仍待退、财务没在办。发起付款确认也先锁同一行，两边不会同时成功。 */
    public void requirePending(String reservationId) {
        lock(reservationId);
    }

    /** 付清并回写定金已退（发退回通知沿用既有事件）；返回实付金额。 */
    public long payOut(String reservationId, String registeredBy, String confirmedBy, String shiftId, String idempotencyKey) {
        Pending pending = lock(reservationId);
        if (!pending.refund()) {
            financeService.settleArApItem(pending.id(), pending.amountCent(), "cash", null, null, idempotencyKey, "bar.shift.manage");
            return pending.amountCent();
        }
        FinanceRefundRecord refund = repository.findRefundById(pending.id(), true).orElseThrow();
        repository.appendRefundAttempt(new FinanceRefundAttemptRecord("refund_attempt_" + UUID.randomUUID().toString().replace("-", ""),
                refund.id(), "confirm", "success", "manual_verified", shiftId, "收银台当场退现金", shiftId, registeredBy, confirmedBy,
                List.of(), Instant.now()));
        financeService.saveRefundState(financeService.refundState(refund, "success", "manual_verified", shiftId));
        return pending.amountCent();
    }

    private Pending lock(String reservationId) {
        Map<String, Object> payable = first("SELECT a.id, a.unpaid_amount_cent AS amount_cent, a.locked_day_close_id FROM ar_ap_items a"
                + " JOIN bar_reservations r ON r.id = a.source_id AND r.deposit_channel = 'cash' WHERE a.direction = 'payable'"
                + " AND a.source_type = 'bar_deposit_refund' AND a.source_id = ? AND a.status = 'pending_payment' FOR UPDATE OF a", reservationId);
        if (payable != null && payable.get("locked_day_close_id") != null) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED", "所属营业日已日结锁定，请由财务走补录");
        }
        Map<String, Object> due = payable != null ? payable : first("SELECT id, refund_amount_cent AS amount_cent FROM finance_refunds"
                + " WHERE source_type = 'bar_deposit_rejection' AND target_id = ? AND refund_channel = 'cash' AND status = 'requested' FOR UPDATE",
                reservationId);
        if (due == null) {
            throw ApiException.conflict("BAR_DEPOSIT_CASH_REFUND_UNAVAILABLE", "没有可在收银台退的现金定金，或该笔已退");
        }
        String id = (String) due.get("id");
        if (jdbc.queryForObject("SELECT count(*) FROM payment_confirmations WHERE object_type = ? AND object_id = ?"
                + " AND status IN ('pending_review', 'approved')", Integer.class, payable != null ? "ar_ap_item" : "finance_refund", id) > 0) {
            throw ApiException.conflict("PAYMENT_CONFIRMATION_EXISTS", "财务已在办理付款确认");
        }
        return new Pending(payable == null, id, (Long) due.get("amount_cent"));
    }

    private Map<String, Object> first(String sql, String reservationId) {
        return jdbc.queryForList(sql, reservationId).stream().findFirst().orElse(null);
    }
}
