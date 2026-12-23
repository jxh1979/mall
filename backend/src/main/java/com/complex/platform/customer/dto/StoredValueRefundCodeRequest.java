package com.complex.platform.customer.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 637-R1 员工给客人发退卡短信验证码的请求：手机号取客人档案，不由员工填。 */
public record StoredValueRefundCodeRequest(
        @NotBlank @Size(max = 120) String idempotencyKey,
        String projectId,
        String merchantId
) {
}
