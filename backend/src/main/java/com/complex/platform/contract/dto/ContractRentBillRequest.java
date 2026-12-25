package com.complex.platform.contract.dto;

/** 生成某期合同租金账单（按 ContractRentMath 算 base+递增−免租）。 */
public record ContractRentBillRequest(
        String idempotencyKey,
        String period,          // YYYY-MM
        String reflowMissingReason // 第 1120 条：标本月收银没按约定回传的理由，不标的不带
) {
    public ContractRentBillRequest(String idempotencyKey, String period) {
        this(idempotencyKey, period, null);
    }
}
