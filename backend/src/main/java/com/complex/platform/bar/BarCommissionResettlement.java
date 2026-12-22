package com.complex.platform.bar;

// 文件版本：V0.02

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.settlement.CommissionRetroRecovery;
import com.complex.platform.settlement.InternalPayDayService;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 631 条，反结后只追加计提差额。已月结拨付的派驻提成另记同一酒吧和原发薪公司的差额。 */
@Component
class BarCommissionResettlement {
    private final JdbcTemplate jdbc;
    private final BusinessDayResolver days;
    private final FinanceRepository finance;
    private final ObjectProvider<CommissionRetroRecovery> recovery;
    private final InternalPayDayService payDays;

    BarCommissionResettlement(JdbcTemplate jdbc, BusinessDayResolver days, FinanceRepository finance,
                              ObjectProvider<CommissionRetroRecovery> recovery, InternalPayDayService payDays) {
        this.jdbc = jdbc;
        this.days = days;
        this.finance = finance;
        this.recovery = recovery;
        this.payDays = payDays;
    }

    void record(BarBillRecord bill, BarCommissionCalculationRecord previous, long base, long amount, String actor) {
        var payroll = recovery.getObject();
        payroll.lock(previous.salesStaffId());
        Instant now = Instant.now();
        if (jdbc.update("""
                INSERT INTO bar_bill_commission_adjustments(commission_id,bill_id,reopen_count,before_base_cent,after_base_cent,
                     commission_rate_bp,before_amount_cent,after_amount_cent,adjusted_by,adjusted_at)
                VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT (commission_id,reopen_count) DO NOTHING
                """, previous.id(), bill.id(), bill.reopenCount(), previous.commissionBaseCent(), base,
                previous.commissionRateBp(), previous.commissionAmountCent(), amount, actor, java.sql.Timestamp.from(now)) == 0) {
            return;
        }
        long delta = amount - previous.commissionAmountCent();
        if (delta == 0) return;
        if (delta < 0) payroll.bookReceivables(previous.salesStaffId(), false);

        String bar = bill.merchantId() == null ? bill.barId() : bill.merchantId();
        var accrual = days.merchantBusinessDate(null, bar, previous.createdAt());
        YearMonth month = YearMonth.from(days.barBillBusinessDate(bill.id()));
        for (Map<String,Object> row : jdbc.queryForList("""
                SELECT s.company_id, s.project_id FROM bar_commission_settlements s
                  JOIN staff_dispatch_records d ON s.merchant_id=d.merchant_id AND s.company_id=d.company_id
                 WHERE s.month=? AND s.merchant_id=? AND s.created_at>=?
                   AND d.user_id=? AND d.start_date<=? AND (d.end_date IS NULL OR d.end_date>=?)
                """, month.toString(), bar, java.sql.Timestamp.from(previous.createdAt()), previous.salesStaffId(), accrual, accrual)) {
            String source = previous.id() + "#" + bill.reopenCount();
            String key = Hashing.idempotencyCode(source);
            String item = "arap_dcs_" + key;
            long cents = Math.abs(delta);
            String project = (String) row.get("project_id");
            // 第 803 条。本次新挂的账按现在的时刻排付款日，原月结的付款日可能已过。
            var schedule = payDays.schedule("dispatch_commission_transfer", project, month.atDay(1), now);
            var entry = new ArApItemRecord(item, "ARAP-DCS-" + key, delta > 0 ? "payable" : "receivable",
                    (String) row.get("company_id"), "dispatch_commission_transfer", source, cents, 0L, cents, "CNY",
                    schedule.dueDate(), month.toString(), delta > 0 ? "pending_payment" : "pending_collection",
                    now, now, bar, project, null, null, "派驻提成重结差额（" + bill.billNo() + "）");
            finance.appendArApItem(entry);
            payDays.record(entry, schedule, project);
            finance.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + item, item, "dispatch_commission_transfer", source, cents, now));
        }
    }
}
