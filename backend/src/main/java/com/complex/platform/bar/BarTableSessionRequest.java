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
        List<Map<String, Object>> items
) {
    /** 739-R1 之前的 12 项构造（items 为空），既有手工构造点不动。 */
    public BarTableSessionRequest(String idempotencyKey, String operatorNote, List<String> evidenceAttachmentIds, String barId, String merchantId,
            String tableId, String reservationId, String customerId, Integer guestCount, String salesStaffId, String serviceStaffId,
            String openedByUserId) {
        this(idempotencyKey, operatorNote, evidenceAttachmentIds, barId, merchantId, tableId, reservationId, customerId, guestCount, salesStaffId,
                serviceStaffId, openedByUserId, null);
    }

    boolean hasItems() {
        return items != null && !items.isEmpty();
    }
}
