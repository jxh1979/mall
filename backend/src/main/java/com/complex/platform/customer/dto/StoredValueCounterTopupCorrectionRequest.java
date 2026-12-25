package com.complex.platform.customer.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 第 1184 条：把录错手机号的一笔柜台充值更正到正确的充值人名下。手机号走请求体（AUD-020）；原收款凭据至少一张；财务复核人由发起人指定，最高权限本人发起
 * 时不填。
 */
public record StoredValueCounterTopupCorrectionRequest(
        @NotBlank @Size(max = 120) String idempotencyKey,
        @NotBlank @Size(max = 32) String correctPhone,
        @NotBlank @Size(max = 500) String reason,
        List<String> evidenceAttachmentIds,
        String financeReviewerId
) {
}
