package com.complex.platform.contract;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.MerchantFeePostings;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.settlement.InternalPayDayService;
import com.complex.platform.settlement.MerchantSettlementStatementNoticeJob;
import com.complex.platform.support.InternalPayDayFixtures;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/** 第 840、846、848 条：每日出账由合同到期作业触发，逐笔失败不拖累后面的单据，每天固定钟点跑。甲、乙两个项目按编号先甲后乙处理。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class ContractExpiryJobJdbcIntegrationTests {

    private static final LocalDate STATEMENT_DAY = LocalDate.of(2027, 4, 3);
    private static final Instant STATEMENT = STATEMENT_DAY.atTime(8, 0).atZone(ZoneId.of("Asia/Shanghai")).toInstant();

    @Autowired private ContractExpiryJob job;
    @Autowired private ContractFeePlans plans;
    @Autowired private ContractRepository contracts;
    @Autowired private FinanceRepository finance;
    @Autowired private InternalPayDayService payDays;
    @Autowired private BusinessDayResolver days;
    @Autowired private AuditEventService audit;
    @Autowired private MerchantAmountChangeNotifier notifier;
    @Autowired private com.complex.platform.common.RevenueRefreshMarks refreshMarks;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;

    private final String suffix = String.valueOf(System.nanoTime());

    @BeforeEach
    void seed() {
        for (String side : List.of("甲", "乙")) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    project(side), "每日出账" + side + "项目" + suffix);
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                    + " VALUES(?,?,'catering','active',?,now(),now())", merchant(side), "每日出账" + side + "餐厅" + suffix, project(side));
            jdbc.update("""
                    INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,
                        lifecycle_status,project_id,rent_terms,created_at,updated_at)
                    VALUES(?,?,?,?,DATE '2027-03-01',DATE '2028-02-29','effective',?,'{}'::jsonb,now(),now())
                    """, contract(side), merchant(side), merchant(side), merchant(side), project(side));
            plans.create(new ContractRentBillRecord(plan(side), contract(side), merchant(side), project(side), "2027-03", "rent",
                    500_000L, null, Instant.now(), null), true);
            fee(side, "work_order_material");
        }
        InternalPayDayFixtures.allWorking(jdbc, STATEMENT_DAY, STATEMENT_DAY.plusDays(60));
    }

    /** N26：配好出账日的项目当天挂账、补定到期日。没配的只是不出账，不报错。 */
    @Test
    void dailyJobIssuesContractFeesAndAccruedFees() {
        MerchantFeeScheduleFixture.seed(jdbc, project("乙"));

        assertThatCode(() -> job.runOnce(STATEMENT_DAY)).doesNotThrowAnyException();

        assertThat(issued("乙")).containsExactly("contract_rent", "work_order_material");
        assertThat(issued("甲")).isEmpty();
    }

    /** 第 840 条：一笔合同费用遇到非业务异常，后面的照常出账。 */
    @Test
    void oneBrokenContractFeeDoesNotStopTheRest() {
        seedRules();
        ContractRepository broken = mock(ContractRepository.class, delegatesTo(contracts));
        doThrow(new QueryTimeoutException("连接中断")).when(broken)
                .insertRentBill(argThat(bill -> bill != null && plan("甲").equals(bill.id())), any());
        ContractFeePlans daily = new ContractFeePlans(jdbc, broken, finance, payDays, audit, notifier, refreshMarks, transactions);

        assertThatCode(() -> daily.issueDue(STATEMENT)).as("一笔出错不得中断整批").doesNotThrowAnyException();

        assertThat(issued("甲")).isEmpty();
        assertThat(issued("乙")).containsExactly("contract_rent");
    }

    /** 第 840 条：一笔商户费用补定到期日遇到非业务异常，后面的照常补定。 */
    @Test
    void oneBrokenAccruedFeeDoesNotStopTheRest() {
        seedRules();
        FinanceRepository broken = mock(FinanceRepository.class, delegatesTo(finance));
        doThrow(new QueryTimeoutException("连接中断")).when(broken).findArApItemByIdForUpdate(item("甲", "work_order_material"));
        MerchantFeePostings daily = new MerchantFeePostings(jdbc, payDays, days, broken, transactions);

        assertThatCode(() -> daily.issueDue(STATEMENT)).as("一笔出错不得中断整批").doesNotThrowAnyException();

        assertThat(issued("甲")).isEmpty();
        assertThat(issued("乙")).containsExactly("work_order_material");
    }

    /** N32：三种随时发生的商户费用到出账日都补定到期日、固化排期。 */
    @Test
    void everyAccruedFeeTypeGetsItsDueDateOnTheStatementDay() {
        seedRules();
        fee("甲", "property_fee");
        fee("甲", "termination_penalty");

        job.runOnce(STATEMENT_DAY);

        assertThat(issued("甲")).containsExactly("contract_rent", "property_fee", "termination_penalty", "work_order_material");
    }

    /** 第 846 条：每天北京时间固定钟点跑，在酒吧 07:00 闭店之后、当天出账短信之前。 */
    @Test
    void runsAtAFixedLocalTimeAfterBarsCloseAndBeforeTheNotices() throws Exception {
        Scheduled daily = ContractExpiryJob.class.getMethod("scheduledExpireContracts").getAnnotation(Scheduled.class);
        assertThat(daily.cron()).as("固定钟点，不随重启漂移").isNotBlank();
        assertThat(localTime(daily)).isAfter(LocalTime.of(BusinessDayResolver.FACTORY_CLOSE_HOUR, 0))
                .isBefore(localTime(MerchantSettlementStatementNoticeJob.class.getMethod("scheduled").getAnnotation(Scheduled.class)));
    }

    private static LocalTime localTime(Scheduled scheduled) {
        String cron = scheduled.cron().replaceAll("^\\$\\{[^:]+:|}$", "");
        ZonedDateTime next = CronExpression.parse(cron).next(STATEMENT_DAY.atStartOfDay(ZoneId.of(scheduled.zone())));
        return next.withZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalTime();
    }

    private void seedRules() {
        MerchantFeeScheduleFixture.seed(jdbc, project("甲"));
        MerchantFeeScheduleFixture.seed(jdbc, project("乙"));
    }

    private void fee(String side, String source) {
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,'receivable',?,?,?,1200,0,1200,'CNY','2027-03','pending_collection',now(),now(),?,?)
                """, item(side, source), item(side, source), merchant(side), source, item(side, source), merchant(side), project(side));
    }

    /** 已定到期日、且与固化排期一致的应收，按来源列出。 */
    private List<String> issued(String side) {
        return jdbc.queryForList("""
                SELECT a.source_type FROM ar_ap_items a JOIN internal_payable_schedules s ON s.ar_ap_item_id=a.id
                 WHERE a.merchant_id=? AND a.due_date=s.scheduled_due_date AND a.due_date>=s.objection_deadline ORDER BY 1
                """, String.class, merchant(side));
    }

    private String project(String side) {
        return "p_daily_" + ("甲".equals(side) ? "1_" : "2_") + suffix;
    }

    private String merchant(String side) {
        return "m_daily_" + ("甲".equals(side) ? "1_" : "2_") + suffix;
    }

    private String contract(String side) {
        return "c_daily_" + ("甲".equals(side) ? "1_" : "2_") + suffix;
    }

    private String plan(String side) {
        return "plan_daily_" + ("甲".equals(side) ? "1_" : "2_") + suffix;
    }

    private String item(String side, String source) {
        return "arap_" + source + ("甲".equals(side) ? "_1_" : "_2_") + suffix;
    }
}
