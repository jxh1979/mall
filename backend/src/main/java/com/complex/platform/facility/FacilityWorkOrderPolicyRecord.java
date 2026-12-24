package com.complex.platform.facility;

import java.time.Instant;

/** 楼宇维保工单 SLA/验收策略（类型 × 优先级）；两个时限的上下限为空＝还没填（1100-R9）。 */
public record FacilityWorkOrderPolicyRecord(
        String id,
        String workOrderType,
        String priority,
        int responseMinutes,
        Integer minResponseMinutes,
        Integer maxResponseMinutes,
        int handleMinutes,
        Integer minHandleMinutes,
        Integer maxHandleMinutes,
        boolean requiresAcceptance,
        String acceptanceBy,
        boolean active,
        Instant createdAt,
        Instant updatedAt) {}
