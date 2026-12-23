package com.complex.platform.finance;

// 文件版本：V0.01

/**
 * 第十八批 FY 段 511-R11（BSM:749「通路费由收款的一方承担，计入其成本」）：应收应付台账上的收款逐笔判由哪家收。酒吧费用台账
 * （merchantexpense.RouteFeeExpenseRepository）与公司渠道费（{@link EntityIncomeService#routeFeeCent}）共用这一段取数，同一笔只落一边。
 */
public final class ArApRouteFeeSources {

    private ArApRouteFeeSources() {
    }

    /**
     * 每行一笔收款（sign 1）或它的一次原路退款（sign −1）。手续费＝sign×（high_cent 的手续费−low_cent 的手续费），费率取 paid_at 那一刻、按 counted_at 归月；
     * 退款的 low_cent 是之前已退合计，几次退完正好冲完原来那笔。不挑收付方式：押金抵扣、分红抵扣、现金没有费率，关联不到就不出行。
     *
     * <p>bar_id 不为空＝该酒吧收。为空＝公司收：entity_id 有值即那家；否则按 stream（收入流）在 project_id 的收入归属；两个都空归该项目的城市项目公司。</p>
     */
    public static final String ROWS = """
            SELECT got.merchant_id bar_id, o.entity_id, o.stream, COALESCE(i.project_id, shop.project_id) project_id,
                   c.channel, c.paid_at, c.counted_at, c.sign, c.low_cent, c.high_cent
              FROM (SELECT ar_ap_item_id, payment_method channel, payment_time paid_at, payment_time counted_at, 1 sign,
                           0::bigint low_cent, amount_cent high_cent
                      FROM ar_ap_payments
                    UNION ALL
                    SELECT p.ar_ap_item_id, p.payment_method, p.payment_time, r.succeeded_at, -1, done.cent, done.cent + r.refund_amount_cent
                      FROM finance_refunds r JOIN ar_ap_payments p ON p.id = r.target_id
                      CROSS JOIN LATERAL (SELECT COALESCE(sum(e.refund_amount_cent), 0)::bigint cent FROM finance_refunds e
                                           WHERE e.source_type = 'ar_ap_payment' AND e.status = 'success' AND e.target_id = r.target_id
                                             AND (e.succeeded_at, e.id) < (r.succeeded_at, r.id)) done
                     WHERE r.source_type = 'ar_ap_payment' AND r.status = 'success') c
              JOIN ar_ap_items i ON i.id = c.ar_ap_item_id
              LEFT JOIN merchants shop ON shop.id = i.merchant_id
              -- 调整后的重述行不写来源记录与追溯台账，沿红冲链回到最初那行判。
              CROSS JOIN LATERAL (
                   WITH RECURSIVE up (id, origin_item_id) AS (
                       SELECT i.id, i.origin_item_id
                       UNION ALL SELECT a.id, a.origin_item_id FROM ar_ap_items a JOIN up ON a.id = up.origin_item_id)
                   SELECT id FROM up WHERE origin_item_id IS NULL) root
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
