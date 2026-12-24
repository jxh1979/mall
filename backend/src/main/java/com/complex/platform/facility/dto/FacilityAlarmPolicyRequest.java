package com.complex.platform.facility.dto;

// 文件版本：V0.02

/** 告警响应时限矩阵保存一格：alarm_type(elevator|hvac|power|water_fire) × priority(urgent|high|normal)；启用时时限连同上下限一起填（1100-R9）。 */
public record FacilityAlarmPolicyRequest(
        String alarmType,
        String priority,
        Integer responseMinutes,
        Integer minResponseMinutes,
        Integer maxResponseMinutes,
        Boolean active,
        String idempotencyKey) {}
