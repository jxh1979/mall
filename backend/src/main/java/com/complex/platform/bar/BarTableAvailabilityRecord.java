package com.complex.platform.bar;

/** BYOD 一期:酒吧空位视图行——员工自有手机帮客人订位用(桌况+活跃预订占用标记)。 */
public record BarTableAvailabilityRecord(
        String id,
        String barId,
        String barName,
        String tableCode,
        String tableName,
        String tableType,
        int capacity,
        long minConsumptionCent,
        String status,
        boolean reserved,
        // 第十八批 EI 段 739-R5（BSM:1059「到店开台」）：正占着该台位的订台号，平板为该客人开台时带上；没有为空。
        String heldReservationId
) {
}
