package com.complex.platform.access.staff;

// 文件版本：V0.02

import static com.complex.platform.access.staff.StaffPayrollModels.Line;
import static com.complex.platform.access.staff.StaffPayrollModels.PendingItem;
import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.settlement.CommissionRetroRecovery.SettledOff;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** 第 507 条。作废提成按定格实发额回收，服务费和小费按负分配原件回收，工资与离职转应收共用一份余额。 */
public final class BarIncomeRecovery {
    private BarIncomeRecovery() {}

    /** former 非空＝这笔钱当时由别的公司发，员工已换发薪公司（第 889 条）。 */
    private record Balance(String kind, String id, String component, long total, long taken, long remaining, List<String> bills, long segments, long booked, boolean voided,
                           FormerPayer.Origin former) {
        String label() {
            if (former != null) return former.label(remaining > 0, component);
            if (remaining < 0) return "酒吧提成重结补发";
            return switch (component) {
                case "tip" -> "小费冲回";
                case "service_fee" -> "服务费冲回";
                default -> voided ? "酒吧提成冲回（账单作废并冲正）" : "酒吧提成重结冲回";
            };
        }

        Line line(long amount, String source, Map<String, Object> facts) {
            var snapshot = new LinkedHashMap<>(facts);
            if (former != null) former.mark(snapshot);
            return new Line(null, component, component, label(), amount, 0, 0, amount, source, segment(this), snapshot);
        }
    }

    /** 计入以后月份的提成差额到那个月才进工资，已离职的不再等。补以前月份的单，算到已定格的最后一个月，不把后来扣过的又补出来。 */
    static String cutoff(JdbcTemplate jdbc, String user, String month, boolean departed) {
        return departed ? "9999-12"
                : jdbc.queryForObject("SELECT GREATEST(?, MAX(month)) FROM staff_payroll_statements WHERE user_id=?", String.class, month, user);
    }

    /** 分配原件属于别的发薪主体的，只在同一账单同一项已由那家工资单发过时才算换公司；没发过的仍由那家办理。 */
    private static List<Balance> open(JdbcTemplate jdbc, String user, String payer, String month, boolean departed) {
        return jdbc.query("""
                WITH original AS (
                    SELECT 'bar_commission_reversal' AS kind, c.id, 'commission' AS component,
                           l.amount_cent - CASE WHEN c.status='void' THEN 0 ELSE c.commission_amount_cent END AS total,
                           s.month, ARRAY[c.bill_id] AS bills, c.status='void' AS voided, s.id AS statement_id, COALESCE(b.merchant_id, b.bar_id) AS bar
                      FROM staff_payroll_statement_lines l
                      JOIN staff_payroll_statements s ON s.id=l.statement_id
                      JOIN bar_commission_as_of(?) c ON c.id=l.source_id
                      JOIN bar_bills b ON b.id=c.bill_id
                     WHERE l.source_type='bar_commission' AND s.user_id=?
                       AND (c.status='void' OR (b.settlement_status='settled' AND c.status='calculated'))
                    UNION ALL
                    SELECT 'bar_payroll_allocation', a.id, a.component_type, -a.amount_cent, a.month,
                           ARRAY(SELECT jsonb_array_elements_text(a.source_bill_ids)), false, paid.id, NULL
                      FROM bar_payroll_allocations a LEFT JOIN LATERAL (
                          SELECT s.id FROM bar_payroll_allocations o
                            JOIN staff_payroll_statement_lines l ON l.source_type='bar_payroll_allocation' AND l.source_id=o.id
                            JOIN staff_payroll_statements s ON s.id=l.statement_id AND s.payer_company_id=o.payer_company_id
                           WHERE o.user_id=a.user_id AND o.merchant_id=a.merchant_id AND o.component_type=a.component_type
                             AND o.payer_company_id=a.payer_company_id AND o.source_bill_ids=a.source_bill_ids AND o.amount_cent>0
                           ORDER BY s.month, s.id LIMIT 1
                      ) paid ON TRUE
                     WHERE a.status='confirmed' AND a.user_id=?
                       AND CASE WHEN a.payer_company_id=? THEN a.amount_cent<0 ELSE paid.id IS NOT NULL END
                ), balances AS (
                    SELECT o.*, COALESCE(paid.net,0) AS taken, COALESCE(paid.segments,0) AS segments,
                           COALESCE((SELECT SUM(x.amount_cent) FROM ar_ap_item_sources x
                              WHERE x.source_type=o.kind AND x.source_id=o.id),0) AS booked
                      FROM original o LEFT JOIN LATERAL (
                          SELECT SUM(-l.amount_cent) AS net, SUM(abs(l.amount_cent)) AS segments
                            FROM staff_payroll_statement_lines l
                           WHERE (l.source_type=o.kind OR (o.kind='bar_commission_reversal' AND l.source_type='bar_commission_adjustment'))
                             AND (l.source_id=o.id OR starts_with(l.source_id, o.id || '#'))
                      ) paid ON TRUE WHERE o.month<=?
                )
                SELECT x.*, total-taken-booked AS remaining, s.payer_company_id AS former_payer, COALESCE(e.entity_name, p.name, s.payer_company_id) AS payer_name,
                       s.project_id AS former_project, s.merchant_id AS former_merchant
                  FROM balances x LEFT JOIN staff_payroll_statements s ON s.id=x.statement_id AND s.payer_company_id<>?
                  LEFT JOIN business_entities e ON e.id=s.payer_company_id LEFT JOIN projects p ON p.id=s.payer_company_id
                 WHERE total<>taken+booked ORDER BY x.month, kind, x.id
                """, (rs,n) -> new Balance(rs.getString("kind"), rs.getString("id"), rs.getString("component"),
                rs.getLong("total"), rs.getLong("taken"), rs.getLong("remaining"), List.of((String[]) rs.getArray("bills").getArray()),
                rs.getLong("segments"), rs.getLong("booked"), rs.getBoolean("voided"), rs.getString("former_payer") == null ? null
                        : new FormerPayer.Origin(rs.getString("statement_id"), rs.getString("former_payer"), rs.getString("payer_name"),
                                rs.getString("former_project"), rs.getString("former_merchant"), rs.getString("bar"))),
                cutoff(jdbc, user, month, departed), user, user, payer, departed ? "9999-12" : month, payer);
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
            lines.add(b.line(extra, "commission".equals(b.component()) ? "bar_commission_adjustment" : b.kind(),
                    Map.of("source_bill_ids", b.bills(), "taken_before_cent", b.taken())));
            left = Math.addExact(left, extra);
        }
        for (Balance b : balances) {
            if (b.remaining() < 0) continue;
            long take = Math.min(left, b.remaining());
            if (take > 0) {
                lines.add(b.line(-take, b.kind(), Map.of("total_cent", b.total(), "taken_before_cent", b.taken(), "remaining_cent", b.remaining() - take,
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

    /** 调用方持员工工资锁。已离职但还未定格离职工资的，仍先由工资扣；换过公司的记在原公司名下（第 889 条）。 */
    public static void book(JdbcTemplate jdbc, FinanceRepository finance, String user, SettledOff so,
                            BusinessDayResolver days, JdbcStaffRepository staff) {
        for (Balance b : open(jdbc, user, so.payerCompanyId(), "", true)) {
            if (b.remaining() <= 0) continue;
            String project = b.former() == null ? so.projectId() : b.former().project();
            Instant now = Instant.now();
            LocalDate today = days.merchantBusinessDate(project, null, now);
            String month = java.time.YearMonth.from(today).toString();
            LocalDate due = StaffService.nextInternalPayDayAfter(staff.internalSettlementPayDays(), today);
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
                    """, so.statementId(), user, b.id());
        }
    }
}
