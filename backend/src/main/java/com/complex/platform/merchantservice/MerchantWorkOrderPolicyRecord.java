package com.complex.platform.merchantservice;

// 文件版本：V0.02

import java.time.Instant;

/**
 * 第十八批 I 段 77-R3：商户服务工单处理时限（工单类型×优先级，分钟）。
 * BSM:1385「响应/处理时限按「工单类型×优先级」矩阵后台配置」「商户服务工单不设首次响应环节」——只有处理时限。
 * 上下限为空＝还没填（1100-R9）。
 */
public record MerchantWorkOrderPolicyRecord(
        String workOrderType,
        String priority,
        int handleMinutes,
        Integer minHandleMinutes,
        Integer maxHandleMinutes,
        String updatedBy,
        Instant updatedAt
) {
}
