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
        // 第十八批 CV 段第 444 条 444-R1、EF 段第 474 条 474-R1（BSM:1273「记录巡检、暂停、关闭、故障、超容和游客争议。」）：accident 事故、fault 设备故障、
        // complaint 游客争议，不传即 accident。
        String incidentType,
        // 第十八批 EF 段第 475 条 475-R1（BSM:1264）：是否需要组织退场，只有设备故障能为真，不传即不需要。
        Boolean evacuationRequired
) {

    /** 不带是否需要组织退场。 */
    public AmusementIncidentCreateRequest(String idempotencyKey, String operatorNote, List<String> evidenceAttachmentIds, String projectId,
            String amusementProjectId, String sessionId, String deviceId, String customerId, String severity, String title, String description,
            String reportedByUserId, String reportedChannel, Instant occurredAt, String incidentType) {
        this(idempotencyKey, operatorNote, evidenceAttachmentIds, projectId, amusementProjectId, sessionId, deviceId, customerId, severity, title,
                description, reportedByUserId, reportedChannel, occurredAt, incidentType, null);
    }
}
