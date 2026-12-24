package com.complex.platform.access.staff;

// 文件版本：V0.03

import static com.complex.platform.access.staff.StaffPayrollModels.*;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** 第 509 条。只对有权读取的工资单解析来源，不把显示名称写入计薪快照或来源指纹。 */
final class PayrollStatementLabels {
    private record Source(String type, String id) {}
    private final Map<Source, String> labels = new HashMap<>();
    private final String month;
    final String employeeLabel;
    final String payerCompanyName;

    PayrollStatementLabels(JdbcTemplate jdbc, PiiCipher pii, String statementId) {
        var row = jdbc.queryForMap("""
                SELECT s.month, COALESCE(e.entity_name, p.name) AS payer, s.user_id,
                       (SELECT f.name FROM staff_profiles f
                         WHERE f.user_id=s.user_id AND f.project_id=s.project_id
                           AND f.merchant_id IS NOT DISTINCT FROM s.merchant_id
                         ORDER BY f.updated_at DESC, f.id LIMIT 1) AS employee
                  FROM staff_payroll_statements s
                  LEFT JOIN business_entities e ON e.id=s.payer_company_id
                  LEFT JOIN projects p ON p.id=s.payer_company_id
                 WHERE s.id=?
                """, statementId);
        month = row.get("month").toString().replace("-", "年") + "月";
        String name = pii.decrypt((String)row.get("employee"));
        employeeLabel = name == null ? null : name + "（" + row.get("user_id") + "）";
        payerCompanyName = (String)row.get("payer");
        jdbc.query(SOURCES, rs -> {
            String label = rs.getString("label");
            if (label != null && !label.isBlank()) {
                labels.put(new Source(rs.getString("source_type"), rs.getString("source_id")), label);
            }
        }, statementId, statementId, LocalZone.ID.getId(), statementId);
    }

    Line line(Line l) {
        String label = labels.get(new Source(l.sourceType(), l.sourceId()));
        if (l.calculationSnapshot() != null && "settlement_retro".equals(l.calculationSnapshot().get("source_type"))) {
            label = Objects.toString(l.calculationSnapshot().get("note"), null);
        }
        if (label == null) {
            label = switch (l.sourceType()) {
                case "salary_component" -> month + "工资方案 · " + l.description();
                case "payroll_bonus" -> month + "奖金登记";
                case "worktime_delta" -> month + "工时核算 · " + l.description();
                default -> null;
            };
        }
        return new Line(l.id(), l.componentCode(), l.componentType(), l.description(), l.grossCent(), l.embeddedLeaveCent(),
                l.additionalLeaveCent(), l.amountCent(), l.sourceType(), l.sourceId(), l.calculationSnapshot(), label);
    }

    PendingItem pending(PendingItem item) {
        String label = labels.get(new Source(item.code(), item.sourceId()));
        String message = item.message();
        if ("BAR_ALLOCATION_PENDING".equals(item.code()) && message.startsWith(item.sourceId() + ":")) {
            message = message.substring(item.sourceId().length() + 1);
        }
        if (label != null && "BAR_ALLOCATION_PAYER_PENDING".equals(item.code())) {
            message = "该笔酒吧收入须由原发薪主体办理，不计入本主体工资";
        }
        if (label == null) {
            label = switch (item.code()) {
                case "WORKTIME_ROSTER_PENDING", "WORKTIME_BASIS_PENDING", "WORKTIME_CYCLE_PENDING" -> month + "工时核算";
                case "PERFORMANCE_BASIS_PENDING" -> month + "绩效核算";
                default -> null;
            };
        }
        return new PendingItem(item.code(), item.sourceId(), message, label);
    }

    WorkResult worktime(WorkResult result) {
        if (result == null || result.pendingItems().isEmpty()) return result;
        return new WorkResult(result.segments(), result.ordinarySeconds(), result.restDaySeconds(), result.holidaySeconds(),
                result.ordinaryOvertimeCent(), result.restDayOvertimeCent(), result.holidayOvertimeCent(),
                result.pendingItems().stream().map(this::pending).toList());
    }

    private static final String SOURCES = """
            WITH sources AS (
                SELECT source_type,source_id FROM staff_payroll_statement_lines WHERE statement_id=?
                UNION
                SELECT source_type,source_id FROM staff_payroll_pending_sources WHERE original_statement_id=?
            )
            SELECT x.source_type, x.source_id, CASE
                WHEN b.id IS NOT NULL THEN concat_ws(' · ', shop.merchant_name, b.bill_no,
                    CASE WHEN c.id IS NOT NULL THEN trim_scale(c.commission_rate_bp / 100.0)::text || '%' END)
                WHEN o.id IS NOT NULL THEN concat_ws(' · ', COALESCE(shop.merchant_name,project.name), o.item_name, o.id)
                WHEN a.id IS NOT NULL THEN concat_ws(' · ', shop.merchant_name, replace(a.month,'-','年') || '月',
                    CASE WHEN a.component_type='tip' THEN '小费分配' ELSE '服务费分配' END,
                    CASE WHEN x.source_type='BAR_ALLOCATION_PAYER_PENDING' THEN COALESCE(ep.entity_name,pp.name,a.payer_company_id) END,
                    (SELECT string_agg(bb.bill_no,'、' ORDER BY bb.bill_no)
                       FROM jsonb_array_elements_text(a.source_bill_ids) source(id)
                       JOIN bar_bills bb ON bb.id=source.id AND bb.bar_id=a.merchant_id))
                WHEN fix.id IS NOT NULL THEN replace(fix.original_month,'-','年') || '月工资补差'
                WHEN sh.id IS NOT NULL THEN to_char(sh.start_at AT TIME ZONE ?, 'YYYY-MM-DD HH24:MI') || ' 班次'
                WHEN prior.id IS NOT NULL THEN replace(prior.month,'-','年') || '月工资单'
                END AS label
              FROM sources x
              JOIN staff_payroll_statements s ON s.id=?
              LEFT JOIN bar_commission_calculations c ON x.source_type IN ('bar_commission','bar_commission_reversal','bar_commission_adjustment',
                   'BAR_COMMISSION_PENDING','BAR_INCOME_REVERSAL_PENDING') AND c.id=split_part(x.source_id,'#',1) AND c.sales_staff_id=s.user_id
              LEFT JOIN bar_bills b ON b.id=CASE WHEN x.source_type='BAR_ALLOCATION_PENDING' THEN x.source_id ELSE c.source_bill_id END
              LEFT JOIN staff_commission_ledger l ON x.source_type IN ('staff_commission_ledger','SERVICE_COMMISSION_PENDING')
                   AND l.id=x.source_id AND l.user_id=s.user_id AND l.source_type='service_order'
              LEFT JOIN service_orders o ON o.id=l.source_id AND o.performer_user_id=s.user_id
              LEFT JOIN projects project ON project.id=o.project_id
              LEFT JOIN bar_payroll_allocations a ON x.source_type IN ('bar_payroll_allocation','BAR_ALLOCATION_PAYER_PENDING',
                   'BAR_INCOME_REVERSAL_PENDING') AND a.id=split_part(x.source_id,'#',1) AND a.user_id=s.user_id
              LEFT JOIN business_entities ep ON ep.id=a.payer_company_id
              LEFT JOIN projects pp ON pp.id=a.payer_company_id
              LEFT JOIN merchants shop ON shop.id=COALESCE(b.bar_id, o.bar_id, a.merchant_id)
              LEFT JOIN staff_payroll_corrections fix ON x.source_type IN ('payroll_correction','CORRECTION_SCOPE_PENDING',
                   'CORRECTION_BASIS_PENDING') AND fix.id=x.source_id AND fix.user_id=s.user_id
              LEFT JOIN staff_shift_schedules sh ON x.source_type IN ('ATTENDANCE_TIME_PENDING','ATTENDANCE_INTERVAL_PENDING')
                   AND sh.id=x.source_id AND sh.user_id=s.user_id
              LEFT JOIN staff_payroll_pending_sources old ON x.source_type='HISTORICAL_PAYROLL_PENDING'
                   AND old.id=x.source_id AND old.user_id=s.user_id
              LEFT JOIN staff_payroll_statements prior ON prior.id=old.original_statement_id
            """;
}
