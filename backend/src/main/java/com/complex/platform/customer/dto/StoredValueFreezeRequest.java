package com.complex.platform.customer.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 储值账户冻结/解冻请求（后台风控）；通用卡必须填原因（看-26，StoredValueFreezeService 核），商户卡可不填。 */
public record StoredValueFreezeRequest(
        String projectId,
        String merchantId,
        @Size(max = 500) String reason,
        @NotBlank @Size(max = 120) String idempotencyKey
) {
}
