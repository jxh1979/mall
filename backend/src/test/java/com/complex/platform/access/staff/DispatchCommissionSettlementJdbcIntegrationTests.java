package com.complex.platform.access.staff;

// 文件版本：V0.10

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.staff.dto.StaffCommissionSettlementCloseRequest;
import com.complex.platform.access.staff.dto.StaffDispatchCreateRequest;
import com.complex.platform.access.staff.dto.StaffDispatchEndRequest;
import com.complex.platform.access.staff.dto.StaffPayrollCloseRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.support.TestSecurityActors;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

/**
 * CG-07 派驻/营销人员提成：酒吧按月拨付所属主体、列入所属主体工资单（BSM「营销人员的归属与报酬」：「营销在某家酒吧促成的订单产生的提成，
 * 由该酒吧按月拨付给娱乐平台公司，列入营销本人的工资单由娱乐平台公司统一发放并代扣个人所得税；拨付作为平台内部各主体之间的普通内部结算
 * 应收应付，按三个付账日结清」；BSM「派驻人员的成本与报酬」：「每一名派驻人员的所属主体、派驻酒吧、派驻起止时间，以及由人员所属主体支付和
 * 由酒吧承担并拨付的各项金额，均须分别记录、可分别统计，不得只保存合并后的净额」）。
 *
 * <p>走真实 Flyway 迁移库，{@code @Transactional} 每用例回滚；派驻登记/结束、提成月结、薪资月结走正路 {@code StaffService}，
 * 追 {@code staff_dispatch_records}、{@code bar_commission_settlements}、{@code ar_ap_items}、{@code staff_payroll_statements} 列。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class DispatchCommissionSettlementJdbcIntegrationTests {

    private static final String MONTH = "2026-09";

    @Autowired private StaffService staffService;
    @Autowired private StaffPayrollService payroll;
    @Autowired private com.fasterxml.jackson.databind.ObjectMapper json;
    @Autowired private JdbcStaffRepository staffRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private com.complex.platform.common.BusinessDayResolver businessDays;

    private String suffix;
    private String projectId;
    private String barMerchantId;
    private String platformCompanyId;
    private String barCompanyId;
    private String dispatchedUserId;
    private String ownStaffUserId;

    @BeforeEach
    void seed() {
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbcTemplate);
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        projectId = "prj_cg07_" + suffix;
        barMerchantId = "mch_cg07_bar_" + suffix;
        platformCompanyId = "ent_cg07_platform_" + suffix;
        barCompanyId = "ent_cg07_bar_" + suffix;
        dispatchedUserId = "usr_cg07_a_" + suffix;
        ownStaffUserId = "usr_cg07_b_" + suffix;
        jdbcTemplate.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES (?,'complex','派驻测试项目','active',now(),now())", projectId);
        jdbcTemplate.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES (?,'派驻测试酒吧','bar',?,'active',now(),now())", barMerchantId, projectId);
        staffUser(dispatchedUserId, platformCompanyId);
        staffUser(ownStaffUserId, barCompanyId);
        // 酒吧账单与提成计提：派驻员工 A 两笔有效（3000 + 2000）+ 一笔作废（9999）；酒吧自有员工 B 一笔 1500。
        String tableId = "tbl_cg07_" + suffix;
        jdbcTemplate.update("INSERT INTO bar_tables (id, bar_id, table_code, table_name, table_type, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '派驻提成测试卡座', 'booth', 'available', now(), now())", tableId, barMerchantId, tableId);
        commission("a1", tableId, dispatchedUserId, 3_000L, "calculated", "2026-09-10T12:00:00Z");
        commission("a2", tableId, dispatchedUserId, 2_000L, "calculated", "2026-09-20T12:00:00Z");
        commission("a3", tableId, dispatchedUserId, 9_999L, "void", "2026-09-21T12:00:00Z");
        commission("b1", tableId, ownStaffUserId, 1_500L, "calculated", "2026-09-12T12:00:00Z");
        authenticateWithStaffPermissions();
    }

    @AfterEach
    void tearDown() {
        TestSecurityActors.clear();
    }

    /** 月结：按（酒吧 → 所属主体 → 月）生成一条内部结算应付，金额＝该月派驻人员提成合计；重复执行不重复挂账；无派驻记录的员工不进通道。 */
    @Test
    void monthlySettlementCreatesOnePayableFromBarToStaffCompany() {
        staffService.createDispatch(new StaffDispatchCreateRequest("cg07-dsp-" + suffix, dispatchedUserId, barMerchantId,
                "2026-09-01", "派驻到酒吧"));

        Map<String, Object> first = staffService.closeCommissionSettlement(
                new StaffCommissionSettlementCloseRequest("cg07-close-1-" + suffix, MONTH));
        assertThat(first.get("settlements")).isEqualTo(1);

        List<Map<String, Object>> settlements = jdbcTemplate.queryForList(
                "SELECT id, company_id, amount_cent, calculation_count, staff_count, due_date, ar_ap_item_id"
                        + " FROM bar_commission_settlements WHERE month = ? AND merchant_id = ?", MONTH, barMerchantId);
        assertThat(settlements).hasSize(1);
        Map<String, Object> settlement = settlements.get(0);
        assertThat(settlement.get("company_id")).isEqualTo(platformCompanyId);
        assertThat(settlement.get("amount_cent")).isEqualTo(5_000L);
        assertThat(settlement.get("calculation_count")).isEqualTo(2);
        assertThat(settlement.get("staff_count")).isEqualTo(1);
        LocalDate due = jdbcTemplate.queryForObject("""
                SELECT scheduled_due_date FROM internal_payable_schedules
                 WHERE ar_ap_item_id=? AND route='dispatch_commission_transfer' AND counterparty_id=?
                   AND billing_period_start='2026-09-01' AND scheduled_due_date>=objection_deadline
                """, LocalDate.class, settlement.get("ar_ap_item_id"), platformCompanyId);
        assertThat(((java.sql.Date) settlement.get("due_date")).toLocalDate()).isEqualTo(due);

        List<Map<String, Object>> payables = jdbcTemplate.queryForList(
                "SELECT id, direction, counterparty_id, amount_cent, due_date, status, merchant_id, source_id, accounting_period"
                        + " FROM ar_ap_items WHERE source_type = 'dispatch_commission_transfer' AND merchant_id = ?",
                barMerchantId);
        assertThat(payables).hasSize(1);
        Map<String, Object> payable = payables.get(0);
        assertThat(payable.get("id")).isEqualTo(settlement.get("ar_ap_item_id"));
        assertThat(payable.get("source_id")).isEqualTo(settlement.get("id"));
        assertThat(payable.get("accounting_period")).isEqualTo(MONTH);
        assertThat(jdbcTemplate.queryForObject("SELECT amount_cent FROM ar_ap_item_sources WHERE ar_ap_item_id = ?",
                Long.class, payable.get("id"))).isEqualTo(5_000L);
        assertThat(payable.get("direction")).isEqualTo("payable");
        assertThat(payable.get("counterparty_id")).isEqualTo(platformCompanyId);
        assertThat(payable.get("amount_cent")).isEqualTo(5_000L);
        assertThat(payable.get("merchant_id")).isEqualTo(barMerchantId);
        assertThat(payable.get("status")).isEqualTo("pending_payment");
        assertThat(((java.sql.Date) payable.get("due_date")).toLocalDate()).isEqualTo(due);
        // 计提不再按单对员工本人挂应付。
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ar_ap_items WHERE source_type = 'employee_commission'"
                + " AND counterparty_id IN (?, ?)", Integer.class, dispatchedUserId, ownStaffUserId)).isZero();
        // 酒吧自有员工（无派驻记录）不进本通道。
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM bar_commission_settlements WHERE month = ? AND company_id = ?",
                Integer.class, MONTH, barCompanyId)).isZero();

        Map<String, Object> second = staffService.closeCommissionSettlement(
                new StaffCommissionSettlementCloseRequest("cg07-close-2-" + suffix, MONTH));
        assertThat(second.get("settlements")).isEqualTo(0);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM bar_commission_settlements WHERE month = ? AND merchant_id = ?",
                Integer.class, MONTH, barMerchantId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ar_ap_items WHERE source_type = 'dispatch_commission_transfer'"
                + " AND merchant_id = ?", Integer.class, barMerchantId)).isEqualTo(1);
    }

    /** 第 847 条：财务在台账逐笔改期后，提成月结表的到期付账日跟着变。 */
    @Test
    void settlementListShowsTheLedgersCurrentDueDate() {
        staffService.createDispatch(new StaffDispatchCreateRequest("cg07-due-dsp-" + suffix, dispatchedUserId, barMerchantId,
                "2026-09-01", "派驻到酒吧"));
        staffService.closeCommissionSettlement(new StaffCommissionSettlementCloseRequest("cg07-due-close-" + suffix, MONTH));
        LocalDate moved = LocalDate.parse("2099-12-25");
        jdbcTemplate.update("UPDATE ar_ap_items SET due_date=? WHERE source_type='dispatch_commission_transfer' AND merchant_id=?",
                moved, barMerchantId);
        assertThat(staffService.listCommissionSettlements(MONTH).items()).filteredOn(row -> barMerchantId.equals(row.merchantId()))
                .singleElement().satisfies(row -> assertThat(row.dueDate()).isEqualTo(moved));
    }

    @Test
    void missingTransferRulePreventsCommissionSettlement() {
        staffService.createDispatch(new StaffDispatchCreateRequest("no-rule-dsp-" + suffix, dispatchedUserId, barMerchantId,
                "2026-09-01", "派驻到酒吧"));
        jdbcTemplate.update("UPDATE internal_pay_day_rules SET status='rejected' WHERE route='dispatch_commission_transfer'");
        assertThatThrownBy(() -> staffService.closeCommissionSettlement(
                new StaffCommissionSettlementCloseRequest("no-rule-close-" + suffix, MONTH)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAY_DAY_NOT_CONFIGURED"));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM bar_commission_settlements WHERE merchant_id=?",
                Integer.class, barMerchantId)).isZero();
    }

    @Test
    void partialCollectionDoesNotTransferAndSecondChannelCompletionTransfersOnce() {
        staffService.createDispatch(new StaffDispatchCreateRequest("cg07-partial-dispatch-"+suffix,dispatchedUserId,barMerchantId,
                "2026-09-01","真实派驻登记"));
        String bill="bill_cg07_a1_"+suffix;
        jdbcTemplate.update("UPDATE bar_commission_calculations SET status='cancelled' WHERE id=?","cm_cg07_a2_"+suffix);
        // 此处构造渠道已入账原件，验证月结消费者；付款确认入口由 Bar 收款集成用例覆盖。
        jdbcTemplate.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,settlement_amount_cent,merchant_id,settled_at) VALUES(?,?,'cash',60000,?,'2026-09-10T12:00:00Z')",
                "collect_first_"+suffix,bill,barMerchantId);
        jdbcTemplate.update("UPDATE bar_bills SET paid_amount_cent=60000,settlement_status='unsettled',payment_status='unpaid' WHERE id=?",bill);
        var first=staffService.closeCommissionSettlement(new StaffCommissionSettlementCloseRequest("cg07-partial-close-"+suffix,MONTH));
        assertThat(first.get("settlements")).isEqualTo(0);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type='dispatch_commission_transfer' AND merchant_id=?",Integer.class,barMerchantId)).isZero();
        jdbcTemplate.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,settlement_amount_cent,merchant_id,settled_at) VALUES(?,?,'pos',40000,?,'2026-09-10T12:01:00Z')",
                "collect_second_"+suffix,bill,barMerchantId);
        jdbcTemplate.update("UPDATE bar_bills SET paid_amount_cent=100000,settlement_status='settled',payment_status='paid' WHERE id=?",bill);
        var completed=staffService.closeCommissionSettlement(new StaffCommissionSettlementCloseRequest("cg07-complete-close-"+suffix,MONTH));
        assertThat(completed.get("settlements")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT amount_cent FROM bar_commission_settlements WHERE month=? AND merchant_id=?",Long.class,MONTH,barMerchantId)).isEqualTo(3000);
        assertThat(staffService.closeCommissionSettlement(new StaffCommissionSettlementCloseRequest("cg07-complete-repeat-"+suffix,MONTH)).get("settlements")).isEqualTo(0);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type='dispatch_commission_transfer' AND merchant_id=?",Integer.class,barMerchantId)).isEqualTo(1);
    }

    /** 工资单：提成栏仍汇总该月酒吧提成（不变）；发放主体＝人员所属主体。 */
    @Test
    void payrollStatementCarriesPayerCompanyAndKeepsCommissionColumn() {
        for(String user:List.of(dispatchedUserId,ownStaffUserId)) {
            PayrollApprovedCloseFixture.prepare(jdbcTemplate,json,user,MONTH,0);
            PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,json,payroll,user,MONTH,"monthly");
        }

        Map<String, Object> dispatched = jdbcTemplate.queryForMap(
                "SELECT commission_cent, payer_company_id FROM staff_payroll_statements WHERE user_id = ? AND month = ?",
                dispatchedUserId, MONTH);
        assertThat(dispatched.get("commission_cent")).isEqualTo(5_000L);
        assertThat(dispatched.get("payer_company_id")).isEqualTo(platformCompanyId);
        Map<String, Object> own = jdbcTemplate.queryForMap(
                "SELECT commission_cent, payer_company_id FROM staff_payroll_statements WHERE user_id = ? AND month = ?",
                ownStaffUserId, MONTH);
        assertThat(own.get("commission_cent")).isEqualTo(1_500L);
        assertThat(own.get("payer_company_id")).isEqualTo(barCompanyId);
    }

    /**
     * 第十八批第 1 条（ENUM:187「日结批次……销售提成月份，一律以开台或下单时点所属的营业日为准」；BSM:1070「提成归属的月份仍以开台或下单
     * 时点所属的营业日为准」）：酒吧已批准 12:00 起算，北京 10-01 11:00 下单（无开台会话）并结账计提的派驻提成属 9-30 营业日，
     * 随 9 月提成月结拨付（计提时刻的自然月是 10 月）。
     */
    @Test
    void commissionMonthFollowsTheOrdersBusinessDayOfTheBar() {
        barVersion(12);
        commission("a4", "tbl_cg07_" + suffix, dispatchedUserId, 700L, "calculated", "2026-10-01T03:00:00Z");
        staffService.createDispatch(new StaffDispatchCreateRequest("cg07-dsp-bd-" + suffix, dispatchedUserId, barMerchantId,
                "2026-09-01", "派驻到酒吧"));
        assertThat(staffService.closeCommissionSettlement(
                new StaffCommissionSettlementCloseRequest("cg07-close-bd-" + suffix, MONTH)).get("settlements")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForMap("SELECT amount_cent, calculation_count FROM bar_commission_settlements WHERE month = ? AND merchant_id = ?",
                MONTH, barMerchantId)).containsEntry("amount_cent", 5_700L).containsEntry("calculation_count", 3);
    }

    /** 同条：开台营业日为 9-30 的订单（会话跨过次日起点，北京 10-01 14:00 才下单结账）的提成列入 9 月工资单。 */
    @Test
    void payrollCommissionMonthFollowsTheOpeningBusinessDay() {
        String table = "tbl_cg07_" + suffix;
        commission("b2", table, ownStaffUserId, 800L, "calculated", "2026-10-01T06:00:00Z");
        openedOn("b2", table, "2026-09-30");
        PayrollApprovedCloseFixture.prepare(jdbcTemplate, json, ownStaffUserId, MONTH, 0);
        PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate, json, payroll, ownStaffUserId, MONTH, "monthly");
        assertThat(jdbcTemplate.queryForObject("SELECT commission_cent FROM staff_payroll_statements WHERE user_id = ? AND month = ?",
                Long.class, ownStaffUserId, MONTH)).isEqualTo(2_300L);
    }

    /**
     * 第十八批裁决 46「派驻提成归集也改按计提时所属营业日」：派驻 9-01 起、9-30 结束；北京 10-01 02:30（出厂起点 10:00 前，属 9-30 营业日）下单结账计提的
     * 提成仍按派驻期内归集、随 9 月拨付。
     */
    @Test
    void dispatchCoverageFollowsTheAccrualBusinessDayOfTheBar() {
        String accrual = "2026-09-30T18:30:00Z";
        assertThat(businessDays.merchantBusinessDate(null, barMerchantId, Instant.parse(accrual))).isEqualTo(LocalDate.of(2026, 9, 30));
        commission("a5", "tbl_cg07_" + suffix, dispatchedUserId, 700L, "calculated", accrual);
        StaffDispatchRecord created = staffService.createDispatch(new StaffDispatchCreateRequest("cg07-dsp-acc-" + suffix, dispatchedUserId,
                barMerchantId, "2026-09-01", "派驻到酒吧"));
        staffService.endDispatch(created.id(), new StaffDispatchEndRequest("cg07-dsp-acc-end-" + suffix, "2026-09-30", "派驻期满"));

        // 修复前红：按计提时点北京日历日（10-01）判不在派驻期内，只计 5000
        assertThat(staffService.closeCommissionSettlement(
                new StaffCommissionSettlementCloseRequest("cg07-close-acc-" + suffix, MONTH)).get("settlements")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForMap("SELECT amount_cent, calculation_count FROM bar_commission_settlements WHERE month = ? AND merchant_id = ?",
                MONTH, barMerchantId)).containsEntry("amount_cent", 5_700L).containsEntry("calculation_count", 3);
    }

    /** 第 1166 条（BSM:1144「均须分别记录、可分别统计，不得只保存合并后的净额」）：同一人 9 月提成 50 元、服务点单份额 400 元，改前只拨 50 元，改后两笔共 450 元。 */
    @Test
    void serviceShareIsTransferredBesideTheCommission() {
        dispatch(dispatchedUserId, platformCompanyId, "2026-09-01", null);
        serviceShare("a1", dispatchedUserId, 40_000L, "2026-09-10T14:00:00Z", "2026-09-10T15:00:00Z");
        assertThat(close(MONTH)).isEqualTo(2);
        assertThat(payables(MONTH)).containsExactly(
                Map.of("source_type", "dispatch_commission_transfer", "amount_cent", 5_000L, "label", "", "company", platformCompanyId),
                Map.of("source_type", "bar_payroll_transfer", "amount_cent", 40_000L, "label", "派驻服务点单份额拨付", "company", platformCompanyId));
        assertThat(jdbcTemplate.queryForList("SELECT s.route FROM internal_payable_schedules s JOIN ar_ap_items i ON i.id=s.ar_ap_item_id"
                + " WHERE i.merchant_id=? ORDER BY 1", String.class, barMerchantId))
                .containsExactly("bar_payroll_transfer", "dispatch_commission_transfer");
        assertThat(jdbcTemplate.queryForList("SELECT component, amount_cent, calculation_count FROM bar_commission_settlements"
                + " WHERE month=? AND merchant_id=? ORDER BY component", MONTH, barMerchantId)).containsExactly(
                Map.of("component", "bar_commission", "amount_cent", 5_000L, "calculation_count", 2),
                Map.of("component", "service_share", "amount_cent", 40_000L, "calculation_count", 1));
        assertThat(staffService.listCommissionSettlements(MONTH).items()).filteredOn(row -> barMerchantId.equals(row.merchantId()))
                .extracting(BarCommissionSettlementRecord::component).containsExactly("bar_commission", "service_share");
        assertThat(close(MONTH)).isZero();
        assertThat(payables(MONTH)).hasSize(2);
    }

    /**
     * 第 1166 条（BSM:1139「归属月份按服务完成时点所在营业日确定」；裁决 46 派驻起止按营业日判）：派驻 9-30 结束，切点 10 点。10 月没有卡座提成，
     * 改前一分不拨。北京 10-01 02:30 完成的 400 元归 9 月；最后一夜下单、次日中午才完成的 400 元与 240 元归 10 月，照拨 640 元；期满后下的单不拨。
     */
    @Test
    void serviceShareFollowsTheCompletionMonthAndTheDispatchOnTheOrderingDay() {
        jdbcTemplate.update("UPDATE bar_commission_calculations SET status='void' WHERE sales_staff_id=?", dispatchedUserId);
        dispatch(dispatchedUserId, platformCompanyId, "2026-09-01", "2026-09-30");
        serviceShare("b1", dispatchedUserId, 40_000L, "2026-09-30T14:00:00Z", "2026-09-30T18:30:00Z");
        serviceShare("b2", dispatchedUserId, 40_000L, "2026-09-30T17:00:00Z", "2026-10-01T04:00:00Z");
        serviceShare("b3", dispatchedUserId, 24_000L, "2026-09-30T17:30:00Z", "2026-10-01T04:30:00Z");
        serviceShare("b4", dispatchedUserId, 40_000L, "2026-10-01T05:00:00Z", "2026-10-01T06:00:00Z");
        assertThat(close(MONTH)).isEqualTo(1);
        assertThat(payables(MONTH)).extracting(row -> row.get("amount_cent")).containsExactly(40_000L);
        assertThat(close("2026-10")).isEqualTo(1);
        assertThat(payables("2026-10")).extracting(row -> row.get("amount_cent")).containsExactly(64_000L);
        assertThat(jdbcTemplate.queryForMap("SELECT calculation_count, staff_count FROM bar_commission_settlements WHERE month='2026-10' AND merchant_id=?",
                barMerchantId)).isEqualTo(Map.of("calculation_count", 2, "staff_count", 1));
    }

    /** 第 1166 条：没登记派驻的不拨；登记了派驻、所属公司就是这家酒吧自己结算公司的不挂自己欠自己（在用的经营主体绑定优先，没有绑定取商户档案）。 */
    @Test
    void serviceShareOwedToTheBarsOwnCompanyIsNotBooked() {
        serviceShare("c1", ownStaffUserId, 40_000L, "2026-09-10T14:00:00Z", "2026-09-10T15:00:00Z");
        assertThat(shares()).isEmpty();
        dispatch(ownStaffUserId, barCompanyId, "2026-09-01", null);
        assertThat(shares()).containsExactly(40_000L);
        for (String company : List.of(barCompanyId, platformCompanyId)) {
            jdbcTemplate.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'management_company', 'active', now(), now())", company, "份额拨付测试公司" + company);
        }
        jdbcTemplate.update("UPDATE merchants SET settlement_entity_id=? WHERE id=?", barCompanyId, barMerchantId);
        assertThat(shares()).isEmpty();
        jdbcTemplate.update("INSERT INTO business_entity_bindings (id, source_entity_type, source_entity_id, target_entity_type, target_entity_id, binding_type,"
                + " status, created_at, merchant_id, operation_entity_id, contract_entity_id, settlement_entity_id, effective_from, updated_at)"
                + " VALUES (gen_random_uuid(), 'merchant', ?, 'business_entity', ?, 'four_party', 'active', now(), ?, ?, ?, ?, DATE '2026-01-01', now())",
                barMerchantId, platformCompanyId, barMerchantId, platformCompanyId, platformCompanyId, platformCompanyId);
        assertThat(shares()).containsExactly(40_000L);
    }

    /** 派驻记录登记 / 重复登记拒绝 / 结束 / 列表。 */
    @Test
    void dispatchRecordLifecycle() {
        StaffDispatchRecord created = staffService.createDispatch(new StaffDispatchCreateRequest(
                "cg07-dsp-c-" + suffix, dispatchedUserId, barMerchantId, "2026-09-01", "派驻到酒吧"));
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT company_id, merchant_id, start_date, end_date, status FROM staff_dispatch_records WHERE id = ?", created.id());
        assertThat(row.get("company_id")).isEqualTo(platformCompanyId);
        assertThat(row.get("merchant_id")).isEqualTo(barMerchantId);
        assertThat(row.get("status")).isEqualTo("active");
        assertThat(row.get("end_date")).isNull();

        assertThatThrownBy(() -> staffService.createDispatch(new StaffDispatchCreateRequest(
                "cg07-dsp-dup-" + suffix, dispatchedUserId, barMerchantId, "2026-09-02", "重复")))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("STAFF_DISPATCH_ALREADY_ACTIVE");

        StaffDispatchRecord ended = staffService.endDispatch(created.id(),
                new StaffDispatchEndRequest("cg07-dsp-end-" + suffix, "2026-09-30", "派驻期满"));
        assertThat(ended.status()).isEqualTo("ended");
        assertThat(jdbcTemplate.queryForMap("SELECT end_date, status FROM staff_dispatch_records WHERE id = ?", created.id()))
                .containsEntry("status", "ended");
        assertThat(((java.sql.Date) jdbcTemplate.queryForMap("SELECT end_date FROM staff_dispatch_records WHERE id = ?",
                created.id()).get("end_date")).toLocalDate()).isEqualTo(LocalDate.of(2026, 9, 30));

        assertThat(staffService.listDispatches(dispatchedUserId, null).items())
                .extracting(StaffDispatchRecord::id).containsExactly(created.id());
    }

    // ---------- helpers ----------

    private int close(String month) {
        return (int) staffService.closeCommissionSettlement(new StaffCommissionSettlementCloseRequest(UUID.randomUUID().toString(), month)).get("settlements");
    }

    /** 本酒吧该月挂出的应付，按金额升序。 */
    private List<Map<String, Object>> payables(String month) {
        return jdbcTemplate.queryForList("SELECT source_type, amount_cent, COALESCE(display_label, '') AS label, counterparty_id AS company FROM ar_ap_items"
                + " WHERE direction='payable' AND merchant_id=? AND accounting_period=? ORDER BY amount_cent", barMerchantId, month);
    }

    /** 本酒吧 9 月归集到的服务点单份额。 */
    private List<Object> shares() {
        return staffRepository.aggregateDispatchedCommissions(MONTH).stream()
                .filter(row -> barMerchantId.equals(row.get("merchant_id")) && "service_share".equals(row.get("component")))
                .map(row -> (Object) ((Number) row.get("amount_cent")).longValue()).toList();
    }

    private void dispatch(String user, String company, String start, String end) {
        jdbcTemplate.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, end_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?::date, ?::date, ?, now())", "dsp_" + user, user, company, barMerchantId, projectId, start, end,
                end == null ? "active" : "ended");
    }

    /** 一张已完成的点舞服务单（售价 = 份额 ÷ 80%，管理费 20%）与完成时记到本人名下的份额，月份按完成时点的营业日。 */
    private void serviceShare(String key, String performer, long shareCent, String orderedAt, String completedAt) {
        String order = "svo_cg07_" + key + "_" + suffix;
        Instant completed = Instant.parse(completedAt);
        long price = shareCent * 5 / 4;
        jdbcTemplate.update("INSERT INTO service_orders (id, catalog_item_id, item_name, price_cent, bar_id, performer_user_id, status, mgmt_fee_cent,"
                + " dancer_share_cent, project_id, created_at, paid_at, updated_at, completed_at)"
                + " VALUES (?, 'svc_cg07', '点舞', ?, ?, ?, 'completed', ?, ?, ?, ?, ?, ?, ?)", order, price, barMerchantId, performer, price - shareCent,
                shareCent, projectId, Timestamp.from(Instant.parse(orderedAt)), Timestamp.from(Instant.parse(orderedAt)), Timestamp.from(completed),
                Timestamp.from(completed));
        staffRepository.insertCommission("cml_cg07_" + key + "_" + suffix, performer,
                java.time.YearMonth.from(businessDays.businessDate(null, barMerchantId, completed)).toString(), "service_order", order, shareCent, "点舞", completed);
    }

    private void staffUser(String userId, String companyId) {
        jdbcTemplate.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'merchant_staff', 'org_1', ?, 'active', now())", userId, "u_" + userId, barMerchantId);
        Instant now = Instant.now();
        staffRepository.saveProfile(new StaffProfileRecord("prof_" + userId, projectId, barMerchantId, userId,
                "派驻提成测试员工", "139" + String.format("%08d", Math.abs(userId.hashCode()) % 100_000_000), null, null,
                "approved", "usr_hr", now, null, "active", now, now,
                null, null, "none", null, null, null, true, "employed", companyId, "company_self"));
    }

    private void commission(String key, String tableId, String staffUserId, long amountCent, String status, String createdAt) {
        String orderId = "ord_cg07_" + key + "_" + suffix;
        String billId = "bill_cg07_" + key + "_" + suffix;
        Timestamp at = Timestamp.from(Instant.parse(createdAt));
        jdbcTemplate.update("INSERT INTO bar_orders (id, bar_id, table_id, order_source, status, total_amount_cent, currency,"
                + " created_at, updated_at, order_type) VALUES (?, ?, ?, 'staff', 'settled', 100000, 'CNY', ?, ?, 'standard')",
                orderId, barMerchantId, tableId, at, at);
        jdbcTemplate.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, table_id, subtotal_amount_cent, payable_amount_cent,"
                + " paid_amount_cent, currency, payment_status, settlement_status, created_at, updated_at, merchant_id, sales_staff_id)"
                + " VALUES (?, ?, ?, ?, ?, 100000, 100000, 100000, 'CNY', 'paid', 'settled', ?, ?, ?, ?)",
                billId, billId, orderId, barMerchantId, tableId, at, at, barMerchantId, staffUserId);
        jdbcTemplate.update("INSERT INTO bar_commission_calculations (id, bill_id, sales_staff_id, sales_role_type, commission_base_cent,"
                + " commission_rate_bp, commission_amount_cent, status, created_at, source_bill_id) VALUES (?, ?, ?, 'staff_sales', 100000, ?, ?, ?, ?, ?)",
                "cm_cg07_" + key + "_" + suffix, billId, staffUserId, (int) (amountCent / 10), amountCent, status, at, billId);
    }

    /** 本酒吧已批准、已生效的营业日版本（起点 cutoffHour 点）。 */
    private void barVersion(int cutoffHour) {
        Instant effective = Instant.parse("2026-01-01T00:00:00Z");
        jdbcTemplate.update("""
                INSERT INTO bar_business_day_configs(id,bar_id,project_id,version,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES(?,?,?,'V0.01',?,0,23,7,0,23,?,'approved','测试已批准版本','cg07_requester',?,'usr_master',?)
                """, "bbd_cg07_" + suffix, barMerchantId, projectId, cutoffHour, Timestamp.from(effective),
                Timestamp.from(effective.minusSeconds(7200)), Timestamp.from(effective.minusSeconds(3600)));
        businessDays.invalidate();
    }

    /** 该订单落单时锁定的开台会话（bar_order_service_sources），会话营业日 businessDate。 */
    private void openedOn(String key, String tableId, String businessDate) {
        String session = "ses_cg07_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO bar_table_sessions (id, bar_id, merchant_id, business_date, table_id, status, opened_at, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?::date, ?, 'closed', now(), now(), now())", session, barMerchantId, barMerchantId, businessDate, tableId);
        jdbcTemplate.update("INSERT INTO bar_order_service_sources (order_id, session_id, table_id, project_id, merchant_id, business_date)"
                + " VALUES (?, ?, ?, ?, ?, ?::date)", "ord_cg07_" + key + "_" + suffix, session, tableId, projectId, barMerchantId, businessDate);
    }

    private void authenticateWithStaffPermissions() {
        String userId = "usr_cg07_admin_" + suffix;
        String roleId = "role_cg07_" + suffix;
        jdbcTemplate.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'platform_admin', 'org_1', NULL, 'active', now())", userId, "u_cg07_admin_" + suffix);
        jdbcTemplate.update("INSERT INTO roles (id, role_name, created_at) VALUES (?, ?, now())", roleId,
                "派驻提成月结测试角色" + System.nanoTime());
        for (String code : List.of("staff.profile.review", "staff.profile.view", "staff.payroll.manage")) {
            jdbcTemplate.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", roleId, code);
        }
        jdbcTemplate.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
        AccessActor actor = new AccessActor(userId, "u_cg07_admin_" + suffix, "platform_admin", "org_1", null, "active");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor, "token", List.of()));
    }
}
