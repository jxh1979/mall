package com.complex.platform.dividend;

// 文件版本：V0.02

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.LocalZone;
import com.complex.platform.contract.ContractFeePlans;
import com.complex.platform.contract.ContractRepository;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 800 条、第 1112 条：本期合同租金、物业费、停车抵免券成本没出账或没自动挂接进费用台账时不出正式分红单（停车成本的扣减见 ParkingCreditExpenseProdHttpTests）；已登记关店的只等到关店日所在月，
 * 免得分红等以后月份的账、关停结算又等分红。分红与自动挂接走真实接口，合同、计划与五类最终标记为夹具直插。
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
class DividendUnbilledContractFeeProdHttpTests {

    private static final long RENT = 50_000L;
    private static final YearMonth OCTOBER = YearMonth.of(2025, 10);
    private static final String WAIT_OCTOBER = "本期 2025-10 的合同租金、物业费、停车抵免券成本尚未出账或尚未自动挂接，"
            + "请出账并在「商户费用台账」自动挂接后再出正式单";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private ContractFeePlans feePlans;
    @Autowired private ContractRepository contracts;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "duf_prj_" + s;
    private final String bar = "duf_bar_" + s;
    private final String contract = "duf_contract_" + s;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        MerchantFeeScheduleFixture.seed(jdbc, project);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2025, 11, 1), LocalDate.of(2026, 1, 31));
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','分红等租金综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,'分红等租金酒吧','bar','active',?,DATE '2020-01-01',now())", bar, project);
        jdbc.update("""
                INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,
                            lifecycle_status,project_id,rent_terms,created_at,updated_at)
                VALUES(?,?,'subj','subj',DATE '2025-07-01',DATE '2026-06-30','effective',?,'{"baseRentCent":50000}'::jsonb,now(),now())
                """, contract, bar, project);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        finance = new WebLoginFixture(mockMvc, jdbc).staff("usr_duf_" + s, "staff", project, null,
                "finance.dividend.manage", "finance.dividend.view", "finance.merchant_expense.manage");
    }

    @Test
    void officialStatementWaitsUntilTheMonthsRentIsBilledAndAttachedThenDeductsIt() throws Exception {
        dividendPlan("monthly");
        feePlan(OCTOBER, "rent");
        feePlan(OCTOBER, "parking_monthly");
        jdbc.update("INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,fee_type,amount_cent,created_at,planned_at,"
                + "voided_at,void_reason) VALUES(?,?,?,?,?,'property_fee',100,now(),now(),now(),'换约重排')",
                "duf_void_" + s, contract, bar, project, OCTOBER.toString());
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), OCTOBER.atEndOfMonth());

        JsonNode waiting = compute("official", OCTOBER.toString());
        assertThat(waiting.path("computed")).as(waiting.toString()).isEmpty();
        assertThat(waiting.at("/skipped/0/reason").asText()).isEqualTo(WAIT_OCTOBER);

        issueOctober();
        jdbc.update("UPDATE contracts SET lifecycle_status='terminated' WHERE id=?", contract); // 多份租约先退一份，已出账的照样要挂接
        JsonNode unattached = compute("official", OCTOBER.toString());
        assertThat(unattached.path("computed")).as("已出账、没挂接：" + unattached).isEmpty();
        assertThat(unattached.at("/skipped/0/reason").asText()).isEqualTo(WAIT_OCTOBER);

        // 车位月租不进费用台账，不拦。
        attachOctober();
        JsonNode issued = compute("official", OCTOBER.toString());
        assertRentDeducted(issued);
    }

    /**
     * 两份租约先退一份：甲的 10 月租金出账并挂接后才终审红冲。费用台账里的原行没冲掉就出单，会照扣这笔已经不用付的租金。
     * 再自动挂接一次，或财务已在台账红字冲销原行，都能出单，且只扣留下那份。
     */
    @ParameterizedTest(name = "财务手工冲销={0}")
    @ValueSource(booleans = {false, true})
    void rentReversedAfterAttachingIsClearedFromTheLedgerBeforeTheOfficialStatement(boolean reversedByFinance) throws Exception {
        dividendPlan("monthly");
        String staying = "duf_staying_" + s;
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,lifecycle_status,"
                + "project_id,rent_terms,created_at,updated_at) SELECT ?,merchant_id,contract_subject_id,settlement_subject_id,effective_date,"
                + "expiry_date,lifecycle_status,project_id,rent_terms,now(),now() FROM contracts WHERE id=?", staying, contract);
        feePlan(contract, OCTOBER, "rent");
        feePlan(staying, OCTOBER, "rent");
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), OCTOBER.atEndOfMonth());
        issueOctober();
        attachOctober();
        assertThat(contracts.voidUnpaidRentBills(List.of(contract), OCTOBER.toString(), List.of("rent"), "退租结算办结")).hasSize(1);

        JsonNode waiting = compute("official", OCTOBER.toString());
        assertThat(waiting.path("computed")).as("冲正行没挂接：" + waiting).isEmpty();
        assertThat(waiting.at("/skipped/0/reason").asText()).isEqualTo(WAIT_OCTOBER);

        if (reversedByFinance) {
            String entry = jdbc.queryForObject("SELECT e.id FROM merchant_expense_entries e JOIN contract_rent_bills b ON b.ar_ap_item_id=e.source_ref"
                    + " WHERE b.contract_id=?", String.class, contract);
            ok(post("/api/v1/finance/merchant-expenses/" + entry + "/reverse"), Map.of("idempotency_key", "duf-rev-" + s, "note", "甲租约退租，租金冲回"));
        } else {
            attachOctober();
        }
        assertRentDeducted(compute("official", OCTOBER.toString()));
    }

    /** 正式单已出，租金只扣一份。 */
    private void assertRentDeducted(JsonNode issued) throws Exception {
        assertThat(issued.path("computed")).as(issued.toString()).hasSize(1);
        JsonNode lines = json.readTree(mockMvc.perform(get("/api/v1/finance/dividends/statements/" + issued.at("/computed/0/id").asText())
                .with(finance)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).at("/data/lines");
        assertThat(lines).as("当月租金已扣").anySatisfy(line -> {
            assertThat(line.path("line_type").asText()).isEqualTo("expense_rent_allocation");
            assertThat(line.path("amount_cent").asLong()).isEqualTo(-RENT);
        });
    }

    @Test
    void monthlyPreviewDoesNotWait() throws Exception {
        dividendPlan("semiannual");
        feePlan(OCTOBER, "rent");
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,unpaid_amount_cent,"
                + "currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id) VALUES(?,?,'receivable',?,'parking_credit_cost',?,4000,0,4000,"
                + "'CNY',DATE '2025-12-15',?,'pending_collection',now(),now(),?,?)", "duf_pcc_" + s, "DUFPCC" + s, bar, "duf_pcc_" + s, OCTOBER.toString(), bar, project);
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atEndOfMonth(), OCTOBER.atEndOfMonth());

        JsonNode preview = compute("preview", OCTOBER.toString());
        assertThat(preview.path("computed")).as(preview.toString()).hasSize(1);
    }

    /** 半年方案、10 月 10 日退租：等 10 月物业费，不等 11、12 月计划（退租终审时才作废，而终审要先等这张分红单）。 */
    @Test
    void closedBarWaitsOnlyForMonthsUpToItsClosingDay() throws Exception {
        dividendPlan("semiannual");
        LocalDate closed = OCTOBER.atDay(10);
        for (YearMonth month = OCTOBER; month.getYear() == 2025; month = month.plusMonths(1)) {
            feePlan(month, "property_fee");
        }
        jdbc.update("INSERT INTO dividend_closeouts(id,merchant_id,closed_business_date,reason,status,created_by)"
                + " VALUES(?,?,?,'退租关店','open',?)", "duf_close_" + s, bar, closed, "usr_duf_" + s);
        markRangeFinal(jdbc, "bar", bar, LocalDate.of(2025, 7, 1), closed);

        JsonNode waiting = compute("official", "2025-H2");
        assertThat(waiting.at("/skipped/0/reason").asText()).as(waiting.toString()).isEqualTo(WAIT_OCTOBER);

        issueOctober();
        attachOctober();
        JsonNode issued = compute("official", "2025-H2");
        assertThat(issued.path("computed")).as(issued.toString()).hasSize(1);
        assertThat(jdbc.queryForList("SELECT period FROM contract_fee_plans WHERE contract_id=? AND voided_at IS NULL AND ar_ap_item_id IS NULL"
                + " ORDER BY period", String.class, contract)).as("出单时以后月份的计划仍在").containsExactly("2025-11", "2025-12");
    }

    private void dividendPlan(String periodType) {
        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,platform_share_bps,period_type,revenue_domains,"
                + "include_inventory_cost,status,payout_pay_slot,effective_from,reason,period_min_months,period_max_months,principal_type,"
                + "arrears_offset_enabled,platform_share_min_bps,platform_share_max_bps) VALUES(?,?,'usr_duf_principal',6000,?,'bar',TRUE,"
                + "'active',1,DATE '2000-01-01','工商登记持股比例',1,12,'individual',FALSE,5000,9000)", "duf_plan_" + s, bar, periodType);
    }

    private void feePlan(YearMonth month, String feeType) {
        feePlan(contract, month, feeType);
    }

    private void feePlan(String contractId, YearMonth month, String feeType) {
        jdbc.update("INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,fee_type,amount_cent,created_at,planned_at)"
                + " VALUES(?,?,?,?,?,?,?,now(),now())", "duf_" + feeType + "_" + month + "_" + contractId.substring(4), contractId, bar, project, month.toString(),
                feeType, RENT);
    }

    private void issueOctober() {
        feePlans.issueDue(LocalDate.of(2025, 11, 3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
    }

    private void attachOctober() throws Exception {
        ok(post("/api/v1/finance/merchant-expenses/sync-auto"), Map.of("idempotency_key", "duf-sync-" + (++seq) + "-" + s, "period", OCTOBER.toString()));
    }

    private JsonNode compute(String kind, String label) throws Exception {
        return ok(post("/api/v1/finance/dividends/statements/compute"), Map.of("idempotency_key", "duf-" + (++seq) + "-" + s,
                "period_label", label, "kind", kind, "merchant_id", bar));
    }

    private JsonNode ok(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        var response = mockMvc.perform(request.with(finance).contentType("application/json").content(json.writeValueAsBytes(body)))
                .andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
