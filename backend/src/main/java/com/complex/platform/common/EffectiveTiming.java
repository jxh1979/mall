package com.complex.platform.common;

// 文件版本：V0.01

import java.time.LocalDate;

/**
 * 第十八批 DR 段第 622 条 622-R5①（看-1、看-2「如果设置的日期是当天啊，那么当天就可以生效；如果不是当天，那么就是第二天生效」；ENUM:187 营业日）：
 * 生效起始日期相对该范围当前营业日的时机——passed 早于（含空）、today 等于、future 晚于。
 */
public record EffectiveTiming(LocalDate effectiveFrom, String timing) {

    public static EffectiveTiming of(LocalDate effectiveFrom, LocalDate businessDate) {
        String timing = effectiveFrom == null || effectiveFrom.isBefore(businessDate) ? "passed"
                : effectiveFrom.isEqual(businessDate) ? "today" : "future";
        return new EffectiveTiming(effectiveFrom, timing);
    }

    public boolean passed() {
        return "passed".equals(timing);
    }
}
