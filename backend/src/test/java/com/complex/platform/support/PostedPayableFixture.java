package com.complex.platform.support;

// 文件版本：V0.01

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第十八批 EH 段第 705 条 705-R1（BSM:1751「开票金额≤已收−已退−已开」）：开票清单按台账账面与已付取小。直造分账明细、业态份额行的用例，照
 * SettlementPostingService 的来源类型与来源编号补上已过账并已付清的应付，让原来按单上金额断言的用例回到原意图；真实过账与登记付款见 RecoveryInvoiceItemsJdbcTests。
 */
public final class PostedPayableFixture {

    private PostedPayableFixture() {
    }

    /** 给该单还没有应付的各正额明细、业态份额（域间、追收、到期未核销三列）各补一行已付清的应付；净额为负的挂应收，不在此列。 */
    public static void paidBill(JdbcTemplate jdbc, String billId) {
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                                         unpaid_amount_cent, currency, due_date, status, created_at, updated_at, project_id)
                SELECT 'arap_ppf_' || md5(x.source_type || x.source_id), 'ARAP-PPF-' || md5(x.source_type || x.source_id), 'payable',
                       COALESCE(x.payee, 'posted_payable_fixture'), x.source_type, x.source_id, x.cent, x.cent, 0, 'CNY', b.period_end,
                       'settled', now(), now(), b.project_id
                  FROM (SELECT bill_id, merchant_id AS payee, 'ticket_distribution' AS source_type, id AS source_id, final_amount_cent AS cent
                          FROM settlement_items WHERE status <> 'reversed'
                        UNION ALL
                        SELECT bill_id, beneficiary_entity_id, 'pass_domain_share', bill_id || '|' || business_format, inter_entity_net_cent
                          FROM settlement_bill_format_shares
                        UNION ALL
                        SELECT bill_id, beneficiary_entity_id, 'pass_domain_share', bill_id || '|' || business_format || '|rcv', recovery_net_cent
                          FROM settlement_bill_format_shares
                        UNION ALL
                        SELECT bill_id, beneficiary_entity_id, 'pass_unverified_attribution', bill_id || '|' || business_format || '|ue',
                               unverified_net_cent
                          FROM settlement_bill_format_shares) x
                  JOIN settlement_bills b ON b.id = x.bill_id
                 WHERE x.bill_id = ? AND x.cent > 0
                   AND NOT EXISTS (SELECT 1 FROM ar_ap_items a WHERE a.direction = 'payable' AND a.source_type = x.source_type
                                                                 AND a.source_id = x.source_id)
                """, billId);
    }
}
