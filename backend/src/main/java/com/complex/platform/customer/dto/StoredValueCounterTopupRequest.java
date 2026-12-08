package com.complex.platform.customer.dto;

// 文件版本：V0.01

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 第十八批 CT 段 424-R3：发卡商户柜台开卡充值。手机号走请求体（AUD-020）；不收商户与收款人——商户取当前账号所属商户，收款人取当前操作人。
 * paymentMethod 只收 cash、pos（BSM:1066、ENUM:107）；pos 时 posTransactionNo 必填。
 * 第十八批裁决 105 A3：projectId＝不挂商户的账号办综合体通用卡时所选综合体（必填）；挂商户的账号忽略。
 */
public record StoredValueCounterTopupRequest(
        @NotBlank @Size(max = 120) String idempotencyKey,
        @NotBlank String phone,
        @NotNull @Positive Long amountCent,
        @NotBlank String paymentMethod,
        @Size(max = 128) String posTransactionNo,
        @Size(max = 64) String projectId
) {
}
