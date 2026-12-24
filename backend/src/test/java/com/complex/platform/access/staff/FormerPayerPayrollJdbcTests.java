package com.complex.platform.access.staff;

// 文件版本：V0.02

import static com.complex.platform.access.staff.StaffPayrollModels.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.finance.EntityProfitService;
import com.complex.platform.merchantexpense.MerchantExpenseRepository;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

/** 第 889 条（规矩 102）：员工换了发薪公司，原公司多发的从新公司工资接着扣、少发的由新公司补，两家公司之间各挂一笔内部往来。 */
@SpringBootTest(properties = {
        "spring.datasource.url=${COMPLEX_DATABASE_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=${COMPLEX_DATABASE_USERNAME:complex}",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"})
@Transactional
class FormerPayerPayrollJdbcTests {
    private static final String JULY = "2025-07";
    private static final String AUGUST = "2025-08";
    private static final String SEPTEMBER = "2025-09";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private AccessRepository access;
    @Autowired private StaffPayrollService payroll;
    @Autowired private StaffApprovalService approvals;
    @Autowired private EntityProfitService profits;
    @Autowired private MerchantExpenseRepository expenses;

    private final String s = key().substring(0, 10);
    private final String project = "prj_fpp_" + s;
    private final String user = "usr_fpp_" + s;
    private final String actor = "usr_fpp_hr_" + s;
    private final String former = "be_fpp_old_" + s;
    private final String current = "be_fpp_new_" + s;
    private final String formerShop = "mer_fpp_old_" + s;
    private final String currentShop = "mer_fpp_new_" + s;
    private final String formerName = "甲公司" + s;

    @BeforeEach
    void seed() {
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex','换发薪公司综合体','active',TIMESTAMPTZ '2025-01-01 00:00:00+08',now())", project);
        company(former, formerName, formerShop);
        company(current, "乙公司" + s, currentShop);
        StaffTestActors.grant(jdbc, access, user, project);
        StaffTestActors.grant(jdbc, access, actor, project);
        jdbc.update("UPDATE roles SET view_all_projects=true WHERE id='role_m010_fixture'");
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,company_id,merchant_id,registration_status,status,employment_status,created_at,updated_at)"
                + " VALUES(?,?,?,'换公司员工',?,?,'approved','active','employed',now(),now())", "prof_" + user, project, user, former, formerShop);
        for (String month : List.of(JULY, AUGUST, SEPTEMBER)) {
            LocalDate first = YearMonth.parse(month).atDay(1);
            jdbc.update("INSERT INTO settlement_bills(id,project_id,period_start,period_end,status) VALUES(?,?,?,?,'confirmed')",
                    "sb_fpp_" + month + s, project, first, YearMonth.parse(month).atEndOfMonth());
        }
        DailyCloseFixture.markRangeFinal(jdbc, "bar", formerShop, LocalDate.of(2025, 7, 1), LocalDate.of(2025, 7, 31));
        StaffTestActors.actor(actor, "staff", project, null);
        StaffTestActors.alignRowToSession(jdbc);
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    /** 多发 100 元：新公司工资单单列一行扣 100 并写原公司名，新公司付原公司 100；扣完以后的月份不再扣、不再挂。 */
    @Test
    void overpaidCommissionIsDeductedByTheNewPayerWhichThenOwesTheFormerPayer() {
        String commission = mergedCommission(30_000);
        assertThat(pay(JULY, former, formerShop, 100_000).statement().totalCent()).isEqualTo(130_000L);
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=20000 WHERE id=?", commission);

        StatementDetail august = pay(AUGUST, current, currentShop, 100_000);

        assertThat(august.statement().totalCent()).isEqualTo(90_000L);
        assertThat(august.lines()).filteredOn(l -> commission.equals(l.sourceId())).singleElement().satisfies(l -> {
            assertThat(l.description()).isEqualTo("原公司" + formerName + "多发的提成");
            assertThat(l.amountCent()).isEqualTo(-10_000L);
        });
        assertThat(transfers()).containsExactly("payable|" + former + "|" + currentShop + "|2025-08|10000");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_schedules p JOIN ar_ap_items i ON i.id=p.ar_ap_item_id"
                + " WHERE i.project_id=? AND p.route='former_payer_transfer'", Integer.class, project)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE counterparty_id=? AND source_type='staff_bar_recovery'", Integer.class, user))
                .isZero();

        assertThat(pay(SEPTEMBER, current, currentShop, 100_000).statement().totalCent()).isEqualTo(100_000L);
        assertThat(transfers()).hasSize(1);
    }

    /** 工资不够扣：余下的下月接着扣，两张工资单各挂一笔，合计等于多发的数。 */
    @Test
    void shortPayCarriesTheRestToTheNextMonthAndBothTransfersAddUp() {
        String commission = paidCommission(30_000);
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=20000 WHERE id=?", commission);

        StatementDetail august = pay(AUGUST, current, currentShop, 4_000);

        assertThat(august.statement().totalCent()).isZero();
        assertThat(august.pendingItems()).filteredOn(p -> commission.equals(p.sourceId())).extracting(PendingItem::message)
                .containsExactly("原公司" + formerName + "多发的提成还剩 60.00 元，下个月工资接着扣");
        StatementDetail september = pay(SEPTEMBER, current, currentShop, 100_000);
        assertThat(september.statement().totalCent()).isEqualTo(94_000L);
        assertThat(payroll.detail(august.statement().id(), false).pendingItems()).noneMatch(p -> commission.equals(p.sourceId()));
        assertThat(transfers()).containsExactly("payable|" + former + "|" + currentShop + "|2025-08|4000",
                "payable|" + former + "|" + currentShop + "|2025-09|6000");
    }

    /** 原公司自己没扣完、员工随后换了公司：余额由新公司接着扣，原工资单上那条待处理随之结清。 */
    @Test
    void remainderLeftByTheFormerPayerIsFinishedByTheNewPayer() {
        String commission = paidCommission(30_000);
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=20000 WHERE id=?", commission);
        StatementDetail august = pay(AUGUST, former, formerShop, 4_000);
        assertThat(august.pendingItems()).filteredOn(p -> commission.equals(p.sourceId())).extracting(PendingItem::message)
                .containsExactly("酒吧提成重结冲回还剩 60.00 元，下个月工资接着扣");
        assertThat(transfers()).isEmpty();

        assertThat(pay(SEPTEMBER, current, currentShop, 100_000).statement().totalCent()).isEqualTo(94_000L);

        assertThat(payroll.detail(august.statement().id(), false).pendingItems()).noneMatch(p -> commission.equals(p.sourceId()));
        assertThat(transfers()).containsExactly("payable|" + former + "|" + currentShop + "|2025-09|6000");
    }

    /** 重算后该补 60 元：新公司工资补 60，原公司付新公司 60。 */
    @Test
    void underpaidCommissionIsPaidByTheNewPayerAndOwedByTheFormerPayer() {
        String commission = paidCommission(30_000);
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=36000 WHERE id=?", commission);

        StatementDetail august = pay(AUGUST, current, currentShop, 100_000);

        assertThat(august.statement().totalCent()).isEqualTo(106_000L);
        assertThat(august.lines()).filteredOn(l -> commission.equals(l.sourceId())).singleElement()
                .satisfies(l -> assertThat(l.description()).isEqualTo("原公司" + formerName + "少发的提成"));
        assertThat(transfers()).containsExactly("receivable|" + former + "|" + currentShop + "|2025-08|6000");
    }

    /** 小费多发 20 元、服务费少发 10 元：同样由新公司扣与补，两个方向各挂一笔，不轧差。 */
    @Test
    void tipAndServiceFeeDifferencesFollowTheSameRule() {
        String bill = bill();
        allocation(bill, "tip", 5_000);
        allocation(bill, "service_fee", 3_000);
        assertThat(pay(JULY, former, formerShop, 100_000).statement().totalCent()).isEqualTo(108_000L);
        String tip = allocation(bill, "tip", -2_000), fee = allocation(bill, "service_fee", 1_000);

        StatementDetail august = pay(AUGUST, current, currentShop, 100_000);

        assertThat(august.statement().totalCent()).isEqualTo(99_000L);
        assertThat(august.lines()).filteredOn(l -> List.of(tip, fee).contains(l.sourceId())).extracting(Line::description)
                .containsExactlyInAnyOrder("原公司" + formerName + "多发的小费", "原公司" + formerName + "少发的服务费");
        assertThat(transfers()).containsExactly("payable|" + former + "|" + currentShop + "|2025-08|2000",
                "receivable|" + former + "|" + currentShop + "|2025-08|1000");
    }

    /** 录错更正的提成率追溯：扣与补按当时发这笔提成的公司判断，同样挂往来。 */
    @Test
    void commissionRetroCorrectionsAreSettledBetweenTheTwoCompanies() {
        String high = mergedCommission(30_000), low = commission(10_000);
        pay(JULY, former, formerShop, 100_000);
        String taken = retro(high, 30_000, -5_000), given = retro(low, 10_000, 2_000);

        StatementDetail august = pay(AUGUST, current, currentShop, 100_000);

        assertThat(august.statement().totalCent()).isEqualTo(97_000L);
        assertThat(august.lines()).filteredOn(l -> List.of(taken, given).contains(l.sourceId())).extracting(Line::description)
                .containsExactlyInAnyOrder("原公司" + formerName + "多发的提成（卡座提成追溯调整）", "原公司" + formerName + "少发的提成（卡座提成追溯调整）");
        assertThat(transfers()).containsExactly("payable|" + former + "|" + currentShop + "|2025-08|5000",
                "receivable|" + former + "|" + currentShop + "|2025-08|2000");
    }

    /** 没换公司：行名照旧，不挂往来。 */
    @Test
    void samePayerKeepsTheOldLinesAndBooksNoTransfer() {
        String commission = paidCommission(30_000);
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=20000 WHERE id=?", commission);
        String ledger = retro(commission, 30_000, -5_000);

        StatementDetail august = pay(AUGUST, former, formerShop, 100_000);

        assertThat(august.statement().totalCent()).isEqualTo(85_000L);
        assertThat(august.lines()).filteredOn(l -> List.of(commission, ledger).contains(l.sourceId())).extracting(Line::description)
                .containsExactlyInAnyOrder("酒吧提成重结冲回", "卡座提成追溯调整");
        assertThat(transfers()).isEmpty();
    }

    /** 离职：新公司工资扣不完的由财务追，记在原公司名下，不挂往来。 */
    @Test
    void leaverBalanceIsChasedForTheFormerPayer() {
        String commission = paidCommission(30_000);
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=20000 WHERE id=?", commission);
        retro(commission, 30_000, -5_000);
        pay(AUGUST, current, currentShop, 4_000);
        String review = "dep_" + key();
        jdbc.update("INSERT INTO supervisor_review_decisions(review_id,policy_code,action_type,object_type,object_id,blocked,review_status,required_level,evaluated_at,initiated_by)"
                + " VALUES(?,'fixture','fixture','fixture',?,false,'approved',1,now(),?)", review, review, actor);
        jdbc.update("INSERT INTO staff_employment_status_revisions(review_id,profile_id,user_id,before_status,after_status,reason,initiated_by,effective_at,applied_at)"
                + " SELECT ?,id,user_id,'employed','departed','批准离职',?,TIMESTAMPTZ '2025-08-28 13:00:00+08',NULL FROM staff_profiles WHERE user_id=?",
                review, actor, user);
        approvals.applyEmploymentStatus(review, Instant.parse("2025-08-28T07:00:00Z"));

        assertThat(jdbc.queryForList("SELECT display_label || '|' || unpaid_amount_cent FROM ar_ap_items WHERE counterparty_id=? AND source_type='staff_bar_recovery'",
                String.class, user)).containsExactly("离职员工的原公司" + formerName + "多发的提成|6000");
        assertThat(jdbc.queryForList("SELECT l.our_entity_id || '|' || i.unpaid_amount_cent || '|' || s.payer_company_id FROM ar_ap_items i"
                + " JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id=i.id JOIN staff_payroll_statements s ON s.id=split_part(i.source_id,':',1)"
                + " WHERE i.counterparty_id=? AND i.source_type='staff_retro_recovery'", String.class, user))
                .containsExactly(former + "|5000|" + former);
        assertThat(transfers()).containsExactly("payable|" + former + "|" + currentShop + "|2025-08|4000");
    }

    /** 主体利润（名下没有酒吧）：新公司担自己的 1000 元，原公司多发的 100 元与追溯 50 元都算回原公司，两家合起来不多不少。 */
    @Test
    void platformProfitGivesTheRecoveryBackToTheFormerPayer() {
        jdbc.update("UPDATE merchants SET business_entity_id=NULL WHERE project_id=?", project);
        recoverInAugust();

        assertThat(august(current)).isEqualTo(100_000L);
        assertThat(august(former)).isEqualTo(-15_000L);
    }

    /** 主体利润（名下有酒吧）：人工按酒吧费用台账计，同样是新公司 1000 元、原公司 −150 元。 */
    @Test
    void barProfitGivesTheRecoveryBackToTheFormerPayer() {
        recoverInAugust();
        expenses.attachPayrollLabor(AUGUST, actor, Instant.now());

        assertThat(august(current)).isEqualTo(100_000L);
        assertThat(august(former)).isEqualTo(-15_000L);
    }

    /** 店换了公司、原公司名下还有别的酒吧：这家店的人工归新公司，扣回的仍算回原公司。 */
    @Test
    void barProfitStillReachesTheFormerPayerAfterTheShopItselfMoved() {
        recoverInAugust();
        jdbc.update("UPDATE merchants SET business_entity_id=? WHERE id=?", current, formerShop);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,status,created_at,updated_at,project_id)"
                + " VALUES(?,'甲公司另一家酒吧','bar',?,'active',now(),now(),?)", "mer_fpp_other_" + s, former, project);
        expenses.attachPayrollLabor(AUGUST, actor, Instant.now());

        assertThat(august(current)).isEqualTo(100_000L);
        assertThat(august(former)).isEqualTo(-15_000L);
    }

    /** 退款重算多发 100 元、追溯多发 50 元，8 月都由新公司工资扣下。 */
    private void recoverInAugust() {
        String commission = paidCommission(30_000);
        jdbc.update("UPDATE bar_commission_calculations SET commission_amount_cent=20000 WHERE id=?", commission);
        retro(commission, 30_000, -5_000);
        assertThat(pay(AUGUST, current, currentShop, 100_000).statement().totalCent()).isEqualTo(85_000L);
    }

    private long august(String entity) {
        return profits.profit(entity, YearMonth.parse(AUGUST), YearMonth.parse(AUGUST)).costCent();
    }

    private void company(String id, String name, String shop) {
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                id, name);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,status,created_at,updated_at,project_id)"
                + " VALUES(?,?,'bar',?,'active',TIMESTAMPTZ '2025-01-01 00:00:00+08',now(),?)", shop, name + "的酒吧", id, project);
    }

    private String facts(String month, String payer, String shop, long base) {
        return PayrollApprovedFactsFixture.createForSubject(jdbc, json, user, project, shop, payer, actor, month, base, 0, null).facts();
    }

    private StatementDetail pay(String month, String payer, String shop, long base) {
        String facts = facts(month, payer, shop, base);
        var calc = payroll.calculate(new SettleRequest(key(), user, month, "monthly", facts, null));
        return payroll.settle(new SettleRequest(key(), user, month, "monthly", facts, null, calc.id(),
                PayrollApprovedCloseFixture.approvedZeroTax(jdbc, json, calc)));
    }

    /** 7 月由原公司随工资发过的一笔提成。 */
    private String paidCommission(long amount) {
        String commission = commission(amount);
        assertThat(pay(JULY, former, formerShop, 100_000).statement().totalCent()).isEqualTo(100_000L + amount);
        return commission;
    }

    private String commission(long amount) {
        String bill = bill();
        return commission(bill, bill, user, amount);
    }

    private String commission(String bill, String source, String sales, long amount) {
        String id = "cm_fpp_" + key();
        jdbc.update("INSERT INTO bar_commission_calculations(id,bill_id,sales_staff_id,sales_role_type,commission_base_cent,commission_rate_bp,commission_amount_cent,status,created_at,source_bill_id)"
                + " VALUES(?,?,?,'sales',300000,1000,?,'calculated',TIMESTAMPTZ '2025-07-15 12:00:00+08',?)", id, bill, sales, amount, source);
        return id;
    }

    /** 这名员工的一桌合到同事那桌一起收款，各有各的提成行（第 1106 条）；返回这名员工那行。 */
    private String mergedCommission(long amount) {
        String primary = bill(), secondary = bill();
        jdbc.update("UPDATE bar_bills SET payment_status='merged', settlement_status='merged' WHERE id=?", secondary);
        commission(primary, primary, actor, 50_000);
        return commission(primary, secondary, user, amount);
    }

    private String bill() {
        String id = "bill_fpp_" + key(), table = "tbl_fpp_" + key(), order = "ord_fpp_" + key();
        jdbc.update("INSERT INTO bar_tables(id,bar_id,table_code,table_name,table_type,status,created_at,updated_at)"
                + " VALUES(?,?,?,'换公司卡座','card_seat','active',now(),now())", table, formerShop, table);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,table_id,order_source,status,total_amount_cent,created_at,updated_at)"
                + " VALUES(?,?,?,'staff','billed',300000,TIMESTAMPTZ '2025-07-15 12:00:00+08',now())", order, formerShop, table);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,payable_amount_cent,paid_amount_cent,"
                + "payment_status,settlement_status,sales_staff_id,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,300000,300000,300000,'paid','settled',?,TIMESTAMPTZ '2025-07-15 12:00:00+08',now())",
                id, id, order, formerShop, formerShop, table, user);
        return id;
    }

    /** 已确认的小费、服务费分配（退款重算另出一条差额原件）；发薪主体是当时的原公司。 */
    private String allocation(String bill, String type, long amount) {
        String run = key(), id = key();
        jdbc.update("INSERT INTO bar_payroll_runs(id,project_id,merchant_id,month,source_fingerprint,source_snapshot,collected_tip_cent,collected_service_fee_cent,"
                + "payable_tip_cent,payable_service_fee_cent,withheld_service_fee_cent,rounding_residual_cent,settlement_entity_id,status,created_by)"
                + " VALUES(?,?,?,?,?,'{}'::jsonb,0,0,0,0,0,0,?,'confirmed',?)", run, project, formerShop, JULY, key(), former, actor);
        jdbc.update("INSERT INTO bar_payroll_allocations(id,run_id,user_id,month,component_type,amount_cent,merchant_id,project_id,payer_company_id,source_bill_ids,"
                + "rule_version_id,status) VALUES(?,?,?,?,?,?,?,?,?,jsonb_build_array(?::text),?,'confirmed')",
                id, run, user, JULY, type, amount, formerShop, project, former, bill, key());
        return id;
    }

    /** 8 月执行的一笔卡座提成追溯：逐笔明细（所调提成）与提成台账行；返回台账行编号。 */
    private String retro(String commission, long original, long impact) {
        String application = "scra_" + key().substring(0, 20), ledger = "scr_" + key();
        jdbc.update("INSERT INTO settlement_config_retro_applications(id,config_type,config_id,retro_from,retro_to,reason,status,submitted_by,reason_category)"
                + " VALUES(?,'commission_rate','bcrc_fpp',DATE '2025-07-01',DATE '2025-07-31','提成率录错更正','executed',?,'late_contract')", application, actor);
        jdbc.update("INSERT INTO settlement_config_retro_items(application_id,phase,document_type,document_id,business_date,original_amount_cent,"
                + "retro_amount_cent,impact_cent,adjustment_ref) VALUES(?,'executed','bar_commission_calculation',?,DATE '2025-07-15',?,?,?,?)",
                application, commission, original, original + impact, impact, ledger);
        jdbc.update("INSERT INTO staff_commission_ledger(id,user_id,month,source_type,source_id,amount_cent,note,created_at,project_id)"
                + " VALUES(?,?,?,'settlement_retro',?,?,'卡座提成追溯',now(),?)", ledger, user, AUGUST, application, impact, project);
        return ledger;
    }

    /** 本综合体的原公司往来：方向｜对方公司｜新公司的店｜工资月｜金额。 */
    private List<String> transfers() {
        return jdbc.queryForList("SELECT direction||'|'||counterparty_id||'|'||merchant_id||'|'||accounting_period||'|'||amount_cent FROM ar_ap_items"
                + " WHERE project_id=? AND source_type='former_payer_transfer' ORDER BY accounting_period, direction", String.class, project);
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
