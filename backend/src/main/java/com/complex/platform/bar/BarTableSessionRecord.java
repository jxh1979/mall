package com.complex.platform.bar;

import java.time.Instant;
import java.time.LocalDate;

public record BarTableSessionRecord(
        String id,
        String barId,
        String merchantId,
        LocalDate businessDate,
        String tableId,
        String reservationId,
        String customerId,
        int guestCount,
        long minConsumptionSnapshotCent,
        int allowedPassFreeGuestCountSnapshot,
        String salesStaffId,
        String serviceStaffId,
        // 第十八批 K 段 95-R1（BSM 第 1021 行）：客人来源 platform_own 平台自有渠道／channel_reflow 回流渠道／marketing 营销带客／walk_in 自来客（V579、V1025）。
        String guestSource,
        String status,
        Instant openedAt,
        Instant closedAt,
        String sourceSessionId,
        long sessionVersion,
        Instant createdAt,
        Instant updatedAt,
        // 第十八批 EI 段 739-R1（BSM:1065）：随本次开台提交的首单编号；只在开台响应里有值，不落库。
        String firstOrderId
) {
    /** 739-R1 之前的 20 项构造（firstOrderId 为空），既有构造点不动。 */
    public BarTableSessionRecord(String id, String barId, String merchantId, LocalDate businessDate, String tableId, String reservationId,
            String customerId, int guestCount, long minConsumptionSnapshotCent, int allowedPassFreeGuestCountSnapshot, String salesStaffId,
            String serviceStaffId, String guestSource, String status, Instant openedAt, Instant closedAt, String sourceSessionId,
            long sessionVersion, Instant createdAt, Instant updatedAt) {
        this(id, barId, merchantId, businessDate, tableId, reservationId, customerId, guestCount, minConsumptionSnapshotCent,
                allowedPassFreeGuestCountSnapshot, salesStaffId, serviceStaffId, guestSource, status, openedAt, closedAt, sourceSessionId,
                sessionVersion, createdAt, updatedAt, null);
    }

    BarTableSessionRecord withFirstOrderId(String orderId) {
        return new BarTableSessionRecord(id, barId, merchantId, businessDate, tableId, reservationId, customerId, guestCount,
                minConsumptionSnapshotCent, allowedPassFreeGuestCountSnapshot, salesStaffId, serviceStaffId, guestSource, status, openedAt,
                closedAt, sourceSessionId, sessionVersion, createdAt, updatedAt, orderId);
    }
}
