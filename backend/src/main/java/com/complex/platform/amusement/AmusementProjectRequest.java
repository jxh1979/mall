package com.complex.platform.amusement;

import java.util.List;
import java.util.Map;

public record AmusementProjectRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String projectName,
        Integer capacity,
        String openStatus,
        String safetyTemplateId,
        Map<String, Object> eligibilityRule,
        // V114 清单#21：项目入口点位（可空）。
        String locationPointId,
        // 第十八批 DA 段 435-R1（BSM:1932）：项目所属游乐商户；平台管理员必填已登记的游乐业态商户（第十八批裁决 99①）；商户账号可不填，不填即本商户。
        String merchantId
) {
}
