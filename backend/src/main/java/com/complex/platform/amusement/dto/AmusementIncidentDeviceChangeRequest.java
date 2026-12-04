package com.complex.platform.amusement.dto;

// 文件版本：V0.01

/** 第十八批裁决 97⑮：修改设备故障的登记设备（changeAmusementIncidentDevice）。deviceId 不传或为空即整个项目；reason 必填，写进事故处置记录。 */
public record AmusementIncidentDeviceChangeRequest(
        String idempotencyKey,
        String deviceId,
        String reason
) {
}
