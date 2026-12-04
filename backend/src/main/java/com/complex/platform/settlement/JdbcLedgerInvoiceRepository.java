package com.complex.platform.settlement;

// 文件版本：V0.02

import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 BU 段第 374 条 374-R1（BSM:1803「平台内部各主体之间的往来需要开具发票」；BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」）：
 * 台账来源月度组取数。每组＝一类往来 × 主体 × 月，应开额取台账现值（出账即进清单，同 290-R2）；同月冲回、货款调整落在原月组里抵减。
 */
@Repository
public class JdbcLedgerInvoiceRepository {

    /**
     * 第十八批 DH 段第 395 条 E1-R13 一（追-62「收到多少进清单多少」、追-160、改-6）：追溯补退另起一组 rta，不与原组相加减。按（申请、来源、往来对方、
     * 我方主体、业态、账本商户）成组——两家公司各自决定的补偿分开成组、购方定得出；只取对方开给我们的一侧（base_side='pay'），应开额＝已收：
     * 差额行已付为正、冲回行已收回为负；期间＝最早一行的会计月（执行月）。冲正来源归回原名（ticket_distribution_recovery→ticket_distribution、
     * compensation_fulfillment_recovery→compensation_fulfillment），差额与冲回同组相抵。单店门票综合服务费（服务费组按已收口径自开）、通票餐饮零售代付
     * （代垫款不开票）、游乐域内结算与内部价券（追-160 等原单一起）不进。比 {@link #GROUPS_SQL} 多 retro_source、business_format、original_months
     * 三列，供 {@link LedgerInvoiceService} 定收入类型、购方与票面摘要。
     */
    static final String RETRO_GROUPS_SQL = """
            SELECT 'rta:' || md5(concat(x.application_id, '|', x.retro_source, '|', x.counterparty_id, '|', x.base_side, '|',
                   COALESCE(x.our_entity_id, ''), '|', COALESCE(x.business_format, ''), '|', COALESCE(x.merchant_id, ''))) AS group_key,
                   'retro_adjustment'::varchar AS ledger_source, MAX(x.project_id) AS project_id,
                   to_date(MIN(x.accounting_period) || '-01', 'YYYY-MM-DD') AS period_start,
                   COALESCE((SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = x.counterparty_id),
                            x.counterparty_id) AS seller_entity_id,
                   (SELECT b.merchant_name FROM merchants b WHERE b.id = x.counterparty_id) AS seller_name,
                   CASE x.retro_source WHEN 'compensation_fulfillment' THEN x.our_entity_id
                        WHEN 'dispatch_commission_transfer' THEN (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b
                                                                   WHERE b.id = x.merchant_id) END AS buyer_entity_id,
                   CASE WHEN x.retro_source = 'dispatch_commission_transfer' THEN x.merchant_id END AS buyer_merchant_id,
                   SUM(CASE WHEN x.entry = 'adjust' THEN x.paid_amount_cent ELSE -x.paid_amount_cent END) AS due_cent,
                   x.retro_source, x.business_format, string_agg(array_to_string(x.original_months, ','), ',') AS original_months
              FROM (SELECT a.counterparty_id, a.merchant_id, a.project_id, a.accounting_period, a.paid_amount_cent, rl.application_id, rl.entry,
                           rl.base_side, rl.our_entity_id, rl.original_months, l.business_format,
                           CASE a.source_type WHEN 'ticket_distribution_recovery' THEN 'ticket_distribution'
                                WHEN 'compensation_fulfillment_recovery' THEN 'compensation_fulfillment' ELSE a.source_type END AS retro_source
                      FROM ar_ap_items a
                      JOIN settlement_config_retro_ledger rl ON rl.ar_ap_item_id = a.id
                      LEFT JOIN settlement_bill_retro_lines l ON l.id = a.source_id
                     WHERE rl.base_side = 'pay'
                       AND a.source_type NOT IN ('single_bar_service_fee', 'pass_domain_direct_settlement', 'amusement_domain_settlement',
                                                 'partner_voucher')) x
             GROUP BY x.application_id, x.retro_source, x.counterparty_id, x.base_side, x.our_entity_id, x.business_format, x.merchant_id
            """;

    /**
     * 各来源月度组（不含绑定参数，好让 {@link JdbcSettlementInvoiceRepository#listOverIssued} 直接 JOIN）。统一列：group_key、ledger_source、
     * project_id、period_start、seller_entity_id、seller_name（只通用卡酒吧商户行有，兼作「收款方是酒吧商户」标记）、buyer_entity_id、
     * buyer_merchant_id、due_cent。
     * 第十八批 CD 段第 402 条另加三支（BSM:1803；BSM:1750「开票金额≤已收−已退−已开」）：lnd 商户之间借调买断货款与借用物赔偿（往来对方不是供货主体，
     * 与 trf 互补；项目缺时取借用单所属项目，第十八批裁决 18）；pds 通票免费酒水结算（出品酒吧 × 会计期间，应付减对冲应收，跨月冲正落冲正所在月）；
     * cpf 补偿新增履约结算（提供方 × 批次承担主体 × 原应付会计期间，冲正、重述与已付追收都并入原履约月）。
     * 第十八批 DH 段第 395 条 E1-R13 一：另加 rta 一支（{@link #RETRO_GROUPS_SQL}）；按台账行取数的 trf、lnd、stf、gcc、pds、cpf 六支剔除追溯台账行
     * （NOT EXISTS settlement_config_retro_ledger），追溯行不掺进原组（派驻提成追溯同样改进 rta）。
     * 第十八批 DH 段第 395 条 E1P-R7（追-63「已开票又要退的列待红冲」）：pds、cpf 两支应开额再减本店原月已执行、没冲回的内部结算价追溯追收
     * （{@link InternalPriceRetroAmounts#collected}；补偿另按决定补偿的公司配），已开超出即列已超开。
     * ponytail: 每轮全量聚合这几类来源的台账行（ar_ap_items 无 source_type 单列索引），行数大了再加 (source_type, accounting_period) 索引或只扫近几个月；
     * 通票酒水逐杯一行，是这些来源里行数最多的一类，聚合慢了先加这个索引。
     */
    /**
     * 第十八批 DH 段第 395 条 SVC-R8（改-6「收到多少进清单多少」，先算原账单、再算追溯）：某计费月已收＝该月应收行（月账单、补收与重开，含冲正、重述）已付合计
     * − 应退行（退票应退、追溯冲回）已付合计。
     */
    static final String SBF_COLLECTED = """
            ((SELECT COALESCE(SUM(i.paid_amount_cent), 0) FROM ar_ap_items i
               WHERE i.direction = 'receivable' AND i.source_type = 'single_bar_service_fee'
                 AND (i.source_id = m.id OR i.source_id IN (SELECT a.refund_id FROM single_bar_service_fee_adjustments a
                                                             WHERE a.month_id = m.id AND a.supplement_item_id IS NOT NULL)))
             - (SELECT COALESCE(SUM(i.paid_amount_cent), 0) FROM ar_ap_items i
                  JOIN single_bar_service_fee_adjustments a ON i.id IN (a.refund_due_item_id, a.retro_due_item_id) WHERE a.month_id = m.id))""";

    static final String GROUPS_SQL = """
            SELECT 'sbf:' || m.id AS group_key, 'single_bar_service_fee'::varchar AS ledger_source, m.project_id,
                   m.billing_month AS period_start, NULL::varchar AS seller_entity_id, NULL::varchar AS seller_name,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = m.bar_merchant_id) AS buyer_entity_id,
                   m.bar_merchant_id AS buyer_merchant_id,
            """ + "(" + SingleBarServiceFeeService.MONTH_TOTAL + ") - " + SingleBarServiceFeeService.MONTH_SEPARATE + " AS due_cent FROM "
            + SingleBarServiceFeeService.MONTH_TOTAL_FROM + """
             WHERE m.ar_ap_item_id IS NOT NULL
            UNION ALL
            SELECT 'sbfr:' || m.id, 'single_bar_service_fee_retro', m.project_id,
                   COALESCE((SELECT to_date(MAX(a.accounting_period) || '-01', 'YYYY-MM-DD') FROM single_bar_service_fee_adjustments a
                              WHERE a.month_id = m.id AND a.retro_application_id IS NOT NULL), m.billing_month), NULL, NULL,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = m.bar_merchant_id), m.bar_merchant_id,
            """ + "LEAST(" + SingleBarServiceFeeService.MONTH_SEPARATE + ", GREATEST(0, " + SBF_COLLECTED + " - ((" + SingleBarServiceFeeService.MONTH_TOTAL
            + ") - " + SingleBarServiceFeeService.MONTH_SEPARATE + "))) FROM " + SingleBarServiceFeeService.MONTH_TOTAL_FROM
            + " WHERE m.ar_ap_item_id IS NOT NULL AND " + SingleBarServiceFeeService.MONTH_SEPARATE + " > 0 " + """
            UNION ALL
            SELECT 'trf:' || md5(concat(a.project_id, '|', a.merchant_id, '|', date_trunc('month', a.due_date::timestamp))), 'inventory_transfer',
                   a.project_id, date_trunc('month', a.due_date::timestamp)::date, NULL, NULL,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.merchant_id), a.merchant_id,
                   SUM(a.amount_cent)
              FROM ar_ap_items a
             WHERE a.source_type = 'inventory_transfer' AND a.direction = 'payable'
               AND a.counterparty_id IN (SELECT id FROM supply_entities)
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.project_id, a.merchant_id, date_trunc('month', a.due_date::timestamp)
            UNION ALL
            SELECT 'lnd:' || md5(concat(COALESCE(a.project_id, o.project_id), '|', a.merchant_id, '|', a.counterparty_id, '|',
                   date_trunc('month', a.due_date::timestamp))), 'inventory_lending',
                   COALESCE(a.project_id, o.project_id), date_trunc('month', a.due_date::timestamp)::date,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.counterparty_id), NULL,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.merchant_id), a.merchant_id,
                   SUM(a.amount_cent)
              FROM ar_ap_items a
              LEFT JOIN inventory_transfer_orders o ON o.id = a.source_id
             WHERE a.source_type = 'inventory_transfer' AND a.direction = 'payable'
               AND a.counterparty_id NOT IN (SELECT id FROM supply_entities)
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY COALESCE(a.project_id, o.project_id), a.merchant_id, a.counterparty_id, date_trunc('month', a.due_date::timestamp)
            UNION ALL
            SELECT 'stf:' || md5(concat(a.source_type, '|', a.merchant_id, '|', a.counterparty_id, '|', a.accounting_period)), a.source_type,
                   MAX(a.project_id), to_date(a.accounting_period || '-01', 'YYYY-MM-DD'), a.counterparty_id, NULL,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.merchant_id), a.merchant_id,
                   SUM(CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END)
              FROM ar_ap_items a
             WHERE a.source_type IN ('dispatch_commission_transfer', 'bar_payroll_transfer')
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.source_type, a.merchant_id, a.counterparty_id, a.accounting_period
            UNION ALL
            SELECT 'pcc:' || pm.id, 'parking_credit_cost', pm.project_id, pm.cost_month, pm.receiver_entity_id, NULL,
                   pm.bearer_entity_id, pm.merchant_id, pm.amount_cent
              FROM parking_credit_cost_months pm
            UNION ALL
            SELECT 'gcc:' || md5(concat(a.project_id, '|', a.counterparty_id, '|', a.accounting_period)), 'general_card_consume', a.project_id,
                   to_date(a.accounting_period || '-01', 'YYYY-MM-DD'),
                   CASE WHEN m.id IS NULL THEN a.counterparty_id ELSE COALESCE(m.settlement_entity_id, m.business_entity_id) END, m.merchant_name,
                   NULL, NULL, SUM(CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END)
              FROM ar_ap_items a
              LEFT JOIN merchants m ON m.id = a.counterparty_id
             WHERE a.source_type = 'general_card_consume'
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.project_id, a.counterparty_id, a.accounting_period, m.id, m.settlement_entity_id, m.business_entity_id, m.merchant_name
            UNION ALL
            SELECT 'pds:' || md5(concat(a.counterparty_id, '|', a.accounting_period)), 'pass_drink_settlement', MAX(a.project_id),
                   to_date(a.accounting_period || '-01', 'YYYY-MM-DD'),
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.counterparty_id), NULL,
                   NULL, NULL, SUM(CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END)
            """ + "       - " + InternalPriceRetroAmounts.collected(InternalPriceRetroRecalculator.DRINK, "a.counterparty_id", "a.accounting_period", "")
            + """

              FROM ar_ap_items a
             WHERE a.source_type = 'pass_drink_settlement'
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.counterparty_id, a.accounting_period
            UNION ALL
            SELECT 'cpf:' || md5(concat(a.project_id, '|', a.counterparty_id, '|', f.bearer_company_id, '|', p.accounting_period)),
                   'compensation_fulfillment', a.project_id, to_date(p.accounting_period || '-01', 'YYYY-MM-DD'),
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.counterparty_id), NULL,
                   f.bearer_company_id, NULL, SUM(CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END)
            """ + "       - " + InternalPriceRetroAmounts.collected(InternalPriceRetroRecalculator.COMPENSATION, "a.counterparty_id", "p.accounting_period",
                    " AND ri.project_id = a.project_id AND EXISTS (SELECT 1 FROM amusement_compensation_fulfillments rf WHERE rf.id = ri.document_id"
                    + " AND rf.bearer_company_id = f.bearer_company_id)") + """

              FROM ar_ap_items a
              JOIN amusement_compensation_fulfillments f
                ON (a.source_type = 'compensation_fulfillment' AND f.id = a.source_id)
                OR (a.source_type = 'compensation_fulfillment_recovery' AND f.reversal_item_id = a.source_id)
              JOIN ar_ap_items p ON p.id = f.payable_item_id
             WHERE a.source_type IN ('compensation_fulfillment', 'compensation_fulfillment_recovery')
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.project_id, a.counterparty_id, f.bearer_company_id, p.accounting_period
            UNION ALL
            SELECT group_key, ledger_source, project_id, period_start, seller_entity_id, seller_name, buyer_entity_id, buyer_merchant_id,
                   due_cent
              FROM (""" + RETRO_GROUPS_SQL + """
                   ) rta
            """;

    private static final String OPEN_STATUSES = "('pending','issuing','issued')";

    private final NamedParameterJdbcTemplate jdbc;

    public JdbcLedgerInvoiceRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 已结束月份（period_start 早于本月首日）里应开额高于已开额（占额三态合计）的组。 */
    public List<LedgerGroup> groupsToInvoice(LocalDate monthStart) {
        return jdbc.query("SELECT g.* FROM (" + GROUPS_SQL + """
                ) g
                  LEFT JOIN (SELECT ledger_group_key, SUM(amount_cent) AS open_cent FROM settlement_invoice_items
                              WHERE ledger_group_key IS NOT NULL AND status IN """ + OPEN_STATUSES + """
                              GROUP BY ledger_group_key) o ON o.ledger_group_key = g.group_key
                 WHERE g.period_start < :month_start AND g.due_cent > COALESCE(o.open_cent, 0)
                 ORDER BY g.group_key
                """, new MapSqlParameterSource("month_start", monthStart), (rs, i) -> new LedgerGroup(rs.getString("group_key"),
                rs.getString("ledger_source"), rs.getString("project_id"), rs.getObject("period_start", LocalDate.class),
                rs.getString("seller_entity_id"), rs.getString("seller_name"), rs.getString("buyer_entity_id"),
                rs.getString("buyer_merchant_id"), rs.getLong("due_cent")));
    }

    /** 该组已开额（占额三态合计）。 */
    public long sumOpen(String groupKey) {
        Long v = jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_invoice_items WHERE ledger_group_key = :key AND status IN "
                + OPEN_STATUSES, new MapSqlParameterSource("key", groupKey), Long.class);
        return v == null ? 0L : v;
    }

    /** 同组并发生成串行（事务级咨询锁，同 JdbcFinanceRepository.lockRefundSource）。 */
    public void lock(String groupKey) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))", new MapSqlParameterSource("key", groupKey), Object.class);
    }

    /**
     * 第十八批 DH 段第 395 条 E1-R13 一：rta 组的来源（冲正来源归回原名）、业态（域间份额与到期归属才有）与所属原月（去重升序）；不是 rta 组返回 null。
     */
    /** SVC-R8：sbfr 组所属的原计费月（按组的项目取，与组同一项目）。 */
    public LocalDate serviceFeeBillingMonth(String groupKey, String projectId) {
        return jdbc.queryForObject("SELECT billing_month FROM single_bar_service_fee_months WHERE id = :id AND project_id = :project",
                new MapSqlParameterSource("id", groupKey.substring("sbfr:".length())).addValue("project", projectId), LocalDate.class);
    }

    public RetroGroup retroGroup(String groupKey) {
        return jdbc.query("SELECT retro_source, business_format, original_months FROM (" + RETRO_GROUPS_SQL + ") r WHERE r.group_key = :key",
                new MapSqlParameterSource("key", groupKey), rs -> rs.next() ? new RetroGroup(rs.getString(1), rs.getString(2),
                        new java.util.TreeSet<>(java.util.Arrays.stream(String.valueOf(rs.getString(3)).split(","))
                                .filter(m -> m.matches("\\d{4}-\\d{2}")).toList()).stream().toList()) : null);
    }

    /** rta 组的原来那类来源、业态、所属原月（YYYY-MM）。 */
    public record RetroGroup(String source, String businessFormat, List<String> months) {
    }

    /** 一个台账来源月度组。 */
    public record LedgerGroup(String groupKey, String ledgerSource, String projectId, LocalDate periodStart, String sellerEntityId,
            String sellerName, String buyerEntityId, String buyerMerchantId, long dueCent) {
    }
}
