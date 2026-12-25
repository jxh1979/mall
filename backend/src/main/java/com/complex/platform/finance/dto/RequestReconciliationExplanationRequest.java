package com.complex.platform.finance.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 第 1121 条 1121-R2（ENUM:202「两者与渠道对账单不符的由渠道限期说明」）：请渠道说明——channel 为渠道码（十个可配说明期限的渠道之一）。 */
public record RequestReconciliationExplanationRequest(
        @NotBlank @Size(max = 128) String idempotencyKey,
        @NotBlank @Size(max = 32) String channel
) {
}
