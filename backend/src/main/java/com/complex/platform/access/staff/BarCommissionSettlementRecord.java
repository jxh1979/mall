package com.complex.platform.access.staff;

// 文件版本：V0.02

import java.time.Instant;
import java.time.LocalDate;

/**
 * CG-07 派驻人员提成月结：按（酒吧商户 → 人员所属主体 → 月）汇总，生成一条内部结算应付（ar_ap_items，direction=payable，
 * source_type=dispatch_commission_transfer）。amountCent＝该月该酒吧派驻人员提成合计（总额收付、不轧差）；dueDate＝按派驻提成拨付配置固化的到期日。
 * component＝拨付项目：bar_commission 卡座提成，service_share 服务点单份额（第 1166 条，来源 bar_payroll_transfer），各一条。
 */
public record BarCommissionSettlementRecord(
        String id,
        String month,
        String merchantId,
        String companyId,
        String projectId,
        String component,
        long amountCent,
        int calculationCount,
        int staffCount,
        String arApItemId,
        LocalDate dueDate,
        String createdBy,
        Instant createdAt
) {
}
