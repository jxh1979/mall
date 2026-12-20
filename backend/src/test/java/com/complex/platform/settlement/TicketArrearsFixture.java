package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.common.LocalZone;
import java.time.LocalDate;
import java.time.YearMonth;
import org.springframework.jdbc.core.JdbcTemplate;

/** 退租终审已落账，还有未清票务应收。实际退租和押金抵扣由 ContractTicketDebtProdHttpTests 验证。 */
record TicketArrearsFixture(JdbcTemplate jdbc, String id) {
    static TicketArrearsFixture pending(JdbcTemplate jdbc, String merchant, String subject) {
        String id = "st_ar_" + System.nanoTime();
        LocalDate today = LocalDate.now(LocalZone.ID);
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, project_id,
                                       effective_date, expiry_date, lifecycle_status, rent_terms, created_at, updated_at)
                SELECT ?, id, ?, ?, project_id,
                       ?, ?, 'terminated', '{}'::jsonb, now(), now() FROM merchants WHERE id = ?
                """, id, subject, subject, today.minusYears(1), today, merchant);
        jdbc.update("""
                INSERT INTO contract_settlements (id, contract_id, trigger_type, status, project_id, settlement_items)
                SELECT ?, id, 'move_out', 'arrears_collecting', project_id,
                       jsonb_build_array(jsonb_build_object('item', 'unpaid_receivable_summary', 'throughMonth', ?::text))
                  FROM contracts WHERE id = ?
                """, id, YearMonth.from(today).toString(), id);
        return new TicketArrearsFixture(jdbc, id);
    }

    String status() {
        return jdbc.queryForObject("SELECT status FROM contract_settlements WHERE id = ?", String.class, id);
    }
}
