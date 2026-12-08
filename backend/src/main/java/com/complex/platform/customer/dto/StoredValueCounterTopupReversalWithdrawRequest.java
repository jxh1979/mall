package com.complex.platform.customer.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 第十八批 CT 段第 424 条（第十八批裁决 105 A4；规矩 48）：申请人撤回本人待审批的柜台充值撤销申请。 */
public record StoredValueCounterTopupReversalWithdrawRequest(
        @NotBlank @Size(max = 120) String idempotencyKey
) {
}
