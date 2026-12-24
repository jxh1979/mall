package com.complex.platform.finance.dto;

/**
 * 提交一版员工退款自助额度（落草案，另一人转正后按 effectiveFrom 起用）。同一主体、退款域、综合体只有一份在审草案，后交覆盖前交。
 * limitAmountCent 必须 >= 0（分），连同下限、上限必填；收回额度就提交 0。
 */
public record RefundAuthorityLimitRequest(
        String idempotencyKey,
        String subjectType,        // staff | staff_level
        String subjectId,          // 员工 id 或职级 code
        String refundDomain,       // ticket | bar | finance | all
        Long limitAmountCent,      // >= 0（分）
        Long minLimitAmountCent,
        Long maxLimitAmountCent,
        String projectId,          // 可空：综合体级；空=全局
        String effectiveFrom       // 年-月-日，不早于今天（按营业日）
) {
}
