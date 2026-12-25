package com.complex.platform.access.staff;

// 文件版本：V0.02

import static com.complex.platform.access.staff.StaffPayrollModels.SettleRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.finance.EntityProfitService;
import com.complex.platform.merchantexpense.MerchantExpenseRepository;
import com.complex.platform.support.AdmissionReviewFixture;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1194 条（BSM:1144）：派驻人员所属公司就是酒吧自己结算公司的，卡座提成哪一步都不挂往来，改从工资行记进促成订单那家酒吧的人工。
 * 第 1017 条（BSM:1490、1775）：离职结算办完后账单作废、向员工追收的卡座提成，在挂应收那个月减那家店的人工和发薪公司的成本。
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
class DispatchSameCompanyCommissionProdHttpTests {

    private static final String JUNE = "2025-06";
    private static final String JULY = "2025-07";
    private static final LocalDate SOLD = LocalDate.of(2025, 6, 15);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private AccessRepository access;
    @Autowired private StaffPayrollService payroll;
    @Autowired private StaffApprovalService approvals;
    @Autowired private MerchantExpenseRepository expenses;
    @Autowired private EntityProfitService profits;
    @Autowired private BusinessDayResolver days;

    private final String seq = Long.toString(System.nanoTime());
    private final String project = "prj_same_" + seq;
    /** 平台公司，也是自营店的结算公司。 */
    private final String company = "ent_same_own_" + seq;
    private final String other = "ent_same_other_" + seq;
    private final String bar = "mer_same_b_" + seq;
    private final String table = "tab_same_" + seq;
    private final String product = "prod_same_" + seq;
    /** 平台公司直属员工，档案没有商户，派驻到各店。 */
    private final String sales = "sales_same_" + seq;
    private final String clerk = "clerk_same_" + seq;
    private final String hr = "hr_same_" + seq;
    private int step;
    private WebLoginFixture web;
    private RequestPostProcessor actor;
    private RequestPostProcessor supervisor;
    private RequestPostProcessor companyHr;
    private AdmissionReviewFixture admission;

    @AfterTransaction
    void cleanReviewAccounts() {
        SecurityContextHolder.clearContext();
        if (admission != null) admission.clean();
    }

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex',?,'active',TIMESTAMPTZ '2025-01-01 00:00:00+08',now())", project, "同公司派驻综合体" + seq);
        for (String id : List.of(company, other)) {
            jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at)"
                    + " VALUES(?,?,'management_company','active',now(),now())", id, "同公司派驻公司" + id);
            jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", id, project);
        }
        shop(bar, company, company);
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,status,created_at,updated_at)"
                + " VALUES(?,?,?,'同公司派驻区','unit','active',now(),now())", table, project, bar);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'同公司派驻台','loose_table',6,0,0,'CNY','active',"
                + "now(),now(),?)", table, bar, bar, table, table);
        web = new WebLoginFixture(mockMvc, jdbc);
        admission = new AdmissionReviewFixture(jdbc);
        String head = "head_same_" + seq;
        actor = admission.webApplicant(web, clerk, head, project, bar, "bar.table_session.create", "bar.table_session.view", "bar.order.create",
                "bar.table_commission.calculate", "finance.payment.register", "bar.bill.adjust", "bar.bill.refund");
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent)"
                + " VALUES(?,'staff',?,'bar',100000000)", "limit_same_" + seq, clerk);
        supervisor = web.staff(head, "staff", project, bar, "governance.supervisor_review.view",
                "governance.supervisor_review.manage", "governance.supervisor_review.approve");
        companyHr = web.staff("chr_same_" + seq, "staff", company, null, "staff.payroll.manage");
        web.staff(sales, "staff", project, null, "bar.order.create");
        profile(clerk, bar, false);
        profile(sales, null, true);
        dispatch(sales, bar);
        StaffTestActors.grant(jdbc, access, hr, project);
        jdbc.update("UPDATE roles SET view_all_projects=true WHERE id='role_m010_fixture'");
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO bar_products(id,bar_id,merchant_id,product_name,product_type,price_cent,currency,stock_deduction_required,status,"
                + "created_at,updated_at,sold_out) VALUES(?,?,?,'测试饮料','beer',3800,'CNY',false,'active',now(),now(),false)", product, bar, bar);
        configure("sales", 1730);
        configure("non_sales", 0);
    }

    /**
     * 平台公司的人派到自营店卖出 300 元、同公司别的店的人派来卖出 100 元：改前两笔都挂成自己欠自己，改后只有派到别家公司店里的 200 元挂往来；
     * 300 元与 100 元记这家店的人工，本店工资单不含派出去促成的那笔；重复执行不多记，已关账的店不写，主体利润只算一次。
     */
    @Test
    void sameCompanyCommissionIsNotTransferredAndCostsTheBarThatSold() throws Exception {
        String home = shop("mer_same_a_" + seq, company, company), outside = shop("mer_same_c_" + seq, other, other);
        String closed = shop("mer_same_d_" + seq, company, company), managed = shop("mer_same_e_" + seq, other, company);
        String colleague = colleague(home);
        dispatch(colleague, bar);
        for (String shop : List.of(outside, closed, managed)) dispatch(sales, shop);
        commission(bar, sales, 30_000);
        commission(outside, sales, 20_000);
        commission(closed, sales, 4_000);
        // 结算公司是平台公司、经营主体是别家的店：不挂往来，提成与费率追溯都要记进这家店。
        String managedCommission = commission(managed, sales, 6_000);
        retro(managedCommission, -1_000);
        commission(bar, colleague, 10_000);
        commission(home, colleague, 5_000);
        closeBooks(closed, JUNE);

        assertThat(close()).isEqualTo(1);
        assertThat(transfers()).containsExactly("payable|" + company + "|" + outside + "|20000");

        pay(sales, null, company, JUNE);
        pay(colleague, home, company, JUNE);
        for (int round = 0; round < 2; round++) {
            expenses.attachPayrollLabor(JUNE, clerk, Instant.now());
            assertThat(labor(bar, JUNE)).containsExactly("mex_ads_|10000", "mex_ads_|30000");
            assertThat(labor(home, JUNE)).containsExactly("mex_apy_|105000");
            assertThat(labor(outside, JUNE)).containsExactly("mex_adc_|20000");
            assertThat(labor(closed, JUNE)).isEmpty();
            assertThat(labor(managed, JUNE)).containsExactly("mex_ads_|6000", "mex_arr_|-1000");
        }
        assertThat(jdbc.queryForList("SELECT DISTINCT source||'|'||expense_type FROM merchant_expense_entries WHERE merchant_id=?", String.class, bar))
                .containsExactly("auto_payroll|labor");
        // 工资单合计：1000＋300＋200＋40＋60－10 元，加 1000＋100＋50 元。
        assertThat(costs(company, JUNE)).containsExactly("payroll|274000");

        // 后来转成那家店自己的员工、改由店的公司发工资，7 月替平台公司扣回多发的 10 元，照样减这家店的人工。
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=5000 WHERE id=?", managedCommission);
        pay(sales, managed, other, "2025-07");
        expenses.attachPayrollLabor("2025-07", clerk, Instant.now());
        assertThat(labor(managed, "2025-07")).containsExactly("mex_ads_|-1000", "mex_apy_|100000");
    }

    /** 6 月卖出 76 元、提成 13.15 元已随工资记进这家店；那天锁日结后退 10 元，差额计入本月：不挂往来，本月人工少 1.73 元。 */
    @Test
    void refundOfALockedDayBooksNoTransferAndLowersTheBarsLabor() throws Exception {
        String bill = soldInJune();
        pay(sales, null, company, JUNE);
        jdbc.update("UPDATE finance_daily_closes SET status='locked' WHERE scope_id=? AND business_date=?", bar, SOLD);

        refund(bill, 1000);

        assertThat(calculated(bill)).isEqualTo(1142L);
        assertThat(transfers()).isEmpty();
        String current = YearMonth.from(days.merchantBusinessDate(null, bar, Instant.now())).toString();
        pay(sales, null, company, current);
        for (String month : List.of(JUNE, current)) expenses.attachPayrollLabor(month, clerk, Instant.now());
        assertThat(labor(bar, JUNE)).containsExactly("mex_ads_|1315");
        assertThat(labor(bar, current)).containsExactly("mex_ads_|-173");
    }

    /** 提成月结办过、费率按 20% 追溯过的账单又退 10 元、再整单作废：员工的追溯差额照记照冲，往来一笔都没有。 */
    @Test
    void retroResettlementAndVoidBookNoTransfer() throws Exception {
        String bill = soldInJune();
        assertThat(close()).isZero();
        String application = retro(jdbc.queryForObject("SELECT id FROM bar_commission_calculations WHERE bill_id=?", String.class, bill), 205);

        refund(bill, 1000);

        assertThat(jdbc.queryForList("SELECT amount_cent FROM staff_commission_ledger WHERE source_id=? AND user_id=? ORDER BY amount_cent DESC",
                Long.class, application, sales)).containsExactly(205L, -27L);
        assertThat(transfers()).isEmpty();

        voidBill(bar, bill);
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM staff_commission_ledger WHERE source_id=? AND user_id=?",
                Long.class, application, sales)).isZero();
        assertThat(transfers()).isEmpty();
    }

    /** 自营店 6 月卖出 76 元、提成 13.15 元，人离职后整单作废：挂应收那个月这家店的人工和公司成本各减一次 13.15 元；多发的小费 50 元两边都不动，已关账的店不写。 */
    @Test
    void commissionChasedFromALeaverLowersTheBarThatSoldAndTheCompanyOnce() throws Exception {
        String home = shop("mer_same_a_" + seq, company, company), closed = shop("mer_same_d_" + seq, company, company);
        dispatch(sales, closed);
        String bill = soldInJune(), closedBill = billOf(commission(closed, sales, 4_000));
        pay(sales, home, company, JUNE);
        pay(sales, home, company, JULY);
        leave(sales);
        overpaidTip(sales, bar);
        voidBill(bar, bill);
        voidBill(closed, closedBill);

        String month = chased(sales, 1_315L, 4_000L, 5_000L);
        closeBooks(closed, month);
        for (int round = 0; round < 2; round++) {
            for (String period : List.of(JUNE, month)) expenses.attachPayrollLabor(period, clerk, Instant.now());
            assertThat(labor(bar, JUNE)).containsExactly("mex_ads_|1315");
            assertThat(labor(bar, month)).containsExactly("mex_abr_|-1315");
            assertThat(labor(home, month)).isEmpty();
            assertThat(labor(closed, month)).isEmpty();
        }
        assertThat(costs(company, JUNE)).containsExactly("payroll|105315");
        assertThat(costs(company, month)).containsExactly("payroll_retro_receivable|-5315");
    }

    /** 派到别家公司店里拿的 1000 元提成：那家店经拨付冲回减过，不再减；平台公司在挂应收那个月冲 1000 元，和提成率追溯追收的 300 元并成一项。 */
    @Test
    void commissionChasedFromALeaverIsNotCutTwiceAtAnotherCompanysBar() throws Exception {
        String outside = shop("mer_same_c_" + seq, other, other);
        dispatch(sales, outside);
        String bill = billOf(commission(outside, sales, 100_000)), adjusted = commission(outside, sales, 50_000);
        assertThat(close()).isEqualTo(1);
        pay(sales, null, company, JUNE);
        pay(sales, null, company, JULY);
        leave(sales);
        retro(adjusted, -30_000);
        voidBill(outside, bill);

        String month = chased(sales, 100_000L);
        for (String period : List.of(JUNE, month)) expenses.attachPayrollLabor(period, clerk, Instant.now());
        assertThat(labor(outside, JUNE)).containsExactly("mex_adc_|-100000", "mex_adc_|150000");
        assertThat(labor(outside, month)).isEmpty();
        assertThat(costs(company, JUNE)).containsExactly("commission_transfer_reversal|100000", "payroll|250000");
        assertThat(costs(company, JULY)).containsExactly("payroll|100000");
        assertThat(costs(company, month)).containsExactly("payroll_retro_receivable|-130000");
    }

    /** 在别家公司店里拿的 1700 元提成，人转到平台公司后账单作废：平台公司工资先扣回 1000 元，离职后剩 700 元挂应收，只再减原来那家店 700 元。 */
    @Test
    void onlyTheRestChasedFromALeaverLowersTheShopOfTheFormerPayer() throws Exception {
        String home = shop("mer_same_a_" + seq, company, company), outside = shop("mer_same_c_" + seq, other, other);
        String colleague = colleague(home), bill = billOf(commission(outside, colleague, 170_000));
        pay(colleague, outside, other, JUNE);
        voidBill(outside, bill);
        pay(colleague, home, company, JULY);
        leave(colleague);

        String month = chased(colleague, 70_000L);
        for (String period : List.of(JUNE, JULY, month)) expenses.attachPayrollLabor(period, clerk, Instant.now());
        assertThat(labor(outside, JUNE)).containsExactly("mex_apy_|270000");
        assertThat(labor(outside, JULY)).containsExactly("mex_afp_|-100000");
        assertThat(labor(outside, month)).containsExactly("mex_abr_|-70000");
        assertThat(labor(home, month)).isEmpty();
        assertThat(costs(other, month)).containsExactly("expense_labor|-70000");
        assertThat(costs(company, month)).isEmpty();
    }

    /** 建一家酒吧（operator 经营、settlement 结算；平台公司经营的标自营），6 月各营业日都已标最终。 */
    private String shop(String id, String operator, String settlement) {
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,"
                + "cooperation_form,status,created_at,updated_at) VALUES(?,?,'bar',?,?,?,?,?,'active',TIMESTAMPTZ '2025-01-01 00:00:00+08',now())",
                id, "同公司派驻酒吧" + id, operator, operator, settlement, project, company.equals(operator) ? "self_operated" : null);
        DailyCloseFixture.markRangeFinal(jdbc, "bar", id, LocalDate.of(2025, 6, 1), LocalDate.of(2025, 6, 30));
        return id;
    }

    private void profile(String user, String merchant, boolean salesPosition) {
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,'在岗员工',?,'approved','active','employed',?,now(),now())",
                "prof_" + user, project, merchant, user, company, salesPosition);
    }

    /** 平台公司另一名员工，档案在 home 店。 */
    private String colleague(String home) {
        String user = "usr_same_" + seq;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,'active',now())",
                user, user, project);
        profile(user, home, true);
        return user;
    }

    private void dispatch(String user, String merchant) {
        jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date) VALUES(?,?,?,?,?,DATE '2025-01-01')",
                "dsp_" + seq + "_" + (++step), user, company, merchant, project);
    }

    private void configure(String role, int rate) {
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,effective_from,status,is_draft)"
                + " VALUES(?,?,?,?,?,DATE '2020-01-01','active',false)", "cfg_" + seq + "_" + (++step), project, bar, role, rate);
    }

    /** 6 月 10 日卖出、已付清结账的一张账单及其提成；返回提成编号。 */
    private String commission(String merchant, String seller, long amount) {
        String key = seq + "_" + (++step), at = "2025-06-10T12:00:00+08:00";
        jdbc.update("INSERT INTO bar_tables(id,bar_id,table_code,table_name,table_type,status,created_at,updated_at)"
                + " VALUES(?,?,?,'同公司派驻卡座','booth','available',now(),now())", "t_" + key, merchant, "t_" + key);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,table_id,order_source,status,total_amount_cent,created_at,updated_at)"
                + " VALUES(?,?,?,'staff','settled',100000,?::timestamptz,now())", "o_" + key, merchant, "t_" + key, at);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,payable_amount_cent,paid_amount_cent,"
                + "payment_status,settlement_status,sales_staff_id,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,100000,100000,100000,'paid','settled',?,?::timestamptz,now())",
                "b_" + key, "b_" + key, "o_" + key, merchant, merchant, "t_" + key, seller, at);
        jdbc.update("INSERT INTO bar_commission_calculations(id,bill_id,sales_staff_id,sales_role_type,commission_base_cent,commission_rate_bp,"
                + "commission_amount_cent,status,created_at,source_bill_id) VALUES(?,?,?,'sales',100000,1500,?,'calculated',?::timestamptz,?)",
                "c_" + key, "b_" + key, seller, amount, at, "b_" + key);
        return "c_" + key;
    }

    /** 一笔已按 20% 执行过的费率追溯，差额记在 6 月；返回申请编号。 */
    private String retro(String commission, long impact) {
        String key = seq + "_" + (++step);
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,status) VALUES(?,?,?,'sales',2000,'inactive')",
                "cfg_" + key, project, bar);
        jdbc.update("INSERT INTO settlement_config_retro_applications(id,config_type,config_id,retro_from,retro_to,reason,reason_category,status,"
                + "submitted_by,executed_at) VALUES(?,'commission_rate',?,DATE '2025-06-01',DATE '2025-06-30','合同晚签','late_contract','executed',?,now())",
                "ra_" + key, "cfg_" + key, clerk);
        jdbc.update("INSERT INTO settlement_config_retro_items(application_id,phase,document_type,document_id,business_date,original_amount_cent,"
                + "retro_amount_cent,impact_cent,adjustment_ref) SELECT ?,'executed','bar_commission_calculation',id,DATE '2025-06-15',"
                + "commission_amount_cent,commission_amount_cent+?,?,? FROM bar_commission_calculations WHERE id=?",
                "ra_" + key, impact, impact, "scr_" + key, commission);
        jdbc.update("INSERT INTO staff_commission_ledger(id,user_id,month,source_type,source_id,amount_cent,note,created_at,project_id)"
                + " VALUES(?,?,?,'settlement_retro',?,?,'卡座提成追溯',now(),?)", "scr_" + key, sales, JUNE, "ra_" + key, impact, project);
        return "ra_" + key;
    }

    private static String billOf(String commission) {
        return commission.replaceFirst("^c_", "b_");
    }

    /** 7 月 28 日离职生效；7 月工资已定格，离职结算随之办完。 */
    private void leave(String user) {
        String review = "dep_" + user;
        jdbc.update("INSERT INTO supervisor_review_decisions(review_id,policy_code,action_type,object_type,object_id,blocked,review_status,required_level,"
                + "evaluated_at,initiated_by) VALUES(?,'fixture','fixture','fixture',?,false,'approved',1,now(),?)", review, review, hr);
        jdbc.update("INSERT INTO staff_employment_status_revisions(review_id,profile_id,user_id,before_status,after_status,reason,initiated_by,"
                + "effective_at) SELECT ?,id,user_id,'employed','departed','批准离职',?,TIMESTAMPTZ '2025-07-28 13:00:00+08' FROM staff_profiles"
                + " WHERE user_id=?", review, hr, user);
        approvals.applyEmploymentStatus(review, Instant.parse("2025-07-28T07:00:00Z"));
    }

    /** 离职后才确认的一条 6 月小费差额：多发 50 元，由平台公司发薪。 */
    private void overpaidTip(String user, String merchant) {
        String run = key();
        jdbc.update("INSERT INTO bar_payroll_runs(id,project_id,merchant_id,month,source_fingerprint,source_snapshot,collected_tip_cent,"
                + "collected_service_fee_cent,payable_tip_cent,payable_service_fee_cent,withheld_service_fee_cent,rounding_residual_cent,"
                + "settlement_entity_id,status,created_by) VALUES(?,?,?,?,?,'{}'::jsonb,0,0,0,0,0,0,?,'confirmed',?)",
                run, project, merchant, JUNE, key(), company, hr);
        jdbc.update("INSERT INTO bar_payroll_allocations(id,run_id,user_id,month,component_type,amount_cent,merchant_id,project_id,payer_company_id,"
                + "source_bill_ids,rule_version_id,status) VALUES(?,?,?,?,'tip',-5000,?,?,?,'[]'::jsonb,?,'confirmed')",
                key(), run, user, JUNE, merchant, project, company, key());
    }

    /** 向这名离职员工追收的酒吧收入正好是这几笔；返回挂应收的会计月份。 */
    private String chased(String user, Long... cents) {
        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE counterparty_id=? AND source_type='staff_bar_recovery' ORDER BY 1",
                Long.class, user)).containsExactly(cents);
        return jdbc.queryForObject("SELECT DISTINCT accounting_period FROM ar_ap_items WHERE counterparty_id=? AND source_type='staff_bar_recovery'",
                String.class, user);
    }

    /** 这家店该月已有批准的正式分红单（关账）。 */
    private void closeBooks(String merchant, String month) {
        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,period_type,revenue_domains,payout_pay_slot,status,effective_from)"
                + " VALUES(?,?,?,'monthly','bar',1,'active',DATE '2000-01-01')", "divp_" + merchant, merchant, clerk);
        jdbc.update("INSERT INTO dividend_statements(id,merchant_id,plan_id,kind,period_label,period_start,period_end,principal_user_id,"
                + "platform_share_bps,tax_rate_bps,revenue_domains,include_inventory_cost,expense_types,revenue_cent,cost_cent,expense_cent,"
                + "net_profit_cent,distributable_cent,platform_share_cent,principal_gross_cent,tax_cent,principal_net_cent,status)"
                + " VALUES(?,?,?,'official',?,?,?,?,8000,2000,'bar',TRUE,'labor',0,0,0,0,0,0,0,0,0,'approved')",
                "divs_" + merchant, merchant, "divp_" + merchant, month, YearMonth.parse(month).atDay(1), YearMonth.parse(month).atEndOfMonth(), clerk);
    }

    /** 真实开台、点单、收款、计提的一张 76 元账单（提成 13.15 元），营业日改到 6 月 15 日；返回账单编号。 */
    private String soldInJune() throws Exception {
        send("table-sessions", Map.of("bar_id", bar, "table_id", table, "guest_count", 2, "sales_staff_id", sales,
                "customer_phone", "13600000000"));
        String order = send("orders", Map.of("bar_id", bar, "table_id", table, "items", List.of(Map.of("product_id", product, "quantity", 2))))
                .path("id").asText();
        String bill = send("orders/" + order + "/bill", Map.of()).path("id").asText();
        send("bills/" + bill + "/settle", Map.of("payment_id", "pay_" + seq, "payment_channel", "cash", "settlement_amount_cent", 7600));
        assertThat(calculated(bill)).isEqualTo(1315L);
        jdbc.update("UPDATE bar_order_service_sources SET business_date=? WHERE order_id=?", SOLD, order);
        return bill;
    }

    private long calculated(String bill) throws Exception {
        return send("bills/" + bill + "/commissions/calculate", Map.of()).path("commission_amount_cent").asLong();
    }

    /** 6 月提成月结；返回新挂的笔数（经办人只办得了平台公司自己的）。 */
    private int close() throws Exception {
        var response = mockMvc.perform(post("/api/v1/staff/commission-settlements/close").with(companyHr).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", "close_" + seq, "month", JUNE)))).andExpect(status().isOk()).andReturn();
        return json.readTree(response.getResponse().getContentAsByteArray()).at("/data/settlements").asInt();
    }

    private void pay(String user, String merchant, String payer, String month) {
        StaffTestActors.actor(hr, "platform_admin", project, null);
        StaffTestActors.alignRowToSession(jdbc);
        String facts = PayrollApprovedFactsFixture.createForSubject(jdbc, json, user, project, merchant, payer, hr, month, 100_000, 0, null).facts();
        var calc = payroll.calculate(new SettleRequest(key(), user, month, "monthly", facts, null));
        payroll.settle(new SettleRequest(key(), user, month, "monthly", facts, null, calc.id(),
                PayrollApprovedCloseFixture.approvedZeroTax(jdbc, json, calc)));
    }

    private void refund(String bill, long cents) throws Exception {
        String path = "/api/v1/bar/bills/" + bill + "/adjustments";
        byte[] body = json.writeValueAsBytes(Map.of("idempotency_key", key(), "adjustment_type", "refund", "amount_cent", cents, "reason", "客人退款",
                "evidence_attachment_ids", List.of("att_" + seq),
                "refund_lines", List.of(Map.of("source_bill_id", bill, "component_type", "goods", "amount_cent", cents))));
        mockMvc.perform(post(path).with(actor).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isConflict());
        String review = "/api/v1/platform/supervisor-review/" + jdbc.queryForObject("SELECT review_id FROM supervisor_review_decisions"
                + " WHERE object_id=? AND action_type='bar.bill_waiver' AND review_status='pending_review'", String.class, bill);
        mockMvc.perform(post(review + "/chain/regenerate").with(supervisor)).andExpect(status().isOk());
        mockMvc.perform(post(review + "/approve").with(supervisor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(
                Map.of("idempotency_key", key(), "decision", "approved", "comment", "已核对账单")))).andExpect(status().isOk());
        mockMvc.perform(post(path).with(actor).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
    }

    /** 店里登记异常，再处置成作废并冲正。 */
    private void voidBill(String merchant, String bill) throws Exception {
        var manager = web.staff("sup_" + merchant, "staff", project, merchant, "bar.bill.adjust", "bar.bill.anomaly.resolve");
        for (var step : List.of(Map.of("reason", "客人称整单不是本桌消费"), Map.of("resolution", "voided_reversed", "reason", "核实整单记错"))) {
            var body = new LinkedHashMap<String, Object>(step);
            body.put("idempotency_key", key());
            mockMvc.perform(post("/api/v1/bar/bills/" + bill + "/anomaly" + (step.size() > 1 ? "/resolve" : "")).with(manager)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andExpect(status().isOk());
        }
    }

    private JsonNode send(String path, Map<String, Object> request) throws Exception {
        var payload = new LinkedHashMap<>(request);
        payload.put("idempotency_key", key());
        var response = mockMvc.perform(post("/api/v1/bar/" + path).with(actor).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(payload))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    /** 本综合体挂出的派驻提成往来：方向｜对方公司｜酒吧｜金额。 */
    private List<String> transfers() {
        return jdbc.queryForList("SELECT direction||'|'||counterparty_id||'|'||merchant_id||'|'||amount_cent FROM ar_ap_items"
                + " WHERE project_id=? AND source_type='dispatch_commission_transfer' ORDER BY 1", String.class, project);
    }

    /** 费用台账里这家店该月的自动人工：编号前缀｜金额。 */
    private List<String> labor(String merchant, String month) {
        return jdbc.queryForList("SELECT left(id,8)||'|'||amount_cent FROM merchant_expense_entries WHERE merchant_id=? AND period=?"
                + " AND source='auto_payroll' AND expense_type='labor' ORDER BY left(id,8), amount_cent", String.class, merchant, month);
    }

    /** 这家公司该月利润里与工资、人工有关的成本：项目｜金额。 */
    private List<String> costs(String entity, String month) {
        YearMonth period = YearMonth.parse(month);
        jdbc.update("INSERT INTO settlement_bills(id,project_id,period_start,period_end,status) VALUES(?,?,?,?,'confirmed') ON CONFLICT DO NOTHING",
                "sb_" + month + seq, project, period.atDay(1), period.atEndOfMonth());
        return profits.profit(entity, period, period).costItems().stream()
                .filter(item -> List.of("payroll", "payroll_retro_receivable", "commission_transfer_reversal", "expense_labor").contains(item.costType()))
                .map(item -> item.costType() + "|" + item.amountCent()).sorted().toList();
    }

    private static String key() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }
}
