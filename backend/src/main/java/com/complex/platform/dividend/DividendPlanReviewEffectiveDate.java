package com.complex.platform.dividend;

// 文件版本：V0.01

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.EffectiveTiming;
import com.complex.platform.governance.review.ReviewEffectiveDateSource;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DR 段第 622 条 622-R9（JDR-10、JDR-12；2026-12-15 18DR 控制席判定第 1、2 点，规矩 19、36）：分红方案调整审批单（object_type=dividend_plan，
 * object_id 即待审版本编号）在审批处写明生效时机的来源——待审版本的生效起始日期按该商户当前营业日判，与 {@link DividendService#onPlanChangeDecided}
 * 批准时记已过期是同一判断；版本不在待审（已批准、已驳回、已过期或编号不存在）返回 null。
 */
@Component
public class DividendPlanReviewEffectiveDate implements ReviewEffectiveDateSource {

    private final DividendRepository repository;
    private final BusinessDayResolver businessDays;

    public DividendPlanReviewEffectiveDate(DividendRepository repository, BusinessDayResolver businessDays) {
        this.repository = repository;
        this.businessDays = businessDays;
    }

    @Override
    public String objectType() {
        return DividendService.PLAN_TYPE;
    }

    @Override
    public EffectiveTiming find(String objectId, Instant now) {
        return repository.findPlanById(objectId).filter(plan -> "pending_review".equals(plan.status()))
                .map(plan -> EffectiveTiming.of(plan.effectiveFrom(), businessDays.merchantBusinessDate(null, plan.merchantId(), now)))
                .orElse(null);
    }
}
