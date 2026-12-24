package com.complex.platform.settlement;

// 文件版本：V0.09

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 BU 段第 374 条 374-R1（BSM:1803「平台内部各主体之间的往来需要开具发票」；BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」）：
 * 台账来源月度组取数。每组＝一类往来 × 主体 × 月；同月冲回、货款调整落在原月组里抵减。
 * 第十八批 DN 段第 617 条 617-R1、617-R2（BSM:1750「除账期经销订单外，开票金额≤已收−已退−已开」；改-6「内部往来各类改成与积分月账单同口径」）：
 * 应开额＝账面应得与已收取小（付多少开多少，余款到账后下一轮另出差额行），不再出账即按账面进清单。
 */
@Repository
public class JdbcLedgerInvoiceRepository {

    /**
     * 第十八批 DH 段第 395 条 E1-R13 一（追-62「收到多少进清单多少」、追-160、改-6）：追溯补退另起一组 rta，不与原组相加减。按（申请、来源、往来对方、
     * 我方主体、业态、账本商户）成组——两家公司各自决定的补偿分开成组、购方定得出；只取对方开给我们的一侧（base_side='pay'），应开额＝已收：
     * 差额行已付为正、冲回行已收回为负；期间＝最早一行的会计月（执行月）。冲正来源归回原名（ticket_distribution_recovery→ticket_distribution、
     * compensation_fulfillment_recovery→compensation_fulfillment），差额与冲回同组相抵。单店门票综合服务费（服务费组按已收口径自开）不进；
     * 第十八批 DN 段第 505 条 505-R2（追-160「差额等原单一起」）起游乐域内结算与内部价券进，购方＝追溯台账的我方主体（原单出钱的公司）。比 {@link #GROUPS_SQL} 多 retro_source、business_format、original_months
     * 三列，供 {@link LedgerInvoiceService} 定收入类型、购方与票面摘要。第十八批 EH 段第 709 条 709-R1（追-160「差额等原单一起」）：单店门票与指定店直付的
     * 差额取该商户业态，与池分账的差额分成两组、各按原来那类开。第 707 条 707-R2（追-62；规矩 64「内部结算价追溯差额也由主管公司还」）：通票指定店代付是我们开给
     * 对方的，取 base_side='collect'（主管公司补还的差额），开票方＝我方主体、购方＝往来对方；它的追溯应退（base_side='pay'）不进这里，从原月代付组扣
     * （{@link #DIRECT_SETTLEMENT_GROUPS}）。
     */
    static final String RETRO_GROUPS_SQL = """
            SELECT 'rta:' || md5(concat(x.application_id, '|', x.retro_source, '|', x.counterparty_id, '|', x.base_side, '|',
                   COALESCE(x.our_entity_id, ''), '|', COALESCE(x.business_format, ''), '|', COALESCE(x.merchant_id, ''))) AS group_key,
                   'retro_adjustment'::varchar AS ledger_source, MAX(x.project_id) AS project_id,
                   to_date(MIN(x.accounting_period) || '-01', 'YYYY-MM-DD') AS period_start,
                   CASE WHEN x.retro_source = 'pass_domain_direct_settlement' THEN x.our_entity_id
                        ELSE COALESCE((SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = x.counterparty_id),
                                      x.counterparty_id) END AS seller_entity_id,
                   (SELECT b.merchant_name FROM merchants b WHERE b.id = x.counterparty_id) AS seller_name,
                   CASE x.retro_source WHEN 'compensation_fulfillment' THEN x.our_entity_id
                        WHEN 'amusement_domain_settlement' THEN x.our_entity_id WHEN 'partner_voucher' THEN x.our_entity_id
                        WHEN 'pass_domain_direct_settlement' THEN x.counterparty_id
                        WHEN 'dispatch_commission_transfer' THEN (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b
                                                                   WHERE b.id = x.merchant_id) END AS buyer_entity_id,
                   CASE WHEN x.retro_source = 'dispatch_commission_transfer' THEN x.merchant_id END AS buyer_merchant_id,
                   SUM(CASE WHEN x.entry = 'adjust' THEN x.paid_amount_cent ELSE -x.paid_amount_cent END) AS due_cent,
                   x.retro_source, x.business_format, string_agg(array_to_string(x.original_months, ','), ',') AS original_months
              FROM (SELECT a.counterparty_id, a.merchant_id, a.project_id, a.accounting_period, a.paid_amount_cent, rl.application_id, rl.entry,
                           rl.base_side, rl.our_entity_id, rl.original_months,
                           CASE WHEN a.source_type IN ('ticket_distribution', 'ticket_distribution_recovery')
                                 AND rl.money_kind IN ('exclusive', 'exclusive_item')
                                THEN (SELECT m.merchant_type FROM merchants m WHERE m.id = a.counterparty_id) ELSE l.business_format END AS business_format,
                           CASE a.source_type WHEN 'ticket_distribution_recovery' THEN 'ticket_distribution'
                                WHEN 'compensation_fulfillment_recovery' THEN 'compensation_fulfillment' ELSE a.source_type END AS retro_source
                      FROM ar_ap_items a
                      JOIN settlement_config_retro_ledger rl ON rl.ar_ap_item_id = a.id
                      LEFT JOIN settlement_bill_retro_lines l ON l.id = a.source_id
                     WHERE (rl.base_side = 'pay' AND a.source_type NOT IN ('single_bar_service_fee', 'pass_domain_direct_settlement'))
                        OR (rl.base_side = 'collect' AND a.source_type = 'pass_domain_direct_settlement')) x
             GROUP BY x.application_id, x.retro_source, x.counterparty_id, x.base_side, x.our_entity_id, x.business_format, x.merchant_id
            """;

    /** cpf 支扣的补偿追溯追收（E1P-R7，按决定补偿的公司配）及其执行月（533-R1）。 */
    private static final String CPF_RETRO_EXTRA = " AND ri.project_id = a.project_id AND EXISTS (SELECT 1 FROM amusement_compensation_fulfillments rf"
            + " WHERE rf.id = ri.document_id AND rf.bearer_company_id = f.bearer_company_id)";
    private static final String CPF_COLLECTED = InternalPriceRetroAmounts.collected(InternalPriceRetroRecalculator.COMPENSATION, "a.counterparty_id",
            "p.accounting_period", CPF_RETRO_EXTRA);
    private static final String CPF_COLLECTED_MONTHS = InternalPriceRetroAmounts.collectedMonths(InternalPriceRetroRecalculator.COMPENSATION,
            "a.counterparty_id", "p.accounting_period", CPF_RETRO_EXTRA);

    /**
     * 第十八批 DN 段第 617 条 617-R2：某计费月的应收行（月账单、补收与重开，含冲正、重述）；别名 i，外层 m＝计费月（SVC-R8 原写法抽出共用）。
     */
    static final String SBF_RECEIVABLES = "i.direction = 'receivable' AND i.source_type = 'single_bar_service_fee' AND (i.source_id = m.id"
            + " OR i.source_id IN (SELECT a.refund_id FROM single_bar_service_fee_adjustments a WHERE a.month_id = m.id AND a.supplement_item_id IS NOT NULL))";

    /** 第 862 条：台账行 a 所属的原行——冲正、重述行会逐级回指（连补两次的第二次回指第一次的重述行），上溯到头。 */
    private static final String ROOT_ITEM = " CASE WHEN a.origin_item_id IS NULL THEN a.id ELSE (WITH RECURSIVE up(id, origin) AS ("
            + "SELECT a.id, a.origin_item_id UNION ALL SELECT p.id, p.origin_item_id FROM ar_ap_items p JOIN up ON p.id = up.origin)"
            + " SELECT id FROM up WHERE origin IS NULL) END";

    /** 停车抵免成本月表的月度应收（ParkingVoucherSettlement 写法：source_id＝月表编号）；别名 i，外层 pm＝月表。 */
    static final String PCC_RECEIVABLES = "i.source_type = 'parking_credit_cost' AND i.source_id = pm.id";

    /**
     * 第十八批 DN 段第 617 条 617-R1 ③、617-R2（ENUM:45「只有“成功”的退款才计入“已退金额”」；BSM:1243；JDN2-07）：经财务退款入口从某些应收行的收款上退回、
     * 已成功的退款（别名 f；申请中、处理中都不算），后接应收行条件（{@link #SBF_RECEIVABLES}、{@link #PCC_RECEIVABLES}）。
     */
    static final String REFUNDS_FROM = " FROM finance_refunds f JOIN ar_ap_payments p ON p.id = f.target_id JOIN ar_ap_items i ON i.id = p.ar_ap_item_id"
            + " WHERE f.source_type = 'ar_ap_payment' AND f.status = 'success' AND ";

    /** 533-R1（ENUM:187）：退款成功时刻、台账行登记时刻写成「@纪元秒」，由 {@link SettlementInvoiceService} 按商户营业日换成营业月。 */
    static final String REFUND_AT = "'@' || floor(extract(epoch FROM f.succeeded_at))::bigint";
    static final String CREATED_AT = "'@' || floor(extract(epoch FROM a.created_at))::bigint";

    /**
     * 第十八批 DH 段第 395 条 SVC-R8（改-6「收到多少进清单多少」，先算原账单、再算追溯）：某计费月已收＝该月应收行已付合计 − 应退行（退票应退、追溯冲回）已付合计；
     * 第十八批 DN 段第 617 条 617-R2 再减这些应收行收款上已成功的退款（{@link #REFUNDS_FROM}）。
     */
    static final String SBF_COLLECTED = "((SELECT COALESCE(SUM(i.paid_amount_cent), 0) FROM ar_ap_items i WHERE " + SBF_RECEIVABLES + ")"
            + " - (SELECT COALESCE(SUM(i.paid_amount_cent), 0) FROM ar_ap_items i"
            + " JOIN single_bar_service_fee_adjustments a ON i.id IN (a.refund_due_item_id, a.retro_due_item_id) WHERE a.month_id = m.id)"
            + " - (SELECT COALESCE(SUM(f.refund_amount_cent), 0)" + REFUNDS_FROM + SBF_RECEIVABLES + "))";

    /**
     * 第十八批 DN 段第 505 条 505-R1（BSM:1803「平台内部各主体之间的往来需要开具发票」；BSM:1750「开票金额≤已收−已退−已开」；追-63；JDN-16）：游乐域内结算组
     * ads＝（综合体、游乐商户、付款方、营业月），开票方＝游乐商户收款主体，购方＝结算行付款方（游乐公司）；账面＝应付，已收＝应付已付。跨月撤销的追收应收按所撤那笔
     * 入场的营业月并回原组（同 533-R1，记撤销追收）；已执行、没冲回的内部结算价追溯追收按入场营业月扣原组（同 pds、cpf，记追溯应退；追-160「差额等原单一起」）。
     */
    static final String AMUSEMENT_GROUPS = """
            SELECT 'ads:' || md5(concat(x.project_id, '|', x.counterparty_id, '|', x.payer, '|', x.period)), 'amusement_domain_settlement', x.project_id,
                   to_date(x.period || '-01', 'YYYY-MM-DD'),
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = x.counterparty_id), NULL,
                   x.payer, NULL, SUM(x.book), SUM(x.paid), SUM(x.retro), string_agg(DISTINCT x.retro_month, ','), SUM(x.recovery),
                   string_agg(DISTINCT x.recovery_month, ','), 0, NULL, NULL
              FROM (SELECT a.project_id, a.counterparty_id, (SELECT MIN(l.payer_entity_id) FROM amusement_domain_settlement_lines l
                                                              WHERE l.ar_ap_item_id =""" + ROOT_ITEM + """
            ) AS payer,
                           a.accounting_period AS period, a.amount_cent AS book, a.paid_amount_cent AS paid, 0::bigint AS retro,
                           NULL::varchar AS retro_month, 0::bigint AS recovery, NULL::varchar AS recovery_month
                      FROM ar_ap_items a
                     WHERE a.source_type = 'amusement_domain_settlement' AND a.direction = 'payable'
                       AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
                    UNION ALL
                    SELECT l.project_id, l.provider_merchant_id, l.payer_entity_id, to_char(s.business_date, 'YYYY-MM'), l.amount_cent, 0, 0, NULL,
                           -l.amount_cent, a.accounting_period
                      FROM amusement_domain_settlement_lines l
                      JOIN ar_ap_items a ON a.id = l.ar_ap_item_id AND a.direction = 'receivable'
                      JOIN amusement_domain_settlement_lines s ON s.verification_id = l.verification_id AND s.kind = 'settled'
                    UNION ALL
                    SELECT s.project_id, s.provider_merchant_id, s.payer_entity_id, to_char(s.business_date, 'YYYY-MM'), ri.impact_cent, 0,
                           -ri.impact_cent, rx.accounting_period, 0, NULL
                      FROM settlement_config_retro_items ri
                      JOIN amusement_domain_settlement_lines s ON s.id = ri.document_id
                      JOIN ar_ap_items rx ON rx.id = ri.adjustment_ref
                     WHERE ri.document_type = 'amusement_domain_settlement_line' AND """ + " " + InternalPriceRetroAmounts.LIVE_COLLECT + """
            ) x
             GROUP BY x.project_id, x.counterparty_id, x.payer, x.period
            """;

    /**
     * 505-R1（追-175「积分兑换券的钱由全国积分结算中心出」；JDN-18、JDN-19、JDN-21、JDN-22）：券核销组 pvc＝（综合体、券归属商户、出钱公司、核销营业月），
     * 开票方＝商户收款主体，购方＝核销记录的出钱公司（积分兑换券为全国积分结算中心，营销赠券为券定义的出资公司）；往来对方不是入驻商户的（外部合作方）不进。已执行、没冲回的
     * 追溯追收（积分兑换券按券、营销赠券按核销记录对到核销记录）按核销营业月扣原组。
     */
    static final String VOUCHER_GROUPS = """
            SELECT 'pvc:' || md5(concat(x.project_id, '|', x.counterparty_id, '|', x.payer, '|', x.period)), 'partner_voucher', x.project_id,
                   to_date(x.period || '-01', 'YYYY-MM-DD'),
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = x.counterparty_id), NULL,
                   x.payer, NULL, SUM(x.book), SUM(x.paid), SUM(x.retro), string_agg(DISTINCT x.retro_month, ','), 0, NULL, 0, NULL, NULL
              FROM (SELECT m.project_id, a.counterparty_id, r.payer_entity_id AS payer, to_char(r.business_date, 'YYYY-MM') AS period,
                           a.amount_cent AS book, a.paid_amount_cent AS paid, 0::bigint AS retro, NULL::varchar AS retro_month
                      FROM ar_ap_items a
                      JOIN voucher_redemption_records r ON r.ar_ap_item_id =""" + ROOT_ITEM + """

                      JOIN merchants m ON m.id = a.counterparty_id
                     WHERE a.source_type = 'partner_voucher' AND a.direction = 'payable'
                       AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
                    UNION ALL
                    SELECT m.project_id, a.counterparty_id, r.payer_entity_id, to_char(r.business_date, 'YYYY-MM'), ri.impact_cent, 0,
                           -ri.impact_cent, rx.accounting_period
                      FROM settlement_config_retro_items ri
                      JOIN voucher_redemption_records r ON (ri.document_type = 'points_voucher' AND r.voucher_instance_id = ri.document_id)
                                                        OR (ri.document_type = 'gift_voucher_redemption' AND r.id = ri.document_id)
                      JOIN ar_ap_items a ON a.id = r.ar_ap_item_id
                      JOIN merchants m ON m.id = a.counterparty_id
                      JOIN ar_ap_items rx ON rx.id = ri.adjustment_ref
                     WHERE """ + " " + InternalPriceRetroAmounts.LIVE_COLLECT + """
            ) x
             GROUP BY x.project_id, x.counterparty_id, x.payer, x.period
            """;

    /**
     * 505-R1（控制席判定第 8 点；追-152；ENUM:187「钱账统一按营业日归集」）：通票所含商户券回流（别名 pr）按出品店家（别名 m）营业日所在月，同
     * {@link BusinessDayResolver#merchantBusinessDate}——核销时刻当时生效的营业日起点（酒吧按该酒吧，否则按综合体；没有配置取出厂起点）与综合体时区。
     * ponytail: 不含起点调晚当日的顺延（BusinessDayResolver 的 joined），回流表没有营业日列、在 SQL 里分组只能这样换算；要逐分对齐就给回流表加营业日列、导入时写。
     */
    static final String PASS_VOUCHER_MONTH = "to_char((timezone(COALESCE((SELECT c.zone_id FROM amusement_business_day_configs c"
            + " WHERE c.project_id = m.project_id AND c.status = 'approved' AND c.effective_at <= pr.redeemed_at ORDER BY c.effective_at DESC LIMIT 1), '"
            + LocalZone.ID.getId() + "'), pr.redeemed_at) - make_interval(hours => COALESCE(CASE WHEN m.merchant_type = 'bar'"
            + " THEN (SELECT c.cutoff_hour FROM bar_business_day_configs c WHERE c.bar_id = m.id AND c.status = 'approved'"
            + " AND c.effective_at <= pr.redeemed_at ORDER BY c.effective_at DESC LIMIT 1)"
            + " ELSE (SELECT c.cutoff_hour FROM amusement_business_day_configs c WHERE c.project_id = m.project_id AND c.status = 'approved'"
            + " AND c.effective_at <= pr.redeemed_at ORDER BY c.effective_at DESC LIMIT 1) END, " + BusinessDayResolver.FACTORY_CUTOFF_HOUR
            + ")))::date, 'YYYY-MM')";

    /**
     * 505-R1（JDN-20、JDN-21、JDN-22）：通票所含商户券组——纯游乐通票（{@link JdbcSettlementBillRepository#OWN_COLLECTED}）为 ppa、其余为 ppv，＝（综合体、商户、
     * 出品店家营业月，{@link #PASS_VOUCHER_MONTH}）；开票方＝商户收款主体，购方由 {@link LedgerInvoiceService} 按通票类别定（娱乐平台公司或游乐公司）；
     * 只取合作方是入驻商户的回流。
     */
    static final String PASS_VOUCHER_GROUPS = """
            SELECT x.kind || ':' || md5(concat(x.project_id, '|', x.counterparty_id, '|', x.period)), 'partner_voucher', x.project_id,
                   to_date(x.period || '-01', 'YYYY-MM-DD'),
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = x.counterparty_id), NULL,
                   NULL, NULL, SUM(x.book), SUM(x.paid), 0, NULL, 0, NULL, 0, NULL, NULL
              FROM (SELECT CASE WHEN """ + " " + JdbcSettlementBillRepository.OWN_COLLECTED.formatted("ie", "'amusement'") + """
             THEN 'ppa' ELSE 'ppv' END AS kind,
                           m.project_id, a.counterparty_id, """ + " " + PASS_VOUCHER_MONTH + """
             AS period, a.amount_cent AS book, a.paid_amount_cent AS paid
                      FROM ar_ap_items a
                      JOIN partner_voucher_redemptions pr ON pr.ar_ap_item_id =""" + ROOT_ITEM + """
             AND pr.partner_kind = 'merchant'
                      JOIN issued_entitlements ie ON ie.id = pr.issued_entitlement_id
                      JOIN merchants m ON m.id = a.counterparty_id
                     WHERE a.source_type = 'partner_voucher' AND a.direction = 'payable'
                       AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)) x
             GROUP BY x.kind, x.project_id, x.counterparty_id, x.period
            """;

    /** 707-R1：月结过账挂的通票指定店代付应收（别名 i；追溯台账行走 {@link #RETRO_GROUPS_SQL}）。应付行是撤销追收，不算账面，只从原月组扣一次。 */
    private static final String DIRECT_SETTLEMENT_RECEIVABLES = "i.source_type = 'pass_domain_direct_settlement' AND i.direction = 'receivable'"
            + " AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = i.id)";

    /**
     * 第十八批 EH 段第 707 条 707-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」；BSM:1751「开票金额≤已收−已退−已开」；规矩 64）：通票指定店代付组
     * pdd＝（结算单、还垫款的主管公司），开票方由 {@link LedgerInvoiceService} 取娱乐平台公司；账面＝该单代付应收，已收＝主管公司已还减成功退款。撤销追收（执行月
     * 单已过账、净额为负）按 recovery_by_original 扣原月组，写法同 {@link JdbcSettlementInvoiceRepository} 的业态份额一支；707-R2（追-63「已开票又要退的列待红冲」；
     * 追-160）：已执行、没冲回的内部结算价追溯降价扣原月组，还款公司判法同 {@link InternalPriceRetroPosting} 的 facts。
     */
    static final String DIRECT_SETTLEMENT_GROUPS = """
            SELECT 'pdd:' || md5(concat(x.bill_id, '|', x.company)), 'pass_domain_direct_settlement', b.project_id, b.period_start, NULL, NULL,
                   x.company, NULL, SUM(x.book), SUM(x.paid), SUM(x.retro), string_agg(DISTINCT x.exec_month, ',') FILTER (WHERE x.retro > 0),
                   SUM(x.recovery), string_agg(DISTINCT x.exec_month, ',') FILTER (WHERE x.recovery > 0),
                   SUM(x.refund), string_agg(DISTINCT x.exec_month, ',') FILTER (WHERE x.refund > 0), NULL
              FROM (SELECT split_part(i.source_id, '|', 1) AS bill_id, i.counterparty_id AS company, i.amount_cent AS book, i.paid_amount_cent AS paid,
                           0::bigint AS retro, 0::bigint AS recovery, 0::bigint AS refund, NULL::varchar AS exec_month
                      FROM ar_ap_items i
                     WHERE """ + " " + DIRECT_SETTLEMENT_RECEIVABLES + """

                    UNION ALL
                    SELECT split_part(i.source_id, '|', 1), i.counterparty_id, 0, -f.refund_amount_cent, 0, 0, f.refund_amount_cent,
            """ + "               to_char(timezone('" + LocalZone.ID.getId() + "', f.succeeded_at), 'YYYY-MM')" + REFUNDS_FROM
            + DIRECT_SETTLEMENT_RECEIVABLES + """

                    UNION ALL
                    SELECT r.bill_id, r.company, -r.cut, 0, 0, r.cut, 0, r.exec_month
                      FROM (SELECT e.key AS bill_id, f.beneficiary_entity_id AS company, to_char(eb.period_start, 'YYYY-MM') AS exec_month,
                                   LEAST(-(e.value ->> 'internal')::bigint, GREATEST(0, -f.recovery_internal_settled_cent
                                       - COALESCE(SUM(-(e.value ->> 'internal')::bigint) OVER (
                                           PARTITION BY f.bill_id, f.business_format, f.beneficiary_entity_id ORDER BY (e.value ->> 'internal')::bigint, e.key
                                           ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0))) AS cut
                              FROM settlement_bill_format_shares f
                              JOIN settlement_bills eb ON eb.id = f.bill_id AND eb.status = 'settled'
                              CROSS JOIN LATERAL jsonb_each(f.recovery_by_original) e
                             WHERE f.business_format IN ('catering', 'retail', 'other') AND f.recovery_internal_settled_cent < 0
                               AND (e.value ->> 'internal')::bigint < 0) r
                    UNION ALL
                    SELECT ob.id, s.beneficiary_entity_id, ri.impact_cent, 0, -ri.impact_cent, 0, 0, rx.accounting_period
                      FROM settlement_config_retro_items ri
                      JOIN settlement_transactions st ON st.transaction_no = 'ST-VS-' || ri.document_id AND st.domain_share_cent IS NOT NULL
                      JOIN merchants m ON m.id = st.exclusive_merchant_id
                      JOIN settlement_bills ob ON ri.business_date BETWEEN ob.period_start AND ob.period_end
                                              AND (ob.project_id = ri.project_id OR ob.project_id IS NULL)
                      JOIN settlement_bill_format_shares s ON s.bill_id = ob.id AND s.business_format = m.merchant_type
                       AND (s.business_format IN ('catering', 'retail') OR s.business_format = 'other'
                            AND s.beneficiary_entity_id = COALESCE(st.beneficiary_entity_id, m.supervising_company_id))
                      JOIN ar_ap_items rx ON rx.id = ri.adjustment_ref
                     WHERE ri.document_type = '""" + InternalPriceRetroRecalculator.EXCLUSIVE + "' AND " + InternalPriceRetroAmounts.LIVE_COLLECT + """
            ) x
              JOIN settlement_bills b ON b.id = x.bill_id
             GROUP BY x.bill_id, x.company, b.project_id, b.period_start
            """;

    /**
     * 各来源月度组（不含绑定参数，好让 {@link JdbcSettlementInvoiceRepository#listOverIssued} 直接 JOIN）。统一列：group_key、ledger_source、
     * project_id、period_start、seller_entity_id、seller_name（只通用卡酒吧商户行有，兼作「收款方是酒吧商户」标记）、buyer_entity_id、
     * buyer_merchant_id、book_cent（账面应得）、paid_cent（已收）、due_cent（应开额）；另带已超开说明用的 cut_retro_cent／cut_retro_months（追溯应退额与执行月）、
     * cut_recovery_cent／cut_recovery_months（撤销追收、派驻提成追回、报酬退款差额、补偿冲正的额与执行月）、cut_refund_cent／cut_refund_months（成功退款额与时刻）、
     * biz_merchant_id（把时刻换成营业月用的商户）。执行月写 YYYY-MM 的是台账会计期间（已是营业月），写「@纪元秒」的是登记时刻。
     * 第十八批 CD 段第 402 条另加三支（BSM:1803；BSM:1750「开票金额≤已收−已退−已开」）：lnd 商户之间借调买断货款与借用物赔偿（往来对方不是供货主体，
     * 与 trf 互补；项目缺时取借用单所属项目，第十八批裁决 18）；pds 通票免费酒水结算（出品酒吧 × 会计期间，应付减对冲应收）；
     * cpf 补偿新增履约结算（提供方 × 批次承担主体 × 原应付会计期间，冲正、重述与已付追收都并入原履约月）。
     * 第十八批 DH 段第 395 条 E1-R13 一：另加 rta 一支（{@link #RETRO_GROUPS_SQL}）；按台账行取数的 trf、lnd、stf、gcc、pds、cpf 六支剔除追溯台账行
     * （NOT EXISTS settlement_config_retro_ledger），追溯行不掺进原组（派驻提成追溯同样改进 rta）。
     * 第十八批 DH 段第 395 条 E1P-R7（追-63「已开票又要退的列待红冲」）：pds、cpf 两支应开额再减本店原月已执行、没冲回的内部结算价追溯追收
     * （{@link InternalPriceRetroAmounts#collected}；补偿另按决定补偿的公司配），已开超出即列已超开。
     * 第十八批 DN 段第 617 条 617-R1、617-R2（BSM:1750「除账期经销订单外，开票金额≤已收−已退−已开」；改-6「内部往来各类改成与积分月账单同口径，
     * 可开额＝已收−已退−已开」；rules-decided 第 9 条「收到多少进清单多少」；JDN2-01、JDN2-02）：sbf、trf、lnd、stf、pcc、gcc、pds、cpf 八支应开额＝账面应得与
     * 已收取小。已收＝登记收付款回写的已付合计，只计开票方收钱的一侧（应付行取已付；停车、单店服务费取应收行已付）；追收、对冲应收收回的钱不另计（登记即从
     * 账面扣过，JDN2-05）。停车、单店服务费再减这些收款上已成功的退款（{@link #REFUNDS_FROM}）。sbfr、rta 两支原已按已收，账面列同已收。
     * 第十八批 DN 段 R1 意见 5（BSM:1760「跨月退款和调整在当期生成冲正」）：pcc 账面取该月表所挂应收链（{@link #PCC_RECEIVABLES}，含锁账补录的冲正、
     * 重述行）金额合计，不取月表金额——锁账补录调整过的月份按调整后金额开。
     * 第十八批 DN 段第 533 条 533-R1（rules-decided 第 9 条「撤销核销单独列追收、按原月重算」；追-63；JDN-34）：gcc 的跨月撤销追收按所撤那笔消费的原消费月
     * （general_card_consume_lines 回指原消费流水所在应付的会计期间）、pds 的对冲应收按同一核销号的原应付月并回原组，不再落追收所在月；原组已开超出即列已超开。
     * 第十八批 DN 段第 505 条 505-R1（BSM:1803；追-160；追-175；JDN-16、JDN-18～22）：另加游乐域内结算 ads（{@link #AMUSEMENT_GROUPS}）与内部价券结算
     * pvc、ppv、ppa（{@link #VOUCHER_GROUPS}、{@link #PASS_VOUCHER_GROUPS}）几支，同样按账面应得与已收取小。
     * 第十八批 EH 段第 707 条 707-R1（BSM:1804）：另加通票指定店代付 pdd（{@link #DIRECT_SETTLEMENT_GROUPS}），初值规则不对外开票。
     * 第 886 条（BSM:1437）：另加积分兑换的停车抵免券 pcv＝（综合体、城市项目公司、出钱公司、会计期间），来源键同 pcc；往来方是公司、没有核销流水，进不了 pvc。
     * ponytail: 每轮全量聚合这几类来源的台账行（ar_ap_items 无 source_type 单列索引），行数大了再加 (source_type, accounting_period) 索引或只扫近几个月；
     * 通票酒水逐杯一行，是这些来源里行数最多的一类，聚合慢了先加这个索引。
     */
    static final String GROUPS_SQL = """
            SELECT u.*, LEAST(u.book_cent, u.paid_cent) AS due_cent FROM (
            SELECT 'sbf:' || m.id AS group_key, 'single_bar_service_fee'::varchar AS ledger_source, m.project_id,
                   m.billing_month AS period_start, NULL::varchar AS seller_entity_id, NULL::varchar AS seller_name,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = m.bar_merchant_id) AS buyer_entity_id,
                   m.bar_merchant_id AS buyer_merchant_id,
            """ + "CAST((" + SingleBarServiceFeeService.MONTH_TOTAL + ") - " + SingleBarServiceFeeService.MONTH_SEPARATE + " AS bigint) AS book_cent, CAST("
            + SBF_COLLECTED + " AS bigint) AS paid_cent, 0::bigint AS cut_retro_cent, NULL::text AS cut_retro_months, 0::bigint AS cut_recovery_cent,"
            + " NULL::text AS cut_recovery_months, CAST((SELECT COALESCE(SUM(f.refund_amount_cent), 0)" + REFUNDS_FROM + SBF_RECEIVABLES
            + ") AS bigint) AS cut_refund_cent, (SELECT string_agg(DISTINCT " + REFUND_AT + ", ',')" + REFUNDS_FROM + SBF_RECEIVABLES
            + ")::text AS cut_refund_months, m.bar_merchant_id::varchar AS biz_merchant_id FROM " + SingleBarServiceFeeService.MONTH_TOTAL_FROM + """
             WHERE m.ar_ap_item_id IS NOT NULL
            UNION ALL
            SELECT 'sbfr:' || m.id, 'single_bar_service_fee_retro', m.project_id,
                   COALESCE((SELECT to_date(MAX(a.accounting_period) || '-01', 'YYYY-MM-DD') FROM single_bar_service_fee_adjustments a
                              WHERE a.month_id = m.id AND a.retro_application_id IS NOT NULL), m.billing_month), NULL, NULL,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = m.bar_merchant_id), m.bar_merchant_id,
            """ + SingleBarServiceFeeService.MONTH_SEPARATE + ", GREATEST(0, " + SBF_COLLECTED + " - ((" + SingleBarServiceFeeService.MONTH_TOTAL
            + ") - " + SingleBarServiceFeeService.MONTH_SEPARATE + ")), 0, NULL, 0, NULL, 0, NULL, m.bar_merchant_id FROM "
            + SingleBarServiceFeeService.MONTH_TOTAL_FROM
            + " WHERE m.ar_ap_item_id IS NOT NULL AND " + SingleBarServiceFeeService.MONTH_SEPARATE + " > 0 " + """
            UNION ALL
            SELECT 'trf:' || md5(concat(a.project_id, '|', a.merchant_id, '|', date_trunc('month', a.due_date::timestamp))), 'inventory_transfer',
                   a.project_id, date_trunc('month', a.due_date::timestamp)::date, NULL, NULL,
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.merchant_id), a.merchant_id,
                   SUM(a.amount_cent), SUM(a.paid_amount_cent), 0, NULL, 0, NULL, 0, NULL, a.merchant_id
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
                   SUM(a.amount_cent), SUM(a.paid_amount_cent), 0, NULL, 0, NULL, 0, NULL, a.merchant_id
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
                   SUM(CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END),
                   SUM(CASE WHEN a.direction = 'payable' THEN a.paid_amount_cent ELSE 0 END), 0, NULL,
                   SUM(CASE WHEN a.direction = 'receivable' THEN a.amount_cent ELSE 0 END),
            """ + "       string_agg(DISTINCT CASE WHEN a.direction = 'receivable' THEN " + CREATED_AT + " END, ','), 0, NULL, a.merchant_id" + """

              FROM ar_ap_items a
             WHERE a.source_type IN ('dispatch_commission_transfer', 'bar_payroll_transfer')
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.source_type, a.merchant_id, a.counterparty_id, a.accounting_period
            UNION ALL
            SELECT 'fpt:' || md5(concat(a.direction, '|', a.project_id, '|', a.counterparty_id, '|', s.payer_company_id, '|', a.accounting_period)),
                   'former_payer_transfer', a.project_id, to_date(a.accounting_period || '-01', 'YYYY-MM-DD'),
                   CASE WHEN a.direction = 'payable' THEN a.counterparty_id ELSE s.payer_company_id END, NULL,
                   CASE WHEN a.direction = 'payable' THEN s.payer_company_id ELSE a.counterparty_id END, NULL,
                   SUM(a.amount_cent), SUM(a.paid_amount_cent), 0, NULL, 0, NULL, 0, NULL, NULL
              FROM ar_ap_items a JOIN staff_payroll_statements s ON s.id = split_part(a.source_id, ':', 1)
             WHERE a.source_type = 'former_payer_transfer'
             GROUP BY a.direction, a.project_id, a.counterparty_id, s.payer_company_id, a.accounting_period
            UNION ALL
            SELECT 'pcc:' || pm.id, 'parking_credit_cost', pm.project_id, pm.cost_month, pm.receiver_entity_id, NULL,
                   pm.bearer_entity_id, pm.merchant_id,
            """ + "       (SELECT COALESCE(SUM(i.amount_cent), 0) FROM ar_ap_items i WHERE " + PCC_RECEIVABLES + "),"
            + " (SELECT COALESCE(SUM(i.paid_amount_cent), 0) FROM ar_ap_items i WHERE " + PCC_RECEIVABLES + ")"
            + " - (SELECT COALESCE(SUM(f.refund_amount_cent), 0)" + REFUNDS_FROM + PCC_RECEIVABLES + "), 0, NULL, 0, NULL,"
            + " (SELECT COALESCE(SUM(f.refund_amount_cent), 0)" + REFUNDS_FROM + PCC_RECEIVABLES + "),"
            + " (SELECT string_agg(DISTINCT " + REFUND_AT + ", ',')" + REFUNDS_FROM + PCC_RECEIVABLES + "), pm.merchant_id" + """

              FROM parking_credit_cost_months pm
            UNION ALL
            SELECT 'pcv:' || md5(concat(a.project_id, '|', a.counterparty_id, '|', v.bearer_entity_id, '|', a.accounting_period)), 'parking_credit_cost',
                   a.project_id, to_date(a.accounting_period || '-01', 'YYYY-MM-DD'), a.counterparty_id, NULL, v.bearer_entity_id, NULL,
                   SUM(a.amount_cent), SUM(a.paid_amount_cent), 0, NULL, 0, NULL, 0, NULL, NULL
              FROM ar_ap_items a JOIN parking_vouchers v ON v.voucher_instance_id = a.source_id
             WHERE a.source_type = 'partner_voucher' AND a.direction = 'payable'
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.project_id, a.counterparty_id, v.bearer_entity_id, a.accounting_period
            UNION ALL
            SELECT 'gcc:' || md5(concat(x.project_id, '|', x.counterparty_id, '|', x.period)), 'general_card_consume', x.project_id,
                   to_date(x.period || '-01', 'YYYY-MM-DD'),
                   CASE WHEN m.id IS NULL THEN x.counterparty_id ELSE COALESCE(m.settlement_entity_id, m.business_entity_id) END, m.merchant_name,
                   NULL, NULL, SUM(x.book), SUM(x.paid), 0, NULL, SUM(x.cut), string_agg(DISTINCT x.cut_month, ','), 0, NULL, NULL
              FROM (SELECT a.project_id, a.counterparty_id, a.accounting_period AS period, a.amount_cent AS book, a.paid_amount_cent AS paid,
                           0::bigint AS cut, NULL::varchar AS cut_month
                      FROM ar_ap_items a
                     WHERE a.source_type = 'general_card_consume' AND a.direction = 'payable'
                       AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
                    UNION ALL
                    SELECT a.project_id, a.counterparty_id, COALESCE(o.accounting_period, a.accounting_period), COALESCE(l.amount_cent, -a.amount_cent),
                           0, -COALESCE(l.amount_cent, -a.amount_cent), a.accounting_period
                      FROM ar_ap_items a
                      LEFT JOIN general_card_consume_lines l ON l.ar_ap_item_id = a.id
                      LEFT JOIN customer_stored_value_transactions t ON t.id = l.txn_id
                      LEFT JOIN general_card_consume_lines ol ON ol.txn_id = t.original_txn_id
                      LEFT JOIN ar_ap_items o ON o.id = ol.ar_ap_item_id
                     WHERE a.source_type = 'general_card_consume' AND a.direction = 'receivable'
                       AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)) x
              LEFT JOIN merchants m ON m.id = x.counterparty_id
             GROUP BY x.project_id, x.counterparty_id, x.period, m.id, m.settlement_entity_id, m.business_entity_id, m.merchant_name
            UNION ALL
            SELECT 'pds:' || md5(concat(x.counterparty_id, '|', x.period)), 'pass_drink_settlement', MAX(x.project_id),
                   to_date(x.period || '-01', 'YYYY-MM-DD'),
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = x.counterparty_id), NULL,
                   NULL, NULL,
            """ + "       SUM(x.book) - " + InternalPriceRetroAmounts.collected(InternalPriceRetroRecalculator.DRINK, "x.counterparty_id", "x.period", "")
            + ", SUM(x.paid), " + InternalPriceRetroAmounts.collected(InternalPriceRetroRecalculator.DRINK, "x.counterparty_id", "x.period", "")
            + ", " + InternalPriceRetroAmounts.collectedMonths(InternalPriceRetroRecalculator.DRINK, "x.counterparty_id", "x.period", "")
            + ", SUM(x.cut), string_agg(DISTINCT x.cut_month, ','), 0, NULL, NULL" + """

              FROM (SELECT a.counterparty_id, a.project_id, a.accounting_period AS period, a.amount_cent AS book, a.paid_amount_cent AS paid,
                           0::bigint AS cut, NULL::varchar AS cut_month
                      FROM ar_ap_items a
                     WHERE a.source_type = 'pass_drink_settlement' AND a.direction = 'payable'
                       AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
                    UNION ALL
                    SELECT a.counterparty_id, a.project_id,
                           COALESCE((SELECT MIN(p.accounting_period) FROM ar_ap_items p WHERE p.direction = 'payable'
                                        AND p.source_type = 'pass_drink_settlement' AND p.source_id = a.source_id AND p.origin_item_id IS NULL),
                                    a.accounting_period),
                           -a.amount_cent, 0, a.amount_cent, a.accounting_period
                      FROM ar_ap_items a
                     WHERE a.source_type = 'pass_drink_settlement' AND a.direction = 'receivable'
                       AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)) x
             GROUP BY x.counterparty_id, x.period
            UNION ALL
            SELECT 'cpf:' || md5(concat(a.project_id, '|', a.counterparty_id, '|', f.bearer_company_id, '|', p.accounting_period)),
                   'compensation_fulfillment', a.project_id, to_date(p.accounting_period || '-01', 'YYYY-MM-DD'),
                   (SELECT COALESCE(b.settlement_entity_id, b.business_entity_id) FROM merchants b WHERE b.id = a.counterparty_id), NULL,
                   f.bearer_company_id, NULL, SUM(CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END)
            """ + "       - " + CPF_COLLECTED + ", SUM(CASE WHEN a.direction = 'payable' THEN a.paid_amount_cent ELSE 0 END), " + CPF_COLLECTED + ", "
            + CPF_COLLECTED_MONTHS + ",\n"
            + "       -SUM(CASE WHEN a.direction = 'payable' AND a.origin_item_id IS NULL THEN 0 WHEN a.direction = 'payable' THEN a.amount_cent"
            + " ELSE -a.amount_cent END),\n"
            + "       string_agg(DISTINCT CASE WHEN a.origin_item_id IS NOT NULL OR a.direction = 'receivable' THEN " + CREATED_AT + " END, ','),"
            + " 0, NULL, a.counterparty_id" + """

              FROM ar_ap_items a
              JOIN amusement_compensation_fulfillments f
                ON (a.source_type = 'compensation_fulfillment' AND f.id = a.source_id)
                OR (a.source_type = 'compensation_fulfillment_recovery' AND f.reversal_item_id = a.source_id)
              JOIN ar_ap_items p ON p.id = f.payable_item_id
             WHERE a.source_type IN ('compensation_fulfillment', 'compensation_fulfillment_recovery')
               AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
             GROUP BY a.project_id, a.counterparty_id, f.bearer_company_id, p.accounting_period
            UNION ALL
            """ + AMUSEMENT_GROUPS + "UNION ALL\n" + VOUCHER_GROUPS + "UNION ALL\n" + PASS_VOUCHER_GROUPS + "UNION ALL\n"
            + DIRECT_SETTLEMENT_GROUPS + """
            UNION ALL
            SELECT group_key, ledger_source, project_id, period_start, seller_entity_id, seller_name, buyer_entity_id, buyer_merchant_id,
                   due_cent, due_cent, 0, NULL, 0, NULL, 0, NULL, NULL
              FROM (""" + RETRO_GROUPS_SQL + """
                   ) rta
            ) u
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
