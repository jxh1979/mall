package com.complex.platform.settlement;

// 文件版本：V0.05

import com.complex.platform.finance.FinanceService;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 第十八批第 13 条：结算金额出账短信。BSM 第 1597 行「结算金额出账与调整……通知中写明金额、原因与异议截止日期……异议期自该账单在
 * 商户专区可查看之日的次日起算」——普通内部结算往来到出账日（visible_at，商户专区可查看）即逐笔通知对方商户，异议截止日取往来固化的
 * objection_deadline。停车抵免成本同此（第 110 条）。去重靠发送日志 request_id。
 * 第 636、798、799 条：通票分账、赠饮和扣回按店、项目、账期汇总成一条，内部价券另汇总成一条，只有扣回也通知。每行恰好进一条短信，
 * 并进哪条记在 internal_payable_schedules.notice_item_id；发过之后才可见的行只发新增部分。
 * 第十八批 DH 段第 395 条 E1-R14（追-44）：追溯账及冲正链由执行当日另发汇总，不进入这里。
 * 第十八批 DU 段第 518 条（JDU-12、JDU-13；附一类比追-44、追-116）：单店门票综合服务费账单写根行加冲正、重述链的净额（商户专区当时看到的待付数），净额 0 的不发；
 * 退票应退（退票调整行的 refund_due_item_id）不逐笔发（退票当天那一条调整短信已写，见 SingleBarServiceFeeService#onRefunded）。
 * 第十八批 DU 段第 513 条（JDU-21）：渠道晚到的单另挂的补收或作废重开那张（调整行的 supplement_item_id）同样不逐笔发（收到当天那一条调整短信已写，
 * 见 SingleBarServiceFeeLateArrival）；追溯挂的那张本就按追溯台账不发。
 * 第 797 条：还没发出账短信就被退租终审红冲的合同费用不再通知应付，冲回由 ContractFeePlans#notifyReversed 发调整短信。
 * 逻辑在可直调的 {@link #notifyVisibleStatements(Instant)}；@Scheduled 薄包装，默认关，prod 开（每日一轮）。
 */
@Component
public class MerchantSettlementStatementNoticeJob {

    static final String EVENT = "settlement_statement";
    private static final String SUMMARY_ROUTES =
            "('ticket_distribution','ticket_distribution_recovery','pass_drink_settlement','partner_voucher')";

    private final JdbcTemplate jdbc;
    private final MerchantAmountChangeNotifier notifier;
    private final boolean scheduledEnabled;

    public MerchantSettlementStatementNoticeJob(JdbcTemplate jdbc, MerchantAmountChangeNotifier notifier,
            @Value("${settlement.merchant-statement-notice.scheduled.enabled:false}") boolean scheduledEnabled) {
        this.jdbc = jdbc;
        this.notifier = notifier;
        this.scheduledEnabled = scheduledEnabled;
    }

    @ConditionalOnProperty(name = "settlement.merchant-statement-notice.scheduled.enabled", havingValue = "true")
    @Scheduled(cron = "${settlement.merchant-statement-notice.scheduled.cron:0 0 9 * * *}", zone = "Asia/Shanghai")
    public void scheduled() {
        if (scheduledEnabled) {
            notifyVisibleStatements(Instant.now());
        }
    }

    /** 通票与内部价券按店按账期汇总，其他商户往来仍逐笔通知。商户费用钱路下有多种费用，短信写单据来源的中文名。 */
    public int notifyVisibleStatements(Instant now) {
        record Row(String itemId, String projectId, String merchantId, String fee, LocalDate deadline,
                   long amountCent, String direction) {
        }
        var rows = jdbc.query("""
                SELECT s.ar_ap_item_id, s.project_id, s.counterparty_id,
                       CASE WHEN s.route = 'merchant_fee' THEN i.source_type ELSE s.route END, s.objection_deadline, n.amount_cent, i.direction
                  FROM internal_payable_schedules s
                  JOIN ar_ap_items i ON i.id = s.ar_ap_item_id
                  JOIN merchants m ON m.id = s.counterparty_id
                  CROSS JOIN LATERAL (SELECT CASE WHEN i.source_type <> 'single_bar_service_fee' THEN i.amount_cent
                                             ELSE (WITH RECURSIVE down(id) AS (
                                                       SELECT i.id
                                                       UNION ALL
                                                       SELECT c.id FROM ar_ap_items c JOIN down ON c.origin_item_id = down.id)
                                                   SELECT SUM(x.amount_cent) FROM ar_ap_items x JOIN down USING (id)) END AS amount_cent) n
                 WHERE s.visible_at <= ?
                   AND s.route NOT IN %s
                   AND NOT EXISTS (SELECT 1 FROM notification_send_log l WHERE l.request_id = 'mamt:settlement_statement:' || s.ar_ap_item_id)
                   AND NOT (i.source_type = 'single_bar_service_fee' AND (i.origin_item_id IS NOT NULL OR n.amount_cent = 0
                            OR EXISTS (SELECT 1 FROM single_bar_service_fee_adjustments a
                                        WHERE i.id IN (a.refund_due_item_id, a.supplement_item_id))))
                   AND NOT EXISTS (SELECT 1 FROM ar_ap_items v WHERE v.origin_item_id = i.id AND starts_with(v.id, 'arap_void_'))
                   AND NOT EXISTS (WITH RECURSIVE up(id, origin_id) AS (
                                       SELECT i.id, i.origin_item_id
                                       UNION ALL
                                       SELECT p.id, p.origin_item_id FROM ar_ap_items p JOIN up ON p.id = up.origin_id)
                                   SELECT 1 FROM up JOIN settlement_config_retro_ledger rl ON rl.ar_ap_item_id = up.id)
                 ORDER BY s.visible_at, s.ar_ap_item_id
                """.formatted(SUMMARY_ROUTES), (rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, LocalDate.class), rs.getLong(6), rs.getString(7)), Timestamp.from(now));
        for (Row r : rows) {
            String reason = FinanceService.sourceTypeLabel(r.fee()) + "出账：" + ("payable".equals(r.direction()) ? "应付商户" : "商户应付");
            notifier.notifyAfterCommit(r.merchantId(), EVENT, r.amountCent(), reason, r.deadline(), null, r.projectId(), r.itemId());
        }
        return rows.size() + notifySummaries(now);
    }

    /** 还没通知过的行先标上本条的代表单据再发；没发出去、没留下发送记录的，下一轮连同晚到的重新汇总。 */
    private int notifySummaries(Instant now) {
        record Summary(String id, String project, String merchant, LocalDate period, LocalDate deadline,
                       long vouchers, long payable, long drinks, long recovery) {}
        var summaries = jdbc.query("""
                WITH batch AS (
                    UPDATE internal_payable_schedules s SET notice_item_id = p.notice_id
                      FROM (SELECT o.ar_ap_item_id, first_value(o.ar_ap_item_id) OVER (
                                       PARTITION BY o.project_id, o.counterparty_id, o.billing_period_start, o.route = 'partner_voucher'
                                       ORDER BY o.route <> 'ticket_distribution', o.visible_at, o.ar_ap_item_id) AS notice_id
                              FROM internal_payable_schedules o
                              JOIN merchants m ON m.id = o.counterparty_id
                             WHERE o.visible_at <= ? AND o.route IN %s
                               AND NOT EXISTS (SELECT 1 FROM notification_send_log l WHERE l.request_id =
                                                   'mamt:settlement_statement:' || COALESCE(o.notice_item_id, o.ar_ap_item_id))) p
                     WHERE s.ar_ap_item_id = p.ar_ap_item_id
                    RETURNING s.*)
                SELECT b.notice_item_id, b.project_id, b.counterparty_id, b.billing_period_start, min(b.objection_deadline),
                       count(*) FILTER (WHERE b.route = 'partner_voucher'),
                       COALESCE(sum(i.amount_cent) FILTER (WHERE i.direction = 'payable'), 0),
                       COALESCE(sum(i.amount_cent) FILTER (WHERE i.direction = 'payable' AND b.route = 'pass_drink_settlement'), 0),
                       COALESCE(sum(i.amount_cent) FILTER (WHERE i.direction = 'receivable'), 0)
                  FROM batch b JOIN ar_ap_items i ON i.id = b.ar_ap_item_id
                 GROUP BY 1, 2, 3, 4
                 ORDER BY b.billing_period_start, b.notice_item_id
                """.formatted(SUMMARY_ROUTES), (rs, n) -> new Summary(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, LocalDate.class), rs.getObject(5, LocalDate.class), rs.getLong(6), rs.getLong(7), rs.getLong(8),
                rs.getLong(9)), Timestamp.from(now));
        for (Summary r : summaries) {
            String reason = YearMonth.from(r.period()) + (r.vouchers() > 0
                    ? " 内部价券结算 " + r.vouchers() + " 张，合计应付 " + yuan(r.payable())
                    : " 通票分账 " + yuan(r.payable() - r.drinks()) + "，赠饮 " + yuan(r.drinks())
                            + "，合计应付 " + yuan(r.payable()) + "，扣回 " + yuan(r.recovery()));
            notifier.notifyAfterCommit(r.merchant(), EVENT, r.payable() == 0 ? r.recovery() : r.payable(),
                    reason, r.deadline(), null, r.project(), r.id());
        }
        return summaries.size();
    }

    private static String yuan(long cent) {
        return BigDecimal.valueOf(cent, 2).toPlainString() + " 元";
    }
}
