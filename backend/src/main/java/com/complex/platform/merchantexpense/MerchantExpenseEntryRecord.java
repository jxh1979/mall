package com.complex.platform.merchantexpense;

import java.time.Instant;

/**
 * 商户费用归集台账行（append-only）：分红净利润基数的费用侧数据。
 * source ∈ auto_energy（能耗应收挂接）/ auto_property（物业费账单挂接）/ manual（手工录入或红字冲销）。
 * 冲销行 = source='manual' 且 sourceRef=原台账行 id、amountCent 为原行取负。
 * 785-R1：dispatchRecordId、dispatchCostKind＝为哪名派驻人员花的、哪一种费用；与派驻人员无关的行两项为空。
 */
public record MerchantExpenseEntryRecord(
        String id,
        String merchantId,
        String period,
        String expenseType,
        long amountCent,
        String source,
        String sourceRef,
        String note,
        String operatorUserId,
        Instant createdAt,
        String dispatchRecordId,
        String dispatchCostKind) {

    public MerchantExpenseEntryRecord(String id, String merchantId, String period, String expenseType, long amountCent, String source,
            String sourceRef, String note, String operatorUserId, Instant createdAt) {
        this(id, merchantId, period, expenseType, amountCent, source, sourceRef, note, operatorUserId, createdAt, null, null);
    }

    /** 是否红字冲销行（manual 且携带原行引用）。派生值不进 JSON（幂等重放按 record 组件反序列化）。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isReversal() {
        return "manual".equals(source) && sourceRef != null;
    }
}
