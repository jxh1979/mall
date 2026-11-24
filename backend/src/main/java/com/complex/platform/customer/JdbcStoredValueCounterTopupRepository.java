package com.complex.platform.customer;

// 文件版本：V0.01

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 第十八批 CT 段 424-R3：柜台开卡充值的收款登记（V854 stored_value_counter_topups；V855 兼记综合体通用卡，第十八批裁决 105 A3）。 */
@Repository
public class JdbcStoredValueCounterTopupRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public JdbcStoredValueCounterTopupRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 柜台开卡充值可选的综合体（{@link StoredValueCounterTopupService#projects}）。 */
    public record CounterTopupProject(String projectId, String projectName) {
    }

    /** merchantId 与 projectId 恰有一个：商户卡记发卡商户，通用卡记所办综合体与预收台账行。 */
    public void insert(String txnId, String merchantId, String projectId, String paymentMethod, String posTransactionNo, String cashierStaffId,
            String prepaidItemId, Instant at) {
        jdbc.update("""
                INSERT INTO stored_value_counter_topups (txn_id, merchant_id, project_id, payment_method, pos_transaction_no, cashier_staff_id,
                    prepaid_item_id, created_at)
                VALUES (:txn_id, :merchant_id, :project_id, :payment_method, :pos_transaction_no, :cashier_staff_id, :prepaid_item_id, :created_at)
                """, new MapSqlParameterSource().addValue("txn_id", txnId).addValue("merchant_id", merchantId).addValue("project_id", projectId)
                .addValue("payment_method", paymentMethod).addValue("pos_transaction_no", posTransactionNo)
                .addValue("cashier_staff_id", cashierStaffId).addValue("prepaid_item_id", prepaidItemId).addValue("created_at", Timestamp.from(at)));
    }

    public boolean projectActive(String projectId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM projects WHERE id = :id AND status = 'active')",
                Map.of("id", projectId), Boolean.class));
    }

    public List<CounterTopupProject> activeProjects() {
        return jdbc.query("SELECT id, name FROM projects WHERE status = 'active' ORDER BY name, id", Map.of(),
                (rs, n) -> new CounterTopupProject(rs.getString("id"), rs.getString("name")));
    }
}
