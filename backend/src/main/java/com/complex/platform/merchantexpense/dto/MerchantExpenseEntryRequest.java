package com.complex.platform.merchantexpense.dto;

/**
 * 手工录入商户费用（人工/摊销/其他等）。amountCent 为分、不可为 0；note=录入理由，必填（审计留痕）。
 * 785-R1：dispatchRecordId（为哪名派驻人员花的）与 dispatchCostKind（uniform/training/supplies/other）同给或同不给，只用于「其他」类。
 */
public record MerchantExpenseEntryRequest(
        String idempotencyKey,
        String merchantId,
        String period,
        String expenseType,
        Long amountCent,
        String note,
        String dispatchRecordId,
        String dispatchCostKind) {

    public MerchantExpenseEntryRequest(String idempotencyKey, String merchantId, String period, String expenseType, Long amountCent, String note) {
        this(idempotencyKey, merchantId, period, expenseType, amountCent, note, null, null);
    }
}
