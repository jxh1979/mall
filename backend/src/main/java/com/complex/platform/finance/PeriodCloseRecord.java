package com.complex.platform.finance;

// 文件版本：V0.02

import java.time.Instant;

/**
 * 第十八批 Z 段第 188 条 188-R1（第十八批裁决 41）：一条封账记录（finance_period_closes）。periodMonth 为 YYYY-MM；
 * 不含四流一致字段——记录存在即封账时本期每类业务的四流核对项都已核对通过（BSM:1804），逐项结果见 finance_four_flow_checks。
 */
public record PeriodCloseRecord(String id, String projectId, String periodMonth, String closedBy, Instant closedAt) {
}
