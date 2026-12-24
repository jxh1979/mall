package com.complex.platform.facility.dto;

/** 工单 SLA/验收策略配置请求；启用时两个时限都要连同上下限一起填（1100-R9）。 */
public record FacilityWorkOrderPolicyRequest(
        String workOrderType,
        String priority,
        Integer responseMinutes,
        Integer minResponseMinutes,
        Integer maxResponseMinutes,
        Integer handleMinutes,
        Integer minHandleMinutes,
        Integer maxHandleMinutes,
        Boolean requiresAcceptance,
        String acceptanceBy,
        Boolean active,
        String idempotencyKey) {}
