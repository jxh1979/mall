package com.complex.platform.inventory;

// 文件版本：V0.01

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * 第十八批 CX 段第 452 条推出项 §2-8（已-15「改成店名、人名、单号」）：库存余额读取的行＝余额行字段平铺，另带库位名称 locationName——
 * 库位编号本身是库房编号（按整库记的货，如存酒到期转入存酒库房）时为该库房名称；已建档子库位没有名称，为空。
 * 写法同 settlement 包 MediaPerformanceRecords.SettlementView 的 @JsonUnwrapped。
 */
public record StockBalanceView(@JsonUnwrapped StockBalanceRecord balance, String locationName) {
}
