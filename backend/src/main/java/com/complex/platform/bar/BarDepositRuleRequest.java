package com.complex.platform.bar;

import java.util.List;

/** R5 T16：创建/更新订台定金规则的请求载荷。 */
public record BarDepositRuleRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String barId,
        String scopeType,
        String scopeId,
        String mode,
        Long fixedAmountCent,
        Integer ratioBps,
        Integer cancelFreeBeforeMinutes,
        // 1091-R10（BSM:1063）：定金上下限跟着收取方式走，固定额按分、低消比例按万分比；免费取消时限上下限按分钟。
        Long minDepositValue,
        Long maxDepositValue,
        Integer minCancelFreeMinutes,
        Integer maxCancelFreeMinutes
) {
}
