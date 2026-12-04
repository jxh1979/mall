package com.complex.platform.amusement.dto;

import java.time.Instant;
import java.util.List;

public record AmusementIncidentCreateRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String projectId,
        String amusementProjectId,
        String sessionId,
        String deviceId,
        String customerId,
        String severity,
        String title,
        String description,
        String reportedByUserId,
        String reportedChannel,
        Instant occurredAt,
        // 第十八批 CV 段第 444 条 444-R1（BSM:1272「记录巡检、暂停、关闭、故障、超容和游客争议。」）：accident 事故、fault 设备故障，不传即 accident。
        String incidentType
) {
}
