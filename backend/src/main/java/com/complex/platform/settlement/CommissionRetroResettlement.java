package com.complex.platform.settlement;

// 文件版本：V0.03

import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.money.MoneyRounding;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 822 条。已执行过费率追溯的提成，账单重结后按追溯后的费率对变化部分再补一条追溯调整。台账行编号＝原追溯行编号＋「~」＋本次序号。 */
@Component
public class CommissionRetroResettlement {
    private final JdbcTemplate jdbc;
    private final JdbcStaffRepository staff;
    private final BusinessDayResolver days;
    private final RetroLedger ledger;

    CommissionRetroResettlement(JdbcTemplate jdbc, JdbcStaffRepository staff, BusinessDayResolver days, RetroLedger ledger) {
        this.jdbc = jdbc;
        this.staff = staff;
        this.days = days;
        this.ledger = ledger;
    }

    /** 第 1106 条起按提成行。baseCent、amountCent 为重结后的基数与按原费率算的提成，作废传 0。返回本次补的追溯差额，没有追溯过的为 0。 */
    public long settle(String commissionId, long baseCent, long amountCent, String key) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT i.application_id, i.adjustment_ref, r.rate_bp, c.sales_staff_id, c.created_at, c.source_bill_id, b.bill_no, b.bar_id,
                       COALESCE(b.merchant_id, b.bar_id) AS merchant_id, %s AS bar_company,
                       (SELECT COALESCE(SUM(l.amount_cent), 0) FROM settlement_config_retro_items x
                          JOIN staff_commission_ledger l ON l.source_type = 'settlement_retro' AND l.source_id = x.application_id
                           AND l.user_id = c.sales_staff_id AND (split_part(l.id, '~', 1) = x.adjustment_ref OR l.id = x.reversal_ref)
                         WHERE x.phase = 'executed' AND x.document_type = i.document_type AND x.document_id = c.id) AS posted
                  FROM bar_commission_calculations c
                  JOIN bar_bills b ON b.id = c.source_bill_id
                  JOIN settlement_config_retro_items i ON i.document_type = 'bar_commission_calculation' AND i.document_id = c.id
                   AND i.phase = 'executed' AND i.adjustment_ref IS NOT NULL
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id AND a.status = 'executed'
                  JOIN bar_commission_rate_configs r ON r.id = a.config_id AND r.role_type = c.sales_role_type
                  LEFT JOIN merchants m ON m.id = COALESCE(b.merchant_id, b.bar_id)
                 WHERE c.id = ? ORDER BY a.executed_at DESC, a.id DESC LIMIT 1
                """.formatted(JdbcStaffRepository.BAR_SETTLEMENT_COMPANY), commissionId);
        if (rows.isEmpty()) return 0L;
        Map<String, Object> row = rows.getFirst();
        long delta = MoneyRounding.bpsOf(baseCent, ((Number) row.get("rate_bp")).intValue()) - amountCent - ((Number) row.get("posted")).longValue();
        if (delta == 0L) return 0L;

        Instant now = Instant.now();
        String user = (String) row.get("sales_staff_id"), application = (String) row.get("application_id");
        String bar = (String) row.get("merchant_id"), id = row.get("adjustment_ref") + "~" + key;
        LocalDate today = days.businessDate(null, (String) row.get("bar_id"), now);
        String month = YearMonth.from(today).toString();
        staff.lockPayrollEmployee(user);
        staff.insertCommission(id, user, month, CommissionRateRetroRecalculator.LEDGER_SOURCE, application, delta,
                "卡座提成追溯" + (delta > 0 ? "补付" : "追收") + "（账单 " + row.get("bill_no") + " 提成重算）", now);
        staff.dispatchAt(user, bar, ((java.sql.Timestamp) row.get("created_at")).toInstant())
                .filter(dispatch -> !dispatch.companyId().equals(row.get("bar_company"))).ifPresent(dispatch -> {
            var exec = new SettlementConfigRetroRecalculator.RetroExecution(application, null, CommissionRateRetroRecalculator.FEE_LABEL, now, false,
                    today, month, 0, null, Map.of(), 0L, new SettlementConfigRetroRecalculator.RetroParties());
            ledger.post(exec, new RetroLedger.Entry(application, "dispatch", delta, "entity", dispatch.companyId(), bar, dispatch.projectId(),
                    dispatch.projectId(), CommissionRateRetroRecalculator.DISPATCH_SOURCE, id,
                    List.of(YearMonth.from(days.barBillBusinessDate((String) row.get("source_bill_id"))).toString()), month,
                    StaffService.nextInternalPayDayAfter(staff.internalSettlementPayDays(), today), "派驻、营销人员提成", null, null, null));
        });
        return delta;
    }
}
