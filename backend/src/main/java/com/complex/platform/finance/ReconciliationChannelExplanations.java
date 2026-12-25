package com.complex.platform.finance;

// 文件版本：V0.01

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第 1121 条 1121-R2（ENUM:202「两者与渠道对账单不符的由渠道限期说明」；ENUM:191「各阶段由财务岗全程负责」）：差异上的请渠道说明、渠道说明与逾期提醒。
 * 三句更新都带原状态条件，并发时只赢一次。
 */
@Repository
class ReconciliationChannelExplanations {

    /** 五种支付通路与五个第三方平台，口径同 {@code SalesGoLiveChecks.routeFees} 与 {@link PaymentConfirmationService#channelLabel}。 */
    static final List<String> CHANNELS = List.of("wechat", "alipay", "unionpay", "aggregate_pay", "pos",
            "meituan", "dianping", "douyin", "koubei", "eleme");

    record Overdue(String differenceId, String responsibleUserId, String channel, Instant dueAt) {
    }

    private final JdbcTemplate jdbc;

    ReconciliationChannelExplanations(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 该渠道说明期限在停留时限里的阶段值。 */
    static String stage(String channel) {
        return "channel:" + channel;
    }

    /** 差异所属项目给该渠道配的说明期限（工作日），没配为空；项目口径同 {@link JdbcFinanceRepository#listReconciliationEscalationCandidates}。 */
    Optional<Integer> workingDays(String differenceId, String channel) {
        return jdbc.queryForList("""
                SELECT l.working_days
                  FROM finance_reconciliation_differences d
                  JOIN finance_reconciliation_batches b ON b.id = d.batch_id
                  LEFT JOIN merchants m ON m.id = b.scope_id AND b.scope_type IN ('merchant', 'bar')
                  JOIN finance_reconciliation_stage_limits l
                    ON l.project_id = CASE WHEN b.scope_type = 'project' THEN b.scope_id ELSE m.project_id END AND l.stage = ?
                 WHERE d.id = ?
                """, Integer.class, stage(channel), differenceId).stream().findFirst();
    }

    /** 请渠道说明：待识别、待处理且没请过的才成立。 */
    boolean request(String differenceId, String channel, Instant now, Instant dueAt) {
        return jdbc.update("""
                UPDATE finance_reconciliation_differences
                   SET explanation_channel = ?, explanation_requested_at = ?, explanation_due_at = ?
                 WHERE id = ? AND status IN ('pending_identification', 'pending_handling') AND explanation_requested_at IS NULL
                """, channel, Timestamp.from(now), Timestamp.from(dueAt), differenceId) == 1;
    }

    /** 登记渠道说明：请过且还没提交复核的才成立，逾期后才回的也收。 */
    boolean explain(String differenceId, String explanation) {
        return jdbc.update("""
                UPDATE finance_reconciliation_differences
                   SET channel_explanation = ?
                 WHERE id = ? AND status IN ('pending_identification', 'pending_handling') AND explanation_requested_at IS NOT NULL
                """, explanation, differenceId) == 1;
    }

    /** 到期仍没说明、还没提交复核、没提醒过的一次记为已提醒并取出，返回要提醒的。 */
    List<Overdue> claimOverdue(Instant now) {
        return jdbc.query("""
                UPDATE finance_reconciliation_differences
                   SET explanation_reminded_at = ?
                 WHERE explanation_due_at <= ? AND explanation_reminded_at IS NULL AND channel_explanation IS NULL
                   AND status IN ('pending_identification', 'pending_handling') AND responsible_user_id IS NOT NULL
                RETURNING id, responsible_user_id, explanation_channel, explanation_due_at
                """, (rs, n) -> new Overdue(rs.getString(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()),
                Timestamp.from(now), Timestamp.from(now));
    }
}
