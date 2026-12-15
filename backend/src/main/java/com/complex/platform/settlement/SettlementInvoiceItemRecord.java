package com.complex.platform.settlement;

// 文件版本：V0.06

import java.time.LocalDate;

/** 批 4b：开票清单条目（settlement_invoice_items 一行）。金额均整数分。 */
public record SettlementInvoiceItemRecord(
        String id,
        String billId,
        /** 池分账行来源；null=结算单头级（如门票综合服务费）。 */
        String settlementItemId,
        String projectId,
        LocalDate periodStart,
        LocalDate periodEnd,
        String incomeType,
        /** 开票主体 business_entities.id；归属未配置时为 null（清单仍出、页面提示去配）。 */
        String subjectEntityId,
        String subjectName,
        String invoiceItemName,
        String taxCategory,
        String evidenceRequired,
        long amountCent,
        /** 第十八批 DS 段第 698 条 698-R2：以下四项为空即该税种没有已生效税率版本（税率未配置）。 */
        Integer vatRateBps,
        Long vatAmountCent,
        boolean culturalFeeApplicable,
        Integer culturalFeeRateBps,
        Long culturalFeeCent,
        String status,
        String remark,
        String updatedBy,
        /** FS-022-R1：积分发行费月账单来源（与 billId 二选一）；结算单来源为 null。 */
        String pointsBillId,
        /** FS-022-R1：购方＝积分账单合同销售方（主体与单店商户）；结算单来源为 null。 */
        String buyerEntityId,
        String buyerMerchantId,
        /** 第十八批 AZ 段 290-R2：传媒演出结算应付行来源（与 billId、pointsBillId 三选一）；其余来源为 null。 */
        String arApItemId,
        /** 第十八批 BU 段 374-R1：台账来源月度组的来源类型与组键（与 billId、pointsBillId、arApItemId 四选一）；其余来源为 null。 */
        String ledgerSource,
        String ledgerGroupKey,
        /** 第十八批 DN 段 694-R1：往来来源键（取开票规则用）；invoiceItemName、incomeType 为空即开票项目未配置。 */
        String sourceKey
) {
}
