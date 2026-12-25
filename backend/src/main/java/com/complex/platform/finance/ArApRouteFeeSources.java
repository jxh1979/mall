package com.complex.platform.finance;

// 文件版本：V0.03

import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.settlement.ConfigVersionAt;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/**
 * 第十八批 FY 段 511-R11（BSM:749「通路费由收款的一方承担，计入其成本」）：应收应付台账上的收款逐笔判由哪家收。酒吧费用台账
 * （merchantexpense.RouteFeeExpenseRepository）与公司渠道费（{@link EntityIncomeService#routeFeeCent}）共用这一段取数，同一笔只落一边。
 */
public final class ArApRouteFeeSources {

    private ArApRouteFeeSources() {
    }

    /**
     * 第 1113 条：门票以外的一笔第三方支付收款。merchantId 有值＝该酒吧收，否则 entityId 那家公司收；refundedCent 是已退成的退款占到的最高位置（先登记的
     * 后退成也不会多算）；收款那一刻没配费率的 configId 为空、feeBps 为 0。
     */
    public record FeeReceipt(String id, String docName, String docNo, String merchantId, String entityId, String projectId, Instant paidAt, long cent,
                          long refundedCent, String configId, int feeBps) {
        public long netCent() {
            return cent - refundedCent;
        }

        /** 按某费率算的手续费：全额的减已退部分的。 */
        public long feeCent(int bps) {
            return MoneyRounding.bpsOf(cent, bps) - MoneyRounding.bpsOf(refundedCent, bps);
        }
    }

    /**
     * 1113-R1 列单：source（各列同 {@link #ROWS}）里该通路、[:lo, :hi) 收的款各一行，带已退到的位置与收款那一刻的费率，没配费率的也出行。
     * 刷储值卡的不列（追-91）。
     */
    public static String receipts(String source, String project) {
        return "SELECT r.*, f.id cfg, f.fee_bps FROM (SELECT x.*, COALESCE(MAX(x.high_cent) FILTER (WHERE x.sign < 0)"
                + " OVER (PARTITION BY x.receipt_id), 0) refunded_cent FROM (" + source + ") x"
                + " WHERE x.channel = :channel AND x.channel <> 'stored_value' AND x.paid_at >= :lo AND x.paid_at < :hi) r"
                + " LEFT JOIN LATERAL (" + ConfigVersionAt.routeFeeAt(project, "r.channel", "r.paid_at") + ") f ON TRUE"
                + " WHERE r.sign = 1 ORDER BY r.paid_at, r.receipt_id";
    }

    public static FeeReceipt receipt(ResultSet rs, String merchantId, String entityId, String projectId, long refundedCent) throws SQLException {
        return new FeeReceipt(rs.getString("receipt_id"), FinanceService.sourceTypeLabel(rs.getString("doc")), rs.getString("doc_no"), merchantId, entityId,
                projectId, rs.getTimestamp("paid_at").toInstant(), rs.getLong("receipt_cent"), refundedCent, rs.getString("cfg"), rs.getInt("fee_bps"));
    }

    /**
     * 1113-R3、1113-R4：source 里被追溯过的收款（落执行那一刻）与它的退款（落退成那一刻）在 [:from, :to) 的行，配 {@link #retroCent} 取金额。
     */
    public static String retro(String source) {
        String at = "CASE WHEN x.sign > 0 THEN d.executed_at ELSE x.counted_at END";
        return "SELECT x.*, d.application_id, d.delta_cent, d.base_cent FROM (" + source + ") x JOIN ticket_retro_deltas d"
                + " ON d.component = 'route_fee' AND d.target_type = 'receipt' AND d.target_id = x.receipt_id"
                + " WHERE " + at + " >= :from AND " + at + " < :to";
    }

    /** {@link #retro} 一行的金额：收款行是追溯差额，退款行是它按比例冲回的部分。 */
    public static long retroCent(ResultSet rs) throws SQLException {
        return rs.getInt("sign") > 0 ? rs.getLong("delta_cent") : retroReversal(rs.getLong("delta_cent"), rs.getLong("base_cent"),
                rs.getLong("receipt_cent"), rs.getLong("low_cent"), rs.getLong("high_cent"));
    }

    /**
     * 1113-R5（BSM:749「退款时，退掉部分的通路费一并冲回」）：退款占这笔收款从头数的 [low, high) 一段，追溯差额按它占执行时净额 base 的比例冲回；
     * 执行前已退掉的那段本来就没进差额，算出来是 0。几次退完正好冲光。
     */
    public static long retroReversal(long deltaCent, long baseCent, long receiptCent, long lowCent, long highCent) {
        long before = receiptCent - baseCent;
        return MoneyRounding.prorate(deltaCent, Math.max(0L, lowCent - before), baseCent)
                - MoneyRounding.prorate(deltaCent, Math.max(0L, highCent - before), baseCent);
    }

    /** 收款现在只剩净额 net 时，执行时按 base 写下的差额已冲回多少。 */
    public static long retroReversed(long deltaCent, long baseCent, long netCent) {
        return retroReversal(deltaCent, baseCent, baseCent, 0L, baseCent - netCent);
    }

    /**
     * 往来行（外层别名 i）沿红冲链最初那行的编号 id 与归属时刻 owned_at（1202-R2，PGM:498）：挂账那一刻与计费月月末取早——11 月的租金换公司后才挂账，也归原公司；
     * 重述行的账期是调整当月，不能用。计费月先看付款排期（门票综合服务费应收的账期写的是付账日所在月），再看账期，都没有就是挂账那一刻。
     */
    public static final String ROOT = """
              CROSS JOIN LATERAL (
                   WITH RECURSIVE up (id, origin_item_id, created_at, accounting_period) AS (
                       SELECT i.id, i.origin_item_id, i.created_at, i.accounting_period
                       UNION ALL SELECT a.id, a.origin_item_id, a.created_at, a.accounting_period FROM ar_ap_items a JOIN up ON a.id = up.origin_item_id)
                   SELECT up.id, LEAST(up.created_at, (COALESCE(ps.billing_period_start, CASE WHEN up.accounting_period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'
                          THEN to_date(up.accounting_period, 'YYYY-MM') END) + interval '1 month') AT TIME ZONE 'Asia/Shanghai' - interval '1 second') owned_at
                     FROM up LEFT JOIN internal_payable_schedules ps ON ps.ar_ap_item_id = up.id WHERE up.origin_item_id IS NULL) root
            """;

    /**
     * 每行一笔收款（sign 1）或它的一次原路退款（sign −1）。手续费＝sign×（high_cent 的手续费−low_cent 的手续费），费率取 paid_at 那一刻、按 counted_at 归月；
     * 退款的 low_cent 是之前已退合计，几次退完正好冲完原来那笔。不挑收付方式：押金抵扣、分红抵扣、现金没有费率，关联不到就不出行。
     *
     * <p>bar_id 不为空＝该酒吧收。为空＝公司收：entity_id 有值即那家；否则按 stream（收入流）在 project_id、owned_at 那一刻的收入归属；两个都空归该项目的城市项目公司。</p>
     *
     * <p>第 1113 条：receipt_id、receipt_cent 是原收款的编号与全额，它的退款行带同一对值；doc 是单据名（中文或往来来源码）。</p>
     */
    public static final String ROWS = """
            SELECT got.merchant_id bar_id, o.entity_id, o.stream, COALESCE(i.project_id, shop.project_id) project_id,
                   c.channel, c.paid_at, c.counted_at, c.sign, c.low_cent, c.high_cent,
                   c.receipt_id, c.receipt_cent, COALESCE(i.display_label, i.source_type) doc, i.item_no doc_no, root.owned_at
              FROM (SELECT ar_ap_item_id, payment_method channel, payment_time paid_at, payment_time counted_at, 1 sign,
                           0::bigint low_cent, amount_cent high_cent, id receipt_id, amount_cent receipt_cent
                      FROM ar_ap_payments
                    UNION ALL
                    SELECT p.ar_ap_item_id, p.payment_method, p.payment_time, r.succeeded_at, -1, done.cent, done.cent + r.refund_amount_cent,
                           p.id, p.amount_cent
                      FROM finance_refunds r JOIN ar_ap_payments p ON p.id = r.target_id
                      CROSS JOIN LATERAL (SELECT COALESCE(sum(e.refund_amount_cent), 0)::bigint cent FROM finance_refunds e
                                           WHERE e.source_type = 'ar_ap_payment' AND e.status = 'success' AND e.target_id = r.target_id
                                             AND (e.succeeded_at, e.id) < (r.succeeded_at, r.id)) done
                     WHERE r.source_type = 'ar_ap_payment' AND r.status = 'success') c
              JOIN ar_ap_items i ON i.id = c.ar_ap_item_id
              LEFT JOIN merchants shop ON shop.id = i.merchant_id
              -- 调整后的重述行不写来源记录与追溯台账，沿红冲链回到最初那行判。
            """ + ROOT + """
              -- 离职员工还款认当时那张工资单（或店内服务收入分配行）的发薪公司与所在店。
              LEFT JOIN LATERAL (
                   SELECT payer_company_id, merchant_id FROM staff_payroll_statements
                    WHERE i.source_type = 'staff_retro_recovery' AND id = split_part(i.source_id, ':', 1)
                   UNION ALL
                   SELECT payer_company_id, merchant_id FROM bar_payroll_allocations
                    WHERE i.source_type = 'staff_bar_recovery' AND id = split_part(i.source_id, '#', 1)
                   UNION ALL
                   SELECT t.payer_company_id, t.merchant_id
                     FROM staff_payroll_statement_lines l JOIN staff_payroll_statements t ON t.id = l.statement_id
                    WHERE i.source_type = 'staff_bar_recovery' AND l.source_type = 'bar_commission'
                      AND l.source_id = split_part(i.source_id, '#', 1)) pay ON TRUE
              CROSS JOIN LATERAL (SELECT CASE
                   WHEN i.direction = 'payable' THEN CASE WHEN NOT EXISTS (
                        SELECT 1 FROM ar_ap_item_sources src JOIN inventory_transfer_orders t ON t.id = src.source_id
                         WHERE src.ar_ap_item_id = root.id AND src.source_type = 'inventory_transfer' AND t.transfer_type = 'supply')
                        THEN i.counterparty_id END
                   WHEN i.source_type = 'bar_bill' THEN (SELECT merchant_id FROM bar_bills WHERE id = i.source_id)
                   WHEN i.source_type IN ('staff_retro_recovery', 'staff_bar_recovery') THEN (
                        SELECT m.id FROM merchants m WHERE m.id = pay.merchant_id AND m.merchant_type = 'bar'
                           AND pay.payer_company_id = """ + EntityIncomeService.OWNER + """
                        )
                   WHEN i.merchant_id <> i.counterparty_id THEN i.merchant_id END merchant_id) got
              CROSS JOIN LATERAL (SELECT
                   CASE WHEN i.direction = 'receivable' THEN COALESCE(pay.payer_company_id,
                        (SELECT our_entity_id FROM settlement_config_retro_ledger WHERE ar_ap_item_id = root.id),
                        CASE i.source_type
                            WHEN 'amusement_domain_settlement' THEN
                                (SELECT max(payer_entity_id) FROM amusement_domain_settlement_lines WHERE ar_ap_item_id = root.id)
                            WHEN 'compensation_fulfillment_recovery' THEN
                                (SELECT bearer_company_id FROM amusement_compensation_fulfillments WHERE reversal_item_id = i.source_id) END)
                   END entity_id,
                   CASE WHEN i.direction = 'payable' THEN 'supply_goods' ELSE CASE i.source_type
                        WHEN 'ticket_distribution_recovery' THEN 'all_pass_ticket'
                        WHEN 'saved_bottle_remedy_recovery' THEN 'all_pass_ticket'
                        WHEN 'pass_drink_settlement' THEN 'all_pass_ticket'
                        WHEN 'single_bar_service_fee' THEN 'ticket_service_fee'
                        WHEN 'contract_rent' THEN 'venue_rent'
                        WHEN 'turnover_rent' THEN 'venue_rent'
                        WHEN 'purchase_return_refund' THEN 'supply_goods'
                        WHEN 'purchase_prepayment_refund' THEN 'supply_goods' END END stream) o
             -- 退品驳回的追回只算冲回原退款；经销订单另按到账记录取；作废账单、本平台公司之间的往来不计。
             WHERE CASE WHEN i.direction = 'payable' THEN i.source_type = 'inventory_transfer'
                        WHEN i.source_type = 'bar_bill' THEN
                            EXISTS (SELECT 1 FROM bar_bills WHERE id = i.source_id AND settlement_status <> 'void')
                        ELSE COALESCE(i.source_type, '') NOT IN ('refund', 'dealer_order') END
               AND (i.direction = 'payable' OR NOT EXISTS (SELECT 1 FROM business_entities WHERE id = i.counterparty_id))
               -- 别的业态商户自己收的钱不在这两本账里。
               AND (got.merchant_id IS NULL OR EXISTS (SELECT 1 FROM merchants WHERE id = got.merchant_id AND merchant_type = 'bar'))
            """;
}
