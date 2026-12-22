package com.complex.platform.access;

// 文件版本：V0.02

import java.time.LocalDate;

/**
 * 第十八批 BX 段第 372 条 372-R1：外审数据时段一行（setAuditDataWindow 响应、listAuditDataWindows 条目；账号名由前端按账号列表对上）。
 * 第十八批 EK 段第 684 条 684-R1：externalAudit＝该账号当前带不带外审标记（员工摘掉外审后时段行还在），页面据此预先变灰。
 */
public record AuditDataWindowRecord(String userId, LocalDate dataFrom, LocalDate dataTo, boolean externalAudit) {
}
