package com.complex.platform.finance;

// 文件版本：V0.09

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.mockito.Mockito.mock;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.finance.dto.TurnoverRentBillRequest;
import com.complex.platform.support.InMemoryAuditEventRepository;
import com.complex.platform.support.InMemoryIdempotencyRepository;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.settlement.InternalPayDayService;
import com.complex.platform.settlement.SettlementConfigWriteService;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ArchiveRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.time.LocalDate;
import java.time.Instant;
import org.springframework.dao.DataAccessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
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
class FinanceHistoricalRentIntegrationTests {

    @Autowired private FinanceService service;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcFinanceRepository repository;
    @Autowired private SettlementConfigWriteService writeService;
    @Autowired private JdbcSettlementConfigWriteRepository writeRepository;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private InternalPayDayService payDays;
    @Autowired private TurnoverRentReversalCap reversalCap;

    @AfterEach
    void clearActor() {
        TestSecurityActors.clear();
    }

    @Test
    void historicalMonthUsesReplacedRuleInsteadOfCurrentActiveRule() {
        rule("rent_history_old", "2026-01-01", null, "inactive", false, null, 10000);
        rule("rent_history_new", "2026-09-01", null, "active", false, null, 20000);

        assertThat(service.computePeriodTurnoverRent("rent_history_merchant", "rent_history_contract", "2026-08"))
                .isEqualTo(10000);
        assertThat(service.computePeriodTurnoverRent("rent_history_merchant", "rent_history_contract", "2026-09"))
                .isEqualTo(20000);
    }

    @Test
    void futureActivatedRuleAndUnapprovedDraftDoNotChangeCurrentMonth() {
        rule("rent_history_old", "2026-01-01", null, "inactive", false, null, 10000);
        rule("rent_history_future", "2026-12-01", null, "active", false, null, 30000);
        rule("rent_history_draft", "2026-08-01", null, "active", true, null, 40000);

        assertThat(service.computePeriodTurnoverRent("rent_history_merchant", "rent_history_contract", "2026-08"))
                .isEqualTo(10000);
    }

    @Test
    void manuallyArchivedLatestRuleDoesNotReviveOlderRule() {
        rule("rent_history_old", "2026-01-01", null, "inactive", false, null, 10000);
        rule("rent_history_archived", "2026-08-01", null, "inactive", false, "审批下线", 20000);

        assertThatThrownBy(() -> service.computePeriodTurnoverRent(
                "rent_history_merchant", "rent_history_contract", "2026-09"))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    @Test
    void partialMonthCoverageAndMidMonthVersionSwitchCannotProduceWholeMonthBill() {
        rule("rent_history_old", "2026-01-01", null, "inactive", false, null, 10000);
        rule("rent_history_midmonth", "2026-08-15", null, "active", false, null, 20000);

        assertThatThrownBy(() -> service.computePeriodTurnoverRent(
                "rent_history_merchant", "rent_history_contract", "2026-08"))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    @Test
    void expiredRuleDoesNotCoverLaterMonth() {
        rule("rent_history_expired", "2026-01-01", "2026-08-15", "active", false, null, 10000);

        assertThatThrownBy(() -> service.computePeriodTurnoverRent(
                "rent_history_merchant", "rent_history_contract", "2026-08"))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    @Test
    void manualRuleIdCannotBillBeforeItsEffectiveDate() {
        rule("rent_history_future", "2026-09-01", null, "active", false, null, 20000);

        assertThatThrownBy(() -> manualService().billTurnoverRent(request("rent_history_future", "manual_future")))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    @Test
    void manualBillingCanUseReplacedRuleForItsHistoricalMonth() {
        rule("rent_history_old", "2026-01-01", null, "inactive", false, null, 10000);
        rule("rent_history_new", "2026-09-01", null, "active", false, null, 20000);
        MerchantFeeScheduleFixture.seed(jdbc, "proj_1");
        jdbc.update("""
                INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,
                            lifecycle_status,project_id,rent_terms,created_at,updated_at)
                VALUES('rent_history_contract','rent_history_merchant','subj','subj',DATE '2026-01-01',DATE '2027-12-31','effective',
                       'proj_1','{}'::jsonb,now(),now())
                """);

        assertThat(manualService().billTurnoverRent(request("rent_history_old", "manual_history")).amountCent())
                .isEqualTo(10000);
    }

    @Test
    void ruleForAnotherMerchantCannotBeUsedToCalculateRent() {
        rule("rent_history_current", "2026-01-01", null, "active", false, null, 10000);

        assertThatThrownBy(() -> service.computePeriodTurnoverRent(
                "another_merchant", "rent_history_contract", "2026-08"))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    @Test
    void archivedRuleWithSameStartDateCannotReviveAnOlderApprovedVersion() {
        rule("rent_history_old", "2026-08-01", null, "inactive", false, null, 10000);
        rule("rent_history_archived", "2026-08-01", null, "inactive", false, "审批下线", 20000);

        assertThatThrownBy(() -> service.computePeriodTurnoverRent(
                "rent_history_merchant", "rent_history_contract", "2026-08"))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    @Test
    void approvedReplacementWithSameStartDateBillsTheLatestApproval() {
        approveRule("rent_history_first", "2026-08-01", 10000);
        approveRule("rent_history_replacement", "2026-08-01", 20000);

        assertThat(service.computePeriodTurnoverRentSnapshot(
                "rent_history_merchant", "rent_history_contract", "2026-08"))
                .extracting(FinanceService.PeriodTurnoverRent::ruleId, FinanceService.PeriodTurnoverRent::amountCent)
                .containsExactly("rent_history_replacement", 20000L);
    }

    @Test
    void approvingFutureRulePreservesEarlierSameDateReplacementForHistoricalMonth() {
        approveRule("rent_history_first", "2026-08-01", 10000);
        approveRule("rent_history_replacement", "2026-08-01", 20000);
        long replacementSequence = activationSequence("rent_history_replacement");
        assertThat(replacementSequence).isGreaterThan(activationSequence("rent_history_first"));
        approveRule("rent_history_later", "2026-09-01", 30000);
        assertThat(activationSequence("rent_history_replacement")).isEqualTo(replacementSequence);
        assertThat(activationSequence("rent_history_later")).isGreaterThan(replacementSequence);

        assertThat(service.computePeriodTurnoverRentSnapshot(
                "rent_history_merchant", "rent_history_contract", "2026-08"))
                .extracting(FinanceService.PeriodTurnoverRent::ruleId, FinanceService.PeriodTurnoverRent::amountCent)
                .containsExactly("rent_history_replacement", 20000L);
        assertThat(service.computePeriodTurnoverRentSnapshot(
                "rent_history_merchant", "rent_history_contract", "2026-09"))
                .extracting(FinanceService.PeriodTurnoverRent::ruleId, FinanceService.PeriodTurnoverRent::amountCent)
                .containsExactly("rent_history_later", 30000L);
    }

    @Test
    void archivingLatestSameDateApprovalDoesNotRevivePriorApproval() {
        approveRule("rent_history_first", "2026-08-01", 10000);
        approveRule("rent_history_replacement", "2026-08-01", 20000);
        long replacementSequence = activationSequence("rent_history_replacement");
        writeService.archive("turnover_rent_rule", "rent_history_replacement",
                new ArchiveRequest("rent-history-archive", "审批后下线"), "rent_history_drafter");
        assertThat(activationSequence("rent_history_replacement")).isEqualTo(replacementSequence);

        assertThatThrownBy(() -> service.computePeriodTurnoverRent(
                "rent_history_merchant", "rent_history_contract", "2026-08"))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED");
    }

    @Test
    void activationSequenceCannotBeOverwritten() {
        approveRule("rent_history_immutable", "2026-08-01", 10000);

        assertThatThrownBy(() -> jdbc.update("""
                UPDATE turnover_rent_rules SET activation_sequence = activation_sequence + 100000
                 WHERE id = 'rent_history_immutable'
                """))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("转正序号不得修改");
    }

    @Test
    void repeatedActivationDoesNotDeactivateCurrentRuleOrChangeSequence() {
        approveRule("rent_history_first", "2026-08-01", 10000);
        approveRule("rent_history_replacement", "2026-08-01", 20000);
        long firstSequence = activationSequence("rent_history_first");

        assertThat(writeRepository.activateSingleRowDraft(
                JdbcSettlementConfigWriteRepository.SingleRowConfig.TURNOVER_RENT_RULE,
                "rent_history_first", "another_approver", Instant.now())).isZero();

        assertThat(activationSequence("rent_history_first")).isEqualTo(firstSequence);
        assertThat(jdbc.queryForObject("SELECT status FROM turnover_rent_rules WHERE id = ?",
                String.class, "rent_history_replacement")).isEqualTo("active");
        assertThat(service.computePeriodTurnoverRent(
                "rent_history_merchant", "rent_history_contract", "2026-08")).isEqualTo(20000);
    }

    private long activationSequence(String id) {
        return jdbc.queryForObject("SELECT activation_sequence FROM turnover_rent_rules WHERE id = ?",
                Long.class, id);
    }

    private void approveRule(String id, String from, long minAmount) {
        TestSecurityActors.asPlatformAdmin();
        rule(id, from, null, "active", true, null, minAmount);
        jdbc.update("UPDATE turnover_rent_rules SET updated_by = 'rent_history_drafter' WHERE id = ?", id);
        // 历史版本按目标生效月的上月批准，避免系统当前月份改变该回归场景。
        Instant approvedAt = LocalDate.parse(from).minusMonths(1).withDayOfMonth(16)
                .atStartOfDay(LocalZone.ID).toInstant();
        assertThat(writeRepository.activateSingleRowDraft(
                JdbcSettlementConfigWriteRepository.SingleRowConfig.TURNOVER_RENT_RULE,
                id, "rent_history_approver", approvedAt)).isEqualTo(1);
    }

    /**
     * 第十八批第 1 条（ENUM:187「按每个项目……可配」）：营业额租金账期窗按商户所属综合体已批准的营业日——11:00 起算时北京 2026-08-01 10:30
     * 落库的回流营业额归 7 月账期（出厂 10:00 会归 8 月）。
     */
    @Test
    void turnoverWindowFollowsTheComplexsApprovedBusinessDay() {
        String project = "rent_bd_prj";
        String merchant = "rent_bd_merchant";
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','营业额租金营业日综合体','active',now(),now())",
                project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'营业额租金营业日商户','catering',?,'active',now(),now())",
                merchant, project);
        Instant effective = Instant.parse("2026-01-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO amusement_business_day_configs(id,project_id,version,zone_id,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES('abd_rent_bd',?,'V0.01','Asia/Shanghai',11,0,23,7,0,23,?,'approved','测试已批准版本','rent_requester',?,'usr_master',?)
                """, project, java.sql.Timestamp.from(effective), java.sql.Timestamp.from(effective.minusSeconds(7200)),
                java.sql.Timestamp.from(effective.minusSeconds(3600)));
        businessDays.invalidate();
        jdbc.update("""
                INSERT INTO turnover_rent_rules
                    (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, effective_to, status, is_draft)
                VALUES ('rent_bd_rule', 'rent_bd_contract', ?, '营业日窗回归规则', 1000, 0, DATE '2026-01-01', NULL, 'active', FALSE)
                """, merchant);
        java.sql.Timestamp landed = java.sql.Timestamp.from(Instant.parse("2026-08-01T02:30:00Z"));
        jdbc.update("""
                INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id,
                    status, amount_cent, currency, merchant_id, created_at, updated_at)
                VALUES ('ios_rent_bd', 'pos_rent_bd', 'catering', 'order', 'ext_rent_bd', 'synced', 100000, 'CNY', ?, ?, ?)
                """, merchant, landed, landed);
        assertThat(service.computePeriodTurnoverRent(merchant, "rent_bd_contract", "2026-07")).isEqualTo(10_000L);
        assertThat(service.computePeriodTurnoverRent(merchant, "rent_bd_contract", "2026-08")).isZero();
    }

    private FinanceService manualService() {
        AuditEventService audit = new AuditEventService(new InMemoryAuditEventRepository());
        AuditedOperationExecutor operations = new AuditedOperationExecutor(
                new IdempotencyService(new InMemoryIdempotencyRepository(), new ObjectMapper()), audit);
        FinanceService manual = new FinanceService(repository, operations, audit, mock(AuthorizationService.class),
                new BusinessDayResolver());
        ReflectionTestUtils.setField(manual, "merchantPayDays", payDays);
        ReflectionTestUtils.setField(manual, "reversalCap", reversalCap);
        return manual;
    }

    private TurnoverRentBillRequest request(String ruleId, String key) {
        return new TurnoverRentBillRequest(key, "期间回归", List.of(), ruleId,
                LocalDate.parse("2026-08-01"), LocalDate.parse("2026-08-31"));
    }

    private void rule(String id, String from, String to, String status, boolean draft,
            String archiveReason, long minAmount) {
        jdbc.update("""
                INSERT INTO turnover_rent_rules
                    (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent,
                     effective_from, effective_to, status, is_draft, archive_reason)
                VALUES (?, 'rent_history_contract', 'rent_history_merchant', '历史期间回归规则',
                        1000, ?, ?, ?, ?, ?, ?)
                """, id, minAmount, LocalDate.parse(from), to == null ? null : LocalDate.parse(to),
                status, draft, archiveReason);
    }
}
