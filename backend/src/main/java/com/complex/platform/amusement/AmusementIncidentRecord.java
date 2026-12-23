package com.complex.platform.amusement;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;

public record AmusementIncidentRecord(
        String id,
        String projectId,
        String amusementProjectId,
        String sessionId,
        String deviceId,
        String customerId,
        String severity,
        String incidentType,
        String status,
        String title,
        String description,
        String reportedByUserId,
        String reportedChannel,
        Instant occurredAt,
        String resolution,
        Instant closedAt,
        List<String> evidenceAttachmentIds,
        Instant createdAt,
        Instant updatedAt,
        @JsonIgnore
        String merchantId,
        // 第十八批 EF 段第 475 条 475-R1、475-R2（BSM:1264）：设备故障的退场留存；evacuatedAt、evacuationNote 取本单最近一条带退出时刻的处置记录，不另存。
        boolean evacuationRequired,
        Integer onsitePeopleCount,
        Instant evacuatedAt,
        String evacuationNote
) {

    /** 没有退场留存的事件（事故、游客争议、系统记的超容）。 */
    public AmusementIncidentRecord(String id, String projectId, String amusementProjectId, String sessionId, String deviceId, String customerId,
            String severity, String incidentType, String status, String title, String description, String reportedByUserId, String reportedChannel,
            Instant occurredAt, String resolution, Instant closedAt, List<String> evidenceAttachmentIds, Instant createdAt, Instant updatedAt,
            String merchantId) {
        this(id, projectId, amusementProjectId, sessionId, deviceId, customerId, severity, incidentType, status, title, description, reportedByUserId,
                reportedChannel, occurredAt, resolution, closedAt, evidenceAttachmentIds, createdAt, updatedAt, merchantId, false, null, null, null);
    }

    public AmusementIncidentRecord transitionTo(String targetStatus, boolean evacuationRequired, Instant now) {
        return new AmusementIncidentRecord(
                id,
                projectId,
                amusementProjectId,
                sessionId,
                deviceId,
                customerId,
                severity,
                incidentType,
                targetStatus,
                title,
                description,
                reportedByUserId,
                reportedChannel,
                occurredAt,
                resolution,
                closedAt,
                evidenceAttachmentIds,
                createdAt,
                now,
                merchantId,
                evacuationRequired,
                onsitePeopleCount,
                evacuatedAt,
                evacuationNote
        );
    }

    public AmusementIncidentRecord close(String resolution, Instant now) {
        return new AmusementIncidentRecord(
                id,
                projectId,
                amusementProjectId,
                sessionId,
                deviceId,
                customerId,
                severity,
                incidentType,
                "closed",
                title,
                description,
                reportedByUserId,
                reportedChannel,
                occurredAt,
                resolution,
                now,
                evidenceAttachmentIds,
                createdAt,
                now,
                merchantId,
                evacuationRequired,
                onsitePeopleCount,
                evacuatedAt,
                evacuationNote
        );
    }
}
