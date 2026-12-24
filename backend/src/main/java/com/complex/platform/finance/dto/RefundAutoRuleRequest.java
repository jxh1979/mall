package com.complex.platform.finance.dto;

/**
 * 提交一版退款自动放行规则（落草案，另一人转正后按 effectiveFrom 起用）。启用、停用都是提交新的一版；enabled 缺省 false（最安全）。
 */
public record RefundAutoRuleRequest(
        String idempotencyKey,
        String refundDomain,       // ticket | bar | finance | all
        String ruleType,           // expired_unused | unused | ...
        Boolean enabled,           // true | false（缺省 false）
        String projectId,          // 可空
        String effectiveFrom       // 年-月-日，不早于今天（按营业日）
) {
}
