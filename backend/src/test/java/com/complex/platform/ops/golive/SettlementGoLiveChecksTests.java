package com.complex.platform.ops.golive;

// 文件版本：V0.08

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.finance.FinanceFourFlowConfigService;
import com.complex.platform.settlement.InternalPayDayService;
import com.complex.platform.settlement.RevenueStreamAttributionRepository;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.TaxRateFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 1058 条 1058-R2：月底结账与发薪八项自动核对——没配时说出缺哪条钱路、哪家公司、哪家店、哪个人，配好后变完成；付账日、四流核对另证与业务报错一致。 */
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
class SettlementGoLiveChecksTests {

    private static final LocalDate TODAY = LocalDate.now(LocalZone.ID);
    private static final String NO_RENT_OWNER = "场地租金还没指定归哪家公司";
    private static final String NO_SUPPLY_OWNER = "中央餐饮供货货款还没指定归哪家公司";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private SettlementGoLiveChecks checks;
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PiiCipher pii;
    @Autowired private InternalPayDayService payDayService;
    @Autowired private RevenueStreamAttributionRepository attributions;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b200_prj_" + s;
    private final String company = "b200_com_" + s;
    private final String bar = "b200_bar_" + s;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex',?,'active',TIMESTAMPTZ '2026-01-01 00:00:00+08',now())", project, "上线核对综合体" + s);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at)"
                + " VALUES(?,'长沙项目公司','project_company','active',now(),now())", company);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
    }

    @Test
    void workingCalendars() {
        LocalDate until = LocalDate.of(GoLiveChecks.calendarYear(TODAY), 12, 31);
        jdbc.update("DELETE FROM ticket_points_calendar_days WHERE calendar_date >= ?", TODAY);
        InternalPayDayFixtures.allWorking(jdbc, TODAY, until.minusDays(2));
        String payroll = "算工资的日历还没有覆盖 " + TODAY.getYear() + " 年 " + TODAY.getMonthValue() + " 月和下个月的已确认版本";
        assertThat(missing("working_calendars")).containsExactly(
                "工作日与银行工作日日历从 " + until.minusDays(1) + " 起还没录入，要录到 " + until, payroll);

        InternalPayDayFixtures.allWorking(jdbc, until.minusDays(1), until);
        assertThat(missing("working_calendars")).containsExactly(payroll);
        jdbc.update("INSERT INTO staff_payroll_calendar_versions(id,project_id,version,start_date,end_date,days,source_basis,reason,status,created_by)"
                        + " VALUES(?,?,'V0.01',?,?,'[]','国家放假安排','上线核对','approved','b200')", "b200_cal_" + s, project,
                TODAY.withDayOfMonth(1), TODAY.withDayOfMonth(1).plusMonths(2).minusDays(1));
        assertThat(missing("working_calendars")).isEmpty();
    }

    /** 与业务报错一致：没配时商户费用出账、钱路排付账日真的报错，配好后业务能办、本项也变完成。 */
    @Test
    void payDaysAgreeWithTheBusinessErrors() {
        jdbc.update("UPDATE internal_pay_day_rules SET status = 'rejected' WHERE kind = 'route'");
        InternalPayDayFixtures.salary(jdbc, project, 10, LocalDate.of(2026, 1, 1));
        LocalDate period = TODAY.withDayOfMonth(1).minusMonths(1);
        refused("PAY_DAY_NOT_CONFIGURED", () -> payDayService.merchantStatementDate(false, project, period, Instant.now()));
        refused("PAY_DAY_NOT_CONFIGURED", () -> payDayService.schedule("parking_credit_cost", project, period, Instant.now()));
        List<String> before = missing("pay_days");
        assertThat(before).hasSize(1);
        assertThat(before.getFirst()).startsWith("这些钱还没定哪天出账、哪天付账：").contains("通票分账应付", "停车抵免成本", "商户费用汇总结算", "营业额抽成租金");
        assertThat(before.getFirst().split("、哪天付账：")[1].split("、")).hasSize(InternalPayDayService.ROUTES.size() + 2);

        for (String route : InternalPayDayService.ROUTES) {
            route(route, null);
        }
        assertThat(missing("pay_days")).containsExactly("这些钱还没定哪天出账、哪天付账：商户费用汇总结算、营业额抽成租金");
        route("merchant_fee", project);
        route("turnover_rent", project);
        InternalPayDayFixtures.allWorking(jdbc, period, TODAY.plusDays(90));
        assertThatCode(() -> payDayService.merchantStatementDate(false, project, period, Instant.now())).doesNotThrowAnyException();
        assertThatCode(() -> payDayService.schedule("parking_credit_cost", project, period, Instant.now())).doesNotThrowAnyException();
        assertThat(missing("pay_days")).isEmpty();
    }

    /** 1102-R4（规矩 112；BSM:1071 发薪日「按项目可配」）：与业务报错一致，只有本综合体已批准、已生效的发薪日才算定了。 */
    @Test
    void salaryDayMustBeApprovedAndInForceForThisComplex() {
        String undecided = "本综合体还没定发薪日";
        String ofProject = "UPDATE internal_pay_day_rules SET status = ?, effective_from = ? WHERE kind = 'salary' AND project_id = ?";
        assertThat(missing("pay_days")).contains(undecided);
        InternalPayDayFixtures.salary(jdbc, "b205_oth_" + s, 10, LocalDate.of(2026, 1, 1));
        assertThat(missing("pay_days")).as("只有别的综合体定了").contains(undecided);
        refused("PAY_DAY_NOT_CONFIGURED", () -> payDayService.salaryPayDay(project, YearMonth.from(TODAY), false, Instant.now()));

        InternalPayDayFixtures.salary(jdbc, project, 10, LocalDate.of(2026, 1, 1));
        jdbc.update(ofProject, "pending", LocalDate.of(2026, 1, 1), project);
        assertThat(missing("pay_days")).as("只提交没批").contains(undecided);
        jdbc.update(ofProject, "approved", TODAY.plusDays(1), project);
        assertThat(missing("pay_days")).as("批了还没到生效日").contains(undecided);

        jdbc.update(ofProject, "approved", LocalDate.of(2026, 1, 1), project);
        assertThat(missing("pay_days")).doesNotContain(undecided);
        assertThatCode(() -> payDayService.salaryPayDay(project, YearMonth.from(TODAY), false, Instant.now())).doesNotThrowAnyException();
    }

    @Test
    void pointsBilling() {
        jdbc.update("UPDATE ticket_points_billing_rules SET status = 'rejected'");
        assertThat(missing("points_billing")).containsExactly("还没有已批准、到本月已生效的积分月结出账日和异议期");

        jdbc.update("INSERT INTO ticket_points_billing_rules(id,version,effective_month,statement_day,objection_working_days,minimum_days,maximum_days,"
                + "pay_days,status,created_by,created_at) VALUES(?,?,DATE '2025-02-01',1,10,5,15,'{5,15,25}','approved','b200',now())", "b200_tpb_" + s, "B200-" + s);
        assertThat(missing("points_billing")).isEmpty();
    }

    /** 与业务报错一致：本月发生过的业务类型没配四流核对，封账真的报错，本项也列出这一类；配全后封账放行、本项变完成。 */
    @Test
    void fourFlowAgreesWithPeriodClose() throws Exception {
        jdbc.update("UPDATE finance_four_flow_config_versions SET status = 'rejected'");
        RequestPostProcessor finance = new WebLoginFixture(mvc, jdbc).staff("b200_fin_" + s, "staff", project, null, "finance.period_close.execute");
        markRangeFinal(jdbc, "project", project, LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28));
        jdbc.update("UPDATE finance_daily_closes SET status = 'locked' WHERE scope_id = ?", project);
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,status,created_at,updated_at,project_id)
                VALUES(?,?,'payable','b200_cp','bar_payroll_transfer',?,100,0,100,'CNY',DATE '2026-02-28','pending_payment',
                    TIMESTAMPTZ '2026-02-20 12:00:00+08',now(),?)""", "b200_ap_" + s, "b200_ap_" + s, "b200_ap_" + s, project);
        assertThat(close(finance, "1")).contains("PERIOD_CLOSE_FOUR_FLOW_CONFIG_MISSING").contains("酒吧报酬月结拨付");
        List<String> before = missing("four_flow");
        assertThat(before).hasSize(1);
        assertThat(before.getFirst()).startsWith("这些业务还没有已生效的四流核对配置：").contains("官方售票", "酒吧报酬月结拨付");

        fourFlow(FinanceFourFlowConfigService.TYPES.keySet().stream().filter(type -> !"bar_deposit".equals(type)));
        assertThat(missing("four_flow")).containsExactly("这些业务还没有已生效的四流核对配置：订台定金");
        jdbc.update("UPDATE finance_four_flow_config_versions SET status = 'rejected'");
        fourFlow(FinanceFourFlowConfigService.TYPES.keySet().stream());
        assertThat(missing("four_flow")).isEmpty();
        jdbc.update("INSERT INTO finance_four_flow_checks (project_id, period_month, type_key, item_no, item_name, method, result, note, checked_by, checked_at)"
                + " SELECT ?, DATE '2026-02-01', 'bar_payroll_transfer', n, '核对' || n, '方法' || n, 'passed', '', 'b200', now() FROM generate_series(1, 4) n", project);
        assertThat(close(finance, "2")).contains("\"period_month\":\"2026-02\"");
    }

    @Test
    void taxAndInvoice() {
        jdbc.update("UPDATE settlement_tax_configs SET status = 'inactive'");
        jdbc.update("UPDATE invoice_subject_rules SET status = 'inactive' WHERE source_key IN ('partner_voucher', 'amusement_domain_settlement')");
        merchant(bar, "夜色酒吧", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", company, bar);
        // 营销员归娱乐平台公司（通票收入归属主体）：酒吧每月拨付提成，这家公司要开人员报酬拨付的票。
        attribute("all_pass_ticket", company);

        assertThat(missing("tax_and_invoice")).containsExactly(NO_RENT_OWNER, NO_SUPPLY_OWNER, "「长沙项目公司」还没有这些税率：平台通票 / 门票综合服务费（增值税、文化事业建设费、附加税）、"
                        + "通票可分配池分账（增值税、文化事业建设费、附加税）、非散台服务费（增值税、文化事业建设费、附加税）、"
                        + "订台低消 / 二次消费 / 额外酒水（增值税、文化事业建设费、附加税）、停车费（增值税、文化事业建设费、附加税）、物业费（增值税、文化事业建设费、附加税）、"
                        + "放弃的储值卡余额（增值税、文化事业建设费、附加税）、人员报酬拨付（增值税、文化事业建设费、附加税）、全部收入（企业所得税）",
                "内部价券结算还没有已生效的开票规则", "游乐域内结算还没有已生效的开票规则");

        attribute("venue_rent", company);
        attribute("supply_goods", company);
        TaxRateFixture.platformDefaults(jdbc);
        jdbc.update("INSERT INTO invoice_subject_rules(id,source_key,income_type,invoice_item_name,tax_category,effective_from) VALUES(?,'partner_voucher','ticket',"
                + "'内部价券','服务费',DATE '2026-01-01'),(?,'amusement_domain_settlement','game','游乐收入','文化服务',DATE '2026-01-01')", "b200_i1_" + s, "b200_i2_" + s);
        // 1100-R3（BSM:521「各种税率与计税档位」「未填写上下限的参数不得上线」）：有这笔费用的税率还要有上下限，「没有这笔费用」的不要。
        assertThat(missing("tax_and_invoice")).containsExactly("「长沙项目公司」的这些税率还没定上限和下限：平台通票 / 门票综合服务费（增值税、文化事业建设费）、"
                + "通票可分配池分账（增值税）、非散台服务费（增值税、文化事业建设费）、订台低消 / 二次消费 / 额外酒水（增值税）、商业租赁 / 市集摊位（增值税）");
        jdbc.update("UPDATE settlement_tax_configs SET min_rate_bps = 0, max_rate_bps = 2000 WHERE status = 'active' AND applicable");
        assertThat(missing("tax_and_invoice")).isEmpty();
        jdbc.update("UPDATE settlement_tax_configs SET status = 'inactive' WHERE income_type = 'parking' AND tax_type = 'vat'");
        assertThat(missing("tax_and_invoice")).containsExactly("「长沙项目公司」还没有这些税率：停车费（增值税）");

        // 全国积分参数里的收款公司开积分发行费的票；没关联本综合体的不查，见上面几句。
        jdbc.update("UPDATE settlement_tax_configs SET status = 'inactive' WHERE income_type = 'points_issuance'");
        assertThat(missing("tax_and_invoice")).containsExactly("「长沙项目公司」还没有这些税率：停车费（增值税）");
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,version,payload,effective_at,published_at,status,created_by,created_at,approved_at)"
                + " VALUES(?,'national','V9.02',jsonb_build_object('receiverEntityId', ?::text),now() - interval '1 minute',now() - interval '2 minutes','approved',"
                + "'b200',now(),now() - interval '3 minutes')", "b200_nat_" + s, company);
        assertThat(missing("tax_and_invoice")).containsExactly(
                "「长沙项目公司」还没有这些税率：停车费（增值税）、积分发行费（增值税、文化事业建设费、附加税）");
    }

    /** 第 1110 条（BSM:1246 经销货款「计入销售主体自身收入」；ENUM:201）：有在册经销合同的销售公司要配经销货款的税率，没有合同或合同已终止的不要。 */
    @Test
    void sellingToDealersNeedsItsTaxRates() {
        jdbc.update("UPDATE settlement_tax_configs SET status = 'inactive'");
        TaxRateFixture.platformDefaults(jdbc);
        jdbc.update("UPDATE settlement_tax_configs SET status = 'inactive' WHERE income_type = 'dealer_goods'");
        assertThat(rateLines()).isEmpty();
        jdbc.update("INSERT INTO dealers(id, project_id, dealer_name, status) VALUES (?, ?, '经销商', 'approved')", "b200_dl_" + s, project);
        jdbc.update("INSERT INTO warehouses(id, project_id, warehouse_type, name, status) VALUES (?, ?, 'main', '中心仓', 'active')", "b200_wh_" + s, project);
        jdbc.update("INSERT INTO dealer_contracts(id, dealer_id, contract_no, sales_entity_id, central_warehouse_id, valid_from, valid_to)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2026-01-01', DATE '2099-12-31')", "b200_dc_" + s, "b200_dl_" + s, "b200_dc_" + s, company, "b200_wh_" + s);
        assertThat(rateLines()).containsExactly("「长沙项目公司」还没有这些税率：经销货款（增值税、文化事业建设费、附加税）");
        jdbc.update("UPDATE dealer_contracts SET status = 'terminated' WHERE id = ?", "b200_dc_" + s);
        assertThat(rateLines()).isEmpty();
    }

    /** 1100-R3：按业务算税同一先后（先看本公司自己的，再看平台默认）找到实际会用的那一版，逐家公司列。 */
    @Test
    void taxRatesNeedTheirBoundsCompanyByCompany() {
        jdbc.update("UPDATE settlement_tax_configs SET status = 'inactive'");
        TaxRateFixture.platformDefaults(jdbc);
        jdbc.update("UPDATE settlement_tax_configs SET applicable = TRUE, rate_bps = 2500 WHERE tax_type = 'corporate_income' AND status = 'active'");
        String canteen = "b200_can_" + s;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at)"
                + " VALUES(?,'长沙餐饮公司','management_company','active',now(),now())", canteen);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", canteen, project);
        String lacking = "的这些税率还没定上限和下限：全部收入（企业所得税）";
        assertThat(rateLines()).containsExactlyInAnyOrder("「长沙项目公司」" + lacking, "「长沙餐饮公司」" + lacking);

        ownIncomeTax(canteen, true, 1500, 500, 2500);
        assertThat(rateLines()).as("餐饮公司用自己那版，带着上下限").containsExactly("「长沙项目公司」" + lacking);
        ownIncomeTax(company, false, 0, null, null);
        assertThat(rateLines()).as("项目公司没有这笔费用").isEmpty();
    }

    private List<String> rateLines() {
        return missing("tax_and_invoice").stream().filter(line -> line.contains("税率")).toList();
    }

    private void ownIncomeTax(String entity, boolean applicable, int bps, Integer min, Integer max) {
        jdbc.update("INSERT INTO settlement_tax_configs(id,business_entity_id,income_type,tax_type,applicable,rate_bps,min_rate_bps,max_rate_bps,rounding_mode,"
                + "effective_from,status,is_draft,reason,updated_at) VALUES(?,?,'all','corporate_income',?,?,?,?,'HALF_UP',DATE '2026-01-01','active',FALSE,"
                + "'上线核对',now())", "b200_cit_" + System.nanoTime(), entity, applicable, bps, min, max);
    }

    /** 1091-R7（ENUM:230「场地租金归对应城市项目公司；中央餐饮供货货款归中央餐饮公司」）：没定归哪家公司的收入，既不进公司收入，也不会报缺税率。 */
    @Test
    void rentAndSupplyIncomeNeedAnOwningCompany() {
        jdbc.update("UPDATE settlement_tax_configs SET status = 'inactive'");
        Object repository = AopTestUtils.getUltimateTargetObject(attributions);
        boolean before = Boolean.TRUE.equals(ReflectionTestUtils.getField(repository, "failLoudOnMissing"));
        ReflectionTestUtils.setField(repository, "failLoudOnMissing", true);
        try {
            assertThat(missing("tax_and_invoice")).as("打开没配就拦的开关，照样逐条列得出").startsWith(NO_RENT_OWNER, NO_SUPPLY_OWNER)
                    .anyMatch(line -> line.startsWith("「长沙项目公司」还没有这些税率：") && !line.contains("商业租赁"));
        } finally {
            ReflectionTestUtils.setField(repository, "failLoudOnMissing", before);
        }

        attribute("venue_rent", null);
        assertThat(missing("tax_and_invoice")).as("归各商户自己＝没有公司收这笔钱").startsWith(NO_RENT_OWNER, NO_SUPPLY_OWNER);
        jdbc.update("DELETE FROM revenue_stream_attribution WHERE project_id = ?", project);
        attribute("venue_rent", company);
        assertThat(missing("tax_and_invoice")).doesNotContain(NO_RENT_OWNER).contains(NO_SUPPLY_OWNER)
                .anyMatch(line -> line.startsWith("「长沙项目公司」还没有这些税率：") && line.contains("商业租赁 / 市集摊位（增值税、文化事业建设费、附加税）"));
        attribute("supply_goods", company);
        assertThat(missing("tax_and_invoice")).doesNotContain(NO_RENT_OWNER, NO_SUPPLY_OWNER);
    }

    @Test
    void dividendPlans() {
        merchant(bar, "夜色酒吧", "bar");
        assertThat(missing("dividend_plans")).containsExactly("「夜色酒吧」还没有已生效的分红方案");

        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,effective_from,status) VALUES(?,?,'b200_own',DATE '2026-01-01','active')",
                "b200_dp_" + s, bar);
        assertThat(missing("dividend_plans")).containsExactly("「夜色酒吧」的分红方案没填付账日");
        jdbc.update("UPDATE dividend_plans SET payout_pay_slot = 1 WHERE merchant_id = ?", bar);
        assertThat(missing("dividend_plans")).isEmpty();

        // 自营、租赁、代运营的店没有主理人分红，不能让它们把这一项卡死；联营的照查。
        String second = "b200_ba2_" + s;
        merchant(second, "月色酒吧", "bar");
        for (String form : List.of("self_operated", "lease", "managed_operation")) {
            jdbc.update("UPDATE merchants SET cooperation_form = ? WHERE id = ?", form, second);
            assertThat(missing("dividend_plans")).as(form).isEmpty();
        }
        jdbc.update("UPDATE merchants SET cooperation_form = 'joint_operation' WHERE id = ?", second);
        assertThat(missing("dividend_plans")).containsExactly("「月色酒吧」还没有已生效的分红方案");
    }

    @Test
    void serviceFeeSplit() {
        merchant(bar, "夜色酒吧", "bar");
        // 经批准在本综合体经营、主项目不在这里的酒吧照样要查。
        jdbc.update("UPDATE merchants SET project_id = NULL WHERE id = ?", bar);
        jdbc.update("INSERT INTO merchant_projects(merchant_id,project_id) VALUES(?,?)", bar, project);
        allocation(TODAY.plusDays(10));
        assertThat(missing("service_fee_split")).containsExactly("「夜色酒吧」还没有已生效的服务费分配规则");

        // BSM:1077 散台与吧台位不收服务费：台位已经建好、又没有卡座类的店用不到分配规则。
        table("散台1", "loose_table");
        table("吧台1", "bar_counter");
        assertThat(missing("service_fee_split")).isEmpty();
        table("卡座1", "card_seat");
        assertThat(missing("service_fee_split")).containsExactly("「夜色酒吧」还没有已生效的服务费分配规则");

        allocation(TODAY.minusDays(10));
        assertThat(missing("service_fee_split")).isEmpty();
    }

    @Test
    void salaryPlans() {
        jdbc.update("UPDATE payroll_tax_versions SET status = 'rejected'");
        String user = "b200_usr_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,'active',now())", user, user, project);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,employment_status) VALUES(?,?,?,?,'approved','active','trial')",
                "b200_sta_" + s, project, user, pii.encrypt("张三"));
        assertThat(missing("salary_plans")).containsExactly("这些在职员工还没有覆盖本月的已批准薪资方案：「张三」", "还没有已批准的个税税表");

        jdbc.update("""
                INSERT INTO staff_payroll_scheme_versions(id,user_id,project_id,payer_company_id,version,effective_from,position_code,components,
                    worktime_terms,payment_basis,reason,status,created_by)
                VALUES(?,?,?,?,'V0.01',?,'waiter','[]','{}','月付','上线核对','approved','b200')""", "b200_sch_" + s, user, project, company,
                TODAY.withDayOfMonth(1));
        taxTable("劳务报酬", "pending_review", user);
        assertThat(missing("salary_plans")).containsExactly("税目「劳务报酬」还没有已生效的税表");
        taxTable("劳务报酬", "approved", user);
        assertThat(missing("salary_plans")).isEmpty();
        // 税目名写错、没提交的草稿删不掉也用不上，不算在用税目。
        taxTable("劳务报酬写错名", "draft", user);
        assertThat(missing("salary_plans")).isEmpty();
    }

    /** 1141-R4（BSM:1490「按经营主体可配，酒吧商户作为独立经营主体同样适用」；规矩 112「只要没配就不能过」）：在职员工所在的每家公司、每家商户各要一份覆盖本月的。 */
    @Test
    void everyEmployerNeedsAnApprovedScoreRule() {
        String owner = "b200_own_" + s;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,'夜色餐饮公司','management_company','active',now(),now())",
                owner);
        merchant(bar, "夜色酒吧", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", owner, bar);
        merchant("b200_ba3_" + s, "月色酒吧", "bar");
        employee("1", "张三", bar, owner);
        employee("2", "李四", null, company);
        employee("3", "王五", "b200_ba3_" + s, owner);
        LocalDate month = TODAY.withDayOfMonth(1);
        String all = "这些公司、酒吧还没有已批准、覆盖本月的绩效规则：「夜色酒吧」、「长沙项目公司」";
        String ownerless = "「月色酒吧」还没写明经营主体，绩效规则建不了";

        scoreRule(bar, owner, "draft", month);
        scoreRule(null, company, "pending_review", month);
        // 公司自己的那份顶替不了它名下的酒吧。
        scoreRule(null, owner, "approved", month);
        assertThat(missing("salary_plans")).contains(all, ownerless)
                .contains("这些在职员工还没有覆盖本月的已批准薪资方案：「张三」、「李四」、「王五」");
        // 只批了下个月 1 日起的，本月仍没有。
        scoreRule(bar, owner, "approved", month.plusMonths(1));
        scoreRule(null, company, "approved", month.plusMonths(1));
        assertThat(missing("salary_plans")).contains(all, ownerless);
        scoreRule(bar, owner, "approved", month);
        assertThat(missing("salary_plans")).contains("这些公司、酒吧还没有已批准、覆盖本月的绩效规则：「长沙项目公司」", ownerless);
        scoreRule(null, company, "approved", month);
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", company, "b200_ba3_" + s);
        scoreRule("b200_ba3_" + s, company, "approved", month);
        assertThat(missing("salary_plans")).noneMatch(line -> line.contains("绩效规则"));

        // 同一家公司的员工分在另一个综合体，还是用这一份。
        String second = "b200_pr2_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','第二综合体','active',now(),now())", second);
        employee("4", "赵六", null, company);
        jdbc.update("UPDATE staff_profiles SET project_id = ? WHERE id = ?", second, "b200_prf4_" + s);
        assertThat(checks.byKey().get("salary_plans").apply(second)).anyMatch(line -> line.contains("「赵六」")).noneMatch(line -> line.contains("绩效规则"));
    }

    /** 只有查看权限的人打开整页：门店与现场、月底结账与发薪两类自动项都查得出结果，没有一项「没查成」。 */
    @Test
    void viewerGetsAnswersForEveryAutoItem() throws Exception {
        merchant(bar, "夜色酒吧", "bar");
        RequestPostProcessor viewer = new WebLoginFixture(mvc, jdbc).staff("b200_vie_" + s, "staff", project, null, "ops.production_readiness.view");
        JsonNode items = json.readTree(mvc.perform(get("/api/v1/ops/go-live").param("project_id", project).with(viewer)).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8)).path("data").path("items");

        List<String> answered = new ArrayList<>();
        for (JsonNode item : items) {
            if ("auto".equals(item.path("mode").asText()) && List.of("门店与现场", "月底结账与发薪").contains(item.path("category").asText())) {
                assertThat(item.path("missing").toString()).as(item.path("key").asText()).doesNotContain("没查成");
                answered.add(item.path("key").asText());
            }
        }
        assertThat(answered).hasSize(18);
    }

    private List<String> missing(String key) {
        List<String> out = new ArrayList<>();
        assertThatCode(() -> out.addAll(checks.byKey().get(key).apply(project))).as(key).doesNotThrowAnyException();
        return out;
    }

    private static void refused(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasFieldOrPropertyWithValue("code", code);
    }

    private void route(String route, String projectId) {
        jdbc.update("INSERT INTO internal_pay_day_rules(id,kind,route,statement_day,pay_slot,effective_from,status,reason,submitted_by,decided_by,decided_at,"
                        + "project_id,min_statement_day,max_statement_day) VALUES(?,'route',?,1,1,DATE '2026-01-01','approved','上线核对','b200_a','b200_b',now(),?,?,?)",
                "b200_pd_" + System.nanoTime(), route, projectId, projectId == null ? null : 1, projectId == null ? null : 5);
    }

    private void fourFlow(Stream<String> types) {
        String items = "[{\"name\":\"核对1\",\"method\":\"方法1\"},{\"name\":\"核对2\",\"method\":\"方法2\"},{\"name\":\"核对3\",\"method\":\"方法3\"},"
                + "{\"name\":\"核对4\",\"method\":\"方法4\"}]";
        jdbc.update("INSERT INTO finance_four_flow_config_versions(id,types,effective_from,reason,status,submitted_by,decided_by,decided_at)"
                        + " VALUES(?,?::jsonb,?,'上线核对','approved','b200','b200',clock_timestamp())", "b200_ffc_" + System.nanoTime(),
                types.map(type -> "{\"type\":\"" + type + "\",\"items\":" + items + "}").collect(Collectors.joining(",", "[", "]")), TODAY);
    }

    private String close(RequestPostProcessor who, String key) throws Exception {
        return mvc.perform(post("/api/v1/finance/period-closes").with(who).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"b200-" + key + "-" + s + "\",\"project_id\":\"" + project + "\",\"period_month\":\"2026-02\"}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void merchant(String id, String name, String type) {
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at) VALUES(?,?,?,'active',?,now(),now())",
                id, name, type, project);
    }

    /** companyId 为空＝归各商户自己。 */
    private void attribute(String stream, String companyId) {
        jdbc.update("INSERT INTO revenue_stream_attribution(id,project_id,revenue_stream,management_entity_id,beneficiary_kind,status,updated_by,updated_at)"
                + " VALUES(?,?,?,?,?,'active','b200',now())", "b200_rsa_" + System.nanoTime(), project, stream, companyId,
                companyId == null ? "per_merchant" : "entity");
    }

    private void employee(String tag, String name, String merchantId, String companyId) {
        String user = "b200_emp" + tag + "_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,'active',now())", user, user, project);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,company_id,user_id,name,registration_status,status,employment_status)"
                + " VALUES(?,?,?,?,?,?,'approved','active','employed')", "b200_prf" + tag + "_" + s, project, merchantId, companyId, user, pii.encrypt(name));
    }

    private void scoreRule(String merchantId, String owner, String status, LocalDate from) {
        String id = "b200_psr_" + System.nanoTime();
        jdbc.update("INSERT INTO staff_performance_rule_versions(id,merchant_id,owner_company_id,version,effective_from,rules,deductions,reason,status,created_by)"
                + " VALUES(?,?,?,'V0.01',?,'{}','{\"迟到\":2}','上线核对',?,'b200')", id, merchantId, owner, from, status);
    }

    private void table(String name, String type) {
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,min_consumption_cent,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,0,'active',now(),now())", "b200_tab_" + System.nanoTime(), bar, bar, name, name, type);
    }

    private void allocation(LocalDate from) {
        jdbc.update("INSERT INTO bar_payroll_rules(id,rule_kind,project_id,merchant_id,effective_from,version,rule_json,reason,status,platform_company_id,created_by)"
                + " VALUES(?,'allocation',?,?,?,'V0.01','{}','上线核对','approved','b200_com','b200')", "b200_alc_" + System.nanoTime(), project, bar, from);
    }

    private void taxTable(String category, String status, String user) {
        String id = "b200_ptx_" + System.nanoTime();
        jdbc.update("INSERT INTO payroll_tax_versions(id,category,version,effective_from,applicability_basis,calculation_basis,rounding_rule,brackets,reason,status,"
                        + "created_by,created_at) VALUES(?,?,?,DATE '2026-01-01','依据','依据','truncate_cent_each_step','[{}]','上线核对',?,?,now())",
                id, category, "V" + status.length(), status, user);
    }
}
