package com.complex.platform.settlement;

// 文件版本：V0.04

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
 * objection_deadline。停车抵免成本同此（第 110 条）。去重靠发送日志 request_id，不加列。
 * 第 636 条：通票分账、赠饮和扣回按店按月共用出账日，金额分方向汇总，仅发一条。没有正向分账的账期同样通知。
 * 第十八批 DH 段第 395 条 E1-R14（追-44）：追溯账及冲正链由执行当日另发汇总，不进入这里。
 * 第十八批 DU 段第 518 条（JDU-12、JDU-13；附一类比追-44、追-116）：单店门票综合服务费账单写根行加冲正、重述链的净额（商户专区当时看到的待付数），净额 0 的不发；
 * 退票应退（退票调整行的 refund_due_item_id）不逐笔发（退票当天那一条调整短信已写，见 SingleBarServiceFeeService#onRefunded）。
 * 第十八批 DU 段第 513 条（JDU-21）：渠道晚到的单另挂的补收或作废重开那张（调整行的 supplement_item_id）同样不逐笔发（收到当天那一条调整短信已写，
 * 见 SingleBarServiceFeeLateArrival）；追溯挂的那张本就按追溯台账不发。
 * 逻辑在可直调的 {@link #notifyVisibleStatements(Instant)}；@Scheduled 薄包装，默认关，prod 开（每日一轮）。
 */
@Component
public class MerchantSettlementStatementNoticeJob {

    static final String EVENT = "settlement_statement";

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

    /** 通票与赠饮同店同月汇总，其他商户往来仍逐笔通知。 */
    public int notifyVisibleStatements(Instant now) {
        record Row(String itemId, String projectId, String merchantId, String route, LocalDate deadline,
                   long amountCent, String direction) {
        }
        var rows = jdbc.query("""
                SELECT s.ar_ap_item_id, s.project_id, s.counterparty_id, s.route, s.objection_deadline, n.amount_cent, i.direction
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
                   AND s.route NOT IN ('ticket_distribution','ticket_distribution_recovery','pass_drink_settlement')
                   AND NOT EXISTS (SELECT 1 FROM notification_send_log l WHERE l.request_id = 'mamt:settlement_statement:' || s.ar_ap_item_id)
                   AND NOT (i.source_type = 'single_bar_service_fee' AND (i.origin_item_id IS NOT NULL OR n.amount_cent = 0
                            OR EXISTS (SELECT 1 FROM single_bar_service_fee_adjustments a
                                        WHERE i.id IN (a.refund_due_item_id, a.supplement_item_id))))
                   AND NOT EXISTS (WITH RECURSIVE up(id, origin_id) AS (
                                       SELECT i.id, i.origin_item_id
                                       UNION ALL
                                       SELECT p.id, p.origin_item_id FROM ar_ap_items p JOIN up ON p.id = up.origin_id)
                                   SELECT 1 FROM up JOIN settlement_config_retro_ledger rl ON rl.ar_ap_item_id = up.id)
                 ORDER BY s.visible_at, s.ar_ap_item_id
                """, (rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, LocalDate.class), rs.getLong(6), rs.getString(7)), Timestamp.from(now));
        for (Row r : rows) {
            String reason = FinanceService.sourceTypeLabel(r.route()) + "出账：" + ("payable".equals(r.direction()) ? "应付商户" : "商户应付");
            notifier.notifyAfterCommit(r.merchantId(), EVENT, r.amountCent(), reason, r.deadline(), null, r.projectId(), r.itemId());
        }
        return rows.size() + notifyPassStatements(now);
    }

    /** 旧单不改期。跨版本同一期等最后一笔可见后发，任一行已有出账通知则本期不再发。 */
    private int notifyPassStatements(Instant now) {
        record Summary(String id, String project, String merchant, LocalDate period, LocalDate deadline,
                       long tickets, long drinks, long recovery) {}
        var summaries = jdbc.query("""
                WITH monthly AS (
                    SELECT s.project_id, s.counterparty_id, s.billing_period_start,
                           (array_agg(s.ar_ap_item_id ORDER BY s.route <> 'ticket_distribution', s.visible_at, s.ar_ap_item_id))[1] AS id,
                           min(s.objection_deadline) AS deadline,
                           sum(CASE WHEN s.route='ticket_distribution' AND i.direction='payable' THEN i.amount_cent ELSE 0 END) AS tickets,
                           sum(CASE WHEN s.route='pass_drink_settlement' AND i.direction='payable' THEN i.amount_cent ELSE 0 END) AS drinks,
                           sum(CASE WHEN i.direction='receivable' THEN i.amount_cent ELSE 0 END) AS recovery
                      FROM internal_payable_schedules s
                      JOIN ar_ap_items i ON i.id=s.ar_ap_item_id
                      JOIN merchants m ON m.id=s.counterparty_id
                     WHERE s.route IN ('ticket_distribution','ticket_distribution_recovery','pass_drink_settlement')
                       AND NOT EXISTS (WITH RECURSIVE up(id,origin_id) AS (
                                           SELECT i.id,i.origin_item_id
                                           UNION ALL
                                           SELECT a.id,a.origin_item_id FROM ar_ap_items a JOIN up ON a.id=up.origin_id)
                                       SELECT 1 FROM up JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id=up.id)
                     GROUP BY s.project_id,s.counterparty_id,s.billing_period_start
                    HAVING max(s.visible_at)<=?
                       AND NOT bool_or(EXISTS (SELECT 1 FROM notification_send_log l
                                              WHERE l.request_id='mamt:settlement_statement:' || s.ar_ap_item_id))
                )
                SELECT b.id,b.project_id,b.counterparty_id,b.billing_period_start,b.deadline,b.tickets,
                       b.drinks+coalesce(old.drinks,0), b.recovery+coalesce(old.recovery,0)
                  FROM monthly b
                  LEFT JOIN LATERAL (
                      SELECT sum(a.amount_cent) FILTER (WHERE a.direction='payable') AS drinks,
                             sum(a.amount_cent) FILTER (WHERE a.direction='receivable') AS recovery
                        FROM ar_ap_items a
                       WHERE a.source_type='pass_drink_settlement' AND a.counterparty_id=b.counterparty_id
                         AND a.accounting_period=to_char(b.billing_period_start,'YYYY-MM')
                         AND (a.project_id IS NULL OR a.project_id=b.project_id)
                         AND NOT EXISTS (SELECT 1 FROM internal_payable_schedules s WHERE s.ar_ap_item_id=a.id)
                         AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger l WHERE l.ar_ap_item_id=a.id)
                  ) old ON TRUE
                 ORDER BY b.billing_period_start,b.id
                """, (rs, n) -> new Summary(rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4, LocalDate.class),
                rs.getObject(5, LocalDate.class), rs.getLong(6), rs.getLong(7), rs.getLong(8)), Timestamp.from(now));
        for (Summary r : summaries) {
            long payable = Math.addExact(r.tickets(), r.drinks());
            String reason = YearMonth.from(r.period()) + " 通票分账 " + yuan(r.tickets()) + "，赠饮 " + yuan(r.drinks())
                    + "，合计应付 " + yuan(payable) + "，扣回 " + yuan(r.recovery());
            notifier.notifyAfterCommit(r.merchant(), EVENT, payable == 0 ? r.recovery() : payable,
                    reason, r.deadline(), null, r.project(), r.id());
        }
        return summaries.size();
    }

    private static String yuan(long cent) {
        return BigDecimal.valueOf(cent, 2).toPlainString() + " 元";
    }
}
