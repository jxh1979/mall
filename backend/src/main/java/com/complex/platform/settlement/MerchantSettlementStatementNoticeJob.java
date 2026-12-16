package com.complex.platform.settlement;

// 文件版本：V0.03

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
 * 操作员裁决（第十八批第 2 条「不逐笔发：只在结算账单出账时发一条，里面已含这些赠饮应付」）：通票赠饮逐杯挂给出品酒吧的应付不逐笔发；
 * 该酒吧本期赠饮应付净额只写进本期一条门票分销出账短信的原因里（同一酒吧同期有几条门票分销往来时取最先出账、编号最小的那条；追收不带）。
 * 第十八批 DH 段第 395 条 E1-R14（追-44）：冲正链根行在追溯台账登记的往来不逐笔发（追溯的钱由执行当天那一条汇总通知），也不当带赠饮的那条、
 * 赠饮净额不含追溯行。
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

    /** 已到出账日、尚未通知的商户往来逐笔通知；返回本轮通知笔数。 */
    public int notifyVisibleStatements(Instant now) {
        record Row(String itemId, String projectId, String merchantId, String route, LocalDate deadline, LocalDate periodStart,
                   long amountCent, String direction, boolean carriesDrinks) {
        }
        var rows = jdbc.query("""
                SELECT s.ar_ap_item_id, s.project_id, s.counterparty_id, s.route, s.objection_deadline, s.billing_period_start,
                       n.amount_cent, i.direction,
                       s.ar_ap_item_id = (SELECT x.ar_ap_item_id FROM internal_payable_schedules x
                                           WHERE x.route = 'ticket_distribution' AND x.counterparty_id = s.counterparty_id
                                             AND x.billing_period_start = s.billing_period_start
                                             AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl
                                                              WHERE rl.ar_ap_item_id = x.ar_ap_item_id)
                                           ORDER BY x.visible_at, x.ar_ap_item_id LIMIT 1) AS carries_drinks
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
                rs.getObject(5, LocalDate.class), rs.getObject(6, LocalDate.class), rs.getLong(7), rs.getString(8),
                rs.getBoolean(9)), Timestamp.from(now));
        for (Row r : rows) {
            String reason = FinanceService.sourceTypeLabel(r.route()) + "出账：" + ("payable".equals(r.direction()) ? "应付商户" : "商户应付");
            if (r.carriesDrinks()) {
                long drinks = jdbc.queryForObject("""
                        SELECT COALESCE(SUM(CASE direction WHEN 'payable' THEN amount_cent ELSE -amount_cent END), 0) FROM ar_ap_items
                         WHERE source_type = 'pass_drink_settlement' AND counterparty_id = ? AND accounting_period = ?
                           AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = ar_ap_items.id)
                        """, Long.class, r.merchantId(), YearMonth.from(r.periodStart()).toString());
                if (drinks != 0) {
                    reason += "；另含本期通票赠饮应付 " + BigDecimal.valueOf(drinks, 2).toPlainString() + " 元";
                }
            }
            notifier.notifyAfterCommit(r.merchantId(), EVENT, r.amountCent(), reason, r.deadline(), null, r.projectId(), r.itemId());
        }
        return rows.size();
    }
}
