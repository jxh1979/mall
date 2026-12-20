package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 632 条，审批后的付账日规则仅管新账，财务可逐笔调整尚未支付的普通内部应付。 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class InternalPayablePayDayProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    private final String id = Long.toString(System.nanoTime());
    private final String project = "ipd_p_" + id;
    private final String merchant = "ipd_m_" + id;
    private final String item = "ipd_a_" + id;
    private final String path = "/api/v1/finance/internal-payables/" + item;
    private final LocalDate month = LocalDate.now(com.complex.platform.common.LocalZone.ID).plusMonths(1).withDayOfMonth(1);
    private RequestPostProcessor finance;
    private WebLoginFixture web;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "改期项目" + id);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,created_at,updated_at,project_id)"
                + " VALUES(?,?,'bar','active',now(),now(),?)", merchant, "收款酒吧" + id, project);
        finance = web.staff("ipd_fin_" + id, "staff", project, null, "finance.ar_ap.view", "finance.payment.register");
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,project_id)
                VALUES(?,?,'payable',?,'ticket_distribution',?,5000,0,5000,'CNY',?,?,'pending_payment',now(),now(),?)
                """, item, "IPD-" + id, merchant, item, month.plusDays(24), YearMonth.from(month).toString(), project);
        jdbc.update("""
                INSERT INTO internal_payable_schedules(ar_ap_item_id,route,project_id,counterparty_id,billing_period_start,visible_at,
                    objection_deadline,designated_pay_day,scheduled_due_date,pay_days_rule_id,route_rule_id,objection_working_days)
                VALUES(?,'ticket_distribution',?,?,?,now()-interval '1 day',?,?,?,'ipdr_initial_pay_days','ipdr_fixture_ticket_distribution',10)
                """, item, project, merchant, month.minusMonths(1), month.plusDays(7), month.plusDays(24), month.plusDays(24));
    }

    @Test
    void changesOneUnpaidItemByItsOwnThreeDaysAndKeepsItsOriginalObjectionDeadline() throws Exception {
        jdbc.update("UPDATE ticket_points_calendar_days SET bank_working_day = (calendar_date <> ?) WHERE calendar_date BETWEEN ? AND ?",
                month.plusDays(14), month.plusDays(14), month.plusDays(15));
        mockMvc.perform(get(path).with(finance))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.configured_pay_days[1]").value(15));
        String key = "choose_" + id;
        for (int n = 0; n < 2; n++) {
            // 选 5 日早于异议截止，依规则先推到 15 日，再遇银行休息日推到 16 日。
            change(finance, key, month.plusDays(4))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.designated_pay_day").value(month.plusDays(4).toString()))
                    .andExpect(jsonPath("$.data.due_date").value(month.plusDays(15).toString()))
                    .andExpect(jsonPath("$.data.objection_deadline").value(month.plusDays(7).toString()));
        }
        assertThat(jdbc.queryForList("SELECT metadata->>'previous_due_date' FROM audit_events "
                + "WHERE event_name='finance.internal_payment.pay_day_changed' AND business_id=?", String.class, item))
                .containsExactly(month.plusDays(24).toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_postponements WHERE ar_ap_item_id=?", Integer.class, item)).isZero();
        var payee = web.staff("ipd_payee_" + id, "staff", project, merchant, "merchant.portal.settlement.view");
        mockMvc.perform(get("/api/v1/merchant-portal/ticket-settlements").with(payee)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].designated_pay_day").value(month.plusDays(4).toString()))
                .andExpect(jsonPath("$.data[0].due_date").value(month.plusDays(15).toString()));
    }

    @Test
    void cannotManuallySelectTheActualStatementDayEvenWithZeroObjectionDays() throws Exception {
        LocalDate visible = month.plusDays(4);
        jdbc.update("UPDATE internal_payable_schedules SET visible_at=?, objection_deadline=?, objection_working_days=0 WHERE ar_ap_item_id=?",
                java.sql.Timestamp.from(visible.atStartOfDay(com.complex.platform.common.LocalZone.ID).toInstant()), visible, item);
        change(finance, "same_day_" + id, visible).andExpect(status().isBadRequest());
        unchanged();
    }

    @Test
    void unconfiguredDateIsRejected() throws Exception {
        change(finance, id, month.plusDays(6)).andExpect(status().isBadRequest());
        unchanged();
    }

    @Test
    void dateBeforeTodayIsRejected() throws Exception {
        change(finance, id, month.minusMonths(2).plusDays(4)).andExpect(status().isBadRequest());
        unchanged();
    }

    @Test
    void aSettledPaymentCannotBeRescheduled() throws Exception {
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent=amount_cent,unpaid_amount_cent=0,status='settled' WHERE id=?", item);
        change(finance, id, month.plusDays(14)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AR_AP_ITEM_SETTLED"));
        unchanged();
    }

    @Test
    void inTransitPaymentCannotBeRescheduled() throws Exception {
        jdbc.update("INSERT INTO internal_payable_payment_attempts(id,ar_ap_item_id,attempt_no,amount_cent,status,initiated_by,initiated_at)"
                + " VALUES(?,?,1,5000,'initiated',?,now())", "attempt_" + id, item, "ipd_fin_" + id);
        change(finance, id, month.plusDays(14)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PAYMENT_IN_TRANSIT"));
        unchanged();
    }

    @Test
    void thePayeeCannotRescheduleItsOwnReceipt() throws Exception {
        var payee = web.staff("ipd_store_" + id, "staff", project, merchant, "finance.payment.register");
        change(payee, id, month.plusDays(14)).andExpect(status().isForbidden());
        unchanged();
    }

    @Test
    void aDepositRefundCannotUseAnInternalPayDay() throws Exception {
        String refund = "refund_" + id;
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,project_id)
                VALUES(?,?,'payable',?,'deposit_refund',?,5000,0,5000,'CNY',?,?,'pending_payment',now(),now(),?)
                """, refund, "DR-" + id, merchant, refund, month.plusDays(24), YearMonth.from(month).toString(), project);
        mockMvc.perform(post("/api/v1/finance/internal-payables/" + refund + "/pay-day").with(finance)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "idempotency_key", id, "designated_pay_day", month.plusDays(14).toString()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("INTERNAL_PAYABLE_NOT_SCHEDULED"));
        assertThat(jdbc.queryForObject("SELECT due_date FROM ar_ap_items WHERE id=?", LocalDate.class, refund)).isEqualTo(month.plusDays(24));
    }

    @Test
    void failedPaymentKeepsItsRepaymentDeadline() throws Exception {
        jdbc.update("""
                INSERT INTO internal_payable_payment_attempts(id,ar_ap_item_id,attempt_no,amount_cent,status,failure_reason,
                       expected_repay_date,initiated_by,initiated_at,resolved_by,resolved_at)
                VALUES (?, ?, 1, 5000, 'failed', '退汇', ?, ?, now(), ?, now())
                """, "attempt_" + id, item, month.plusDays(4), "ipd_fin_" + id, "ipd_fin_" + id);
        change(finance, id, month.plusDays(14)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("REPAY_AFTER_NEXT_PAY_DAY"));
        unchanged();
    }

    @Test
    void cannotChangeAStaffPayrollItem() throws Exception {
        jdbc.update("UPDATE ar_ap_items SET source_type='staff_payroll' WHERE id=?", item);
        change(finance, id, month.plusDays(14)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PAYROLL_DEDICATED_WORKFLOW_REQUIRED"));
        unchanged();
    }

    @Test
    void checksProjectScopeBeforeReplayingASuccessfulRequest() throws Exception {
        change(finance, id, month.plusDays(14)).andExpect(status().isOk());
        String other = "ipd_other_" + id;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                other, "其他项目" + id);
        jdbc.update("UPDATE ar_ap_items SET project_id=? WHERE id=?", other, item);
        change(finance, id, month.plusDays(14)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
    }

    private ResultActions change(RequestPostProcessor actor, String key, LocalDate day) throws Exception {
        return mockMvc.perform(post(path + "/pay-day").with(actor).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key, "designated_pay_day", day.toString()))));
    }

    private void unchanged() {
        assertThat(jdbc.queryForObject("SELECT due_date FROM ar_ap_items WHERE id=?", LocalDate.class, item)).isEqualTo(month.plusDays(24));
        assertThat(jdbc.queryForObject("SELECT designated_pay_day FROM internal_payable_schedules WHERE ar_ap_item_id=?",
                LocalDate.class, item)).isEqualTo(month.plusDays(24));
    }
}
