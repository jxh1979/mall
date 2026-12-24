package com.complex.platform.customer;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 生日加倍规则（gap-analysis §7A P2：生日加倍）。
 * windowType=birthday_day（仅生日当天）/birthday_month（生日当月）；
 * multiplierBasisPoints=倍率万分比（>10000，如 20000=2.0x）。
 * 第十八批第 12 条同根：生日加倍规则全平台一套（BSM L831「生日倍率与生日窗口全国平台统一规定，不按项目分别配置」）。
 * 上下限为空＝还没填（1100-R7）。
 * 第 1136 条起按版本留存：effectiveFrom 生效起始日期（空＝自始有效），status 为 active 在用或在审草案、scheduled 待生效、inactive 已被替换，updatedBy 起草人（批准后为批准人）。
 */
public record CustomerBirthdayRuleRecord(
        String id,
        String ruleName,
        String windowType,
        int multiplierBasisPoints,
        Integer minMultiplierBasisPoints,
        Integer maxMultiplierBasisPoints,
        LocalDate effectiveFrom,
        String status,
        boolean isDraft,
        String updatedBy,
        Instant createdAt,
        Instant updatedAt
) {
}
