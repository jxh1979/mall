package com.complex.platform.access.staff;

// 文件版本：V0.01

import com.complex.platform.access.staff.StaffPayrollModels.CalculationDraft;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 第十八批 DH 段第 395 条 cross_tests（K12）：别的包的跨类用例借本包的已批计薪依据、0 分税额与工资原件读法（照
 * PayrollFinalSnapshotCommissionJdbcIntegrationTests）。只用于测试。
 */
public final class PayrollCrossFixture {

    private PayrollCrossFixture() {
    }

    /** 已批计薪依据（底薪 base、绩效 0；所属商户 merchant、发薪公司 payer）。返回编号。 */
    public static String facts(JdbcTemplate jdbc, ObjectMapper json, String user, String project, String merchant, String payer, String actor,
                               String month, long base) {
        return PayrollApprovedFactsFixture.createForSubject(jdbc, json, user, project, merchant, payer, actor, month, base, 0, null).facts();
    }

    /** 人事 actor 批准 0 分税额（同 PayrollApprovedCloseFixture.approvedZeroTax）。返回税额编号。 */
    public static String approvedZeroTax(JdbcTemplate jdbc, ObjectMapper json, CalculationDraft calc, String actor, String project) {
        StaffTestActors.actor(actor, "staff", project, null);
        try {
            return PayrollApprovedCloseFixture.approvedZeroTax(jdbc, json, calc);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 工资原件上的追溯行：来源编号|名称|金额。 */
    public static List<String> retroLines(ObjectMapper json, CalculationDraft calc) {
        return snapshot(json, calc).lines().stream().filter(l -> "staff_commission_ledger".equals(l.sourceType()))
                .map(l -> l.sourceId() + "|" + l.description() + "|" + l.amountCent()).toList();
    }

    /** 工资原件待处理：码|来源编号|文字。 */
    public static List<String> pending(ObjectMapper json, CalculationDraft calc) {
        return snapshot(json, calc).pending().stream().map(p -> p.code() + "|" + p.sourceId() + "|" + p.message()).toList();
    }

    private static StaffPayrollService.Snapshot snapshot(ObjectMapper json, CalculationDraft calc) {
        return json.convertValue(calc.calculationSnapshot(), StaffPayrollService.Snapshot.class);
    }
}
