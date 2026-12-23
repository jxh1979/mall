package com.complex.platform.customer.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 第十八批 EC 段第 638 条（规矩 48）：提交人撤回本人待审批的通用卡冻结、解冻申请。 */
public record StoredValueFreezeWithdrawRequest(
        @NotBlank @Size(max = 120) String idempotencyKey
) {
}
