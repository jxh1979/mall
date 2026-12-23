package com.complex.platform.analytics;

/** V219 提醒窗天数 upsert 请求(经营参数页):window_key + days(>0)；上下限只有线索未跟进、合同续约两个键必填（1091-R9）。 */
public record NotificationWindowRequest(
        String idempotencyKey,
        String windowKey,
        Integer days,
        Integer minDays,
        Integer maxDays,
        String description
) {
}
