package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.LocalZone;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import com.complex.platform.support.InternalPayDayFixtures;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R7：追溯差额挂应收应付的唯一写法 RetroLedger——补一条、退一条（追-52），会计月一律执行月（追-47），
 * 到期日走可配规则「追溯补退」retro_adjustment 并固化（追-54），款项中文名（追-64），冲回另记一行（追-55），不判商户状态（追-56）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class RetroLedgerJdbcTests {

    /** 执行于 2026-12-05（营业日 12 月），差额属 11 月。 */
    private static final Instant EXECUTED_AT = LocalDateTime.of(2026, 12, 5, 10, 0).atZone(LocalZone.ID).toInstant();
    private static final LocalDate EXECUTION_DAY = LocalDate.of(2026, 12, 5);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private RetroLedger ledger;
    @Autowired private InternalPayDayService payDays;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_k1l_" + s;
    private final String merchant = "bar_k1l_" + s;
    private final String app = "scra_k1l_" + s;

    @BeforeEach
    void fixture() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '追溯台账综合体', 'active',"
                + " now(), now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '蓝调', 'bar', 'active', ?, now() - interval '60 days', now())", merchant, project);
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category) VALUES (?, 'channel_fee', ?, DATE '2026-11-01', DATE '2026-11-30', '台账', 'approved',"
                + " 'usr_k1l', 'late_contract')", app, "cfc_k1l_" + s);
        routeRule("a", 10, 3, 1);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 3, 31));
    }

    /**
     * 正 440.00 元（单店、蓝调）→ 应付、单店门票结付来源、会计月 2026-12、款项中文名「单店门票结付（支付通路费追溯补付）」、来源指向申请、台账原月 {2026-11}、
     * 付款时点固化 retro_adjustment；负 1450.00 → 应收、门票分账追收来源、「通票分账（赠送权益预估成本追溯追收）」。两条到期日都等于按执行月推的值、在 2027-01。
     * 同一编号重放不重写，金额 0 不写。
     */
    @Test
    void payAndCollectArePostedSeparatelyInExecutionMonth() {
        String pay = ledger.post(exec("支付通路费", false, EXECUTED_AT), entry(44000, "ticket_distribution", "pay", "单店门票结付"));
        String collect = ledger.post(exec("赠送权益预估成本", false, EXECUTED_AT), entry(-145000, "ticket_distribution_recovery", "collect", "通票分账"));
        LocalDate expectedDue = payDays.schedule(InternalPayDayService.ROUTE_RETRO_ADJUSTMENT, project, LocalDate.of(2026, 12, 1), EXECUTED_AT)
                .dueDate();

        Map<String, Object> p = item(pay);
        assertThat(p).containsEntry("direction", "payable").containsEntry("source_type", "ticket_distribution").containsEntry("amount_cent", 44000L)
                .containsEntry("unpaid_amount_cent", 44000L).containsEntry("accounting_period", "2026-12").containsEntry("merchant_id", merchant)
                .containsEntry("project_id", project).containsEntry("counterparty_id", merchant)
                .containsEntry("display_label", "单店门票结付（支付通路费追溯补付）");
        assertThat(((java.sql.Date) p.get("due_date")).toLocalDate()).isEqualTo(expectedDue);
        assertThat(YearMonth.from(expectedDue)).isEqualTo(YearMonth.of(2027, 1));
        assertThat(source(pay)).isEqualTo(RetroLedger.SOURCE + "|" + app + "|44000");
        assertThat(ledgerRow(pay)).isEqualTo("adjust|pay|2026-11|" + app);
        assertThat(schedule(pay)).isEqualTo("retro_adjustment|true");

        Map<String, Object> c = item(collect);
        assertThat(c).containsEntry("direction", "receivable").containsEntry("source_type", "ticket_distribution_recovery")
                .containsEntry("amount_cent", 145000L).containsEntry("accounting_period", "2026-12")
                .containsEntry("display_label", "通票分账（赠送权益预估成本追溯追收）");
        assertThat(((java.sql.Date) c.get("due_date")).toLocalDate()).isEqualTo(expectedDue);
        assertThat(ledgerRow(collect)).isEqualTo("adjust|collect|2026-11|" + app);
        assertThat(schedule(collect)).isEqualTo("retro_adjustment|true");

        assertThat(ledger.post(exec("支付通路费", false, EXECUTED_AT), entry(44000, "ticket_distribution", "pay", "单店门票结付"))).isEqualTo(pay);
        assertThat(ledger.post(exec("支付通路费", false, EXECUTED_AT), entry(0, "ticket_distribution", "zero", "单店门票结付"))).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_ledger WHERE application_id = ?", Integer.class, app))
                .isEqualTo(2);
    }

    /** 改配出账日（10 日 → 28 日）后新挂的跟着变、已挂的不变（规则管新账）。 */
    @Test
    void changedRuleAppliesToNewItemsOnly() {
        String first = ledger.post(exec("支付通路费", false, EXECUTED_AT), entry(44000, "ticket_distribution", "first", "单店门票结付"));
        LocalDate firstDue = ((java.sql.Date) item(first).get("due_date")).toLocalDate();

        routeRule("b", 28, 3, 2);
        String second = ledger.post(exec("支付通路费", false, EXECUTED_AT), entry(44000, "ticket_distribution", "second", "单店门票结付"));
        LocalDate secondDue = ((java.sql.Date) item(second).get("due_date")).toLocalDate();

        assertThat(secondDue).isEqualTo(payDays.schedule(InternalPayDayService.ROUTE_RETRO_ADJUSTMENT, project, LocalDate.of(2026, 12, 1),
                EXECUTED_AT).dueDate()).isNotEqualTo(firstDue);
        assertThat(((java.sql.Date) item(first).get("due_date")).toLocalDate()).isEqualTo(firstDue);
    }

    /** 预览且该执行日没有任何已批规则（1999 年）：post 不抛、到期日写执行日、不写付款时点固化行。 */
    @Test
    void previewWithoutRuleDoesNotScheduleOrThrow() {
        Instant at = LocalDateTime.of(1999, 12, 5, 10, 0).atZone(LocalZone.ID).toInstant();
        String id = ledger.post(new RetroExecution(app, null, "支付通路费", at, true, LocalDate.of(1999, 12, 5), "1999-12", 1, null, Map.of(), 0L,
                null), new RetroLedger.Entry(app, "exclusive", 44000, "merchant", merchant, merchant, project, project, "ticket_distribution",
                "tk_k1l_preview_" + s, List.of("1999-11"), "1999-12", null, "单店门票结付", null, null, null));

        assertThat(((java.sql.Date) item(id).get("due_date")).toLocalDate()).isEqualTo(LocalDate.of(1999, 12, 5));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_schedules WHERE ar_ap_item_id = ?", Integer.class, id)).isZero();
    }

    /**
     * 冲回：对补付 reverse 22 → 应收、门票分账追收来源 22、款项名以「追溯冲回）」结尾、台账 reversal 指向原行；同一冲回键重放不增行；
     * 同一行被两张单（冲回键不同）各冲一次得两行。
     */
    @Test
    void reversalIsOwnRowAndIdempotentPerKey() {
        String pay = ledger.post(exec("支付通路费", false, EXECUTED_AT), entry(44000, "ticket_distribution", "rev", "单店门票结付"));

        String r1 = ledger.reverse(new RetroLedger.ReverseEntry(pay, 22, "作废", "void_bill_a", null, "2026-12", null));
        Map<String, Object> row = item(r1);
        assertThat(row).containsEntry("direction", "receivable").containsEntry("source_type", "ticket_distribution_recovery")
                .containsEntry("amount_cent", 22L).containsEntry("merchant_id", merchant).containsEntry("project_id", project)
                .containsEntry("display_label", "单店门票结付（支付通路费追溯冲回）");
        assertThat((String) row.get("display_label")).endsWith("追溯冲回）");
        assertThat(jdbc.queryForObject("SELECT entry || '|' || base_side || '|' || reverses_item_id || '|' || array_to_string(original_months, ',')"
                + " FROM settlement_config_retro_ledger WHERE ar_ap_item_id = ?", String.class, r1)).isEqualTo("reversal|pay|" + pay + "|2026-11");
        assertThat(schedule(r1)).isEqualTo("retro_adjustment|true");

        assertThat(ledger.reverse(new RetroLedger.ReverseEntry(pay, 22, "作废", "void_bill_a", null, "2026-12", null))).isEqualTo(r1);
        assertThat(reversals(pay)).isEqualTo(1);

        String r2 = ledger.reverse(new RetroLedger.ReverseEntry(pay, 22, "作废", "void_bill_b", null, "2026-12", null));
        assertThat(r2).isNotEqualTo(r1);
        assertThat(reversals(pay)).isEqualTo(2);
    }

    /** 退租店：商户已归档，post 照样挂（不经准入闸、不判商户状态）。 */
    @Test
    void archivedMerchantStillPosts() {
        jdbc.update("UPDATE merchants SET status = 'archived' WHERE id = ?", merchant);

        String id = ledger.post(exec("支付通路费", false, EXECUTED_AT), entry(-145000, "ticket_distribution_recovery", "archived", "通票分账"));

        assertThat(item(id)).containsEntry("direction", "receivable").containsEntry("merchant_id", merchant).containsEntry("amount_cent", 145000L);
    }

    private RetroExecution exec(String feeLabel, boolean preview, Instant at) {
        return new RetroExecution(app, null, feeLabel, at, preview, EXECUTION_DAY, "2026-12", 1, null, Map.of(), 0L, null);
    }

    private RetroLedger.Entry entry(long signedCent, String sourceType, String tag, String lineLabel) {
        return new RetroLedger.Entry(app, "exclusive", signedCent, "merchant", merchant, merchant, project, project, sourceType,
                "tk_k1l_" + tag + "_" + s, List.of("2026-11"), "2026-12", null, lineLabel, null, null, null);
    }

    /** 追溯补退钱路规则：生效日取执行日与今天较早者（冲回按当时推）、审批时刻按 order 往后排，保证本用例的规则是当时最新那条。 */
    private void routeRule(String tag, int statementDay, int paySlot, int order) {
        LocalDate today = LocalDate.now(LocalZone.ID);
        LocalDate effectiveFrom = today.isBefore(EXECUTION_DAY) ? today : EXECUTION_DAY;
        jdbc.update("INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by,"
                + " decided_by, decided_at) VALUES (?, 'route', 'retro_adjustment', ?, ?, ?, 'approved', '测试夹具',"
                + " 'fixture-finance', 'fixture-approver', now() + make_interval(days => ?))", "ipdr_k1l_" + tag + "_" + s, statementDay,
                paySlot, java.sql.Date.valueOf(effectiveFrom), order);
    }

    private Map<String, Object> item(String id) {
        return jdbc.queryForMap("SELECT * FROM ar_ap_items WHERE id = ?", id);
    }

    private String source(String id) {
        return jdbc.queryForObject("SELECT source_type || '|' || source_id || '|' || amount_cent FROM ar_ap_item_sources WHERE ar_ap_item_id = ?",
                String.class, id);
    }

    private String ledgerRow(String id) {
        return jdbc.queryForObject("SELECT entry || '|' || base_side || '|' || array_to_string(original_months, ',') || '|' || application_id"
                + " FROM settlement_config_retro_ledger WHERE ar_ap_item_id = ?", String.class, id);
    }

    private String schedule(String id) {
        return jdbc.queryForObject("SELECT s.route || '|' || (s.scheduled_due_date = i.due_date) FROM internal_payable_schedules s"
                + " JOIN ar_ap_items i ON i.id = s.ar_ap_item_id WHERE s.ar_ap_item_id = ?", String.class, id);
    }

    private int reversals(String id) {
        return jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_ledger WHERE reverses_item_id = ?", Integer.class, id);
    }
}
