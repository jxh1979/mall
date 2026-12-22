package com.complex.platform.amusement.dto;

import java.time.Instant;
import java.util.List;

public record AmusementIncidentActionRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String targetStatus,
        String operatorUserId,
        // 第十八批 EF 段第 475 条 475-R2（BSM:1264）：设备故障的退场两项，不传即不改；填了 evacuatedAt（全部人员实际退出时刻）即需要组织退场，operatorNote 就是应急处置经过。
        Boolean evacuationRequired,
        Instant evacuatedAt
) {

    /** 不带退场两项。 */
    public AmusementIncidentActionRequest(String idempotencyKey, String operatorNote, List<String> evidenceAttachmentIds, String targetStatus,
            String operatorUserId) {
        this(idempotencyKey, operatorNote, evidenceAttachmentIds, targetStatus, operatorUserId, null, null);
    }
}
