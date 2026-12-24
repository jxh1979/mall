package com.complex.platform.finance;

import java.time.Instant;
import java.time.LocalDate;

/**
 * F-OPS-08 物业费单价的一版（项目级，第 1136 条起按版本留存）。effectiveFrom 为生效起始日期，空＝自始有效；status：active 在用或在审草案、scheduled 待生效、
 * inactive 已被替换；updatedBy 为起草人，批准后为批准人。
 * ratePerSquareMeterCent：每平米单价（分 / ㎡ / 期）；min、max 为它的下限、上限，空＝还没填。替代已废止的 CAM 权重分摊（cam_allocations）。
 */
public record PropertyFeeRateRecord(
        String id,
        String projectId,
        long ratePerSquareMeterCent,
        Long minRatePerSquareMeterCent,
        Long maxRatePerSquareMeterCent,
        LocalDate effectiveFrom,
        String status,
        boolean isDraft,
        String updatedBy,
        Instant createdAt,
        Instant updatedAt
) {
}
