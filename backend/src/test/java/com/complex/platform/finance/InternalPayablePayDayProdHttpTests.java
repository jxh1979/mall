package com.complex.platform.finance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 632 条，审批后的付账日规则仅管新账，财务可逐笔调整尚未支付的普通内部应付。第 827、828、841 条：改期可选的日子、公司收款方换账户、日结锁。
 * 第 842、843 条：同一批往来在商户专区「我的对账」按账期列出。
 */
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

    /** 第 848 条：账早已出账、异议期也过了，选刚过去的付账日只能被「早于当前营业日」拦下。 */
    @Test
    void dateBeforeTodayIsRejected() throws Exception {
        LocalDate past = LocalDate.now(com.complex.platform.common.LocalZone.ID).minusDays(2);
        while (past.getDayOfMonth() % 10 != 5) {
            past = past.minusDays(1);
        }
        jdbc.update("UPDATE internal_payable_schedules SET visible_at=now()-interval '40 days', objection_deadline=? WHERE ar_ap_item_id=?",
                past.minusDays(10), item);
        InternalPayDayFixtures.allWorking(jdbc, past, past.plusDays(10));
        change(finance, id, past).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不能早于当前营业日")));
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

    /** 第 827 条：三个付账日改掉后，旧账可选当前生效的新日子，也可选本笔原定的旧日子。 */
    @Test
    void anOldItemCanMoveToACurrentPayDayOrToItsOwn() throws Exception {
        jdbc.update("INSERT INTO internal_pay_day_rules(id,kind,day_1,day_2,day_3,effective_from,status,reason,submitted_by,decided_by,decided_at)"
                + " VALUES(?,'pay_days',10,20,28,CURRENT_DATE-1,'approved','新付账日','ipd_submit','ipd_decide',now())", "ipdr_" + id);
        jdbc.update("UPDATE ticket_points_calendar_days SET bank_working_day=TRUE WHERE calendar_date BETWEEN ? AND ?", month, month.plusDays(27));
        mockMvc.perform(get(path).with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured_pay_days", contains(5, 10, 15, 20, 25, 28)));
        change(finance, "new_" + id, month.plusDays(27)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.designated_pay_day").value(month.plusDays(27).toString()))
                .andExpect(jsonPath("$.data.due_date").value(month.plusDays(27).toString()));
        change(finance, "old_" + id, month.plusDays(14)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.due_date").value(month.plusDays(14).toString()));
        change(finance, "none_" + id, month.plusDays(6)).andExpect(status().isBadRequest());
    }

    /** 第 841 条：已被日结锁定的改了日子也登记不了付款，改期与资金不足顺延都拒绝，锁不清。 */
    @Test
    void aDayCloseLockedItemCannotBeRescheduledOrPostponed() throws Exception {
        String close = DailyCloseFixture.closeWithMarks(jdbc, "project", project, month.plusDays(24), List.of());
        jdbc.update("UPDATE ar_ap_items SET locked_day_close_id=? WHERE id=?", close, item);
        change(finance, "locked_" + id, month.plusDays(14)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DAY_CLOSE_LOCKED"));
        send(finance, path + "/funds-insufficient", Map.of("idempotency_key", "funds_" + id, "note", "账上资金不足"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DAY_CLOSE_LOCKED"));
        unchanged();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_postponements WHERE ar_ap_item_id=?", Integer.class, item)).isZero();
        assertThat(jdbc.queryForObject("SELECT locked_day_close_id FROM ar_ap_items WHERE id=?", String.class, item)).isEqualTo(close);
    }

    /** 第 828 条（BSM:1684「更换收款账户须经收款方所属公司财务负责人审批」）：收款方是公司的在平台侧登记，付款公司的人与商户员工都不能批。 */
    @Test
    void thePayeeCompanyFinanceLeadApprovesANewAccount() throws Exception {
        mockMvc.perform(get(path).with(finance)).andExpect(status().isOk()).andExpect(jsonPath("$.data.company_payee").value(false));
        String payee = company("收款公司", 1);
        String payer = company("付款公司", 2);
        jdbc.update("UPDATE ar_ap_items SET counterparty_id=?,source_type='bar_payroll_transfer' WHERE id=?", payee, item);
        jdbc.update("UPDATE internal_payable_schedules SET counterparty_id=?,route='bar_payroll_transfer' WHERE ar_ap_item_id=?", payee, item);
        failed(item);
        mockMvc.perform(get(path).with(finance)).andExpect(status().isOk()).andExpect(jsonPath("$.data.company_payee").value(true));

        approve(finance, "a1").andExpect(status().isForbidden());
        approve(lead("payer", payer, null), "a1").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        approve(lead("shop", payee, merchant), "a1").andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_account_changes WHERE ar_ap_item_id=?", Integer.class, item)).isZero();
        approve(lead("payee", payee, null), "a1").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT approved_by FROM internal_payable_account_changes WHERE ar_ap_item_id=?", String.class, item))
                .isEqualTo("ipd_payee_" + id);
        mockMvc.perform(get(path).with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.account_changes[0].new_account_ref").value("新账户尾号 0828"));
        approve(lead("payer", payer, null), "a1").andExpect(status().isForbidden()); // 重放也先过归属
        approve(web.master(), "a2").andExpect(status().isOk());
    }

    /** 第 828 条：每月自动出的平台月结单挂给公司的应付，台账行没有项目，只有付款时点固化了项目；收款公司财务负责人在台账里列得到，付款公司的人列不到。 */
    @Test
    void thePayeeCompanyFinanceLeadListsAPlatformBillItem() throws Exception {
        String payee = platformBillItem();
        var lead = lead("payee", payee, null);
        assertThat(ledgerIds(lead)).containsExactly(item);
        assertThat(ledgerIds(lead("payer", company("付款公司", 2), null))).isEmpty();
        scheduledUnderAnotherProject();
        assertThat(ledgerIds(lead)).isEmpty();
    }

    /** 第 828 条：同上，读得出付款状态与收付款记录、批得了新账户；付款类操作仍按台账行项目拦，付款公司的人读不了。 */
    @Test
    void thePayeeCompanyFinanceLeadReadsAndApprovesAPlatformBillItem() throws Exception {
        String payee = platformBillItem();
        var lead = lead("payee", payee, null);
        mockMvc.perform(get(path).with(lead)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.execution_status").value("failed_pending"))
                .andExpect(jsonPath("$.data.company_payee").value(true));
        mockMvc.perform(get("/api/v1/finance/ar-ap-items/" + item + "/payments").with(lead)).andExpect(status().isOk());
        approve(lead, "p1").andExpect(status().isOk());
        send(lead, path + "/payment-attempts", Map.of("idempotency_key", "pay_" + id)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        mockMvc.perform(get(path).with(lead("payer", company("付款公司", 2), null))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        scheduledUnderAnotherProject();
        mockMvc.perform(get(path).with(lead)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
    }

    /** 第 842 条：租金与营业额抽成在「我的账单」里看，不进门票分账、不算它的未读，也不被它记成已读。 */
    @Test
    void rentStaysOutOfTicketSettlementsAndKeepsItsBillUnread() throws Exception {
        listed("rent", "receivable", "merchant_fee", "contract_rent", month.minusMonths(1));
        listed("reversal", "payable", "turnover_rent", "turnover_rent_reversal", month.minusMonths(1));
        JsonNode before = unread(shop());
        assertThat(before.path("ticket_settlement_unread_count").asLong()).isEqualTo(1);
        assertThat(before.path("bill_months").path(0).path("unread_count").asLong()).isEqualTo(2);
        assertThat(ids("")).containsExactly(item);
        JsonNode after = unread(shop());
        assertThat(after.path("ticket_settlement_unread_count").asLong()).isZero();
        assertThat(after.path("bill_months")).isEqualTo(before.path("bill_months"));
    }

    /** 第 843 条：缺省只列最近一期，别的账期按月查；付款失败待处理的不分月份都列，押金退还没有账期也一直列；只把列出的记已读。 */
    @Test
    void listsOneBillingMonthPlusFailedPaymentsAndMarksOnlyThoseRead() throws Exception {
        LocalDate latest = month.minusMonths(1);
        String older = listed("older", "payable", "ticket_distribution", "ticket_distribution", latest.minusMonths(1));
        String oldest = listed("oldest", "payable", "ticket_distribution", "ticket_distribution", latest.minusMonths(2));
        failed(oldest);
        String paid = listed("paid", "payable", "ticket_distribution", "ticket_distribution", latest.minusMonths(2));
        failed(paid);
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent=amount_cent,unpaid_amount_cent=0,status='settled' WHERE id=?", paid);
        String refund = ledger("refund", "payable", "deposit_refund");
        JsonNode before = unread(shop());
        assertThat(before.path("ticket_settlement_unread_count").asLong()).isEqualTo(4);
        assertThat(before.path("ticket_settlement_unread_month").asText()).isEqualTo(YearMonth.from(latest).toString());

        assertThat(ids("")).containsExactlyInAnyOrder(item, oldest, refund);
        JsonNode after = unread(shop());
        assertThat(after.path("ticket_settlement_unread_count").asLong()).isEqualTo(2);
        assertThat(after.path("ticket_settlement_unread_month").asText()).isEqualTo(YearMonth.from(latest.minusMonths(1)).toString());

        assertThat(ids("?month=" + YearMonth.from(latest.minusMonths(1)))).containsExactlyInAnyOrder(older, oldest, refund);
        assertThat(ids("?month=" + YearMonth.from(latest.minusMonths(2)))).containsExactlyInAnyOrder(paid, oldest, refund);
        assertThat(unread(shop()).path("ticket_settlement_unread_count").asLong()).isZero();
        mockMvc.perform(get("/api/v1/merchant-portal/ticket-settlements").with(shop())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.ar_ap_item_id == '" + item + "')].billing_month", contains(YearMonth.from(latest).toString())));
        mockMvc.perform(get("/api/v1/merchant-portal/ticket-settlements?month=2026-13").with(shop())).andExpect(status().isBadRequest());
    }

    /** 第 843 条：查库次数不随行数增长。 */
    @Test
    void merchantListQueryCountDoesNotGrowWithRows() throws Exception {
        ids("");
        long one = queriesOfOneListing();
        for (int n = 0; n < 5; n++) {
            failed(listed("more" + n, "payable", "ticket_distribution", "ticket_distribution", month.minusMonths(1)));
        }
        assertThat(ids("")).hasSize(6);
        assertThat(queriesOfOneListing()).isEqualTo(one);
    }

    private ResultActions change(RequestPostProcessor actor, String key, LocalDate day) throws Exception {
        return send(actor, path + "/pay-day", Map.of("idempotency_key", key, "designated_pay_day", day.toString()));
    }

    private ResultActions approve(RequestPostProcessor actor, String key) throws Exception {
        return send(actor, path + "/account-change", Map.of("idempotency_key", key + id, "new_account_ref", "新账户尾号 0828", "reason", "原账户已销户"));
    }

    private ResultActions send(RequestPostProcessor actor, String url, Map<String, String> body) throws Exception {
        return mockMvc.perform(post(url).with(actor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private RequestPostProcessor shop() throws Exception {
        return web.staff("ipd_shop_" + id, "staff", project, merchant, "merchant.portal.settlement.view", "merchant.billing.view");
    }

    private JsonNode unread(RequestPostProcessor who) throws Exception {
        return data(get("/api/v1/merchant-portal/unread-bills").with(who));
    }

    private List<String> ids(String query) throws Exception {
        List<String> ids = new ArrayList<>();
        data(get("/api/v1/merchant-portal/ticket-settlements" + query).with(shop())).forEach(row -> ids.add(row.path("ar_ap_item_id").asText()));
        return ids;
    }

    private JsonNode data(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mockMvc.perform(request).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /** 商户列表一次请求发出的语句数（按 JdbcTemplate 执行日志数，登录与后台定时作业的不计）。 */
    private long queriesOfOneListing() throws Exception {
        RequestPostProcessor who = shop();
        Logger log = (Logger) LoggerFactory.getLogger(JdbcTemplate.class);
        Thread request = Thread.currentThread();
        ListAppender<ILoggingEvent> seen = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (Thread.currentThread() == request) {
                    super.append(event);
                }
            }
        };
        seen.start();
        log.addAppender(seen);
        log.setAdditive(false);
        log.setLevel(Level.DEBUG);
        try {
            data(get("/api/v1/merchant-portal/ticket-settlements").with(who));
        } finally {
            log.setLevel(null);
            log.setAdditive(true);
            log.detachAppender(seen);
        }
        return seen.list.stream().map(ILoggingEvent::getMessage)
                .filter(m -> m.startsWith("Executing prepared SQL statement") || m.startsWith("Executing SQL")).count();
    }

    private String company(String name, int n) {
        String company = "ipd_c" + n + "_" + id;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'platform','active',now(),now())",
                company, name + id);
        return company;
    }

    /** 平台月结单挂给收款公司的域间份额，付款失败待处理；返回收款公司。 */
    private String platformBillItem() {
        String payee = company("收款公司", 1);
        jdbc.update("UPDATE ar_ap_items SET project_id=NULL,counterparty_id=?,source_type='pass_domain_share' WHERE id=?", payee, item);
        jdbc.update("UPDATE internal_payable_schedules SET counterparty_id=?,route='pass_domain_share' WHERE ar_ap_item_id=?", payee, item);
        failed(item);
        return payee;
    }

    private void scheduledUnderAnotherProject() {
        String other = "ipd_other_" + id;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                other, "其他项目" + id);
        jdbc.update("UPDATE internal_payable_schedules SET project_id=? WHERE ar_ap_item_id=?", other, item);
    }

    private List<String> ledgerIds(RequestPostProcessor who) throws Exception {
        JsonNode page = data(get("/api/v1/finance/ar-ap-items").with(who));
        List<String> ids = new ArrayList<>();
        page.path("items").forEach(row -> ids.add(row.path("id").asText()));
        assertThat(page.path("total").asInt()).isEqualTo(ids.size());
        return ids;
    }

    /** 归属某公司、看得到台账、持日结锁定权限的人（公司财务负责人）。 */
    private RequestPostProcessor lead(String tag, String company, String merchantId) throws Exception {
        String user = "ipd_" + tag + "_" + id;
        var session = web.staff(user, "staff", project, merchantId, "finance.daily_close.lock", "finance.ar_ap.view", "finance.payment.register");
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,registration_status,status,company_id,created_at,updated_at)"
                + " VALUES(?,?,?,?,'财务负责人','approved','active',?,now(),now()) ON CONFLICT DO NOTHING",
                "stf_" + user, project, merchantId, user, company);
        return session;
    }

    private void failed(String payable) {
        jdbc.update("""
                INSERT INTO internal_payable_payment_attempts(id,ar_ap_item_id,attempt_no,amount_cent,status,failure_reason,
                       expected_repay_date,initiated_by,initiated_at,resolved_by,resolved_at)
                VALUES (?, ?, 1, 5000, 'failed', '退汇', ?, ?, now(), ?, now())
                """, "f_" + payable, payable, month.plusDays(4), "ipd_fin_" + id, "ipd_fin_" + id);
    }

    /** 与本商户的一笔台账往来，未付 5000 分。 */
    private String ledger(String tag, String direction, String source) {
        String row = "ipd_" + tag + "_" + id;
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,project_id)
                VALUES(?,?,?,?,?,?,5000,0,5000,'CNY',?,?,'pending_payment',now(),now(),?)
                """, row, row, direction, merchant, source, row, month.plusDays(24), YearMonth.from(month).toString(), project);
        return row;
    }

    /** 同上，已出账可查看，账期 period。 */
    private String listed(String tag, String direction, String route, String source, LocalDate period) {
        String row = ledger(tag, direction, source);
        jdbc.update("""
                INSERT INTO internal_payable_schedules(ar_ap_item_id,route,project_id,counterparty_id,billing_period_start,visible_at,
                    objection_deadline,designated_pay_day,scheduled_due_date,pay_days_rule_id,route_rule_id,objection_working_days)
                VALUES(?,?,?,?,?,now()-interval '1 day',?,?,?,'ipdr_initial_pay_days','ipdr_fixture_ticket_distribution',10)
                """, row, route, project, merchant, period, month.plusDays(7), month.plusDays(24), month.plusDays(24));
        return row;
    }

    private void unchanged() {
        assertThat(jdbc.queryForObject("SELECT due_date FROM ar_ap_items WHERE id=?", LocalDate.class, item)).isEqualTo(month.plusDays(24));
        assertThat(jdbc.queryForObject("SELECT designated_pay_day FROM internal_payable_schedules WHERE ar_ap_item_id=?",
                LocalDate.class, item)).isEqualTo(month.plusDays(24));
    }
}
