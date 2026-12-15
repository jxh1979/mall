package com.complex.platform.governance.review;

// 文件版本：V0.01

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.LocalDate;

/**
 * 第十八批 DR 段第 622 条 622-R6：审批原件＝复核单字段平铺（写法同 StoredValueCounterTopupRulesView 的 @JsonUnwrapped），另带待审对象的生效起始日期
 * effectiveFrom 与生效时机 effectiveTiming（passed 已过、today 今天、future 以后，见 {@link ReviewEffectiveDateSource}）；复核单不在待审、或对象没有生效日来源时两者为空。
 */
public record SupervisorReviewOriginalView(@JsonUnwrapped SupervisorReviewDecisionRecord decision, LocalDate effectiveFrom, String effectiveTiming) {
}
