package com.complex.platform.customer;

// 文件版本：V0.04

import java.time.Instant;
import java.time.LocalDate;

/**
 * 会员等级配置：upgradeThreshold＝升级门槛（滚动统计周期内的成长值，BSM L820）；
 * pointMultiplierBasisPoints＝该等级积分倍率（万分比，10000=1.0x）。
 * 滚动统计周期、保护期、提前通知天数三项等级参数全平台统一，按版本审批（{@link TicketRewardConfigService#LEVEL_KINDS}）。
 * 第十八批第 12 条：等级档位全平台一套（BSM L820/L821，ENUM L70/L72），不按综合体。
 * 上下限为空＝还没填（1100-R7）。
 * 第 1136 条起按版本留存：effectiveFrom 生效起始日期（空＝自始有效），status 为 active 在用或在审草案、scheduled 待生效、inactive 已被替换，updatedBy 起草人（批准后为批准人）。
 */
public record CustomerMemberLevelRecord(
        String id,
        String levelCode,
        String levelName,
        int levelRank,
        long upgradeThreshold,
        Long minUpgradeThreshold,
        Long maxUpgradeThreshold,
        int pointMultiplierBasisPoints,
        Integer minPointMultiplierBasisPoints,
        Integer maxPointMultiplierBasisPoints,
        LocalDate effectiveFrom,
        String status,
        boolean isDraft,
        String updatedBy,
        Instant createdAt,
        Instant updatedAt
) {
}
