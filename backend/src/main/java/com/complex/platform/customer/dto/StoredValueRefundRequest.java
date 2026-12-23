package com.complex.platform.customer.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 储值退卡/退余额请求（后台，退回余额；实际退款打款待支付渠道）。verificationCode＝客人的短信验证码或动态退卡码（637-R2）。 */
public record StoredValueRefundRequest(
        String idempotencyKey,
        String projectId,
        String merchantId,
        Long amountCent,
        String reason,
        Boolean closeAccount,
        @NotBlank @Size(max = 64) String verificationCode
) {
}
