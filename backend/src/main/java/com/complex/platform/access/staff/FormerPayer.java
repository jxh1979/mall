package com.complex.platform.access.staff;

// 文件版本：V0.01

import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.settlement.InternalPayDayService;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第 889 条（规矩 102）：员工换了发薪公司，原公司以前多发少发的提成、小费、服务费由现在的公司在工资里接着扣、接着补，两家公司之间再挂内部往来。
 * 只认当时发过这笔钱的工资单：酒吧分配的发薪主体本来就可以与工资的不同，没有发过的不算换公司。
 */
public final class FormerPayer {
    /** 往来来源、付账日钱路、付款确认类型同名。 */
    public static final String SOURCE = "former_payer_transfer";

    private FormerPayer() {}

    /** 当时发这笔钱的工资单及其发薪公司；bar 是提成所在酒吧，小费与服务费为空。 */
    public record Origin(String statementId, String payer, String payerName, String project, String merchant, String bar) {
        String label(boolean overpaid, String component) {
            return "原公司" + payerName + (overpaid ? "多发的" : "少发的")
                    + switch (component) { case "tip" -> "小费"; case "service_fee" -> "服务费"; default -> "提成"; };
        }

        /** 记进工资行快照，两家公司的往来、酒吧人工与主体利润都从工资行取原公司。 */
        void mark(Map<String, Object> snapshot) {
            snapshot.put("former_payer_id", payer);
            snapshot.put("former_merchant_id", merchant);
            snapshot.put("former_bar_id", bar);
        }
    }

    /** 工资单定格后按原公司、方向各挂一笔，不轧差（BSM:755）：扣下的由新公司付给原公司，补发的由原公司付给新公司。 */
    public static void book(JdbcTemplate jdbc, FinanceRepository finance, InternalPayDayService payDays, String statement) {
        Instant now = Instant.now();
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT s.project_id, s.merchant_id, s.month, l.calculation_snapshot->>'former_payer_id' AS former, l.amount_cent < 0 AS taken,
                       abs(SUM(l.amount_cent)) AS cent
                  FROM staff_payroll_statement_lines l JOIN staff_payroll_statements s ON s.id = l.statement_id
                 WHERE s.id = ? AND l.calculation_snapshot->>'former_payer_id' IS NOT NULL
                 GROUP BY 1, 2, 3, 4, 5 ORDER BY 4, 5
                """, statement)) {
            String project = (String) row.get("project_id"), month = (String) row.get("month"), former = (String) row.get("former");
            boolean taken = (Boolean) row.get("taken");
            long cent = ((Number) row.get("cent")).longValue();
            var schedule = payDays.schedule(SOURCE, project, YearMonth.parse(month).atDay(1), now);
            String key = Hashing.idempotencyCode(statement + "|" + former + "|" + taken);
            var item = new ArApItemRecord("arap_fpt_" + key, "ARAP-FPT-" + key, taken ? "payable" : "receivable", former, SOURCE,
                    statement + ":" + Hashing.idempotencyCode(former), cent, 0L, cent, "CNY", schedule.dueDate(), month,
                    taken ? "pending_payment" : "pending_collection", now, now, (String) row.get("merchant_id"), project);
            finance.appendArApItem(item);
            payDays.record(item, schedule, project);
            finance.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + item.id(), item.id(), SOURCE, statement, cent, now));
        }
    }
}
