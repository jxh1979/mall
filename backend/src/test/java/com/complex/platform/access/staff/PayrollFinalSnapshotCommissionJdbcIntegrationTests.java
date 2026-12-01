package com.complex.platform.access.staff;

// 文件版本：V0.03

import static com.complex.platform.access.staff.StaffPayrollModels.*;
import static com.complex.platform.support.DailyCloseFixture.closeWithMarks;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.Hashing;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 V 段第 159 条 159-R7：工资计算只收所属营业日相关类别已标最终的提成。依据：ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」；
 * BSM:1500「正式提成使用该项计算所依赖的已最终确认数据，再统一进入工资单月结」；决策台账 §25 Q32「正式提成仅用该项计算依赖的最终确认数据，再进入原工资月结。
 * 不要求无关五类数据全最终，不新增工资发放日、退款重算、月结重开或税务政策。」；第十八批裁决 35「酒吧逐店逐日查；游乐等按综合体逐日查」。
 *
 * <p>夹具随测试事务回滚：综合体与其下酒吧都在 2025-01-01 建档，工资月 2025-07。财务 BP 持 finance.daily_close.lock 与 finance.daily_close.manage、
 * 负责范围是该综合体，日结生成与标记走真实接口（蛇形键）与真实授权链。人事持 staff.payroll.manage（真库角色、负责范围同上），工资计算与定格按前端
 * 请求形状（蛇形键）经真实接口 POST /api/v1/staff/payroll/calculations 与 /settlements、走真实授权链（控制席补：9d8af4dc 上
 * StaffPayrollController.call 经代理读 config.audit 为空，/api/v1/staff/payroll 下接口一律 500，已改为构造注入审计服务）。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${COMPLEX_DATABASE_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=${COMPLEX_DATABASE_USERNAME:complex}",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class PayrollFinalSnapshotCommissionJdbcIntegrationTests {

    private static final String MONTH = "2025-07";
    private static final LocalDate D15 = LocalDate.of(2025, 7, 15);
    private static final LocalDate D16 = LocalDate.of(2025, 7, 16);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_pfs_" + s;
    private final String bar = "mer_pfs_bar_" + s;
    private final String barName = "提成快照酒吧" + s;
    private final String projectName = "提成快照综合体" + s;
    private final String user = "usr_pfs_emp_" + s;
    private final String hrId = "usr_pfs_hr_" + s;
    private String facts;
    private RequestPostProcessor financeBp;
    private RequestPostProcessor hr;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', ?, 'active', TIMESTAMPTZ '2025-01-01 00:00:00+08', now())", project, projectName);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', TIMESTAMPTZ '2025-01-01 00:00:00+08', now())", bar, barName, project);
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", user, user, project);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, '提成快照员工', ?, 'approved', 'active', 'employed', now(), now())",
                "prof_pfs_" + s, project, user, project);
        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        hr = fixture.staff(hrId, "staff", project, null, "staff.payroll.manage");
        financeBp = fixture.staff("usr_pfs_bp_" + s, "staff", project, null, "finance.daily_close.lock", "finance.daily_close.manage");
        facts = PayrollApprovedFactsFixture.create(jdbc, json, user, project, hrId, MONTH, 100000, 0).facts();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // 修复前已结算账单的提成不看最终标记直接进工资：第一条断言（pending 有 BAR_COMMISSION_PENDING）即红。
    @Test
    void barCommissionWaitsUntilRefundsAreFinalThenSupplementPaysIt() throws Exception {
        String commission = barCommission(4500);
        String close = JsonPath.read(mockMvc.perform(post("/api/v1/finance/daily-closes").with(financeBp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"pfs-gen-" + s + "\",\"business_date\":\"" + D15
                                + "\",\"scope_type\":\"bar\",\"scope_id\":\"" + bar + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
        for (String category : List.of("orders_verifications", "production_handover", "attendance", "anomaly_resolutions")) {
            finalMark(close, category);
        }

        CalculationDraft monthly = calculate("monthly");
        var snapshot = snapshot(monthly);
        assertThat(snapshot.pending()).anyMatch(p -> "BAR_COMMISSION_PENDING".equals(p.code()) && commission.equals(p.sourceId())
                && p.message().contains("尚未标记为最终") && p.message().contains(D15 + " " + barName + "：当日退款与冲正记录"));
        assertThat(snapshot.lines()).noneMatch(l -> "bar_commission".equals(l.sourceType()));
        String original = settle(monthly);
        assertThat(jdbc.queryForObject("SELECT commission_cent FROM staff_payroll_statements WHERE id = ?", Long.class, original)).isZero();
        assertThat(pendingStatus("BAR_COMMISSION_PENDING", commission)).isEqualTo("pending");

        finalMark(close, "refunds_reversals");
        CalculationDraft supplement = calculate("supplemental");
        assertThat(snapshot(supplement).lines()).anyMatch(l -> "bar_commission".equals(l.sourceType()) && commission.equals(l.sourceId())
                && l.amountCent() == 4500);
        String paid = settle(supplement);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM staff_payroll_statement_lines WHERE statement_id = ? AND source_type = 'bar_commission'"
                + " AND source_id = ?", Long.class, paid, commission)).isEqualTo(4500L);
        assertThat(pendingStatus("BAR_COMMISSION_PENDING", commission)).isEqualTo("resolved");
    }

    // Q32「不要求无关五类数据全最终」：只缺当日考勤记录时提成照常进工资（修复前后都绿，防闸收得过宽）。
    @Test
    void barCommissionDoesNotWaitForUnrelatedAttendance() throws Exception {
        String commission = barCommission(3000);
        closeWithMarks(jdbc, "bar", bar, D15, List.of("orders_verifications", "refunds_reversals", "production_handover",
                "anomaly_resolutions"));
        var snapshot = snapshot(calculate("monthly"));
        assertThat(snapshot.lines()).anyMatch(l -> "bar_commission".equals(l.sourceType()) && commission.equals(l.sourceId()));
        assertThat(snapshot.pending()).noneMatch(p -> "BAR_COMMISSION_PENDING".equals(p.code()));
    }

    // 不选酒吧的服务单按综合体营业日判订单与核销（裁决 35）；修复前份额不看最终标记直接进工资：第一条断言即红。
    @Test
    void serviceShareWithoutBarWaitsForComplexOrdersFinalOnly() throws Exception {
        String waiting = serviceShare(D15, 20000);
        String ready = serviceShare(D16, 30000);
        closeWithMarks(jdbc, "project", project, D15, List.of("refunds_reversals", "production_handover", "attendance",
                "anomaly_resolutions"));
        closeWithMarks(jdbc, "project", project, D16, List.of("orders_verifications", "production_handover", "attendance",
                "anomaly_resolutions"));

        CalculationDraft monthly = calculate("monthly");
        var snapshot = snapshot(monthly);
        assertThat(snapshot.pending()).anyMatch(p -> "SERVICE_COMMISSION_PENDING".equals(p.code()) && waiting.equals(p.sourceId())
                && p.message().contains(D15 + " " + projectName + "：当日订单与核销记录"));
        assertThat(snapshot.lines()).noneMatch(l -> waiting.equals(l.sourceId()));
        assertThat(snapshot.lines()).anyMatch(l -> "staff_commission_ledger".equals(l.sourceType()) && ready.equals(l.sourceId())
                && l.amountCent() == 30000);
        settle(monthly);
        assertThat(pendingStatus("SERVICE_COMMISSION_PENDING", waiting)).isEqualTo("pending");

        closeWithMarks(jdbc, "project", project, D15, List.of("orders_verifications"));
        CalculationDraft supplement = calculate("supplemental");
        assertThat(snapshot(supplement).lines()).anyMatch(l -> "staff_commission_ledger".equals(l.sourceType()) && waiting.equals(l.sourceId())
                && l.amountCent() == 20000);
        settle(supplement);
        assertThat(pendingStatus("SERVICE_COMMISSION_PENDING", waiting)).isEqualTo("resolved");
    }

    // 第十八批 CR 段第 395 条（PGM:287「全局原则 · 界面全中文（所有终端零英文）」；第十八批裁决 82「自动补记调整、多退少补」）：提成台账里的卡座提成追溯
    // 调整行（source_type=settlement_retro，正为少补、负为多退）在工资单上按来源取名「卡座提成追溯调整」，不并称服务提成。修复前一律记作「已确认服务提成」，断言即红。
    @Test
    void cardSeatRetroAdjustmentLineIsNamedAsSuch() throws Exception {
        String ledger = "scr_pfs_" + s;
        jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                + " VALUES (?, ?, ?, 'settlement_retro', ?, 5000, '卡座提成追溯调整', ?::timestamptz, ?)", ledger, user, MONTH, "scra_pfs_" + s,
                D15 + "T12:00:00+08:00", project);
        assertThat(snapshot(calculate("monthly")).lines()).anyMatch(l -> "staff_commission_ledger".equals(l.sourceType())
                && ledger.equals(l.sourceId()) && "卡座提成追溯调整".equals(l.description()) && l.amountCent() == 5000);
    }

    // 18CR 复核修复（第十八批裁决 82「多退少补」；平台治理 PRD §12B.5.1「超出本期待付的部分保留待核，不发负工资」）：追溯多退大于本期可付——月薪单其余照发、
    // 多退行整行转待核不入单；只剩该行的补发单照出、应发 0 仍待核；后来够抵时随行扣回并结清。修复前月薪单抹成 0 且该行当作已扣，补发单 500，断言红。
    @Test
    void retroClawbackBeyondPayableWaitsUntilLaterSupplementCoversIt() throws Exception {
        String ledger = "scr_pfs_" + s;
        retroLedger(ledger, MONTH, -250000);

        CalculationDraft monthly = calculate("monthly");
        assertThat(monthly.beforeTaxCent()).isEqualTo(100000);
        assertThat(snapshot(monthly).lines()).noneMatch(l -> ledger.equals(l.sourceId()));
        assertThat(snapshot(monthly).pending()).anyMatch(p -> "BAR_INCOME_REVERSAL_PENDING".equals(p.code()) && ledger.equals(p.sourceId()));
        settle(monthly);
        assertThat(pendingStatus("BAR_INCOME_REVERSAL_PENDING", ledger)).isEqualTo("pending");

        CalculationDraft only = calculate("supplemental");
        assertThat(only.beforeTaxCent()).isZero();
        settle(only);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM staff_payroll_statement_lines WHERE source_id = ?", Integer.class, ledger)).isZero();
        assertThat(pendingStatus("BAR_INCOME_REVERSAL_PENDING", ledger)).isEqualTo("pending");

        bonus(MONTH, 300000);
        CalculationDraft covered = calculate("supplemental");
        assertThat(covered.beforeTaxCent()).isEqualTo(50000);
        settle(covered);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM staff_payroll_statement_lines WHERE source_id = ?", Long.class, ledger))
                .isEqualTo(-250000L);
        assertThat(pendingStatus("BAR_INCOME_REVERSAL_PENDING", ledger)).isEqualTo("resolved");
    }

    // 第十八批裁决 88（BSM:1481「提成（含提成的追溯调整与冲回）和一次性奖金不因事假扣减」，取代 18CR 按原计提月事假比例折的做法）：所调提成归属更早月份的
    // 追溯行按影响金额原额——5 月无事假、6 月事假 8/22、没有原工资行的都一样；作废冲回行（scrv_）同样按原额。改前 6 月原单的 2200 折成 1400，断言红。
    @Test
    void retroRowsOfEarlierMonthsArePaidInFull() throws Exception {
        LocalDate may = LocalDate.of(2025, 5, 15), june = LocalDate.of(2025, 6, 15);
        String mayCommission = barCommission(4500, may), juneCommission = barCommission(4400, june);
        for (LocalDate day : List.of(may, june)) {
            closeWithMarks(jdbc, "bar", bar, day, List.of("orders_verifications", "refunds_reversals"));
        }
        leaveEightOfTwentyTwo(june);
        leaveEightOfTwentyTwo(D15);
        for (String month : List.of("2025-05", "2025-06")) {
            settle(calculate("monthly", month, PayrollApprovedFactsFixture.create(jdbc, json, user, project, hrId, month, 100000, 0).facts()));
        }
        assertThat(jdbc.queryForObject("SELECT additional_leave_cent FROM staff_payroll_statement_lines WHERE source_type = 'bar_commission'"
                + " AND source_id = ?", Long.class, juneCommission)).isZero();

        String reversed = "scrv_" + Hashing.idempotencyCode("scr_pfs_june_" + s);
        retro("scr_pfs_may_" + s, MONTH, 5000, mayCommission, may);
        retro("scr_pfs_none_" + s, MONTH, -2500, "cm_pfs_none_" + s, may.plusDays(1));
        retro("scr_pfs_june_" + s, MONTH, 2200, juneCommission, june);
        retroLedger(reversed, MONTH, -2200);

        assertThat(snapshot(calculate("monthly")).lines().stream().filter(l -> "staff_commission_ledger".equals(l.sourceType()))
                .map(l -> l.sourceId() + "|" + l.description() + "|" + l.grossCent() + "|" + l.additionalLeaveCent() + "|" + l.amountCent()))
                .containsExactlyInAnyOrder("scr_pfs_may_" + s + "|卡座提成追溯调整|5000|0|5000", "scr_pfs_none_" + s + "|卡座提成追溯调整|-2500|0|-2500",
                        "scr_pfs_june_" + s + "|卡座提成追溯调整|2200|0|2200", reversed + "|卡座提成追溯调整|-2200|0|-2200");
    }

    // 第十八批裁决 88（BSM:1481，取代 18CR 同月同一事假比例的做法）：所调提成归属本月的追溯行与原提成行各按原额——原提成 5000、多退 2500、事假 8/22；
    // 定格后销假只退底薪当时被扣的 36364，提成没扣过不退。改前两行折成 3182、-1591，断言红。
    @Test
    void sameMonthRetroRowIsPaidInFullAndLeaveRevocationRestoresBaseOnly() throws Exception {
        String commission = barCommission(5000);
        closeWithMarks(jdbc, "bar", bar, D15, List.of("orders_verifications", "refunds_reversals"));
        String leave = leaveEightOfTwentyTwo(D15);
        retro("scr_pfs_" + s, MONTH, -2500, commission, D15);

        CalculationDraft monthly = calculate("monthly");
        assertThat(snapshot(monthly).lines().stream().filter(l -> "commission".equals(l.componentType())).map(Line::amountCent))
                .containsExactlyInAnyOrder(5000L, -2500L);
        settle(monthly);

        assertThat(revokeLeave(leave)).isEqualTo(36364L);
    }

    // 第十八批裁决 88：当月事假 8/22——卡座提成、服务点单份额、手录提成、一次性奖金、卡座提成追溯调整（同月与更早月、少补与多退）各按原额、另扣事假 0；基础薪资、
    // 绩效、补贴与薪资方案里的奖金项目照方案逐项配置的「按事假比例」「不扣事假」。补发单里后到的卡座提成、手录提成与奖金同样按原额；销假补差只退方案项目当时被扣的。
    // 改前提成与一次性奖金一律另扣 8/22，断言红。
    @Test
    void leaveDeductsSchemeItemsOnlyAndRevocationRestoresOnlyThem() throws Exception {
        LocalDate may = LocalDate.of(2025, 5, 15), june = LocalDate.of(2025, 6, 15);
        String month = "2025-06", juneFacts = PayrollApprovedFactsFixture.create(jdbc, json, user, project, hrId, month, 100000, 22000, List.of(
                new Component("traffic", "交通补贴", "allowance", "fixed_monthly", 22000, "month", "proportional", "测试批准补贴依据"),
                new Component("meal", "餐饮补贴", "allowance", "fixed_monthly", 22000, "month", "exempt", "测试批准补贴依据"),
                new Component("quarter", "季度奖金", "bonus", "fixed_monthly", 11000, "month", "proportional", "测试批准奖金依据"),
                new Component("annual", "年度奖金", "bonus", "fixed_monthly", 11000, "month", "exempt", "测试批准奖金依据"))).facts();
        String commission = barCommission(5000, june);
        serviceShare(june, 3000);
        closeWithMarks(jdbc, "bar", bar, june, List.of("orders_verifications", "refunds_reversals"));
        closeWithMarks(jdbc, "project", project, june, List.of("orders_verifications"));
        jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                + " VALUES (?, ?, ?, 'manual', ?, 2000, '手录提成', now(), ?)", "cml_pfs_manual_" + s, user, month, "manual_pfs_" + s, project);
        bonus(month, 4000);
        retro("scr_pfs_same_up_" + s, month, 1100, commission, june);
        retro("scr_pfs_same_down_" + s, month, -2200, "cm_pfs_same_" + s, june);
        retro("scr_pfs_may_up_" + s, month, 3300, "cm_pfs_may_a_" + s, may);
        retro("scr_pfs_may_down_" + s, month, -1000, "cm_pfs_may_b_" + s, may);
        String leave = leaveEightOfTwentyTwo(june);

        CalculationDraft monthly = calculate("monthly", month, juneFacts);
        assertThat(snapshot(monthly).lines().stream()
                .map(l -> l.description() + "|" + l.grossCent() + "|" + l.additionalLeaveCent() + "|" + l.amountCent()))
                .containsExactlyInAnyOrder("基础工资|100000|36364|63636", "绩效工资|22000|8000|14000", "交通补贴|22000|8000|14000",
                        "餐饮补贴|22000|0|22000", "季度奖金|11000|4000|7000", "年度奖金|11000|0|11000", "奖金|4000|0|4000",
                        "已确认酒吧提成|5000|0|5000", "已确认服务提成|3000|0|3000", "已确认服务提成|2000|0|2000",
                        "卡座提成追溯调整|1100|0|1100", "卡座提成追溯调整|-2200|0|-2200",
                        "卡座提成追溯调整|3300|0|3300", "卡座提成追溯调整|-1000|0|-1000");
        String statement = settle(monthly);
        assertThat(jdbc.queryForMap("SELECT commission_cent, bonus_cent, leave_deduction_cent, total_cent FROM staff_payroll_statements"
                + " WHERE id = ?", statement)).isEqualTo(Map.of("commission_cent", 11200L, "bonus_cent", 26000L,
                "leave_deduction_cent", 56364L, "total_cent", 146836L));

        bonus(month, 2200);
        barCommission(1100, june);
        jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                + " VALUES (?, ?, ?, 'manual', ?, 3300, '后到手录提成', now(), ?)", "cml_pfs_late_" + s, user, month, "late_pfs_" + s, project);
        CalculationDraft late = calculate("supplemental", month, juneFacts);
        assertThat(late.beforeTaxCent()).isEqualTo(6600);
        settle(late);
        assertThat(revokeLeave(leave)).isEqualTo(56364L);
    }

    // 第十八批裁决 88 ⑥「保持：当时实发多少扣多少」：当月事假 8/22，卡座提成按原额实发 5000，账单作废后补发单按实发 5000 扣回——作废时把提成记录的金额
    // 改成另一个数，区分出没选的「按提成全额扣」。改前实发 3182，断言红。
    @Test
    void voidedBarCommissionIsTakenBackAtThePaidAmount() throws Exception {
        String commission = barCommission(5000);
        closeWithMarks(jdbc, "bar", bar, D15, List.of("orders_verifications", "refunds_reversals"));
        leaveEightOfTwentyTwo(D15);
        String paid = settle(calculate("monthly"));
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM staff_payroll_statement_lines WHERE statement_id = ? AND source_id = ?",
                Long.class, paid, commission)).isEqualTo(5000L);

        jdbc.update("UPDATE bar_commission_calculations SET status = 'void', commission_amount_cent = 9999 WHERE id = ?", commission);
        bonus(MONTH, 9000);
        CalculationDraft back = calculate("supplemental");
        assertThat(snapshot(back).lines()).anyMatch(l -> "bar_commission_reversal".equals(l.sourceType()) && commission.equals(l.sourceId())
                && l.amountCent() == -5000);
        assertThat(back.beforeTaxCent()).isEqualTo(4000);
    }

    // 控制席补（并入 159-R7）：修复前 StaffPayrollController.call 经代理读 config.audit 为空，只读接口同样 500。
    @Test
    void hrListsCalculationsThroughRealEndpoint() throws Exception {
        mockMvc.perform(get("/api/v1/staff/payroll/calculations").param("user_id", user).param("month", MONTH).with(hr))
                .andExpect(status().isOk());
    }

    /** 人事（真库角色只持 staff.payroll.manage）按前端请求形状（StaffPayrollBasisPanel 经 adminClient 蛇形化）经真实接口算工资原件。 */
    private CalculationDraft calculate(String kind) throws Exception {
        return calculate(kind, MONTH, facts);
    }

    private CalculationDraft calculate(String kind, String month, String factsId) throws Exception {
        String body = "{\"idempotency_key\":\"" + key() + "\",\"user_id\":\"" + user + "\",\"month\":\"" + month
                + "\",\"facts_id\":\"" + factsId + "\",\"statement_kind\":\"" + kind + "\",\"origin_event_id\":null}";
        String response = mockMvc.perform(post("/api/v1/staff/payroll/calculations").with(hr).contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Map<String, Object> data = JsonPath.read(response, "$.data");
        return json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).convertValue(data, CalculationDraft.class);
    }

    /** 本用例批准 0 分税额后，人事按前端请求形状（OpenAPI StaffPayrollSettleRequest）经真实接口定格；返回工资单编号。 */
    private String settle(CalculationDraft calc) throws Exception {
        StaffTestActors.actor(hrId, "staff", project, null);
        String tax = PayrollApprovedCloseFixture.approvedZeroTax(jdbc, json, calc);
        String body = "{\"facts_id\":\"" + calc.factsId() + "\",\"statement_kind\":\"" + calc.statementKind() + "\",\"calculation_id\":\""
                + calc.id() + "\",\"tax_assessment_id\":\"" + tax + "\",\"idempotency_key\":\"" + key() + "\",\"user_id\":\"" + user
                + "\",\"month\":\"" + calc.month() + "\",\"origin_event_id\":null}";
        return JsonPath.read(mockMvc.perform(post("/api/v1/staff/payroll/settlements").with(hr).contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.statement.id");
    }

    private StaffPayrollService.Snapshot snapshot(CalculationDraft calc) {
        return json.convertValue(calc.calculationSnapshot(), StaffPayrollService.Snapshot.class);
    }

    private String pendingStatus(String code, String sourceId) {
        return jdbc.queryForObject("SELECT status FROM staff_payroll_pending_sources WHERE user_id = ? AND source_type = ? AND source_id = ?",
                String.class, user, code, sourceId);
    }

    private void finalMark(String dailyCloseId, String category) throws Exception {
        mockMvc.perform(post("/api/v1/finance/daily-closes/" + dailyCloseId + "/final-marks").with(financeBp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"pfs-" + category + "-" + key() + "\",\"category\":\"" + category + "\"}"))
                .andExpect(status().isOk());
    }

    /** 本员工为销售归属人、已付清并确认结算的酒吧账单及其提成计提；下单时点 7-15 北京 12:00（该酒吧 7-15 营业日，ENUM:187）。 */
    private String barCommission(long amount) {
        return barCommission(amount, D15);
    }

    /** 同上，下单时点 day 北京 12:00。 */
    private String barCommission(long amount, LocalDate day) {
        String table = "tbl_pfs_" + key(), order = "ord_pfs_" + key(), bill = "bill_pfs_" + key(), id = "cm_pfs_" + key();
        String at = day + "T12:00:00+08:00";
        jdbc.update("INSERT INTO bar_tables (id, bar_id, table_code, table_name, table_type, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '提成快照卡座', 'card_seat', 'active', now(), now())", table, bar, table);
        jdbc.update("INSERT INTO bar_orders (id, bar_id, table_id, order_source, status, total_amount_cent, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'staff', 'billed', 30000, ?::timestamptz, ?::timestamptz)", order, bar, table, at, at);
        jdbc.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, merchant_id, table_id, subtotal_amount_cent, payable_amount_cent,"
                + " paid_amount_cent, payment_status, settlement_status, sales_staff_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 30000, 30000, 30000, 'paid', 'settled', ?, now(), now())", bill, bill, order, bar, bar, table, user);
        jdbc.update("INSERT INTO bar_commission_calculations (id, bill_id, sales_staff_id, sales_role_type, commission_base_cent,"
                + " commission_rate_bp, commission_amount_cent, status, created_at) VALUES (?, ?, ?, 'sales', 30000, 1500, ?, 'calculated',"
                + " ?::timestamptz)", id, bill, user, amount, at);
        return id;
    }

    /** 不选酒吧的已完成服务单（属该综合体，day 北京 12:00 完成）及其份额台账行；返回台账行编号。 */
    private String serviceShare(LocalDate day, long share) {
        String order = "svo_pfs_" + key(), ledger = "cml_pfs_" + key();
        String at = day + "T12:00:00+08:00";
        jdbc.update("INSERT INTO service_orders (id, catalog_item_id, item_name, price_cent, performer_user_id, status, project_id,"
                + " paid_at, mgmt_fee_cent, dancer_share_cent, created_at, updated_at, completed_at)"
                + " VALUES (?, ?, '提成快照服务', ?, ?, 'completed', ?, ?::timestamptz, 0, ?, ?::timestamptz, ?::timestamptz, ?::timestamptz)",
                order, "cat_pfs_" + s, share, user, project, at, share, at, at, at);
        jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                + " VALUES (?, ?, ?, 'service_order', ?, ?, '提成快照服务', ?::timestamptz, ?)", ledger, user, YearMonth.from(day).toString(), order,
                share, at, project);
        return ledger;
    }

    /** 本申请（scra_pfs_）一笔追溯执行：逐笔明细（所调提成 document、其营业日、调整记录＝台账行）与提成台账行（month 记账）。 */
    private void retro(String ledger, String month, long impact, String document, LocalDate businessDate) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by) VALUES (?, 'commission_rate', 'bcrc_pfs', ?, ?, '追溯夹具', 'executed', ?) ON CONFLICT DO NOTHING",
                "scra_pfs_" + s, LocalDate.of(2025, 5, 1), D16, hrId);
        jdbc.update("INSERT INTO settlement_config_retro_items (application_id, document_type, document_id, business_date, original_amount_cent,"
                + " retro_amount_cent, impact_cent, adjustment_ref) VALUES (?, 'bar_commission_calculation', ?, ?, 10000, ?, ?, ?)",
                "scra_pfs_" + s, document, businessDate, 10000 + impact, impact, ledger);
        retroLedger(ledger, month, impact);
    }

    private void retroLedger(String ledger, String month, long impact) {
        jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                + " VALUES (?, ?, ?, 'settlement_retro', ?, ?, '卡座提成追溯调整', now(), ?)", ledger, user, month, "scra_pfs_" + s, impact, project);
    }

    /** 一次性奖金（已生效的奖金调整，真实复核链另有用例）。 */
    private void bonus(String month, long amount) {
        jdbc.update("INSERT INTO staff_payroll_adjustments (id, user_id, month, adj_type, amount_cent, reason, created_by, project_id)"
                + " VALUES (?, ?, ?, 'bonus', ?, '已批奖金', ?, ?)", "adj_pfs_" + key(), user, month, amount, hrId, project);
    }

    /** 本人已申请、主管经真实接口批准销假；返回由此生成的补差金额。 */
    private long revokeLeave(String leave) throws Exception {
        jdbc.update("UPDATE staff_leave_requests SET status = 'revoke_requested', revoke_requested_by = ? WHERE id = ?", user, leave);
        mockMvc.perform(post("/api/v1/staff/leaves/" + leave + "/revoke")
                        .with(new StaffRequestFixture(jdbc).staff("usr_pfs_mgr_" + s, "staff", project, null, "staff.shift.manage"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + key() + "\",\"decision\":\"approve\",\"review_note\":\"定格后批准销假\"}"))
                .andExpect(status().isOk());
        return jdbc.queryForObject("SELECT amount_cent FROM staff_payroll_corrections WHERE source_adjustment_id = ?", Long.class, leave);
    }

    /** 本员工两班共 22 小时（day 09:00 起 14 小时、次日 09:00 起 8 小时），次日整天已批事假：事假工时 8/22；返回请假编号。 */
    private String leaveEightOfTwentyTwo(LocalDate day) {
        String leave = "lev_pfs_" + day + "_" + s;
        for (int i = 0; i < 2; i++) {
            String start = day.plusDays(i) + "T09:00:00+08:00";
            jdbc.update("INSERT INTO staff_shift_schedules (id, user_id, work_date, start_at, end_at, point_space_ids, created_by, project_id)"
                    + " VALUES (?, ?, ?, ?::timestamptz, ?::timestamptz + ? * interval '1 hour', '[]'::jsonb, ?, ?)",
                    key(), user, day.plusDays(i), start, start, i == 0 ? 14 : 8, hrId, project);
        }
        jdbc.update("INSERT INTO staff_leave_requests (id, user_id, leave_type, start_date, end_date, reason, status, reviewed_by, project_id)"
                + " VALUES (?, ?, 'personal', ?, ?, '已批事假', 'approved', ?, ?)", leave, user, day.plusDays(1), day.plusDays(1), hrId, project);
        return leave;
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
