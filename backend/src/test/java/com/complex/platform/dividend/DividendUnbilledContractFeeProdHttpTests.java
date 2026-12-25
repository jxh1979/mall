package com.complex.platform.dividend;

// 文件版本：V0.05

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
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
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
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
 * 第 1201 条：退回商户的费用冲退成那个月，没冲先不出单；第 1207 条：按单价收的物业费能出没出、出了没挂先不出单（物业费出账走真实接口，收款与退款直插）。
 * 第 1263 条：约定独表实费代收的店，能源费没抄、没登记、没核结、没挂先不出单（核结走真实接口，表计、读数与供能费用直插）。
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
    private static final long SALES = 1_000_000L;
    private static final YearMonth SEPTEMBER = YearMonth.of(2025, 9);
    private static final YearMonth OCTOBER = YearMonth.of(2025, 10);
    private static final YearMonth NOVEMBER = YearMonth.of(2025, 11);
    private static final YearMonth DECEMBER = YearMonth.of(2025, 12);
    private static final String WAIT_OCTOBER = "本期 2025-10 的合同租金、物业费、能源费、停车抵免券成本、退回的费用尚未出账或尚未自动挂接，"
            + "请出账并在「商户费用台账」自动挂接后再出正式单";

    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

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
    private final String meter = "duf_em_" + s;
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
                "finance.dividend.manage", "finance.dividend.view", "finance.merchant_expense.manage", "finance.property_fee.manage",
                "energy.reading.manage", "evidence.attachment.create");
    }

    @Test
    void officialStatementWaitsUntilTheMonthsRentIsBilledAndAttachedThenDeductsIt() throws Exception {
        dividendPlan("monthly");
        feePlan(OCTOBER, "rent");
        feePlan(OCTOBER, "parking_monthly");
        jdbc.update("INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,fee_type,amount_cent,created_at,planned_at,"
                + "voided_at,void_reason) VALUES(?,?,?,?,?,'rent',100,now(),now(),now(),'换约重排')",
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
        leasedAtRate(2_500L, "100");
        refund(received("contract_rent", 50_000L), 10_000L, "2025-10-20T04:00:00Z");
        energyByMeter(OCTOBER.atDay(1));
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atEndOfMonth(), OCTOBER.atEndOfMonth());

        JsonNode preview = compute("preview", OCTOBER.toString());
        assertThat(preview.path("computed")).as(preview.toString()).hasSize(1);
    }

    /** 半年方案、10 月 10 日退租：等 10 月租金，不等 11、12 月计划（退租终审时才作废，而终审要先等这张分红单）。 */
    @Test
    void closedBarWaitsOnlyForMonthsUpToItsClosingDay() throws Exception {
        dividendPlan("semiannual");
        LocalDate closed = OCTOBER.atDay(10);
        for (YearMonth month = OCTOBER; month.getYear() == 2025; month = month.plusMonths(1)) {
            feePlan(month, "rent");
        }
        closeOn(closed);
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

    /** 11 月租金 10,000 元已收已挂、11 月正式单已批准，12 月 20 日退成 2,000 元：只冲 12 月的租金（净利润 12,000 元、主理人 4,800 元），11 月一字不变。 */
    @Test
    void rentRefundedAfterItsMonthIsClosedReducesTheMonthTheRefundSucceeded() throws Exception {
        dividendPlan("monthly");
        for (YearMonth month : List.of(NOVEMBER, DECEMBER)) {
            feePlan(contract, month, "rent", 1_000_000L);
            sales(month, 2_000_000L);
            markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        }
        issue(NOVEMBER);
        attach(NOVEMBER);
        JsonNode closed = compute("official", NOVEMBER.toString()).at("/computed/0");
        assertThat(closed.path("net_profit_cent").asLong()).as(closed.toString()).isEqualTo(1_000_000L);
        jdbc.update("UPDATE dividend_statements SET status='approved' WHERE id=?", closed.path("id").asText());
        List<Map<String, Object>> november = expenses(NOVEMBER);

        refund(paid(rentItem(NOVEMBER)), 200_000L, "2025-12-20T04:00:00Z");
        issue(DECEMBER);
        attach(NOVEMBER);
        attach(DECEMBER);

        assertThat(expenses(DECEMBER)).as("12 月租金 10,000 元，冲减 2,000 元").extracting(row -> row.get("expense_type"), row -> row.get("amount_cent"))
                .containsExactly(tuple("rent_allocation", 1_000_000L), tuple("rent_allocation", -200_000L));
        assertThat(expenses(NOVEMBER)).isEqualTo(november);
        JsonNode issued = compute("official", DECEMBER.toString());
        assertThat(issued.at("/computed/0/net_profit_cent").asLong()).as(issued.toString()).isEqualTo(1_200_000L);
        assertThat(issued.at("/computed/0/principal_gross_cent").asLong()).isEqualTo(480_000L);
        assertThat(jdbc.queryForMap("SELECT status, net_profit_cent FROM dividend_statements WHERE id=?", closed.path("id").asText()))
                .isEqualTo(Map.of("status", "approved", "net_profit_cent", 1_000_000L));
    }

    /** 9 月租金 500 元在 10 月 20 日退 100 元：办理中不拦；办成没冲先不出 10 月单；自动挂接后 10 月租金扣 500－100＝400 元，主理人比没冲多分 40 元。 */
    @Test
    void officialStatementWaitsUntilTheMonthsRefundsAreDeducted() throws Exception {
        dividendPlan("monthly");
        feePlan(SEPTEMBER, "rent");
        feePlan(OCTOBER, "rent");
        sales(OCTOBER, SALES);
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), OCTOBER.atEndOfMonth());
        issueOctober();
        attach(SEPTEMBER);
        attachOctober();
        String refund = refund(paid(rentItem(SEPTEMBER)), 10_000L, null);
        assertProfit(compute("official", OCTOBER.toString()), 950_000L, 380_000L);

        jdbc.update("UPDATE finance_refunds SET status='success', succeeded_at=TIMESTAMPTZ '2025-10-20 12:00:00+08' WHERE id=?", refund);
        assertWaitsForOctober("退成没冲");

        attachOctober();
        assertProfit(compute("official", OCTOBER.toString()), 960_000L, 384_000L);
    }

    /** 北京时间 11 月 1 日 05:00 办成的还在 10 月 31 日这个营业日里：拦 10 月，不拦 11 月；挂进 10 月。 */
    @Test
    void refundSucceededBeforeTheBusinessDayCutoffBelongsToThePreviousMonth() throws Exception {
        dividendPlan("monthly");
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), NOVEMBER.atEndOfMonth());
        refund(received("energy_fee", 50_000L), 10_000L, "2025-10-31T21:00:00Z");

        assertWaitsForOctober("11 月 1 日 05:00 退成");
        assertThat(compute("official", NOVEMBER.toString()).path("computed")).hasSize(1);

        attach(NOVEMBER);
        assertThat(expenses(NOVEMBER)).isEmpty();
        attachOctober();
        assertThat(expenses(OCTOBER)).extracting(row -> row.get("expense_type"), row -> row.get("amount_cent")).containsExactly(tuple("energy", -10_000L));
        assertThat(compute("official", OCTOBER.toString()).path("computed")).hasSize(1);
    }

    /**
     * 每平米 25 元、100 平米，10 月物业费 2,500 元，店里另有 10,000 元净利润：没出账、出了没挂都不出单；挂接后扣 2,500 元，主理人 3,000 元。
     * 9 月那笔在 10 月退成 200 元，没冲又先不出，冲后物业费按 2,300 元扣。
     */
    @Test
    void officialStatementWaitsUntilThePropertyFeeByRateIsBilledAndAttached() throws Exception {
        dividendPlan("monthly");
        leasedAtRate(2_500L, "100");
        sales(OCTOBER, SALES);
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), OCTOBER.atEndOfMonth());
        assertWaitsForOctober("没出账");

        assertThat(billPropertyFee(OCTOBER).at("/0/amount_cent").asLong()).isEqualTo(250_000L);
        assertWaitsForOctober("出了没挂");

        attachOctober();
        assertProfit(compute("official", OCTOBER.toString()), 750_000L, 300_000L);

        refund(paid(billPropertyFee(SEPTEMBER).at("/0/ar_ap_item_id").asText()), 20_000L, "2025-10-20T04:00:00Z");
        assertWaitsForOctober("退成没冲");
        attachOctober();
        assertProfit(compute("official", OCTOBER.toString()), 770_000L, 308_000L);
    }

    /** 出不了账的店不能因为等物业费被卡死，照出单、不扣物业费。 */
    @ParameterizedTest(name = "{0}")
    @CsvSource(nullValues = "-", value = {
            "没配单价, -, 100, 2026-06-30", "单价是 0, 0, 100, 2026-06-30", "合同没登记面积, 2500, -, 2026-06-30",
            "面积登记为 0, 2500, 0, 2026-06-30", "当月不在租, 2500, 100, 2025-09-30"})
    void shopsThatCannotBeBilledForPropertyFeeAreNotHeldUp(String why, Long rateCent, String area, LocalDate leaseEnd) throws Exception {
        dividendPlan("monthly");
        leasedAtRate(rateCent, area);
        jdbc.update("UPDATE contracts SET expiry_date=? WHERE id=?", leaseEnd, contract);
        sales(OCTOBER, SALES);
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), OCTOBER.atEndOfMonth());

        assertProfit(compute("official", OCTOBER.toString()), SALES, 400_000L);
    }

    /** 1206-R2：物业费只有按单价出的这一路，挂接结果里不再有合同物业费那一项。 */
    @Test
    void propertyFeeIsAttachedOnceFromTheBillByRate() throws Exception {
        leasedAtRate(2_500L, "50");
        assertThat(billPropertyFee(OCTOBER).at("/0/amount_cent").asLong()).isEqualTo(125_000L);

        JsonNode result = attach(OCTOBER);
        assertThat(result.path("property_inserted").asInt()).as(result.toString()).isEqualTo(1);
        assertThat(result.has("contract_property_inserted")).as(result.toString()).isFalse();
        assertThat(expenses(OCTOBER)).singleElement().satisfies(row -> assertThat(row).containsEntry("expense_type", "property_fee")
                .containsEntry("amount_cent", 125_000L));
    }

    /** 半年方案、10 月 10 日关店：只等 10 月的物业费，退租后按 10 天收 806.45 元；租约还没了结也不等 11、12 月。 */
    @Test
    void closedBarWaitsOnlyForThePropertyFeeOfItsClosingMonth() throws Exception {
        dividendPlan("semiannual");
        leasedAtRate(2_500L, "100");
        LocalDate closed = OCTOBER.atDay(10);
        jdbc.update("UPDATE contracts SET effective_date=? WHERE id=?", OCTOBER.atDay(1), contract);
        closeOn(closed);
        markRangeFinal(jdbc, "bar", bar, LocalDate.of(2025, 7, 1), closed);
        assertThat(compute("official", "2025-H2").at("/skipped/0/reason").asText()).isEqualTo(WAIT_OCTOBER);

        jdbc.update("INSERT INTO contract_changes(id,contract_id,change_type,payload,approval_status) VALUES(?,?,'move_out',"
                + "jsonb_build_object('moveOutDate',?::text),'approved')", "duf_exit_" + s, contract, closed.toString());
        assertThat(billPropertyFee(OCTOBER).at("/0/amount_cent").asLong()).isEqualTo(80_645L);
        attachOctober();
        JsonNode issued = compute("official", "2025-H2");
        assertThat(issued.at("/computed/0/net_profit_cent").asLong()).as(issued.toString()).isEqualTo(-80_645L);
    }

    /**
     * 约定独表实费代收的店，10 月能源费 1,200 元：没抄表、抄了没登记供能费用、登记了没核结、核结了没挂，四步都先不出单；
     * 挂接后净利润 10,000 元减成 8,800 元，主理人 4,000 元减成 3,520 元。
     */
    @Test
    void officialStatementWaitsUntilTheMonthsEnergyFeeIsReadChargedSettledAndAttached() throws Exception {
        dividendPlan("monthly");
        energyByMeter(OCTOBER.atDay(1));
        sales(OCTOBER, SALES);
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), OCTOBER.atEndOfMonth());
        assertWaitsForOctober("没抄表");

        readMeter(OCTOBER.atDay(31));
        assertWaitsForOctober("抄了没登记");

        energyCharge(120_000L);
        assertWaitsForOctober("登记没核结");

        assertThat(settleEnergy().at("/0/amount_cent").asLong()).isEqualTo(120_000L);
        assertWaitsForOctober("核结没挂");

        attachOctober();
        assertProfit(compute("official", OCTOBER.toString()), 880_000L, 352_000L);
    }

    /** 10 月没有能源费可出的店不等：照出单、不扣能源费。漏抄的那个月用量算在 11 月那次读数里。 */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"没约定代收", "没有表", "11 月才装表", "9 月底已停用", "0 元核结", "10 月漏抄、11 月已抄"})
    void shopsWithNoEnergyFeeLeftToBillAreNotHeldUp(String why) throws Exception {
        dividendPlan("monthly");
        energyByMeter(switch (why) {
            case "11 月才装表" -> NOVEMBER.atDay(5);
            case "9 月底已停用" -> SEPTEMBER.atDay(1);
            default -> OCTOBER.atDay(1);
        });
        switch (why) {
            case "没约定代收" -> jdbc.update("UPDATE contracts SET energy_fee_basis='none' WHERE id=?", contract);
            case "没有表" -> jdbc.update("UPDATE energy_meters SET merchant_id=NULL, gather_object='public_area' WHERE id=?", meter);
            case "9 月底已停用" -> {
                readMeter(SEPTEMBER.atDay(30));
                jdbc.update("INSERT INTO energy_meter_retirements(meter_id,terminal_reading_id,retired_at) SELECT meter_id,id,read_at"
                        + " FROM energy_meter_readings WHERE meter_id=?", meter);
                jdbc.update("UPDATE energy_meters SET active=FALSE WHERE id=?", meter);
            }
            case "0 元核结" -> {
                readMeter(OCTOBER.atDay(31));
                energyCharge(0L);
                assertThat(settleEnergy()).isEmpty();
            }
            case "10 月漏抄、11 月已抄" -> readMeter(NOVEMBER.atDay(30));
            default -> { }
        }
        sales(OCTOBER, SALES);
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), OCTOBER.atEndOfMonth());

        assertProfit(compute("official", OCTOBER.toString()), SALES, 400_000L);
    }

    /** 半年方案、10 月 10 日关店：只等 10 月的能源费，11、12 月没抄表也不等。 */
    @Test
    void closedBarWaitsOnlyForTheEnergyFeeOfItsClosingMonth() throws Exception {
        dividendPlan("semiannual");
        energyByMeter(OCTOBER.atDay(1));
        LocalDate closed = OCTOBER.atDay(10);
        closeOn(closed);
        markRangeFinal(jdbc, "bar", bar, LocalDate.of(2025, 7, 1), closed);
        assertThat(compute("official", "2025-H2").at("/skipped/0/reason").asText()).isEqualTo(WAIT_OCTOBER);

        readMeter(closed);
        energyCharge(120_000L);
        settleEnergy();
        attachOctober();
        JsonNode issued = compute("official", "2025-H2");
        assertThat(issued.at("/computed/0/net_profit_cent").asLong()).as(issued.toString()).isEqualTo(-120_000L);
    }

    private void assertWaitsForOctober(String why) throws Exception {
        JsonNode waiting = compute("official", OCTOBER.toString());
        assertThat(waiting.path("computed")).as(why + "：" + waiting).isEmpty();
        assertThat(waiting.at("/skipped/0/reason").asText()).as(why).isEqualTo(WAIT_OCTOBER);
    }

    private static void assertProfit(JsonNode issued, long netCent, long principalCent) {
        assertThat(issued.path("computed")).as(issued.toString()).hasSize(1);
        assertThat(issued.at("/computed/0/net_profit_cent").asLong()).as("净利润").isEqualTo(netCent);
        assertThat(issued.at("/computed/0/principal_gross_cent").asLong()).as("主理人 40%").isEqualTo(principalCent);
    }

    private void closeOn(LocalDate closed) {
        jdbc.update("INSERT INTO dividend_closeouts(id,merchant_id,closed_business_date,reason,status,created_by)"
                + " VALUES(?,?,?,'退租关店','open',?)", "duf_close_" + s, bar, closed, "usr_duf_" + s);
    }

    /** 合同约定独表实费代收，店里一只电表当天启用、表底 100。 */
    private void energyByMeter(LocalDate opened) {
        jdbc.update("UPDATE contracts SET energy_fee_basis='by_contract' WHERE id=?", contract);
        jdbc.update("INSERT INTO energy_meters(id,name,meter_type,gather_object,merchant_id,project_id,read_mode)"
                + " VALUES(?,'分红等能源费电表','electricity','merchant',?,?,'manual')", meter, bar, project);
        jdbc.update("INSERT INTO energy_meter_openings(meter_id,initial_value,initial_at,recorded_by,note,attachment_ids)"
                + " VALUES(?,100,?,?,'现场启用表底','[\"duf_opening\"]'::jsonb)", meter, noon(opened), "usr_duf_" + s);
    }

    /** 当天中午抄到 150，已审核。 */
    private void readMeter(LocalDate day) {
        jdbc.update("INSERT INTO energy_meter_readings(id,meter_id,period,reading_value,prev_reading_value,consumption,status,read_mode,reader_id,read_at,"
                + "reviewed_by,reviewed_at) VALUES(?,?,?,150,100,50,'reviewed','manual',?,?,'usr_duf_reviewer',now())", "duf_er_" + s, meter,
                YearMonth.from(day).toString(), "usr_duf_" + s, noon(day));
    }

    /** 按 10 月读数登记的供能单位账单，凭证真实上传。 */
    private void energyCharge(long cent) throws Exception {
        String bill = json.readTree(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "供能单位账单.png", "image/png", PNG)).param("business_type", "energy_meter")
                .param("business_id", meter).with(finance)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).at("/data/id").asText();
        jdbc.update("INSERT INTO energy_actual_charges(id,contract_id,meter_id,merchant_id,project_id,period,amount_cent,due_date,supplier_bill_reference,"
                + "attachment_ids,reading_ids,consumption,recorded_by,created_at) VALUES(?,?,?,?,?,?,?,DATE '2025-11-20','供能单位 10 月账单',"
                + "jsonb_build_array(?::text),jsonb_build_array(?::text),50,?,now())", "duf_eac_" + s, contract, meter, bar, project, OCTOBER.toString(), cent,
                bill, "duf_er_" + s, "usr_duf_" + s);
    }

    private JsonNode settleEnergy() throws Exception {
        return ok(post("/api/v1/energy/settlements/energy-fee"), Map.of("idempotency_key", "duf-energy-" + s, "period", OCTOBER.toString()));
    }

    private static Timestamp noon(LocalDate day) {
        return Timestamp.from(day.atTime(12, 0).atZone(LocalZone.ID).toInstant());
    }

    /** 综合体物业费单价（空＝没配）与本合同的计租面积（空＝没登记）。 */
    private void leasedAtRate(Long rateCent, String area) {
        if (rateCent != null) {
            jdbc.update("INSERT INTO property_fee_rates(id,project_id,rate_per_square_meter_cent,status,created_at,updated_at)"
                    + " VALUES(?,?,?,'active',now(),now())", "duf_rate_" + s, project, rateCent);
        }
        if (area != null) {
            jdbc.update("UPDATE contracts SET rent_terms=rent_terms||jsonb_build_object('resolvedAreaSqm',?::numeric) WHERE id=?", area, contract);
        }
    }

    private JsonNode billPropertyFee(YearMonth month) throws Exception {
        return ok(post("/api/v1/finance/property-fee/bills"), Map.of("idempotency_key", "duf-pf-" + (++seq) + "-" + s, "project_id", project,
                "period", month.toString(), "merchant_ids", List.of(bar)));
    }

    /** 店里这个月 15 日收的一笔现金账。 */
    private void sales(YearMonth month, long cent) {
        String k = month + "_" + s;
        Timestamp at = Timestamp.from(month.atDay(15).atTime(21, 0).atZone(LocalZone.ID).toInstant());
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at)"
                + " VALUES(?,?,'分红等费用卡座区','unit','active',now(),now())", "duf_space_" + k, project);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,space_id,table_code,table_name,table_type,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,'分红等费用桌','card_seat','active',now(),now())", "duf_tbl_" + k, bar, bar, "duf_space_" + k, "T" + month);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,created_at,updated_at,paid_at)"
                + " VALUES(?,?,?,?,'staff','completed',?,?,?,?)", "duf_ord_" + k, bar, bar, "duf_tbl_" + k, cent, at, at, at);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,payable_amount_cent,paid_amount_cent,"
                + "payment_status,settlement_status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,'paid','settled',?,?)", "duf_bill_" + k, "DUF" + k,
                "duf_ord_" + k, bar, bar, "duf_tbl_" + k, cent, cent, cent, at, at);
        jdbc.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,cashier_staff_id,settlement_amount_cent,merchant_id,settled_at)"
                + " VALUES(?,?,'cash','usr_duf_cashier',?,?,?)", "duf_bs_" + k, "duf_bill_" + k, cent, bar, at);
    }

    /** 9 月一笔已收的费用应收，返回收款编号。 */
    private String received(String sourceType, long cent) {
        String id = "duf_ar_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,unpaid_amount_cent,"
                + "currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id) VALUES(?,?,'receivable',?,?,?,?,0,?,"
                + "'CNY',DATE '2025-10-15',?,'pending_collection',now(),now(),?,?)", id, "DUFAR" + seq + s, bar, sourceType, id, cent, cent,
                SEPTEMBER.toString(), bar, project);
        return paid(id);
    }

    private String rentItem(YearMonth month) {
        return jdbc.queryForObject("SELECT ar_ap_item_id FROM contract_rent_bills WHERE contract_id=? AND period=?", String.class, contract, month.toString());
    }

    /** 整笔收清，返回收款编号。 */
    private String paid(String item) {
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent=amount_cent, unpaid_amount_cent=0, status='paid' WHERE id=?", item);
        jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,created_at)"
                + " SELECT 'duf_pay_'||?,id,amount_cent,'bank_transfer',TIMESTAMPTZ '2025-10-10 12:00:00+08',now() FROM ar_ap_items WHERE id=?",
                ++seq + "_" + s, item);
        return "duf_pay_" + seq + "_" + s;
    }

    /** 原路退款；没有办成时刻的是办理中。 */
    private String refund(String payment, long cent, String succeededAt) {
        String id = "duf_rf_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO finance_refunds(id,target_id,refund_amount_cent,refund_channel,refund_direction,reason,status,project_id,source_type,"
                + "requested_by,created_at,updated_at,succeeded_at) VALUES(?,?,?,'bank_transfer','original','多收退回',?,?,'ar_ap_payment','usr_duf_req',"
                + "now(),now(),?)", id, payment, cent, succeededAt == null ? "processing" : "success", project,
                succeededAt == null ? null : Timestamp.from(Instant.parse(succeededAt)));
        return id;
    }

    private List<Map<String, Object>> expenses(YearMonth month) {
        return jdbc.queryForList("SELECT * FROM merchant_expense_entries WHERE merchant_id=? AND period=? ORDER BY amount_cent DESC", bar, month.toString());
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
        feePlan(contractId, month, feeType, RENT);
    }

    private void feePlan(String contractId, YearMonth month, String feeType, long cent) {
        jdbc.update("INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,fee_type,amount_cent,created_at,planned_at)"
                + " VALUES(?,?,?,?,?,?,?,now(),now())", "duf_" + feeType + "_" + month + "_" + contractId.substring(4), contractId, bar, project, month.toString(),
                feeType, cent);
    }

    private void issueOctober() {
        issue(OCTOBER);
    }

    /** 次月 3 日出这个月的合同费用。 */
    private void issue(YearMonth month) {
        feePlans.issueDue(month.plusMonths(1).atDay(3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
    }

    private void attachOctober() throws Exception {
        attach(OCTOBER);
    }

    private JsonNode attach(YearMonth month) throws Exception {
        return ok(post("/api/v1/finance/merchant-expenses/sync-auto"), Map.of("idempotency_key", "duf-sync-" + (++seq) + "-" + s, "period", month.toString()));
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
