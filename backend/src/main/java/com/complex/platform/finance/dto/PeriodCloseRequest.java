package com.complex.platform.finance.dto;

// 文件版本：V0.02

/**
 * 第十八批 Z 段第 188 条 188-R1（第十八批裁决 41「财务中心按综合体＋月份在平台办理」）：封账请求——综合体 projectId、月份 periodMonth（YYYY-MM）。
 * 四流一致按逐类核对结果由系统判（BSM:1804，753-R3），不在请求里勾选。
 */
public record PeriodCloseRequest(String idempotencyKey, String projectId, String periodMonth) {
}
