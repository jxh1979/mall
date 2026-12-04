package com.complex.platform.amusement;

import java.time.Instant;
import java.util.List;

public record AmusementSafetyActionRecord(
        String id,
        String inspectionId,
        String actionType,
        String actionResult,
        String comment,
        List<String> attachmentIds,
        Instant createdAt,
        // 第十八批 CV 段第 442 条 442-R1（BSM:940 操作人按登录会话定位）：动作操作人（登录账号）。
        String operatorId
) {
}
