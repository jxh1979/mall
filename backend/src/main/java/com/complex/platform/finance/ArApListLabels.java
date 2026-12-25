package com.complex.platform.finance;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// 文件版本：V0.03

/** 第 508 条。先按原商户、项目、工资权限和时段取本页，再取相关档案。来源号可能由手工录入，不能单凭它关联其他商户。 */
final class ArApListLabels {
    private ArApListLabels() {}

    /** 台账页面与导出叫法不同的三个：页面叫法 → 代码。 */
    private static final Map<String, String> PAGE_WORDING = Map.of(
            "部分支付", "partial_paid", "已冲正", "reversed", "门票分销", "ticket_distribution");

    /** 1318-R1（PGM:287 界面全中文）：中文名里含关键词的方向、状态、类别代码；关键词本身也在内，集合不为空。 */
    static Set<String> codesNamed(String keyword) {
        Set<String> codes = new HashSet<>(Set.of(keyword));
        for (Map<String, String> labels : List.of(FinanceService.AR_AP_DIRECTION_LABELS, FinanceService.AR_AP_STATUS_LABELS,
                FinanceService.AR_AP_SOURCE_TYPE_LABELS)) {
            labels.forEach((code, name) -> { if (name.contains(keyword)) codes.add(code); });
        }
        PAGE_WORDING.forEach((name, code) -> { if (name.contains(keyword)) codes.add(code); });
        return codes;
    }

    static final String SELECT = """
            SELECT a.*,
                   COALESCE(CASE WHEN a.counterparty_id = 'platform_self' THEN '平台自营' END,
                            sup.supplier_name, dealer.dealer_name, loan.lender_name,
                            m.merchant_name, entity.entity_name, project.name, a.counterparty_id) AS counterparty,
                   staff.name AS staff_name,
                   COALESCE(bill.bill_no, ord.order_no, purchase.request_no,
                            (SELECT src.source_id FROM ar_ap_item_sources src
                              WHERE a.direction = 'internal_accounting' AND src.ar_ap_item_id = a.id LIMIT 1), a.source_id) AS source_doc
              FROM (%s) a
              LEFT JOIN merchants m ON m.id = a.counterparty_id
                 AND (m.id = a.merchant_id OR (a.merchant_id IS NULL AND (a.project_id IS NULL OR m.project_id = a.project_id)))
              LEFT JOIN business_entities entity ON entity.id = a.counterparty_id
                 AND (a.project_id IS NULL OR EXISTS (SELECT 1 FROM business_entity_projects bp
                         WHERE bp.business_entity_id = entity.id AND bp.project_id = a.project_id))
              LEFT JOIN projects project ON project.id = a.counterparty_id AND project.id = a.project_id
              LEFT JOIN inventory_suppliers sup ON a.source_type IN ('purchase_inbound','purchase_prepayment',
                         'purchase_consignment','purchase_return_refund','purchase_prepayment_refund')
                 AND sup.id = a.counterparty_id AND sup.merchant_id IS NOT DISTINCT FROM a.merchant_id
              LEFT JOIN dealers dealer ON a.source_type = 'dealer_order' AND dealer.id = a.counterparty_id
                 AND dealer.project_id = a.project_id AND a.merchant_id IS NULL
              LEFT JOIN LATERAL (
                  SELECT p.name
                    FROM staff_profiles p
                   WHERE a.source_type IN ('staff_payroll','employee_commission','staff_retro_recovery','staff_bar_recovery',
                               'dividend_payout','dividend_reserve_withheld','dividend_reserve_released')
                     AND p.user_id = a.counterparty_id AND (a.project_id IS NULL OR p.project_id = a.project_id)
                     AND (a.merchant_id IS NULL OR p.merchant_id = a.merchant_id)
                   ORDER BY p.updated_at DESC, p.id LIMIT 1
              ) staff ON TRUE
              LEFT JOIN dividend_bar_loans loan ON a.source_type = 'bar_loan' AND loan.id = a.source_id
                 AND loan.merchant_id = a.merchant_id AND COALESCE(loan.lender_entity_id, loan.id) = a.counterparty_id
              LEFT JOIN bar_bills bill ON a.source_type = 'bar_bill' AND bill.id = a.source_id
                 AND bill.bar_id = a.merchant_id
              LEFT JOIN dealer_orders ord ON ord.id = a.source_id AND ord.dealer_id = dealer.id
              LEFT JOIN purchase_returns ret ON a.source_type = 'purchase_return_refund' AND ret.id = a.source_id
              LEFT JOIN purchase_consignment_sales sale ON a.source_type = 'purchase_consignment' AND sale.id = a.source_id
              LEFT JOIN purchase_receipts receipt ON receipt.id = COALESCE(ret.receipt_id, sale.receipt_id,
                         CASE WHEN a.source_type = 'purchase_inbound' THEN a.source_id END)
                 AND receipt.supplier_id = sup.id AND receipt.project_id = a.project_id
              LEFT JOIN purchase_prepayment_resolutions pr ON a.source_type = 'purchase_prepayment_refund' AND pr.id = a.source_id
              LEFT JOIN inventory_purchase_requests purchase ON purchase.id = COALESCE(receipt.purchase_id, pr.purchase_id,
                         CASE WHEN a.source_type = 'purchase_prepayment' THEN a.source_id END)
                 AND purchase.supplier_id = sup.id AND purchase.merchant_id IS NOT DISTINCT FROM a.merchant_id
                 AND purchase.project_id = a.project_id
             ORDER BY a.created_at DESC, a.id
            """;
}
