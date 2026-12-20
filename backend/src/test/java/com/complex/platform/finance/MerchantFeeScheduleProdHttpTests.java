package com.complex.platform.finance;

// 文件版本：V0.03

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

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
class MerchantFeeScheduleProdHttpTests {
    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private FinanceService accounting;
    @Autowired private MerchantFeePostings postings;

    private final String key = String.valueOf(System.nanoTime());
    private final String project = "project_633_" + key;
    private final String bar = "bar_633_" + key;
    private final String contract = "contract_633_" + key;
    private final String rule = "rule_633_" + key;
    private final LocalDate today = LocalDate.now(LocalZone.ID);
    private final YearMonth month = YearMonth.from(today).minusMonths(4);
    private RequestPostProcessor admin;
    private RequestPostProcessor finance;

    @BeforeEach
    void seed() throws Exception {
        MerchantFeeScheduleFixture.seed(jdbc, project);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) "
                + "VALUES(?,'complex','抽成排期项目','active',now(),now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at) "
                + "VALUES(?,'月结测试酒吧','bar','active',?,DATE '2020-01-01',now())", bar, project);
        jdbc.update("""
                INSERT INTO contracts (id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,
                            lifecycle_status,project_id,rent_terms,created_at,updated_at)
                VALUES (?,?,'subj','subj',DATE '2020-01-01',DATE '2099-12-31','effective',?,'{}'::jsonb,now(),now())
                """, contract, bar, project);
        jdbc.update("""
                INSERT INTO turnover_rent_rules(id,contract_id,merchant_id,rule_name,rate_bps,min_amount_cent,effective_from,status,is_draft)
                VALUES(?,?,?,'测试抽成',1000,0,DATE '2020-01-01','active',false)
                """, rule, contract, bar);
        WebLoginFixture web = new WebLoginFixture(mvc, jdbc);
        admin = web.staff("master_633_" + key, "platform_admin", project, null,
                "finance.turnover_rent.bill", "merchant.billing.manage");
        finance = web.staff("finance_633_" + key, "staff", project, null, "finance.ar_ap.manage");
        sale(month);
    }

    private void sale(YearMonth period) {
        markRangeFinal(jdbc, "bar", bar, period.atDay(1), period.atEndOfMonth());
        Timestamp at = Timestamp.from(period.atDay(10).atTime(18, 0).atZone(LocalZone.ID).toInstant());
        String id = "sale_" + period + key;
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at) "
                + "VALUES(?,?,'酒吧抽成铺位','shop','active',now(),now())", id, project);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,status,created_at,updated_at,space_id) "
                + "VALUES(?,?,?,?,'抽成台位','bar_counter','available',now(),now(),?)", id, bar, bar, id, id);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,currency,created_at,updated_at) "
                + "VALUES(?,?,?,?,'staff','created',100000,'CNY',?,?)", id, bar, bar, id, at, at);
        jdbc.update("""
                INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,discount_amount_cent,
                      deposit_deduct_amount_cent,payable_amount_cent,paid_amount_cent,currency,payment_status,settlement_status,
                      tip_amount_cent,created_at,updated_at)
                VALUES(?,?,?,?,?,?,100000,0,0,100000,100000,'CNY','paid','settled',0,?,?)
                """, id, id, id, bar, bar, id, at, at);
        jdbc.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,settlement_amount_cent,merchant_id,settled_at) "
                + "VALUES(?,?,'aggregate_pay',100000,?,?)", id, id, bar, at);
    }

    private void send(String path, RequestPostProcessor who, Map<String, Object> body) throws Exception {
        var response = mvc.perform(post("/api/v1/" + path).with(who).contentType("application/json")
                .content(json.writeValueAsBytes(body))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(200);
    }

    private void manual(YearMonth period) throws Exception {
        send("finance/turnover-rent/bills", admin, Map.of("idempotency_key", "manual_" + key + period,
                "rule_id", month.equals(period) ? rule : rule + "_next", "period_start", period.atDay(1).toString(), "period_end", period.atEndOfMonth().toString(),
                "due_date", period.atDay(1).toString()));
    }

    private void terms(String mode) throws Exception {
        jdbc.update("UPDATE contracts SET rent_terms=?::jsonb WHERE id=?",
                json.writeValueAsString(Map.of("rentBillingMode", mode, "baseRentCent", 18000)), contract);
    }

    private void expectSchedule(String source, YearMonth period, long amount, String route) {
        var row = jdbc.queryForMap("""
                SELECT a.amount_cent,a.due_date,s.route,s.billing_period_start,s.visible_at,s.objection_deadline,s.scheduled_due_date
                  FROM ar_ap_items a LEFT JOIN internal_payable_schedules s ON s.ar_ap_item_id=a.id
                 WHERE a.merchant_id=? AND a.project_id=? AND a.accounting_period=? AND a.source_type=?
                """, bar, project, period.toString(), source);
        assertThat(row.get("amount_cent")).isEqualTo(amount);
        LocalDate due = ((java.sql.Date) row.get("due_date")).toLocalDate();
        assertThat(due).as(source + " 补出旧月账单不能立即到期").isAfter(today);
        assertThat(row.get("route")).isEqualTo(route);
        assertThat(row.get("billing_period_start")).isEqualTo(java.sql.Date.valueOf(period.atDay(1)));
        assertThat(row.get("scheduled_due_date")).isEqualTo(java.sql.Date.valueOf(due));
        LocalDate visible = ((Timestamp) row.get("visible_at")).toInstant().atZone(LocalZone.ID).toLocalDate();
        LocalDate deadline = ((java.sql.Date) row.get("objection_deadline")).toLocalDate();
        assertThat(visible).isAfterOrEqualTo(today);
        assertThat(deadline).isAfter(visible);
        assertThat(due).isAfterOrEqualTo(deadline);
    }

    @Test
    void aDifferentProjectsRuleCannotAuthorizeTheCharge() throws Exception {
        jdbc.update("UPDATE internal_pay_day_rules SET project_id=? WHERE project_id=? AND route='turnover_rent'",
                "other_" + key, project);
        var response = mvc.perform(post("/api/v1/finance/turnover-rent/bills").with(admin).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("idempotency_key", "excluded_" + key, "rule_id", rule,
                        "period_start", month.atDay(1).toString(), "period_end", month.atEndOfMonth().toString(),
                        "due_date", today.toString())))).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json.readTree(response.getContentAsByteArray()).path("detail_code").asText()).isEqualTo("PAY_DAY_NOT_CONFIGURED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE merchant_id=?", Integer.class, bar)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"turnover_only", "higher_of", "sum"})
    void contractModesRetainTheBilledMonthAndUseTurnoverPayDays(String mode) throws Exception {
        terms(mode);
        String endpoint = "higher_of".equals(mode) ? "rent-bills" : "period-bills";
        send("contracts/" + contract + "/" + endpoint, finance, Map.of("idempotency_key", "rent_" + key, "period", month.toString()));
        long expected = "sum".equals(mode) ? 28000L : "higher_of".equals(mode) ? 18000L : 10000L;
        expectSchedule("contract_rent", month, expected, "turnover_rent");
    }

    private org.springframework.test.web.servlet.ResultActions merchantBill(String id, long amount) throws Exception {
        return mvc.perform(post("/api/v1/merchant-billing/bills").with(admin).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("idempotency_key", "manual_bill_" + key, "merchant_id", bar,
                        "ar_ap_item_id", id, "bill_period_start", today.minusYears(2).toString(),
                        "bill_period_end", today.minusYears(1).toString(), "due_date", today.minusDays(1).toString(),
                        "total_amount_cent", amount, "source_type", "ar_ap", "source_id", id, "lines",
                        java.util.List.of(Map.of("fee_type", "other", "description", "已登记商户费用", "amount_cent", amount))))));
    }

    @Test
    void manualStatementUsesApprovedDatesWithoutCreatingAnotherSchedule() throws Exception {
        terms("turnover_only");
        manual(month);
        String id = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE merchant_id=? AND source_type='turnover_rent'", String.class, bar);
        var response = merchantBill(id, 10000).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(200);
        var data = json.readTree(response.getContentAsByteArray()).path("data");
        assertThat(data.path("bill_period_start").asText()).isEqualTo(month.atDay(1).toString());
        assertThat(data.path("bill_period_end").asText()).isEqualTo(month.atEndOfMonth().toString());
        assertThat(data.path("due_date").asText()).isEqualTo(jdbc.queryForObject(
                "SELECT scheduled_due_date::text FROM internal_payable_schedules WHERE ar_ap_item_id=?", String.class, id));
    }

    @Test
    void materialIsBookedWithoutRulesAndManuallyIssuingEarlyIsRejected() throws Exception {
        jdbc.update("UPDATE internal_pay_day_rules SET project_id=? WHERE project_id=? AND route='merchant_fee'", "other_" + key, project);
        var item = accounting.postWorkOrderMaterial("order_" + key, "商户设备维修用料", bar, project, 1200);
        assertThat(item.accountingPeriod()).isEqualTo(YearMonth.from(today).toString());
        assertThat(item.dueDate()).isNull();
        var response = merchantBill(item.id(), 1200).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(409);
        assertThat(json.readTree(response.getContentAsByteArray()).path("detail_code").asText()).isEqualTo("MERCHANT_FEE_NOT_ISSUED");
        LocalDate issue = today.plusMonths(1).withDayOfMonth(3);
        var at = issue.atTime(18,0).atZone(LocalZone.ID).toInstant();
        postings.issueDue(at);
        assertThat(postings.terms(item.id())).isNull();
        jdbc.update("UPDATE internal_pay_day_rules SET project_id=? WHERE project_id=? AND route='merchant_fee'", project, "other_" + key);
        postings.issueDue(at.minus(1, java.time.temporal.ChronoUnit.DAYS));
        assertThat(postings.terms(item.id())).isNull();
        postings.issueDue(at);
        postings.issueDue(at);
        expectSchedule("work_order_material", YearMonth.from(today), 1200, "merchant_fee");
    }

    @Test
    void manualChargeAndCrossPeriodReversalIgnoreTheSubmittedDueDate() throws Exception {
        terms("turnover_only");
        manual(month);
        YearMonth next = month.plusMonths(1);
        sale(next);
        // 每个抽成版本对应一笔应收。本月改 20%，跨期退货仍用上月原 10% 冲正。
        jdbc.update("UPDATE turnover_rent_rules SET effective_to=? WHERE id=?", month.atEndOfMonth(), rule);
        jdbc.update("""
                INSERT INTO turnover_rent_rules(id,contract_id,merchant_id,rule_name,rate_bps,min_amount_cent,effective_from,status,is_draft)
                VALUES(?,?,?,'第二个月的抽成',2000,0,?,'active',false)
                """, rule + "_next", contract, bar, next.atDay(1));
        Timestamp at = Timestamp.from(next.atDay(12).atTime(18, 0).atZone(LocalZone.ID).toInstant());
        String original = "sale_" + month + key;
        jdbc.update("UPDATE bar_bills SET payable_amount_cent=80000 WHERE id=?", original);
        jdbc.update("""
                INSERT INTO bar_bill_adjustments(id,bill_id,adjustment_type,amount_cent,before_payable_amount_cent,after_payable_amount_cent,
                            reason,requested_by_user_id,approval_required,status,idempotency_key,created_at,refunded_at)
                VALUES(?,?,'refund',20000,100000,80000,'次月退货',?,true,'applied',?,?,?)
                """, key, original, "finance_633_" + key, key, at, at);
        jdbc.update("INSERT INTO bar_payroll_refund_lines(id,adjustment_id,collection_bill_id,source_bill_id,component_type,amount_cent) "
                + "VALUES(?,?,?,?,'goods',20000)", key, key, original, original);
        manual(next);
        manual(next);
        expectSchedule("turnover_rent_reversal", next, 2000, "turnover_rent");
        expectSchedule("turnover_rent", month, 10000, "turnover_rent");
        expectSchedule("turnover_rent", next, 20000, "turnover_rent");
    }
}
