package com.complex.platform.finance.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 第 1121 条 1121-R2（ENUM:202「两者与渠道对账单不符的由渠道限期说明」）：登记渠道说明——explanation 为渠道说的话，由财务填。 */
public record RecordReconciliationExplanationRequest(
        @NotBlank @Size(max = 128) String idempotencyKey,
        @NotBlank @Size(max = 1000) String explanation
) {
}
