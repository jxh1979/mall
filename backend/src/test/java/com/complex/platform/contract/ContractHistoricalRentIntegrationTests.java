package com.complex.platform.contract;

// 文件版本：V0.06

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.contract.dto.ContractRentBillRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class ContractHistoricalRentIntegrationTests {

    @Autowired private JdbcContractRepository repository;
    @Autowired private FinanceService financeService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;

    @BeforeEach
    void paySchedule() {
        MerchantFeeScheduleFixture.seed(jdbc, "proj_1");
    }

    @Test
    void rentBillLocksHistoricalRuleAndRepeatingPeriodDoesNotRecalculateOriginalBill() {
        contract("turnover_only");
        rule("contract_history_old", "2026-01-01", "inactive", 10000);
        rule("contract_history_new", "2026-09-01", "active", 20000);
        ContractService service = service();

        ContractRentBillRecord bill = service.generateRentBill("contract_history",
                new ContractRentBillRequest("history_bill", "2026-08"));
        assertThat(bill.amountCent()).isEqualTo(10000);
        assertThat(jdbc.queryForObject(
                "SELECT turnover_rule_id FROM contract_rent_bills WHERE id = ?", String.class, bill.id()))
                .isEqualTo("contract_history_old");

        jdbc.update("UPDATE turnover_rent_rules SET archive_reason = '审批下线' WHERE id = 'contract_history_old'");
        assertThat(service.generatePeriodBills("contract_history",
                new ContractRentBillRequest("history_bill_repeat", "2026-08"))).isEmpty();
        assertThat(jdbc.queryForObject(
                "SELECT amount_cent FROM contract_rent_bills WHERE id = ?", Long.class, bill.id())).isEqualTo(10000L);
        assertThat(jdbc.queryForObject(
                "SELECT turnover_rule_id FROM contract_rent_bills WHERE id = ?", String.class, bill.id()))
                .isEqualTo("contract_history_old");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM contract_rent_bills WHERE contract_id = 'contract_history'", Integer.class))
                .isEqualTo(1);
    }

    /** 第 825 条（规矩 67「含生效首月照旧按整月收」）：首版月中起用，当月保底按整月收、营业额从起日起算；起日之前整月的账期照旧出不了。 */
    @ParameterizedTest
    @CsvSource({"higher_of,30000,5000", "higher_of,200000,20000", "sum,200000,25000", "turnover_only,200000,20000"})
    void firstRuleStartingMidMonthBillsThatMonth(String mode, long sale, long expected) {
        contract(mode);
        rule("contract_history_first", "2026-08-10", "active", 0);
        sale("before", "2026-08-05T06:00:00Z", 100_000);
        sale("after", "2026-08-20T06:00:00Z", sale);
        ContractRentBillRecord[] bill = new ContractRentBillRecord[1];

        assertThatCode(() -> bill[0] = service().generateRentBill("contract_history",
                new ContractRentBillRequest("first_month_bill", "2026-08"))).doesNotThrowAnyException();

        assertThat(bill[0].amountCent()).isEqualTo(expected);
        assertThatThrownBy(() -> service().generateRentBill("contract_history",
                new ContractRentBillRequest("month_before_bill", "2026-07")))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    /** 第 825 条：起日之前的单当时没按抽成收，事后退款不冲回，也不能卡住以后的账期。 */
    @Test
    void refundOfASaleBeforeTheFirstRuleStartedDoesNotBlockLaterMonths() {
        contract("turnover_only");
        rule("contract_history_first", "2026-08-10", "active", 0);
        sale("before", "2026-08-05T06:00:00Z", 100_000);
        sale("september", "2026-09-10T06:00:00Z", 200_000);
        jdbc.update("""
                INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id,
                    original_external_business_id, status, amount_cent, currency, merchant_id, project_id, created_at, updated_at)
                VALUES ('rent_first_refund', 'pos_rent_first', 'catering', 'refund', 'refund', 'before', 'synced', 40000, 'CNY',
                    'rent_history_merchant', 'proj_1', TIMESTAMPTZ '2026-09-12T06:00:00Z', now())
                """);
        ContractRentBillRecord[] bill = new ContractRentBillRecord[1];

        assertThatCode(() -> bill[0] = service().generateRentBill("contract_history",
                new ContractRentBillRequest("september_bill", "2026-09"))).doesNotThrowAnyException();

        assertThat(bill[0].amountCent()).isEqualTo(20000);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal'"
                + " AND counterparty_id = 'rent_history_merchant'", Integer.class)).isZero();
    }

    /** 第 825 条：变更子合同自己的首版月中起用，父合同规则那个月还在管，属月中换版，当月照旧按父合同规则。 */
    @Test
    void childContractsOwnRuleStartingMidMonthLeavesThatMonthToTheParentRule() {
        contract("turnover_only");
        rule("contract_history_rule", "2026-01-01", "active", 10000);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        repository.saveContract(new ContractRecord("contract_history_child", "rent_history_merchant", "subj_1", null, "subj_1",
                LocalDate.parse("2026-01-01"), LocalDate.parse("2027-12-31"),
                Map.of("rentBillingMode", "turnover_only", "parentContractId", "contract_history"),
                "fixed_ratio", "none", 0L, Map.of(), List.of(), null, null, List.of(), "effective",
                "proj_1", null, null, null, now, now));
        rule("contract_history_child_rule", "2026-08-15", "active", 20000);
        jdbc.update("UPDATE turnover_rent_rules SET contract_id = 'contract_history_child' WHERE id = 'contract_history_child_rule'");

        assertThat(service().generateRentBill("contract_history_child",
                new ContractRentBillRequest("child_august_bill", "2026-08")).amountCent()).isEqualTo(10000);
        assertThat(service().generateRentBill("contract_history_child",
                new ContractRentBillRequest("child_september_bill", "2026-09")).amountCent()).isEqualTo(20000);
    }

    @Test
    void missingTurnoverRuleCannotSilentlyFallBackToFixedRent() {
        contract("sum");

        assertThatThrownBy(() -> service().generateRentBill("contract_history",
                new ContractRentBillRequest("missing_rule_bill", "2026-08")))
                .isInstanceOf(ApiException.class);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM contract_rent_bills WHERE contract_id = 'contract_history'", Integer.class))
                .isZero();
    }

    /**
     * 「保底加抽成叠加」合同面积/位置变更后的子合同出账（第四轮裁决第 2 条「按子合同新月租和重新计期的递增重排剩余租期」；BSM L1347 列明该模式）——真库口径：
     * 抽成规则按 contract_id 精确匹配、只挂在父合同；子合同（rent_terms.parentContractId 指向同商户父合同）沿变更链取父合同该期规则出账，
     * 叠加＝子合同月租 8000＋父合同规则保底 10000，账单固化父合同规则 id。
     */
    @Test
    void amendmentChildBillsWithParentTurnoverRuleAlongChain() {
        contract("sum");
        rule("contract_history_rule", "2026-01-01", "active", 10000);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        repository.saveContract(new ContractRecord("contract_history_child", "rent_history_merchant", "subj_1", null, "subj_1",
                LocalDate.parse("2026-01-01"), LocalDate.parse("2027-12-31"),
                Map.of("baseRentCent", 8000, "rentBillingMode", "sum", "parentContractId", "contract_history"),
                "fixed_ratio", "none", 0L, Map.of(), List.of(), null, null, List.of(), "effective",
                "proj_1", null, null, null, now, now));
        ContractRentBillRecord[] bill = new ContractRentBillRecord[1];
        assertThatCode(() -> bill[0] = service().generateRentBill("contract_history_child",
                new ContractRentBillRequest("child_rule_bill", "2026-08"))).doesNotThrowAnyException();
        assertThat(bill[0].amountCent()).isEqualTo(18000);
        assertThat(jdbc.queryForObject(
                "SELECT turnover_rule_id FROM contract_rent_bills WHERE id = ?", String.class, bill[0].id()))
                .isEqualTo("contract_history_rule");
    }

    @Test
    void fixedRentKeepsWorkingWithoutTurnoverRule() {
        contract("fixed_only");

        ContractRentBillRecord bill = service().generateRentBill("contract_history",
                new ContractRentBillRequest("fixed_rule_bill", "2026-08"));

        assertThat(bill.amountCent()).isEqualTo(5000);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items a JOIN internal_payable_schedules s ON s.ar_ap_item_id = a.id"
                + " WHERE a.id = ? AND a.due_date = s.scheduled_due_date AND s.route = 'merchant_fee'", Integer.class, bill.arApItemId()))
                .as("到期日按项目已批排期").isEqualTo(1);
    }

    private ContractService service() {
        AuthorizationService authz = mock(AuthorizationService.class);
        org.mockito.Mockito.when(authz.isPlatformAdmin(org.mockito.ArgumentMatchers.any())).thenReturn(true);   // 82b-R3：按平台管理员出账
        ContractService service = new ContractService(repository, mock(AuditEventService.class), authz,
                null, null, null, financeService, null, null);
        ReflectionTestUtils.setField(service, "feePlans", feePlans);
        return service;
    }

    private void contract(String mode) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        repository.saveContract(new ContractRecord("contract_history", "rent_history_merchant", "subj_1", null, "subj_1",
                LocalDate.parse("2026-01-01"), LocalDate.parse("2027-12-31"),
                Map.of("baseRentCent", 5000, "rentBillingMode", mode),
                "fixed_ratio", "none", 0L, Map.of(), List.of(), null, null, List.of(), "effective",
                "proj_1", null, null, null, now, now));
    }

    private void sale(String tag, String at, long amount) {
        jdbc.update("""
                INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at)
                VALUES ('rent_history_merchant', '首版起租餐厅', 'catering', 'active', now(), now()) ON CONFLICT DO NOTHING
                """);
        jdbc.update("""
                INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)
                VALUES ('proj_1', 'complex', '首版起租综合体', 'active', now(), now()) ON CONFLICT DO NOTHING
                """);
        jdbc.update("""
                INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id,
                    status, amount_cent, currency, merchant_id, project_id, created_at, updated_at)
                VALUES (?, 'pos_rent_first', 'catering', 'order', ?, 'synced', ?, 'CNY', 'rent_history_merchant', 'proj_1', ?::timestamptz, now())
                """, "rent_first_" + tag, tag, amount, at);
    }

    private void rule(String id, String from, String status, long minAmount) {
        jdbc.update("""
                INSERT INTO turnover_rent_rules
                    (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent,
                     effective_from, status, is_draft)
                VALUES (?, 'contract_history', 'rent_history_merchant', '合同期间回归规则', 1000, ?, ?, ?, FALSE)
                """, id, minAmount, LocalDate.parse(from), status);
    }
}
