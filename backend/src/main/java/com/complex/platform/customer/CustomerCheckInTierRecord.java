package com.complex.platform.customer;

import java.time.Instant;

/** 连续签到阶梯奖励配置（streakDays→awardPoints）；奖励积分的上下限为空＝还没填（1100-R7）。 */
public record CustomerCheckInTierRecord(
        String id,
        String projectId,
        int streakDays,
        long awardPoints,
        Long minAwardPoints,
        Long maxAwardPoints,
        String status,
        Instant createdAt,
        Instant updatedAt
) {
}
