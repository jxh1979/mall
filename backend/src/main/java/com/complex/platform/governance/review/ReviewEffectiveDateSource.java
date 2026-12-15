package com.complex.platform.governance.review;

// 文件版本：V0.01

import com.complex.platform.common.EffectiveTiming;
import java.time.Instant;

/**
 * 第十八批 DR 段第 622 条 622-R6（JDR-10、JDR-12；规矩 19「相关的人看得到与自己有关的、写清楚」、规矩 36「系统事先知道必被拒的先变灰」；2026-12-15 18DR
 * 控制席判定第 1、2 点）：审批处写明待审单的生效时机。批准后才按生效起始日期生效的审批对象（高价值判定阈值、分红方案）各自提供，按该对象范围的当前营业日判，
 * 与批准时草案下线或记过期是同一判断；审批原件与待复核清单在 {@link SupervisorReviewController} 经它补 effective_from、effective_timing。
 */
public interface ReviewEffectiveDateSource {

    /** 复核单的 object_type。 */
    String objectType();

    /** 该对象仍在待审草案态时的生效时机；不在（已转正、已下线或编号不存在）返回 null。 */
    EffectiveTiming find(String objectId, Instant now);
}
