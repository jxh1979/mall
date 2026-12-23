package com.complex.platform.bar;

import java.time.Instant;

/** R5 T16：订台定金规则（后台可配：固定额 / 按低消比例；退没收免没收时限）。 */
public record BarDepositRuleRecord(
        String id,
        String barId,
        String merchantId,
        String scopeType,
        String scopeId,
        String mode,
        Long fixedAmountCent,
        Integer ratioBps,
        int cancelFreeBeforeMinutes,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt,
        // 1091-R10：定金上下限（固定额按分，低消比例按万分比）、免费取消时限上下限（分钟）；空＝没填。
        Long minDepositValue,
        Long maxDepositValue,
        Integer minCancelFreeMinutes,
        Integer maxCancelFreeMinutes
) {
    /** 只算定金、不看上下限的取用处。 */
    public BarDepositRuleRecord(String id, String barId, String merchantId, String scopeType, String scopeId, String mode, Long fixedAmountCent,
            Integer ratioBps, int cancelFreeBeforeMinutes, boolean enabled, Instant createdAt, Instant updatedAt) {
        this(id, barId, merchantId, scopeType, scopeId, mode, fixedAmountCent, ratioBps, cancelFreeBeforeMinutes, enabled, createdAt, updatedAt,
                null, null, null, null);
    }
}
