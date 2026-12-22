package com.complex.platform.bar;

// 文件版本：V0.03

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.settlement.CommissionRetroRecovery;
import com.complex.platform.settlement.CommissionRetroResettlement;
import com.complex.platform.settlement.InternalPayDayService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 631、819 条，反结和退款后只追加计提差额。已月结拨付的派驻提成另记同一酒吧和原发薪公司的差额。 */
@Component
class BarCommissionResettlement {
    private final JdbcTemplate jdbc;
    private final BusinessDayResolver days;
    private final FinanceRepository finance;
    private final ObjectProvider<CommissionRetroRecovery> recovery;
    private final InternalPayDayService payDays;
    private final CommissionRetroResettlement retro;

    BarCommissionResettlement(JdbcTemplate jdbc, BusinessDayResolver days, FinanceRepository finance,
                              ObjectProvider<CommissionRetroRecovery> recovery, InternalPayDayService payDays,
                              CommissionRetroResettlement retro) {
        this.jdbc = jdbc;
        this.days = days;
        this.finance = finance;
        this.recovery = recovery;
        this.payDays = payDays;
        this.retro = retro;
    }

    void record(BarBillRecord bill, BarCommissionCalculationRecord previous, long base, long amount, String actor) {
        var payroll = recovery.getObject();
        payroll.lock(previous.salesStaffId());
        Instant now = Instant.now();
        String bar = bill.merchantId() == null ? bill.barId() : bill.merchantId();
        LocalDate sold = days.barBillBusinessDate(bill.id());
        YearMonth soldMonth = YearMonth.from(sold);
        // 第 819 条。账单那天已锁日结的不回写旧日，差额计入本次变动所在的月份。
        YearMonth month = finance.lockedDailyCloseExistsForDate(sold, bar)
                ? YearMonth.from(days.merchantBusinessDate(null, bar, now)) : soldMonth;
        long seq = jdbc.queryForObject("""
                INSERT INTO bar_bill_commission_adjustments(commission_id,bill_id,month,before_base_cent,after_base_cent,
                     commission_rate_bp,before_amount_cent,after_amount_cent,adjusted_by,adjusted_at)
                VALUES (?,?,?,?,?,?,?,?,?,?) RETURNING seq
                """, Long.class, previous.id(), bill.id(), month.toString(), previous.commissionBaseCent(), base,
                previous.commissionRateBp(), previous.commissionAmountCent(), amount, actor, java.sql.Timestamp.from(now));
        long delta = amount - previous.commissionAmountCent();
        if (delta != 0) transfer(bill, previous, bar, soldMonth, month, previous.id() + "#" + seq, delta, now);
        long retroDelta = retro.settle(bill.id(), base, amount, Long.toString(seq));
        if (delta < 0 || retroDelta < 0) payroll.bookReceivables(previous.salesStaffId(), false);
    }

    /** 原月已拨付的补挂差额。计入以后月份的，原月拨付（含还没做的）仍按原数，差额同样单独挂。 */
    private void transfer(BarBillRecord bill, BarCommissionCalculationRecord previous, String bar, YearMonth soldMonth, YearMonth month,
                          String source, long delta, Instant now) {
        var accrual = days.merchantBusinessDate(null, bar, previous.createdAt());
        for (Map<String,Object> row : jdbc.queryForList("""
                SELECT d.company_id, d.project_id FROM staff_dispatch_records d
                  LEFT JOIN bar_commission_settlements s ON s.month=? AND s.merchant_id=d.merchant_id AND s.company_id=d.company_id
                 WHERE d.merchant_id=? AND d.user_id=? AND d.start_date<=? AND (d.end_date IS NULL OR d.end_date>=?)
                   AND COALESCE(s.created_at>=?, ?)
                """, soldMonth.toString(), bar, previous.salesStaffId(), accrual, accrual,
                java.sql.Timestamp.from(previous.createdAt()), month.isAfter(soldMonth))) {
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
