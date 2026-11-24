package com.complex.platform.customer.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 第十八批 CT 段第 424 条（第十八批裁决 105 A4）：办理人申请撤销本人办理的一笔柜台开卡充值；理由必填、不超过 500 字。 */
public record StoredValueCounterTopupReversalRequest(
        @NotBlank @Size(max = 120) String idempotencyKey,
        @NotBlank @Size(max = 500) String reason
) {
}
