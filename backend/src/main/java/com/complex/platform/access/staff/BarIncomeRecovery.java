package com.complex.platform.access.staff;

// 文件版本：V0.01

import static com.complex.platform.access.staff.StaffPayrollModels.Line;
import static com.complex.platform.access.staff.StaffPayrollModels.PendingItem;
import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.settlement.CommissionRetroRecovery.SettledOff;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** 第 507 条。作废提成按定格实发额回收，服务费和小费按负分配原件回收，工资与离职转应收共用一份余额。 */
public final class BarIncomeRecovery {
    private BarIncomeRecovery() {}

    private record Balance(String kind, String id, String component, long total, long taken, long remaining, List<String> bills, long segments, long booked, boolean voided) {
        String label() {
            return switch (component) {
                case "tip" -> "小费冲回";
                case "service_fee" -> "服务费冲回";
                default -> voided ? "酒吧提成冲回（账单作废并冲正）" : "酒吧提成重结冲回";
            };
        }
    }

    private static List<Balance> open(JdbcTemplate jdbc, String user, String payer, String month, boolean departed) {
        return jdbc.query("""
                WITH original AS (
                    SELECT 'bar_commission_reversal' AS kind, c.id, 'commission' AS component,
                           l.amount_cent - CASE WHEN c.status='void' THEN 0 ELSE c.commission_amount_cent END AS total,
                           s.month, s.payer_company_id, ARRAY[c.bill_id] AS bills, c.status='void' AS voided
                      FROM staff_payroll_statement_lines l
                      JOIN staff_payroll_statements s ON s.id=l.statement_id
                      JOIN bar_commission_current c ON c.id=l.source_id
                      JOIN bar_bills b ON b.id=c.bill_id
                     WHERE l.source_type='bar_commission' AND s.user_id=?
                       AND (c.status='void' OR (b.reopen_count>0 AND b.settlement_status='settled' AND c.status='calculated'))
                    UNION ALL
                    SELECT 'bar_payroll_allocation', a.id, a.component_type, -a.amount_cent, a.month, a.payer_company_id,
                           ARRAY(SELECT jsonb_array_elements_text(a.source_bill_ids)), false
                      FROM bar_payroll_allocations a
                     WHERE a.status='confirmed' AND a.user_id=? AND a.amount_cent<0
                ), balances AS (
                    SELECT o.*, COALESCE(paid.net,0) AS taken, COALESCE(paid.segments,0) AS segments,
                           COALESCE((SELECT SUM(x.amount_cent) FROM ar_ap_item_sources x
                              WHERE x.source_type=o.kind AND x.source_id=o.id),0) AS booked
                      FROM original o LEFT JOIN LATERAL (
                          SELECT SUM(-l.amount_cent) AS net, SUM(abs(l.amount_cent)) AS segments
                            FROM staff_payroll_statement_lines l
                           WHERE (l.source_type=o.kind OR (o.kind='bar_commission_reversal' AND l.source_type='bar_commission_adjustment'))
                             AND (l.source_id=o.id OR starts_with(l.source_id, o.id || '#'))
                      ) paid ON TRUE WHERE o.payer_company_id=? AND (o.month<=? OR ?)
                )
                SELECT *, total-taken-booked AS remaining FROM balances WHERE total<>taken+booked ORDER BY month, kind, id
                """, (rs,n) -> new Balance(rs.getString("kind"), rs.getString("id"), rs.getString("component"),
                rs.getLong("total"), rs.getLong("taken"), rs.getLong("remaining"), List.of((String[]) rs.getArray("bills").getArray()),
                rs.getLong("segments"), rs.getLong("booked"), rs.getBoolean("voided")),
                user, user, payer, month, departed);
    }

    // 已扣又补发后净额可能回到原值。分段键按累计绝对金额递增，避免与先前那次碰撞。
    private static String segment(Balance b) {
        return b.segments() == 0 ? b.id() : b.id() + "#" + b.segments();
    }

    static long deduct(JdbcTemplate jdbc, String user, String month, String payer, boolean departed, long available,
                       List<Line> lines, List<PendingItem> pending) {
        long left = available;
        List<Balance> balances = open(jdbc, user, payer, month, departed);
        for (Balance b : balances) {
            if (b.remaining() >= 0) continue;
            long extra = -b.remaining();
            lines.add(new Line(null,"commission","commission","酒吧提成重结补发",extra,0,0,extra,"bar_commission_adjustment",
                    segment(b),Map.of("source_bill_ids", b.bills(), "taken_before_cent", b.taken())));
            left = Math.addExact(left, extra);
        }
        for (Balance b : balances) {
            if (b.remaining() < 0) continue;
            long take = Math.min(left, b.remaining());
            if (take > 0) {
                String id = segment(b);
                lines.add(new Line(null, b.component(), b.component(), b.label(), -take, 0, 0, -take, b.kind(), id,
                        Map.of("total_cent", b.total(), "taken_before_cent", b.taken(), "remaining_cent", b.remaining() - take,
                                "source_bill_ids", b.bills())));
                left -= take;
            }
            if (take < b.remaining()) {
                pending.add(new PendingItem("BAR_INCOME_REVERSAL_PENDING", b.id(), b.label() + "还剩 "
                        + BigDecimal.valueOf(b.remaining() - take, 2).toPlainString() + " 元"
                        + (departed ? "，离职结算扣不完的转应收，由财务追" : "，下个月工资接着扣")));
            }
        }
        return available - left;
    }

    /** 调用方持员工工资锁。已离职但还未定格离职工资的，仍先由工资扣。 */
    public static void book(JdbcTemplate jdbc, FinanceRepository finance, String user, SettledOff so,
                            BusinessDayResolver days, JdbcStaffRepository staff) {
        List<Balance> balances = open(jdbc, user, so.payerCompanyId(), "", true).stream().filter(b -> b.remaining() > 0).toList();
        if (balances.isEmpty()) return;
        Instant now = Instant.now();
        String statement = so.statementId();
        String project = so.projectId();
        LocalDate today = days.merchantBusinessDate(project, null, now);
        String month = java.time.YearMonth.from(today).toString();
        LocalDate due = StaffService.nextInternalPayDayAfter(staff.internalSettlementPayDays(), today);
        for (Balance b : balances) {
            // 再次重结只追新增差额。应收按已挂金额分段，来源仍关联同一原件。
            String source = b.booked() == 0 ? b.id() : b.id() + "#" + b.booked();
            String key = Hashing.idempotencyCode(b.kind() + ":" + source);
            String item = "arap_bir_" + key;
            finance.appendArApItem(new ArApItemRecord(item, "ARAP-BIR-" + key, "receivable", user, "staff_bar_recovery", source,
                    b.remaining(), 0L, b.remaining(), "CNY", due, month, "pending_collection", now, now, null, project,
                    null, null, "离职员工的" + b.label()));
            finance.saveArApItemSource(new ArApItemSourceRecord("src_bir_" + key, item, b.kind(), b.id(), b.remaining(), now));
            jdbc.update("""
                    UPDATE staff_payroll_pending_sources SET status='resolved',resolved_statement_id=?,resolved_at=clock_timestamp()
                     WHERE user_id=? AND source_type='BAR_INCOME_REVERSAL_PENDING' AND source_id=? AND status='pending'
                    """, statement, user, b.id());
        }
    }
}
