package com.complex.platform.contract;

// 文件版本：V0.02

import java.time.Instant;

/** 合同租金账单（生效合同按 ContractRentMath 逐期挂账 → 联动 ar_ap_items 应收）。 */
public record ContractRentBillRecord(
        String id,
        String contractId,
        String merchantId,
        String projectId,
        String period,          // YYYY-MM
        String feeType,         // rent / property_fee / energy_fee
        long amountCent,
        String arApItemId,
        Instant createdAt,
        String turnoverRuleId, // 固定租金及非租金费目为空；抽成租金锁定本次采用的规则版本。
        Long turnoverShareCent, // 第 1120 条：本月抽成额（保底之前的数）；没按约定回传的月份是取用的那个月的，按保底额两倍计收的为空。
        String reflowMissingReason,
        Integer referenceMonths,
        String referencePeriod
) {
    public ContractRentBillRecord(String id, String contractId, String merchantId, String projectId, String period, String feeType,
            long amountCent, String arApItemId, Instant createdAt, String turnoverRuleId) {
        this(id, contractId, merchantId, projectId, period, feeType, amountCent, arApItemId, createdAt, turnoverRuleId, null, null, null, null);
    }
}
