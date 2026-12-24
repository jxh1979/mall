package com.complex.platform.customer;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 连续签到阶梯奖励配置（streakDays→awardPoints）；奖励积分的上下限为空＝还没填（1100-R7）。
 * 第 1136 条起按版本留存：effectiveFrom 生效起始日期（空＝自始有效），status 为 active 在用或在审草案、scheduled 待生效、inactive 已被替换，updatedBy 起草人（批准后为批准人）。
 */
public record CustomerCheckInTierRecord(
        String id,
        String projectId,
        int streakDays,
        long awardPoints,
        Long minAwardPoints,
        Long maxAwardPoints,
        LocalDate effectiveFrom,
        String status,
        boolean isDraft,
        String updatedBy,
        Instant createdAt,
        Instant updatedAt
) {
}
