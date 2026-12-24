package com.complex.platform.contract;

/** 铺位到期着色分类（配置）：每类 = 分类名 + 颜色 + 提前天数；提前天数的上下限为空＝还没填（1100-R8）。 */
public record SpaceExpiryColorRuleRecord(
        String id,
        String projectId,       // NULL=平台默认
        String categoryName,
        String color,
        int thresholdDays,
        Integer minThresholdDays,
        Integer maxThresholdDays,
        int seq,
        boolean active
) {
}
