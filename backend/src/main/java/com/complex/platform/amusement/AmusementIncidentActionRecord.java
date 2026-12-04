package com.complex.platform.amusement;

import java.time.Instant;
import java.util.List;

public record AmusementIncidentActionRecord(
        String id,
        String incidentId,
        String actionType,
        String fromStatus,
        String toStatus,
        String operatorUserId,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        Instant createdAt,
        // 第十八批裁决 97⑮：device_changed（主管修改设备故障的登记设备）的前后设备码，空＝整个项目；其余处置为空。
        String fromDeviceId,
        String toDeviceId
) {

    /** 不改设备的处置记录：前后设备码为空。 */
    public AmusementIncidentActionRecord(String id, String incidentId, String actionType, String fromStatus, String toStatus,
            String operatorUserId, String operatorNote, List<String> evidenceAttachmentIds, Instant createdAt) {
        this(id, incidentId, actionType, fromStatus, toStatus, operatorUserId, operatorNote, evidenceAttachmentIds, createdAt, null, null);
    }
}
