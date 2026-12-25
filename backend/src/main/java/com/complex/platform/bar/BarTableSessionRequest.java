package com.complex.platform.bar;

import java.util.List;
import java.util.Map;

/** 开台请求。营业日由服务端按开台时点所属酒吧营业日确定（ENUM:187），不收前端日期。 */
public record BarTableSessionRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String barId,
        String merchantId,
        String tableId,
        String reservationId,
        String customerId,
        Integer guestCount,
        String salesStaffId,
        String serviceStaffId,
        String openedByUserId,
        // 第十八批 EI 段 739-R1（BSM:1065）：随开台一并提交的首单商品，元素同 BarOrderRequest.items；有最低消费的台位必填且须达标。
        List<Map<String, Object>> items,
        // 第 1216 条（规矩 120；PGM:878「一律只能输入手机号」）：没订台时用来查客人当天已核销的门票定来源；补选销售时必填。不写进会话。
        String customerPhone
) {
    boolean hasItems() {
        return items != null && !items.isEmpty();
    }
}
