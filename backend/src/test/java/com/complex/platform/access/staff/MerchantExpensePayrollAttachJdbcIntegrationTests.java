package com.complex.platform.access.staff;

// 文件版本：V0.06

import static com.complex.platform.access.staff.StaffPayrollModels.*;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 AC 段第 210 条 210-R1：工资单月结人工成本与派驻、营销人员提成拨付自动挂接进费用台账人工类。依据：BSM:1801「连接工资单月结，
 * 拿到这期的人工成本」；BSM:1774 人工成本「含薪资、销售提成、绩效、奖金与社保，并含主理人本人的报酬」；BSM:1143「除此之外的一切费用一律由使用方酒吧
 * 承担——包括但不限于该人员在该酒吧促成订单产生的提成」；BSM:1719「月结定格的应发部分作代收代付、不计商户收入」；BSM:1787「一个周期一旦关账，
 * 这个已核算月份的费用就不能再改」；决策台账 E-01、DEC-R4-2026-08-04-60。
 *
 * <p>夹具随测试事务回滚：综合体、酒吧甲与酒吧乙（经营主体都是 E）2024-01-01 建档，月份 2024-11。甲的本店员工发放主体 E，工资带小费 2000、
 * 服务费 1500，个税 5000；派驻员工所属主体 C、在甲工作、工资由 C 发，在甲促成两笔提成 3000、1200；乙的本店员工发放主体 E，乙该月已有已审批正式分红单。
 * 工资计算与定格由平台人事、提成月结由 C 的人事、费用挂接与正式分红单由平台财务，都按前端蛇形键走真实接口与授权链；1200 那笔账单作废后的应收冲回
 * 照 BarBillAnomalyService 写法直接落库。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${COMPLEX_DATABASE_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=${COMPLEX_DATABASE_USERNAME:complex}",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class MerchantExpensePayrollAttachJdbcIntegrationTests {

    private static final String MONTH = "2024-11";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_mep_" + s;
    private final String entity = "ent_mep_e_" + s;
    private final String company = "ent_mep_c_" + s;
    private final String barA = "mer_mep_a_" + s;
    private final String barB = "mer_mep_b_" + s;
    private final String local = "usr_mep_local_" + s;
    private final String dispatched = "usr_mep_disp_" + s;
    private final String lockedLocal = "usr_mep_lock_" + s;
    private final String hrId = "usr_mep_hr_" + s;
    private RequestPostProcessor hr;
    private RequestPostProcessor companyHr;
    private RequestPostProcessor finance;
    private RequestPostProcessor arFinance;

    @BeforeEach
    void seed() {
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', ?, 'active', TIMESTAMPTZ '2024-01-01 00:00:00+08', now())", project, "人工挂接综合体" + s);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "人工挂接酒吧公司" + s);
        for (String bar : List.of(barA, barB)) {
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, project_id, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', ?, ?, 'active', TIMESTAMPTZ '2024-01-01 00:00:00+08', now())", bar, "人工挂接酒吧" + bar, entity, project);
            jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, period_type, revenue_domains, payout_pay_slot, status, effective_from)"
                    + " VALUES (?, ?, 'usr_mep_principal', 'monthly', 'bar', 1, 'active', DATE '2000-01-01')", "divp_" + bar, bar);
        }
        // 210-R3 第十八批裁决 42 出单闸前提：经营主体 E 各月已有生效税费登记。
        com.complex.platform.support.EntityTaxFixture.taxDeclaredForAllMonths(jdbc, barA);
        employee(local, barA, entity);
        employee(dispatched, null, company);
        employee(lockedLocal, barB, entity);
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2024-11-01', 'active', now())", "dsp_mep_" + s, dispatched, company, barA, project);
        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        hr = fixture.staff(hrId, "platform_admin", project, null, "staff.payroll.manage");
        companyHr = fixture.staff("usr_mep_chr_" + s, "staff", company, null, "staff.payroll.manage");
        finance = fixture.staff("usr_mep_fin_" + s, "platform_admin", project, null,
                "finance.merchant_expense.manage", "finance.dividend.manage");
        arFinance = fixture.staff("usr_mep_ar_" + s, "platform_admin", project, null, "finance.ar_ap.manage", "finance.ar_ap.view");
        markRangeFinal(jdbc, "bar", barA, LocalDate.of(2024, 11, 1), LocalDate.of(2024, 11, 30));
        // 乙 2024-11 已出已审批正式分红单（关账）。
        jdbc.update("INSERT INTO dividend_statements (id, merchant_id, plan_id, kind, period_label, period_start, period_end,"
                + " principal_user_id, platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,"
                + " revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent, principal_gross_cent,"
                + " tax_cent, principal_net_cent, status) VALUES (?, ?, ?, 'official', ?, DATE '2024-11-01', DATE '2024-11-30',"
                + " 'usr_mep_principal', 8000, 2000, 'bar', TRUE, 'rent_allocation,energy,property_fee,labor,amortization,other',"
                + " 0, 0, 0, 0, 0, 0, 0, 0, 0, 'approved')", "divs_mep_" + s, barB, "divp_" + barB, MONTH);
    }

    // 修复前自动挂接不接工资单与提成拨付：响应没有 payroll_inserted，第一条断言即红。
    @Test
    void payrollLaborAndDispatchCommissionTransfersAttachToTheBarWhoseEntityPays() throws Exception {
        allocations();
        String localStatement = settle(local, barA, entity, 100000, 5000);
        assertThat(jdbc.queryForMap("SELECT total_cent, tax_cent, tip_cent, service_fee_cent FROM staff_payroll_statements WHERE id = ?",
                localStatement)).containsAllEntriesOf(Map.of("total_cent", 98500L, "tax_cent", 5000L, "tip_cent", 2000L, "service_fee_cent", 1500L));
        commission("one", barA, dispatched, 3000);
        String voided = commission("two", barA, dispatched, 1200);
        String dispatchedStatement = settle(dispatched, barA, company, 80000, 0);
        String lockedStatement = settle(lockedLocal, barB, entity, 50000, 0);
        postJson(companyHr, "/api/v1/staff/commission-settlements/close",
                "{\"idempotency_key\":\"mep-close-" + s + "\",\"month\":\"" + MONTH + "\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.settlements").value(1));
        String transfer = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'dispatch_commission_transfer'"
                + " AND direction = 'payable' AND merchant_id = ?", String.class, barA);
        String reversal = "arap_dcr_mep_" + s;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, 'receivable', ?, 'dispatch_commission_transfer', ?, 1200, 0, 1200, 'CNY', DATE '2024-12-05', ?,"
                + " 'pending_collection', now(), now(), ?, ?)", reversal, "ARAP-DCR-MEP-" + s, company, voided, MONTH, barA, project);

        sync("mep-sync-1-" + s)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payroll_inserted").value(3))
                .andExpect(jsonPath("$.data.drift[?(@.source == 'auto_payroll')]").isEmpty());
        Map<String, Long> attached = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT source_ref, amount_cent, expense_type FROM merchant_expense_entries"
                + " WHERE merchant_id = ? AND period = ? AND source = 'auto_payroll'", barA, MONTH)) {
            assertThat(row.get("expense_type")).isEqualTo("labor");
            attached.put((String) row.get("source_ref"), ((Number) row.get("amount_cent")).longValue());
        }
        assertThat(attached).isEqualTo(Map.of(localStatement, 100000L, transfer, 4200L, reversal, -1200L));
        assertThat(note(transfer)).isEqualTo("派驻、营销人员提成拨付（应付单 "
                + jdbc.queryForObject("SELECT item_no FROM ar_ap_items WHERE id = ?", String.class, transfer) + "）");
        assertThat(note(reversal)).isEqualTo("派驻、营销人员提成作废冲回（应收单 ARAP-DCR-MEP-" + s + "）");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant_expense_entries WHERE source_ref IN (?, ?)", Integer.class,
                dispatchedStatement, lockedStatement)).isZero();
        sync("mep-sync-2-" + s).andExpect(status().isOk()).andExpect(jsonPath("$.data.payroll_inserted").value(0));

        String statement = JsonPath.read(postJson(finance, "/api/v1/finance/dividends/statements/compute",
                        "{\"idempotency_key\":\"mep-div-" + s + "\",\"period_label\":\"" + MONTH + "\",\"kind\":\"official\","
                                + "\"merchant_id\":\"" + barA + "\"}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.computed[0].id");
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'expense_labor'",
                Long.class, statement)).isEqualTo(-103000L);
    }

    // 18AC 复核修复（BSM:1143「人员所属主体只承担该人员的基本薪资、社保和其他常规报酬……除此之外的一切费用一律由使用方酒吧承担——包括但不限于
    // 该人员在该酒吧促成订单产生的提成」）：甲的本店员工（档案商户甲、所属主体为甲经营主体 E）经后台派驻登记派到经营主体不同的酒吧丙，在丙促成的
    // 提成 3000 经提成月结由丙拨付给 E、挂丙的人工类；甲挂这张工资单时扣掉这笔，只留基本工资与在甲本店促成的 1200。
    // 修复前甲整张工资单 104200 挂进人工类（丙那笔被两家各算一次），甲人工类金额断言即红。
    @Test
    void barStaffDispatchedToAnotherBarHasCommissionThereBorneOnlyByThatBar() throws Exception {
        String otherEntity = "ent_mep_f_" + s, barC = "mer_mep_c_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", otherEntity, "人工挂接另一酒吧公司" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', TIMESTAMPTZ '2024-01-01 00:00:00+08', now())", barC, "人工挂接酒吧" + barC, otherEntity, project);
        markRangeFinal(jdbc, "bar", barC, LocalDate.of(2024, 11, 1), LocalDate.of(2024, 11, 30));
        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        postJson(fixture.staff("usr_mep_dop_" + s, "platform_admin", project, null, "staff.profile.review"), "/api/v1/staff/dispatches",
                "{\"idempotency_key\":\"mep-dsp-" + s + "\",\"user_id\":\"" + local + "\",\"merchant_id\":\"" + barC
                        + "\",\"start_date\":\"2024-11-01\",\"note\":\"派驻到另一家酒吧\"}")
                .andExpect(status().isOk());
        commission("there", barC, local, 3000);
        commission("here", barA, local, 1200);
        String localStatement = settle(local, barA, entity, 100000, 0);
        assertThat(jdbc.queryForObject("SELECT total_cent FROM staff_payroll_statements WHERE id = ?", Long.class, localStatement))
                .isEqualTo(104200L);
        postJson(fixture.staff("usr_mep_ehr_" + s, "staff", entity, null, "staff.payroll.manage"), "/api/v1/staff/commission-settlements/close",
                "{\"idempotency_key\":\"mep-close-e-" + s + "\",\"month\":\"" + MONTH + "\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.settlements").value(1));
        String transfer = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'dispatch_commission_transfer'"
                + " AND direction = 'payable' AND merchant_id = ? AND counterparty_id = ? AND amount_cent = 3000", String.class, barC, entity);

        sync("mep-sync-d1-" + s).andExpect(status().isOk()).andExpect(jsonPath("$.data.payroll_inserted").value(2));
        assertThat(labor(barA)).isEqualTo(Map.of(localStatement, 101200L));
        assertThat(labor(barC)).isEqualTo(Map.of(transfer, 3000L));
        sync("mep-sync-d2-" + s).andExpect(status().isOk()).andExpect(jsonPath("$.data.payroll_inserted").value(0));

        String statement = JsonPath.read(postJson(finance, "/api/v1/finance/dividends/statements/compute",
                        "{\"idempotency_key\":\"mep-div-d-" + s + "\",\"period_label\":\"" + MONTH + "\",\"kind\":\"official\","
                                + "\"merchant_id\":\"" + barA + "\"}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.computed[0].id");
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'expense_labor'",
                Long.class, statement)).isEqualTo(-101200L);
    }

    // 第十八批 CR 段第 395 条（BSM:1143「……除此之外的一切费用一律由使用方酒吧承担——包括但不限于该人员在该酒吧促成订单产生的提成」；第十八批裁决 82
    // 「自动补记调整、多退少补」）：甲的本店员工派驻到丙期间在丙促成的提成经卡座提成追溯少补 500——提成台账记追溯调整行、丙向发放主体 E 追加拨付应付 500
    // （照 CommissionRateRetroRecalculator 写法直接落库）；甲挂这张工资单时把这行同 18AC 那笔一样扣掉，丙的人工类挂这笔拨付。
    // 修复前甲按 101700 挂（追溯差额被两家各算一次），甲人工类金额断言即红。
    // 18CR 复核修复：另一笔多退 200 记应收——丙的人工类这两笔的说明取提成台账行的说明（追溯调整，不是提成拨付或作废冲回）。修复前多退那笔
    // 写成「提成作废冲回」、少补那笔写成「提成拨付」，说明断言红。
    @Test
    void retroAdjustmentOfCommissionAtDispatchedBarIsBorneOnlyByThatBar() throws Exception {
        String otherEntity = "ent_mep_f_" + s, barC = "mer_mep_c_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", otherEntity, "人工挂接另一酒吧公司" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', TIMESTAMPTZ '2024-01-01 00:00:00+08', now())", barC, "人工挂接酒吧" + barC, otherEntity, project);
        markRangeFinal(jdbc, "bar", barC, LocalDate.of(2024, 11, 1), LocalDate.of(2024, 11, 30));
        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        postJson(fixture.staff("usr_mep_dop_" + s, "platform_admin", project, null, "staff.profile.review"), "/api/v1/staff/dispatches",
                "{\"idempotency_key\":\"mep-dsp-" + s + "\",\"user_id\":\"" + local + "\",\"merchant_id\":\"" + barC
                        + "\",\"start_date\":\"2024-11-01\",\"note\":\"派驻到另一家酒吧\"}")
                .andExpect(status().isOk());
        commission("there", barC, local, 3000);
        commission("here", barA, local, 1200);
        String ledger = "scr_mep_" + s, retroTransfer = "arap_scr_mep_" + s;
        String back = "scr_mep_back_" + s, retroBack = "arap_scr_mep_back_" + s;
        String ledgerNote = "卡座提成追溯补付（账单 B-MEP-" + s + "，营业日 2024 年 11 月 20 日）";
        String backNote = "卡座提成追溯追收（账单 B-MEP-" + s + "，营业日 2024 年 11 月 20 日）";
        for (Map.Entry<String, Long> row : Map.of(ledger, 500L, back, -200L).entrySet()) {
            jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                    + " VALUES (?, ?, ?, 'settlement_retro', ?, ?, ?, now(), ?)", row.getKey(), local, MONTH, "scra_mep_" + s, row.getValue(),
                    row.getValue() > 0 ? ledgerNote : backNote, project);
        }
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, 'payable', ?, 'dispatch_commission_transfer', ?, 500, 0, 500, 'CNY', DATE '2024-12-05', ?,"
                + " 'pending_payment', now(), now(), ?, ?)", retroTransfer, "ARAP-SCR-MEP-" + s, entity, ledger, MONTH, barC, project);
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, 'receivable', ?, 'dispatch_commission_transfer', ?, 200, 0, 200, 'CNY', DATE '2024-12-05', ?,"
                + " 'pending_collection', now(), now(), ?, ?)", retroBack, "ARAP-SCRB-MEP-" + s, entity, back, MONTH, barC, project);
        String localStatement = settle(local, barA, entity, 100000, 0);
        assertThat(jdbc.queryForObject("SELECT total_cent FROM staff_payroll_statements WHERE id = ?", Long.class, localStatement))
                .isEqualTo(104500L);
        postJson(fixture.staff("usr_mep_ehr_" + s, "staff", entity, null, "staff.payroll.manage"), "/api/v1/staff/commission-settlements/close",
                "{\"idempotency_key\":\"mep-close-e-" + s + "\",\"month\":\"" + MONTH + "\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.settlements").value(1));
        String transfer = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'dispatch_commission_transfer'"
                + " AND direction = 'payable' AND merchant_id = ? AND counterparty_id = ? AND amount_cent = 3000", String.class, barC, entity);

        sync("mep-sync-r1-" + s).andExpect(status().isOk()).andExpect(jsonPath("$.data.payroll_inserted").value(4));
        assertThat(labor(barA)).isEqualTo(Map.of(localStatement, 101200L));
        assertThat(labor(barC)).isEqualTo(Map.of(transfer, 3000L, retroTransfer, 500L, retroBack, -200L));
        assertThat(note(retroTransfer)).isEqualTo("派驻、营销人员" + ledgerNote + "（应付单 ARAP-SCR-MEP-" + s + "）");
        assertThat(note(retroBack)).isEqualTo("派驻、营销人员" + backNote + "（应收单 ARAP-SCRB-MEP-" + s + "）");
    }

    // 第十八批 DH 段第 395 条 EC-R1 三（2026-12-02 EC-Q5「执行月一次减」、EC-Q5b）：本店员工的追溯扣回在执行当月记原单酒吧一次足额（mex_arr_），
    // 工资单那张店的人工不含追溯行。旧码甲只按工资单 70000 挂、没有 mex_arr_，红。
    @Test
    void homeBarClawbackTakenOnceInExecutionMonth() throws Exception {
        String ledger = "scr_mep_h_" + s;
        retro(ledger, commission("h", barA, local, 3000), MONTH, -30000);
        String statement = settle(local, barA, entity, 100000, 0);
        sync("mep-sync-h-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).isEqualTo(Map.of(statement, 103000L, ledger, -30000L));
        assertThat(note(ledger)).endsWith("（执行当月一次计足额，以后工资里接着扣的不再计）");
        sync("mep-sync-h2-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).hasSize(2);
    }

    // EC-Q5c：员工调到乙后执行——扣回记原单那家甲，乙只按工资单（不含追溯行）。把店换成工资单那张店即记到乙，红。
    @Test
    void transferredEmployeeChargedToOriginalBar() throws Exception {
        String barD = otherBar("d", entity);
        String ledger = "scr_mep_t_" + s;
        retro(ledger, commission("t", barA, local, 3000), MONTH, -30000);
        String statement = settle(local, barD, entity, 100000, 0);
        sync("mep-sync-t-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).isEqualTo(Map.of(ledger, -30000L));
        assertThat(labor(barD)).isEqualTo(Map.of(statement, 103000L));
        // 执行当月甲分红「费用·人工」少 30000（甲本月没有别的人工）。
        String dividend = JsonPath.read(postJson(finance, "/api/v1/finance/dividends/statements/compute",
                        "{\"idempotency_key\":\"mep-div-t-" + s + "\",\"period_label\":\"" + MONTH + "\",\"kind\":\"official\","
                                + "\"merchant_id\":\"" + barA + "\"}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.computed[0].id");
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'expense_labor'",
                Long.class, dividend)).isEqualTo(30000L);
    }

    // 总案 analogies：调店员工另一份追溯少补 +5000 也记原单甲，乙的工资单人工不含它。
    @Test
    void topUpOfTransferredEmployeeChargedToOriginalBar() throws Exception {
        String barD = otherBar("d", entity);
        String ledger = "scr_mep_u_" + s;
        retro(ledger, commission("u", barA, local, 3000), MONTH, 5000);
        String statement = settle(local, barD, entity, 100000, 0);
        sync("mep-sync-u-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).isEqualTo(Map.of(ledger, 5000L));
        assertThat(labor(barD)).isEqualTo(Map.of(statement, 103000L));
    }

    // 已-10：派驻到别家（丙，另一经营主体）挂过拨付的追溯行由丙经拨付拿回，甲与丙都没有 mex_arr_。
    @Test
    void dispatchedRetroNotOnHomeBar() throws Exception {
        String barC = otherBar("c", "ent_mep_f_" + s);
        String ledger = "scr_mep_dp_" + s;
        retro(ledger, commission("dp", barC, local, 3000), MONTH, -500);
        transfer(ledger, barC, 500);
        String statement = settle(local, barA, entity, 100000, 0);
        sync("mep-sync-dp-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).isEqualTo(Map.of(statement, 103000L));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_expense_entries WHERE id LIKE 'mex\\_arr\\_%' AND source_ref = ?",
                Integer.class, ledger)).isZero();
    }

    // EC-R3（EC-Q5、EC-Q5c）：执行时已离职结算、整笔记应收（arap_src_rx_）——挂应收当月甲（原单）多一行 −20000，派驻丙那行不记，甲没有 mex_arr_；再同步不增。
    @Test
    void leaverReceivableReducesHomeBarLabor() throws Exception {
        String barC = otherBar("c", entity);
        String statement = settle(local, barA, entity, 100000, 0);
        String home = "scr_mep_lh_" + s, away = "scr_mep_la_" + s;
        retro(home, commission("lh", barA, local, 3000), MONTH, -20000);
        retro(away, commission("la", barC, local, 3000), MONTH, -10000);
        transfer(away, barC, 10000);
        String root = receivable(statement, "arap_src_rx_", Map.of(home, 20000L, away, 10000L));
        sync("mep-sync-lr-" + s).andExpect(status().isOk());
        Map<String, Long> a = labor(barA);
        assertThat(a).containsEntry(statement, 100000L).hasSize(2);
        assertThat(a.values()).contains(-20000L);
        assertThat(jdbc.queryForObject("SELECT note FROM merchant_expense_entries WHERE id LIKE 'mex\\_aer\\_%' AND merchant_id = ?", String.class, barA))
                .contains("离职员工应收单 " + itemNo(root));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_expense_entries WHERE id LIKE 'mex\\_aer\\_%' AND merchant_id = ?",
                Integer.class, barC)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_expense_entries WHERE id LIKE 'mex\\_arr\\_%' AND merchant_id = ?",
                Integer.class, barA)).isZero();
        sync("mep-sync-lr2-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).hasSize(2);
        // EC-R3 分红：甲当月正式分红单「费用·人工」含 −20000 那行（人工合计少 20000）。
        String dividend = JsonPath.read(postJson(finance, "/api/v1/finance/dividends/statements/compute",
                        "{\"idempotency_key\":\"mep-div-lr-" + s + "\",\"period_label\":\"" + MONTH + "\",\"kind\":\"official\","
                                + "\"merchant_id\":\"" + barA + "\"}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.computed[0].id");
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'expense_labor'",
                Long.class, dividend)).isEqualTo(-80000L);
    }

    // EC-Q5c：离职单那张店是乙、原单在甲 → 离职员工应收那行记甲。把店改回离职单的店即记到乙，红。
    @Test
    void leaverOfOtherStoreChargedToOriginalBar() throws Exception {
        String barD = otherBar("d", entity);
        String statement = settle(local, barD, entity, 100000, 0);
        String ledger = "scr_mep_lo_" + s;
        retro(ledger, commission("lo", barA, local, 3000), MONTH, -30000);
        receivable(statement, "arap_src_rx_", Map.of(ledger, 30000L));
        sync("mep-sync-lo-" + s).andExpect(status().isOk());
        assertThat(labor(barA).values()).containsExactly(-30000L);
        assertThat(labor(barD)).isEqualTo(Map.of(statement, 100000L));
    }

    // 第 1194 条（PGM:497「四类主体可分属不同公司」）：原单酒吧的经营主体是别的公司、结算公司才是发薪公司 → 离职员工应收照样减这家的人工。只认经营主体即不减，红。
    @Test
    void leaverChargedToTheBarWhoseSettlementCompanyPaid() throws Exception {
        String barM = otherBar("m", "ent_mep_f_" + s);
        jdbc.update("UPDATE merchants SET settlement_entity_id = ? WHERE id = ?", entity, barM);
        String statement = settle(local, barA, entity, 100000, 0);
        String ledger = "scr_mep_lm_" + s;
        retro(ledger, commission("lm", barM, local, 3000), MONTH, -30000);
        receivable(statement, "arap_src_rx_", Map.of(ledger, 30000L));
        sync("mep-sync-lm-" + s).andExpect(status().isOk());
        assertThat(labor(barM).values()).containsExactly(-30000L);
    }

    // EC-Q5：在职时执行、执行月已一次减足额（mex_arr_），离职后剩的记应收（arap_src_rr_）→ 不再有 mex_aer_。去掉 rx 条件即再减一次，红。
    @Test
    void inServiceLeftoverNotBookedTwice() throws Exception {
        String ledger = "scr_mep_in_" + s;
        retro(ledger, commission("in", barA, local, 3000), MONTH, -30000);
        String statement = settle(local, barA, entity, 10000, 0);
        receivable(statement, "arap_src_rr_", Map.of(ledger, 20000L));
        sync("mep-sync-in-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).isEqualTo(Map.of(statement, 13000L, ledger, -30000L));
    }

    // EC-R2 五、EC-R3 一：作废冲回（scrv_ 经明细 reversal_ref 找回原单）在冲回当月记甲 +20000，只一次。
    @Test
    void cancelledReceivableAddsBackOnce() throws Exception {
        String statement = settle(local, barA, entity, 100000, 0);
        String ledger = "scr_mep_cr_" + s;
        retro(ledger, commission("cr", barA, local, 3000), MONTH, -20000);
        receivable(statement, "arap_src_rx_", Map.of(ledger, 20000L));
        String back = "scrv_" + com.complex.platform.common.Hashing.idempotencyCode(ledger);
        jdbc.update("UPDATE settlement_config_retro_items SET reversal_ref = ? WHERE adjustment_ref = ?", back, ledger);
        ledgerRow(back, "2024-12", 20000, "卡座提成追溯冲回（账单 B-MEP-" + s + "）");
        syncAt("mep-sync-cr-" + s, "2024-12").andExpect(status().isOk());
        assertThat(laborAt(barA, "2024-12")).isEqualTo(Map.of(back, 20000L));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_expense_entries WHERE id LIKE 'mex\\_aer\\_%' AND amount_cent > 0"
                + " AND merchant_id = ?", Integer.class, barA)).isZero();
    }

    // EC-Q5a（题面例）：执行月甲已减 30000、剩 20000 记应收（rr）；财务转坏账 20000 → 转坏账当月甲加回 +20000、说明写明；再同步不增。旧码无转坏账接口，红。
    @Test
    void badDebtAddsBackToOriginalBar() throws Exception {
        String ledger = "scr_mep_bd_" + s;
        retro(ledger, commission("bd", barA, local, 3000), MONTH, -30000);
        String statement = settle(local, barA, entity, 10000, 0);
        sync("mep-sync-bd0-" + s).andExpect(status().isOk());
        String root = receivable(statement, "arap_src_rr_", Map.of(ledger, 20000L));
        badDebt(root, 20000).andExpect(status().isOk());
        syncAt("mep-sync-bd1-" + s, now()).andExpect(status().isOk());
        Map<String, Long> added = laborAt(barA, now());
        assertThat(added.values()).containsExactly(20000L);
        assertThat(jdbc.queryForObject("SELECT note FROM merchant_expense_entries WHERE id LIKE 'mex\\_aru\\_%' AND merchant_id = ?", String.class, barA))
                .isEqualTo("离职员工提成追收转坏账，加回人工（离职员工应收单 " + itemNo(root) + "）");
        syncAt("mep-sync-bd2-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now())).isEqualTo(added);
    }

    // 套用「已办完离职结算整笔挂的也加回」：rx 应收转坏账，按 mex_aer_ 那行的店加回。
    @Test
    void badDebtOfSettledLeaverAlsoAddedBack() throws Exception {
        String statement = settle(local, barA, entity, 100000, 0);
        String ledger = "scr_mep_sl_" + s;
        retro(ledger, commission("sl", barA, local, 3000), MONTH, -30000);
        String root = receivable(statement, "arap_src_rx_", Map.of(ledger, 30000L));
        sync("mep-sync-sl0-" + s).andExpect(status().isOk());
        badDebt(root, 30000).andExpect(status().isOk());
        syncAt("mep-sync-sl1-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactly(30000L);
    }

    // EC-Q5a「只有派驻到别家、由别的公司发薪的，才只由发薪公司担」：应收 20000＝甲本店 15000＋派驻丙 5000（丙已挂拨付）→ 甲 +15000、丙没有。
    @Test
    void badDebtOfDispatchedPartNotAddedBack() throws Exception {
        String barC = otherBar("c", entity);
        String home = "scr_mep_1_" + s, away = "scr_mep_2_" + s;
        retro(home, commission("dh", barA, local, 3000), MONTH, -15000);
        retro(away, commission("dc", barC, local, 3000), MONTH, -5000);
        transfer(away, barC, 5000);
        String statement = settle(local, barA, entity, 0, 0);
        sync("mep-sync-dd0-" + s).andExpect(status().isOk());
        String root = receivable(statement, "arap_src_rr_", Map.of(home, 15000L, away, 5000L));
        badDebt(root, 20000).andExpect(status().isOk());
        syncAt("mep-sync-dd1-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactly(15000L);
        assertThat(laborAt(barC, now())).isEmpty();
    }

    // EC-Q5a-5：甲、乙同由甲公司经营，两行各 −10000；先转 10000 摊到先建的甲那行、再转 10000 摊到乙。可摊额不减前次已摊即两次都摊到甲，红。
    @Test
    void partialBadDebtAllocatesFrontToBack() throws Exception {
        String barD = otherBar("d", entity);
        String first = "scr_mep_1_" + s, second = "scr_mep_2_" + s;
        retro(first, commission("pa", barA, local, 3000), MONTH, -10000);
        retro(second, commission("pd", barD, local, 3000), MONTH, -10000);
        String statement = settle(local, barA, entity, 0, 0);
        sync("mep-sync-pa0-" + s).andExpect(status().isOk());
        String root = receivable(statement, "arap_src_rr_", Map.of(first, 10000L, second, 10000L));
        badDebt(root, 10000).andExpect(status().isOk());
        syncAt("mep-sync-pa1-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactly(10000L);
        assertThat(laborAt(barD, now())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT display_label FROM ar_ap_items WHERE origin_item_id = ? AND id LIKE 'arap\\_rus\\_%'", String.class, root))
                .endsWith("（已转坏账 100.00 元）");
        badDebt(root, 10000).andExpect(status().isOk());
        syncAt("mep-sync-pa2-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactly(10000L);
        assertThat(laborAt(barD, now()).values()).containsExactly(10000L);
    }

    // EC-Q5a-6：最高权限撤销后的同步把加回过的减回（mex_arv_），说明写明；再同步不增。删减回那句即不减，红。
    @Test
    void revokeReducesInRevokeMonth() throws Exception {
        String root = writtenOffRoot("rv");
        syncAt("mep-sync-rv1-" + s, now()).andExpect(status().isOk());
        String id = jdbc.queryForObject("SELECT id FROM staff_retro_bad_debts WHERE receivable_item_id = ?", String.class, root);
        revoke(root, id).andExpect(status().isOk());
        syncAt("mep-sync-rv2-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactlyInAnyOrder(20000L, -20000L);
        assertThat(jdbc.queryForObject("SELECT note FROM merchant_expense_entries WHERE id LIKE 'mex\\_arv\\_%' AND merchant_id = ?", String.class, barA))
                .isEqualTo("离职员工提成追收撤销转坏账，减回人工（离职员工应收单 " + itemNo(root) + "）");
        syncAt("mep-sync-rv3-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now())).hasSize(2);
    }

    // EC-Q5a-6：同月转坏账又撤销、月底只同步一次 → 加回与减回各一行、净额 0。两句并成一句（子查询看不到本句刚插的 mex_aru_）即漏记减回，红。
    @Test
    void sameMonthWriteOffAndRevokeOneSync() throws Exception {
        String root = writtenOffRoot("sm");
        String id = jdbc.queryForObject("SELECT id FROM staff_retro_bad_debts WHERE receivable_item_id = ?", String.class, root);
        revoke(root, id).andExpect(status().isOk());
        syncAt("mep-sync-sm1-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactlyInAnyOrder(20000L, -20000L);
        syncAt("mep-sync-sm2-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now())).hasSize(2);
    }

    // EC-R1 三 1、三 2（EC-Q5）：执行时甲 11 月工资单已定格（台账行 month 11 月）——12 月工资单首扣（来源不带 #）、1 月接着扣（#100000）；11 月同步记 mex_arr_
    // −300000，12 月、1 月工资单人工把扣回行加回、不再减。只剔带 # 的行（首扣换成足额写法）即 12 月再减 100000，红。
    @Test
    void firstTakeAfterExecutionMonth() throws Exception {
        String commissionId = commission("ft", barA, local, 3000);
        String november = settle(local, barA, entity, 100000, 0);
        String ledger = "scr_mep_ft_" + s;
        retro(ledger, commissionId, MONTH, -300000);
        sync("mep-sync-ft0-" + s).andExpect(status().isOk());
        assertThat(labor(barA)).isEqualTo(Map.of(november, 103000L, ledger, -300000L));
        String december = settleIn(local, barA, entity, 100000, 0, "2024-12");
        syncAt("mep-sync-ft1-" + s, "2024-12").andExpect(status().isOk());
        assertThat(laborAt(barA, "2024-12")).isEqualTo(Map.of(december, 100000L));
        String january = settleIn(local, barA, entity, 100000, 0, "2025-01");
        syncAt("mep-sync-ft2-" + s, "2025-01").andExpect(status().isOk());
        assertThat(laborAt(barA, "2025-01")).isEqualTo(Map.of(january, 100000L));
        assertThat(jdbc.queryForList("SELECT source_id FROM staff_payroll_statement_lines WHERE statement_id IN (?, ?)"
                + " AND source_type = 'staff_commission_ledger' AND (source_id = ? OR source_id LIKE ?)", String.class, december, january, ledger,
                ledger + "#%")).containsExactlyInAnyOrder(ledger, ledger + "#100000");
    }

    // EC-R1 三 1、EC-R5（EC-Q5）：执行月甲已减 300000（11 月工资单扣 103000），12 月作废原账单 → scrv_ +300000；12 月工资单那两行（+300000 与接着扣的
    // −197000）都不计进甲的工资单人工，12 月甲多一行 mex_arr_（scrv_）+300000，两月追溯影响合计 0。三 1 只剔负额即 +300000 记两次，红。
    @Test
    void voidAfterPartialClawbackNetsToZero() throws Exception {
        String ledger = "scr_mep_vz_" + s;
        retro(ledger, commission("vz", barA, local, 3000), MONTH, -300000);
        settle(local, barA, entity, 100000, 0);
        sync("mep-sync-vz0-" + s).andExpect(status().isOk());
        String back = "scrv_" + com.complex.platform.common.Hashing.idempotencyCode(ledger);
        jdbc.update("UPDATE settlement_config_retro_items SET reversal_ref = ? WHERE adjustment_ref = ?", back, ledger);
        ledgerRow(back, "2024-12", 300000, "卡座提成追溯冲回（账单 B-MEP-" + s + " 已作废）");
        String december = settleIn(local, barA, entity, 100000, 0, "2024-12");
        syncAt("mep-sync-vz1-" + s, "2024-12").andExpect(status().isOk());
        assertThat(laborAt(barA, "2024-12")).isEqualTo(Map.of(december, 100000L, back, 300000L));
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM merchant_expense_entries WHERE merchant_id = ? AND id LIKE 'mex\\_arr\\_%'",
                Long.class, barA)).isZero();
    }

    // EC-Q5c：调到乙后执行、离职剩的记应收再转坏账 → 加回甲（原单、减项所在那家），乙没有。把店换成离职单那张工资单的店即记到乙，红。
    @Test
    void badDebtAfterTransferGoesToOriginalBar() throws Exception {
        String barD = otherBar("d", entity);
        String ledger = "scr_mep_bt_" + s;
        retro(ledger, commission("bt", barA, local, 3000), MONTH, -30000);
        String statement = settle(local, barD, entity, 10000, 0);
        sync("mep-sync-bt0-" + s).andExpect(status().isOk());
        String root = receivable(statement, "arap_src_rr_", Map.of(ledger, 20000L));
        badDebt(root, 20000).andExpect(status().isOk());
        syncAt("mep-sync-bt1-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactly(20000L);
        assertThat(laborAt(barD, now())).isEmpty();
    }

    // EC-R10 五：执行时甲公司发薪（甲 mex_arr_ −30000），后来改由别的公司发薪、离职剩 20000 转应收（离职单发薪公司不是甲公司）→ 转坏账当月甲加回 +20000。
    // 按离职单的发薪公司重判即不加回，红。
    @Test
    void badDebtAfterPayerChangeAddsBackWhereReduced() throws Exception {
        String ledger = "scr_mep_pc_" + s;
        retro(ledger, commission("pc", barA, local, 3000), MONTH, -30000);
        settle(local, barA, entity, 10000, 0);
        sync("mep-sync-pc0-" + s).andExpect(status().isOk());
        String leave = "sps_mep_pc_" + s;
        jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, total_cent, payer_company_id, project_id, statement_kind)"
                + " VALUES (?, ?, '2025-03', 0, ?, ?, 'termination')", leave, local, "ent_mep_g_" + s, project);
        String root = receivable(leave, "arap_src_rr_", Map.of(ledger, 20000L));
        badDebt(root, 20000).andExpect(status().isOk());
        syncAt("mep-sync-pc1-" + s, now()).andExpect(status().isOk());
        assertThat(laborAt(barA, now()).values()).containsExactly(20000L);
    }

    // EC-R10 五（EC-Q5a-9「只在酒吧费用明细和分红单人工明细里写明」、EC-Q5a-10）：转坏账加回那行进分红单「费用·人工」明细。旧码没有转坏账接口，红。
    @Test
    void badDebtShownInDividendLaborLine() throws Exception {
        String root = writtenOffRoot("dv");
        jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE id = (SELECT reversal_item_id FROM staff_retro_bad_debts WHERE receivable_item_id = ?)",
                MONTH, root);
        sync("mep-sync-dv1-" + s).andExpect(status().isOk());
        String statement = JsonPath.read(postJson(finance, "/api/v1/finance/dividends/statements/compute",
                        "{\"idempotency_key\":\"mep-div-dv-" + s + "\",\"period_label\":\"" + MONTH + "\",\"kind\":\"official\","
                                + "\"merchant_id\":\"" + barA + "\"}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.computed[0].id");
        assertThat(jdbc.queryForObject("SELECT detail FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'expense_labor'", String.class,
                statement)).endsWith("；其中离职员工提成追收转坏账，加回人工（离职员工应收单 " + itemNo(root) + "）200.00 元");
    }

    // EC-R10 五（EC-Q5a-6「撤销当月人工再减回」、EC-Q5a-9）：撤销当月分红单「费用·人工」明细接撤销减回那句。删第六句即不减、明细不含，红。
    @Test
    void revokeShownInDividendLaborLine() throws Exception {
        String root = writtenOffRoot("rd");
        jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE id = (SELECT reversal_item_id FROM staff_retro_bad_debts WHERE receivable_item_id = ?)",
                MONTH, root);
        sync("mep-sync-rd1-" + s).andExpect(status().isOk());
        String id = jdbc.queryForObject("SELECT id FROM staff_retro_bad_debts WHERE receivable_item_id = ?", String.class, root);
        revoke(root, id).andExpect(status().isOk());
        jdbc.update("UPDATE ar_ap_items SET accounting_period = '2024-12' WHERE id = (SELECT revoke_item_id FROM staff_retro_bad_debts WHERE id = ?)", id);
        markRangeFinal(jdbc, "bar", barA, LocalDate.of(2024, 12, 1), LocalDate.of(2024, 12, 31));
        syncAt("mep-sync-rd2-" + s, "2024-12").andExpect(status().isOk());
        assertThat(laborAt(barA, "2024-12").values()).containsExactly(-20000L);
        String statement = JsonPath.read(postJson(finance, "/api/v1/finance/dividends/statements/compute",
                        "{\"idempotency_key\":\"mep-div-rd-" + s + "\",\"period_label\":\"2024-12\",\"kind\":\"official\","
                                + "\"merchant_id\":\"" + barA + "\"}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.computed[0].id");
        assertThat(jdbc.queryForObject("SELECT detail FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'expense_labor'", String.class,
                statement)).endsWith("；其中离职员工提成追收撤销转坏账，减回人工（离职员工应收单 " + itemNo(root) + "）200.00 元");
    }

    // EC-R10 五（EC-Q5a-6）：转坏账当月甲分红已关账、加回没记上 → 撤销当月也不减。去掉 EXISTS 即多减 20000，红。
    @Test
    void revokeOfUnrecordedAddBackNotReduced() throws Exception {
        String root = writtenOffRoot("ur");
        jdbc.update("UPDATE ar_ap_items SET accounting_period = '2024-12' WHERE id = (SELECT reversal_item_id FROM staff_retro_bad_debts WHERE receivable_item_id = ?)",
                root);
        jdbc.update("INSERT INTO dividend_statements (id, merchant_id, plan_id, kind, period_label, period_start, period_end,"
                + " principal_user_id, platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,"
                + " revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent, principal_gross_cent,"
                + " tax_cent, principal_net_cent, status) VALUES (?, ?, ?, 'official', '2024-12', DATE '2024-12-01', DATE '2024-12-31',"
                + " 'usr_mep_principal', 8000, 2000, 'bar', TRUE, 'rent_allocation,energy,property_fee,labor,amortization,other',"
                + " 0, 0, 0, 0, 0, 0, 0, 0, 0, 'approved')", "divs_mep_ur_" + s, barA, "divp_" + barA);
        syncAt("mep-sync-ur1-" + s, "2024-12").andExpect(status().isOk());
        assertThat(laborAt(barA, "2024-12")).isEmpty();
        String id = jdbc.queryForObject("SELECT id FROM staff_retro_bad_debts WHERE receivable_item_id = ?", String.class, root);
        revoke(root, id).andExpect(status().isOk());
        jdbc.update("UPDATE ar_ap_items SET accounting_period = '2025-01' WHERE id = (SELECT revoke_item_id FROM staff_retro_bad_debts WHERE id = ?)", id);
        syncAt("mep-sync-ur2-" + s, "2025-01").andExpect(status().isOk());
        assertThat(laborAt(barA, "2025-01")).isEmpty();
    }

    /** 执行月甲已减 30000（mex_arr_）、剩 20000 记应收（rr）并已整笔转坏账；返回应收原始行编号。 */
    private String writtenOffRoot(String tag) throws Exception {
        String ledger = "scr_mep_" + tag + "_" + s;
        retro(ledger, commission(tag, barA, local, 3000), MONTH, -30000);
        String statement = settle(local, barA, entity, 10000, 0);
        sync("mep-sync-" + tag + "0-" + s).andExpect(status().isOk());
        String root = receivable(statement, "arap_src_rr_", Map.of(ledger, 20000L));
        badDebt(root, 20000).andExpect(status().isOk());
        return root;
    }

    /** 同一综合体另一家酒吧（经营主体 owner，不存在即建）。 */
    private String otherBar(String tag, String owner) {
        String bar = "mer_mep_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now()) ON CONFLICT (id) DO NOTHING", owner, "人工挂接公司" + owner);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', TIMESTAMPTZ '2024-01-01 00:00:00+08', now())", bar, "人工挂接酒吧" + bar, owner, project);
        markRangeFinal(jdbc, "bar", bar, LocalDate.of(2024, 11, 1), LocalDate.of(2024, 11, 30));
        return bar;
    }

    /** 本员工一笔已执行的卡座提成追溯：逐笔明细（所调提成、调整记录＝台账行）与提成台账行。 */
    private void retro(String ledger, String commissionId, String month, long impact) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category) VALUES (?, 'commission_rate', 'bcrc_mep', DATE '2024-11-01', DATE '2024-11-30', '追溯夹具', 'executed', ?,"
                + " 'late_contract') ON CONFLICT DO NOTHING", "scra_mep_" + s, hrId);
        jdbc.update("INSERT INTO settlement_config_retro_items (application_id, phase, document_type, document_id, business_date,"
                + " original_amount_cent, retro_amount_cent, impact_cent, adjustment_ref) VALUES (?, 'executed', 'bar_commission_calculation', ?,"
                + " DATE '2024-11-10', 30000, ?, ?, ?)", "scra_mep_" + s, commissionId, 30000 + impact, impact, ledger);
        ledgerRow(ledger, month, impact, (impact < 0 ? "卡座提成追溯追收" : "卡座提成追溯补付") + "（账单 B-MEP-" + s + "，营业日 2024 年 11 月 10 日）");
    }

    private void ledgerRow(String id, String month, long amount, String note) {
        jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                + " VALUES (?, ?, ?, 'settlement_retro', ?, ?, ?, now(), ?)", id, local, month, "scra_mep_" + s, amount, note, project);
    }

    /** 派驻那家已挂的追溯拨付（source_id＝台账行）。 */
    private void transfer(String ledger, String bar, long amount) {
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, 'receivable', ?, 'dispatch_commission_transfer', ?, ?, 0, ?, 'CNY', DATE '2024-12-05', ?,"
                + " 'pending_collection', now(), now(), ?, ?)", "arap_" + ledger, "ARAP-" + ledger, entity, ledger, amount, amount, MONTH, bar, project);
    }

    /** 离职员工提成追收应收原始行（形状同 CommissionRetroRecovery#bookReceivables），逐台账行来源前缀 prefix；返回编号。 */
    private String receivable(String statement, String prefix, Map<String, Long> parts) {
        String root = "arap_rta_mep_" + key();
        long total = parts.values().stream().mapToLong(Long::longValue).sum();
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id, display_label)"
                + " VALUES (?, ?, 'receivable', ?, 'staff_retro_recovery', ?, ?, 0, ?, 'CNY', DATE '2024-12-05', ?, 'pending_collection', now(), now(),"
                + " NULL, ?, '离职员工人工挂接员工的提成（卡座提成费率追溯追收）')", root, "追溯调整-MEP" + key(), local, statement + ":" + key(), total, total,
                MONTH, project);
        for (Map.Entry<String, Long> part : new java.util.TreeMap<>(parts).entrySet()) {
            jdbc.update("INSERT INTO ar_ap_item_sources (id, ar_ap_item_id, source_type, source_id, amount_cent, created_at)"
                    + " VALUES (?, ?, 'staff_commission_ledger', ?, ?, now())", prefix + key(), root, part.getKey(), part.getValue());
        }
        return root;
    }

    private String itemNo(String id) {
        return jdbc.queryForObject("SELECT item_no FROM ar_ap_items WHERE id = ?", String.class, id);
    }

    private ResultActions badDebt(String root, long amount) throws Exception {
        return postJson(arFinance, "/api/v1/finance/ar-ap-items/" + root + "/bad-debts",
                "{\"idempotency_key\":\"" + key() + "\",\"amount_cent\":" + amount + ",\"reason\":\"员工失联\",\"evidence_attachment_ids\":[]}");
    }

    private ResultActions revoke(String root, String id) throws Exception {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active");
        RequestPostProcessor master = request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
        return postJson(master, "/api/v1/finance/ar-ap-items/" + root + "/bad-debts/" + id + "/revoke", "{\"idempotency_key\":\"" + key() + "\"}");
    }

    private static String now() {
        return YearMonth.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    private Map<String, Long> laborAt(String merchant, String period) {
        Map<String, Long> attached = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT source_ref, amount_cent FROM merchant_expense_entries"
                + " WHERE merchant_id = ? AND period = ? AND source = 'auto_payroll' AND expense_type = 'labor'", merchant, period)) {
            attached.put((String) row.get("source_ref"), ((Number) row.get("amount_cent")).longValue());
        }
        return attached;
    }

    private ResultActions syncAt(String key, String period) throws Exception {
        return postJson(finance, "/api/v1/finance/merchant-expenses/sync-auto",
                "{\"idempotency_key\":\"" + key + "\",\"period\":\"" + period + "\"}");
    }

    private String note(String sourceRef) {
        return jdbc.queryForObject("SELECT note FROM merchant_expense_entries WHERE source_ref = ?", String.class, sourceRef);
    }

    private Map<String, Long> labor(String merchant) {
        Map<String, Long> attached = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT source_ref, amount_cent FROM merchant_expense_entries"
                + " WHERE merchant_id = ? AND period = ? AND source = 'auto_payroll' AND expense_type = 'labor'", merchant, MONTH)) {
            attached.put((String) row.get("source_ref"), ((Number) row.get("amount_cent")).longValue());
        }
        return attached;
    }

    private ResultActions sync(String key) throws Exception {
        return postJson(finance, "/api/v1/finance/merchant-expenses/sync-auto",
                "{\"idempotency_key\":\"" + key + "\",\"period\":\"" + MONTH + "\"}");
    }

    private ResultActions postJson(RequestPostProcessor session, String url, String body) throws Exception {
        return mockMvc.perform(post(url).with(session).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void employee(String user, String merchant, String payer) {
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", user, user, project);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, merchant_id, registration_status, status,"
                + " employment_status, created_at, updated_at) VALUES (?, ?, ?, '人工挂接员工', ?, ?, 'approved', 'active', 'employed', now(), now())",
                "prof_" + user, project, user, payer, merchant);
    }

    /** 甲本店员工已确认的小费、服务费分配（发放主体 E；收款与分配规则链由 BarPayroll 用例覆盖）。 */
    private void allocations() {
        String run = "bpr_mep_" + s;
        jdbc.update("INSERT INTO bar_payroll_runs(id,project_id,merchant_id,month,source_fingerprint,source_snapshot,collected_tip_cent,"
                + "collected_service_fee_cent,payable_tip_cent,payable_service_fee_cent,withheld_service_fee_cent,rounding_residual_cent,"
                + "settlement_entity_id,status,created_by) VALUES(?,?,?,?,?,'{}'::jsonb,2000,1500,2000,1500,0,0,?,'confirmed',?)",
                run, project, barA, MONTH, key(), entity, hrId);
        for (Map.Entry<String, Long> part : Map.of("tip", 2000L, "service_fee", 1500L).entrySet()) {
            jdbc.update("INSERT INTO bar_payroll_allocations(id,run_id,user_id,month,component_type,amount_cent,merchant_id,project_id,"
                    + "payer_company_id,source_bill_ids,rule_version_id,status) VALUES(?,?,?,?,?,?,?,?,?,'[]'::jsonb,?,'confirmed')",
                    key(), run, local, MONTH, part.getKey(), part.getValue(), barA, project, entity, key());
        }
    }

    /** 员工 staff 在酒吧 bar 北京 2024-11-10 12:00 下单、已付清结账的账单及其提成计提；返回提成编号。 */
    private String commission(String tag, String bar, String staff, long amount) {
        String table = "tbl_mep_" + tag + "_" + s, order = "ord_mep_" + tag + "_" + s, bill = "bill_mep_" + tag + "_" + s;
        String id = "cm_mep_" + tag + "_" + s, at = "2024-11-10T12:00:00+08:00";
        jdbc.update("INSERT INTO bar_tables (id, bar_id, table_code, table_name, table_type, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '人工挂接卡座', 'booth', 'available', now(), now())", table, bar, table);
        jdbc.update("INSERT INTO bar_orders (id, bar_id, table_id, order_source, status, total_amount_cent, currency, created_at, updated_at,"
                + " order_type) VALUES (?, ?, ?, 'staff', 'settled', 100000, 'CNY', ?::timestamptz, ?::timestamptz, 'standard')",
                order, bar, table, at, at);
        jdbc.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, table_id, subtotal_amount_cent, payable_amount_cent,"
                + " paid_amount_cent, currency, payment_status, settlement_status, created_at, updated_at, merchant_id, sales_staff_id)"
                + " VALUES (?, ?, ?, ?, ?, 100000, 100000, 100000, 'CNY', 'paid', 'settled', ?::timestamptz, ?::timestamptz, ?, ?)",
                bill, bill, order, bar, table, at, at, bar, staff);
        jdbc.update("INSERT INTO bar_commission_calculations (id, bill_id, sales_staff_id, sales_role_type, commission_base_cent,"
                + " commission_rate_bp, commission_amount_cent, status, created_at, source_bill_id) VALUES (?, ?, ?, 'staff_sales', 100000, 300, ?, 'calculated',"
                + " ?::timestamptz, ?)", id, bill, staff, amount, at, bill);
        return id;
    }

    /** 平台人事按前端请求形状经真实接口算工资原件、（本用例批准税额后）定格；返回工资单编号。 */
    private String settle(String user, String merchant, String payer, long base, long taxCent) throws Exception {
        return settleIn(user, merchant, payer, base, taxCent, MONTH);
    }

    /** 同 settle，工资月份 month（第十八批 DH 段第 395 条 EC-R1 跨月扣回用例）。 */
    private String settleIn(String user, String merchant, String payer, long base, long taxCent, String month) throws Exception {
        String facts = PayrollApprovedFactsFixture.createForSubject(jdbc, json, user, project, merchant, payer, hrId, month, base, 0, null).facts();
        Map<String, Object> data = JsonPath.read(postJson(hr, "/api/v1/staff/payroll/calculations",
                        "{\"idempotency_key\":\"" + key() + "\",\"user_id\":\"" + user + "\",\"month\":\"" + month + "\",\"facts_id\":\""
                                + facts + "\",\"statement_kind\":\"monthly\",\"origin_event_id\":null}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data");
        CalculationDraft calc = json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).convertValue(data, CalculationDraft.class);
        String tax = approvedTax(calc, taxCent);
        return JsonPath.read(postJson(hr, "/api/v1/staff/payroll/settlements",
                        "{\"facts_id\":\"" + facts + "\",\"statement_kind\":\"monthly\",\"calculation_id\":\"" + calc.id()
                                + "\",\"tax_assessment_id\":\"" + tax + "\",\"idempotency_key\":\"" + key() + "\",\"user_id\":\"" + user
                                + "\",\"month\":\"" + month + "\",\"origin_event_id\":null}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.statement.id");
    }

    /** 同 PayrollApprovedCloseFixture.approvedZeroTax，税额由用例指定（真实核税证据链由 Workflow/TaxVersion 测试覆盖）。 */
    private String approvedTax(CalculationDraft calc, long taxCent) {
        String version = "v_" + key(), category = "fixture_" + key(), id = "tax_" + key();
        LocalDate date = YearMonth.parse(calc.month()).atEndOfMonth();
        var bracket = new PayrollTaxVersion.Bracket(1, 0L, null, 10000, 0L, 0, 0L);
        var calculation = new PayrollTaxAssessment.Calculation(version, "V0.01", category, date, "professional_confirmed", "本用例明确批准税额",
                null, calc.beforeTaxCent(), null, null, null, taxCent);
        jdbc.update("INSERT INTO payroll_tax_versions(id,category,version,effective_from,applicability_basis,calculation_basis,rounding_rule,"
                + "brackets,reason,status,created_by,created_at,decided_at) VALUES(?,?,'V0.01',?,'测试已核身份','本用例专业税额原件',"
                + "'truncate_cent_each_step',?::jsonb,'已批准输入夹具','approved',?,now(),now())",
                version, category, date, PayrollApprovedFactsFixture.encode(json, List.of(bracket)), hrId);
        jdbc.update("INSERT INTO payroll_tax_assessments(id,user_id,month,project_id,merchant_id,payer_company_id,category,tax_date,identity_basis,"
                + "transaction_basis,professional_basis,income_cent,source_lines,source_fingerprint,tax_version_id,tax_cent,calculation_snapshot,"
                + "reason,status,created_by,created_at,decided_at,payroll_calculation_id,professional_calculation_reference)"
                + " VALUES(?,?,?,?,?,?,?,?,'测试已核身份','本次完整工资','本用例明确批准税额',?,?::jsonb,?,?,?,?::jsonb,'已批准输入夹具','approved',?,"
                + "now(),now(),?,'测试专业原件')",
                id, calc.userId(), calc.month(), calc.projectId(), calc.merchantId(), calc.payerCompanyId(), category, date, calc.beforeTaxCent(),
                PayrollApprovedFactsFixture.encode(json, List.of(new PayrollTaxAssessment.SourceLine(calc.id(), calc.id(), calc.beforeTaxCent()))),
                calc.sourceFingerprint(), version, taxCent, PayrollApprovedFactsFixture.encode(json, calculation), hrId, calc.id());
        return id;
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
