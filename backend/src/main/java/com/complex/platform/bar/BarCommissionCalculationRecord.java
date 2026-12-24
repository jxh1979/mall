package com.complex.platform.bar;

import java.time.Instant;

/** billId＝收钱的账单（管结清、作废、退款）；sourceBillId＝客人原账单（管归谁、哪一档费率、算哪天，第 1106 条）。 */
public record BarCommissionCalculationRecord(
        String id,
        String billId,
        String salesStaffId,
        String salesRoleType,
        long commissionBaseCent,
        int commissionRateBp,
        long commissionAmountCent,
        String status,
        Instant createdAt,
        String sourceBillId
) {
}
