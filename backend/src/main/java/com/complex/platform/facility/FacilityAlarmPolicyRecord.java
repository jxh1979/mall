package com.complex.platform.facility;

// 文件版本：V0.02

import java.time.Instant;

/** HP-F01 告警响应时限矩阵一格（V529 facility_alarm_response_policies）：告警类型（设备四组台账）×优先级；上下限为空＝还没填（1100-R9）。 */
public record FacilityAlarmPolicyRecord(
        String alarmType,
        String priority,
        int responseMinutes,
        Integer minResponseMinutes,
        Integer maxResponseMinutes,
        boolean active,
        Instant createdAt,
        Instant updatedAt) {}
