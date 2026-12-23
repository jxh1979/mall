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
        String toDeviceId,
        // 第十八批 EF 段第 475 条 475-R2（BSM:1264）：本次处理登记的全部人员实际退出时刻，没登记为空。
        Instant evacuatedAt
) {

    /** 没登记退出时刻的处置记录。 */
    public AmusementIncidentActionRecord(String id, String incidentId, String actionType, String fromStatus, String toStatus, String operatorUserId,
            String operatorNote, List<String> evidenceAttachmentIds, Instant createdAt, String fromDeviceId, String toDeviceId) {
        this(id, incidentId, actionType, fromStatus, toStatus, operatorUserId, operatorNote, evidenceAttachmentIds, createdAt, fromDeviceId, toDeviceId, null);
    }

    /** 不改设备的处置记录：前后设备码为空。 */
    public AmusementIncidentActionRecord(String id, String incidentId, String actionType, String fromStatus, String toStatus,
            String operatorUserId, String operatorNote, List<String> evidenceAttachmentIds, Instant createdAt) {
        this(id, incidentId, actionType, fromStatus, toStatus, operatorUserId, operatorNote, evidenceAttachmentIds, createdAt, null, null);
    }
}
