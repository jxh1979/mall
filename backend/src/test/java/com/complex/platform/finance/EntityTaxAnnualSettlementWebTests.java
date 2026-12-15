package com.complex.platform.finance;

// 文件版本：V0.01

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.TaxRateFixture;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DS 段第 626 条 626-R1（看-16 操作员原话「需要进行处理啊，只能扣一次啊，否则交不了啊」；18DS 控制席判定第 1 点「年度汇算只认企业所得税：所属期首末月在
 * 同一自然年、且包住同主体另一条已生效企业所得税登记的，认作年度汇算（年中开业或关店按实际经营期登记的也算）；其他税种（含其他税费）照旧各条按末月整额计入」；
 * JDS-21、JDS-22、JDS-24；BSM:1761「原期间已经关账、开票或申报的，只能在当前开放期间生成关联原期间的差异调整单」）：企业所得税年度汇算不再在所属期末月整额扣，
 * 只把「汇算申报额 − 年内已生效登记额」的差额计入汇算批准当天（北京时间）所在月的那期分红，多退少补。
 *
 * <p>prod 档真实网页登录（浏览器设备编号 Cookie），最高确认走 USB 签名破窗登录，都经真实授权链与真实接口（蛇形键）。夹具随测试事务回滚：各酒吧有月度、只计酒吧收入的
 * 已批准分红方案（自 2000-01-01 起），2025-12 与 2026-05 逐日五类已标最终，各月有夹具「其他税费」登记（裁决 42 出单闸，所属期 2000-01～2099-12、金额 0，
 * 首末月不在同一年，也不是企业所得税，不会被认作汇算）；2025-01～2025-12 与 2026-05 每月一张已确认月度分账单，酒吧没有待核实的收入来源；企业所得税全部收入版本经平台默认税率夹具生效。
 * 汇算经三线与最高确认批准后，把 approved_at 钉到 2026-05-20 10:00（北京时间），不随运行时刻变化。</p>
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
class EntityTaxAnnualSettlementWebTests {

    private static final String DEC = "2025-12";
    private static final String MAY = "2026-05";
    private static final Instant OPENED_BEFORE_2025 = Instant.parse("2024-12-31T16:00:00Z");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "eas_prj_" + s;
    private final String financeApprover = "usr_eas_fr_" + s;
    private final String taxApprover = "usr_eas_tr_" + s;
    private final String legalApprover = "usr_eas_lr_" + s;
    private RequestPostProcessor finance;
    private RequestPostProcessor dividendAdmin;
    private RequestPostProcessor financeReviewer;
    private RequestPostProcessor taxReviewer;
    private RequestPostProcessor legalReviewer;
    private RequestPostProcessor master;
    private final String lines = "\"parallel_lines\":[{\"line_code\":\"finance_review\",\"final_approver_id\":\"" + financeApprover + "\"},"
            + "{\"line_code\":\"tax_review\",\"final_approver_id\":\"" + taxApprover + "\"},"
            + "{\"line_code\":\"legal_review\",\"final_approver_id\":\"" + legalApprover + "\"}]";

    private record Bar(String id, String entity) {
    }

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex','年度汇算综合体','active',TIMESTAMPTZ '2024-12-01 00:00:00+08',now())", project);
        TaxRateFixture.platformDefaults(jdbc);
        for (int m = 1; m <= 12; m++) {
            confirmedBill(YearMonth.of(2025, m));
        }
        confirmedBill(YearMonth.parse(MAY));
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff("usr_eas_fin_" + s, "staff", project, null, "finance.entity_tax.manage", "finance.entity_tax.view");
        dividendAdmin = web.staff("usr_eas_div_" + s, "platform_admin", project, null, "finance.dividend.manage", "finance.dividend.view");
        financeReviewer = web.staff(financeApprover, "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        taxReviewer = web.staff(taxApprover, "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        legalReviewer = web.staff(legalApprover, "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        master = web.master();
        for (String[] line : List.of(new String[]{"finance_review", financeApprover}, new String[]{"tax_review", taxApprover},
                new String[]{"legal_review", legalApprover})) {
            jdbc.update("INSERT INTO approval_lines(line_code,line_name,min_start_rank,entry_user_id,status) VALUES(?,?,1,?,'active')"
                    + " ON CONFLICT(line_code) DO UPDATE SET entry_user_id=EXCLUDED.entry_user_id,status='active'", line[0], line[0], line[1]);
        }
    }

    /**
     * 组一（整年；JDS-21、JDS-22）：2025 年四个季度企业所得税 100.00、200.00、300.00、400.00 元都已生效，2025-01～2025-12 汇算 1,200.50 元于 2026-05-20 批准。
     * 2025-12 正式单企业所得税只扣第四季度一行 −400.00 元（汇算不在末月整额扣）；2026-05 正式单只扣差额一行 −200.50 元，说明写明汇算额、年内已登记额与计入月份。
     * 修复前 2025-12 为一行 −1,600.50 元（季度与汇算末月同为 2025-12，合成一行重复扣）：断言红。
     */
    @Test
    void fullYearSettlementDeductsOnlyTheDifferenceInApprovalMonth() throws Exception {
        Bar bar = bar(1, OPENED_BEFORE_2025);
        quarters(bar, 1, 10_000L, 20_000L, 30_000L, 40_000L);
        pinApprovedAt(approved(declare(bar, "corporate_income", "2025-01", DEC, 120_050L)));

        List<Map<String, Object>> december = corporateIncomeLines(statement(bar, DEC));
        assertThat(december).extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(-40_000L);
        assertThat((String) december.getFirst().get("detail")).contains("2025-10～2025-12").doesNotContain("2025-01～2025-12");

        String may = statement(bar, MAY);
        List<Map<String, Object>> mayLines = corporateIncomeLines(may);
        assertThat(mayLines).extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(-20_050L);
        assertThat((String) mayLines.getFirst().get("detail"))
                .contains("2025-01～2025-12 年度汇算差额", "汇算申报 1200.50 元", "年内已登记 1000.00 元", "计入 2026-05");
        assertThat(jdbc.queryForObject("SELECT period_tax_cent FROM dividend_statements WHERE id = ?", Long.class, may)).isEqualTo(20_050L);
    }

    /**
     * 组一 ③（JDS-21「汇算 900.00 元，则退回 100.00 元」）：另一主体同样四个季度共 1,000.00 元，汇算 900.00 元于 2026-05-20 批准：2026-05 正式单企业所得税一行
     * +100.00 元（多退），本期税费为 −100.00 元，净利润随之加回。修复前 2026-05 单没有企业所得税行：断言红。
     */
    @Test
    void overpaidSettlementIsRefundedAndAddedBackToNetProfit() throws Exception {
        Bar bar = bar(2, OPENED_BEFORE_2025);
        quarters(bar, 1, 10_000L, 20_000L, 30_000L, 40_000L);
        pinApprovedAt(approved(declare(bar, "corporate_income", "2025-01", DEC, 90_000L)));

        String may = statement(bar, MAY);
        assertThat(corporateIncomeLines(may)).extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(10_000L);
        Map<String, Object> head = jdbc.queryForMap("SELECT revenue_cent, cost_cent, expense_cent, period_tax_cent, net_profit_cent"
                + " FROM dividend_statements WHERE id = ?", may);
        assertThat(head).containsEntry("period_tax_cent", -10_000L);
        assertThat(((Number) head.get("net_profit_cent")).longValue()).isEqualTo(((Number) head.get("revenue_cent")).longValue()
                - ((Number) head.get("cost_cent")).longValue() - ((Number) head.get("expense_cent")).longValue() + 10_000L);
    }

    /**
     * 组二（年中开业；控制席判定第 1 点「年中开业或关店按实际经营期登记的也算」）：2025-04 开业的酒吧登记 2025 年二至四季度 100.00、200.00、300.00 元，
     * 汇算 2025-04～2025-12 共 650.00 元于 2026-05-20 批准：2025-12 正式单企业所得税只有一行 −300.00 元，2026-05 正式单一行 −50.00 元。
     * 修复前 2025-12 为一行 −950.00 元：断言红。
     */
    @Test
    void midYearOpeningSettlementByActualOperatingPeriodIsRecognised() throws Exception {
        Bar bar = bar(3, Instant.parse("2025-03-31T16:00:00Z"));
        quarters(bar, 2, 10_000L, 20_000L, 30_000L);
        pinApprovedAt(approved(declare(bar, "corporate_income", "2025-04", DEC, 65_000L)));

        assertThat(corporateIncomeLines(statement(bar, DEC))).extracting(row -> ((Number) row.get("amount_cent")).longValue())
                .containsExactly(-30_000L);
        List<Map<String, Object>> mayLines = corporateIncomeLines(statement(bar, MAY));
        assertThat(mayLines).extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(-5_000L);
        assertThat((String) mayLines.getFirst().get("detail")).contains("2025-04～2025-12 年度汇算差额", "汇算申报 650.00 元", "年内已登记 600.00 元");
    }

    /**
     * ④（JDS-24 及控制席判定第 1 点随改）：登记包住同主体已生效第四季度企业所得税的 2025 年汇算时，复核摘要写「企业所得税年度汇算」与只计差额、多退少补；
     * 季度登记照旧写「新登记」。修复前汇算的摘要也写「新登记，生效后计入该期分红应扣税费」：断言红。
     */
    @Test
    void annualSettlementReviewSummarySaysOnlyTheDifferenceCounts() throws Exception {
        Bar bar = bar(4, OPENED_BEFORE_2025);
        String quarter = declare(bar, "corporate_income", "2025-10", DEC, 40_000L);
        assertThat(reviewSummary(quarter)).contains("（新登记，生效后计入该期分红应扣税费）");
        approved(quarter);
        assertThat(reviewSummary(declare(bar, "corporate_income", "2025-01", DEC, 120_050L)))
                .contains("（企业所得税年度汇算：生效后只把与本年度已生效登记的差额计入生效当月所在期分红应扣税费，多退少补）")
                .doesNotContain("新登记");
    }

    /**
     * 控制席判定第 1 点「其他税种（含其他税费）照旧各条按末月整额计入」（JDS-35：其他税费合了印花税、房产税等多种税，互相包含不是重复）：同主体「其他税费」
     * 全年一条 500.00 元与 2025-12 一条 30.00 元都已生效，2025-12 正式单两条都整额计入（一行 −530.00 元）。防止把包含关系推广到其他税种的守卫用例，修复前即绿。
     */
    @Test
    void otherTaxesFullYearAndMonthlyAreBothDeductedInFull() throws Exception {
        Bar bar = bar(5, OPENED_BEFORE_2025);
        approved(declare(bar, "other", "2025-01", DEC, 50_000L));
        approved(declare(bar, "other", DEC, DEC, 3_000L));

        List<Map<String, Object>> december = jdbc.queryForList("SELECT amount_cent, detail FROM dividend_statement_lines"
                + " WHERE statement_id = ? AND line_type = 'tax_period' AND detail LIKE '其他税费%' ORDER BY seq", statement(bar, DEC));
        assertThat(december).extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(-53_000L);
        assertThat((String) december.getFirst().get("detail")).contains("2025-01～2025-12", "2025-12").doesNotContain("年度汇算");
    }

    /**
     * 组一 ⑤（JDS-21「汇算额 − 年内已登记额（含这些登记的更正调整单）」；626-R1「Σq (q.declared_amount_cent ＋ q 的已生效 period_difference 调整单合计)」；
     * 看-16「只能扣一次」）：2025 年四个季度企业所得税 100.00、200.00、300.00、400.00 元都已生效，财务对第三季度登记生成 +50.00 元差异调整单并经三审与最高确认
     * 生效（计入月份钉到 2025-11），2025-01～2025-12 汇算 1,200.50 元于 2026-05-20 批准：2025-11 正式单照常扣调整单一行 −50.00 元；2026-05 正式单只扣差额
     * 1,200.50 −（1,000.00 ＋ 50.00）＝ 150.50 元，明细写「年内已登记 1050.00 元」，调整单不在汇算差额里再扣一次。现码已对，本用例补回归保护（R1 修复意见 5；
     * 变异：年内已登记额去掉调整单子查询，本用例即红）。
     */
    @Test
    void settlementDifferenceAlsoSubtractsApprovedCorrectionOfCoveredQuarter() throws Exception {
        Bar bar = bar(6, OPENED_BEFORE_2025);
        markRangeFinal(jdbc, "bar", bar.id(), LocalDate.of(2025, 11, 1), LocalDate.of(2025, 11, 30));
        quarters(bar, 1, 10_000L, 20_000L, 30_000L, 40_000L);
        String q3 = jdbc.queryForObject("SELECT id FROM entity_tax_declarations WHERE business_entity_id = ? AND tax_type = 'corporate_income'"
                + " AND period_start_month = '2025-07' AND status = 'approved'", String.class, bar.entity());
        String correction = approved(adjust(q3, 5_000L));
        assertThat(jdbc.update("UPDATE entity_tax_adjustments SET accounting_month = '2025-11', approved_at = TIMESTAMPTZ '2025-11-20 10:00:00+08'"
                + " WHERE review_id = ? AND kind = 'period_difference' AND status = 'approved'", correction)).isEqualTo(1);
        pinApprovedAt(approved(declare(bar, "corporate_income", "2025-01", DEC, 120_050L)));

        List<Map<String, Object>> november = corporateIncomeLines(statement(bar, "2025-11"));
        assertThat(november).extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(-5_000L);
        assertThat((String) november.getFirst().get("detail")).contains("2025-07～2025-09 更正（差异调整单，计入 2025-11）");
        List<Map<String, Object>> mayLines = corporateIncomeLines(statement(bar, MAY));
        assertThat(mayLines).extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(-15_050L);
        assertThat((String) mayLines.getFirst().get("detail"))
                .contains("2025-01～2025-12 年度汇算差额", "汇算申报 1200.50 元", "年内已登记 1050.00 元", "计入 2026-05");
    }

    // ---------- 夹具 ----------

    /** 已确认月度分账单（企业所得税系统计算金额要求所属期各月分账已定）。 */
    private void confirmedBill(YearMonth month) {
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'confirmed', now(), now())", "sb_eas_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 酒吧及其经营主体、月度只计酒吧收入的已批准分红方案；2025-12 与 2026-05 逐日五类已标最终；各月已有夹具「其他税费」登记。 */
    private Bar bar(int n, Instant opened) {
        String id = "eas_bar_" + s + "_" + n;
        String entity = "eas_be_" + s + "_" + n;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "年度汇算酒吧公司" + s + n);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,status,project_id,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,'active',?,?,now())", id, "年度汇算酒吧" + s + n, entity, project, Timestamp.from(opened));
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, period_type, revenue_domains, include_inventory_cost, status,"
                + " payout_pay_slot, effective_from) VALUES (?, ?, 'usr_eas_principal', 'monthly', 'bar', TRUE, 'active', 1, DATE '2000-01-01')",
                "divp_" + id, id);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, id);
        markRangeFinal(jdbc, "bar", id, LocalDate.of(2025, 12, 1), LocalDate.of(2025, 12, 31));
        markRangeFinal(jdbc, "bar", id, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31));
        return new Bar(id, entity);
    }

    /** 2025 年从第 firstQuarter 季度起逐季登记企业所得税并逐级批准。 */
    private void quarters(Bar bar, int firstQuarter, long... cents) throws Exception {
        for (int i = 0; i < cents.length; i++) {
            YearMonth start = YearMonth.of(2025, (firstQuarter + i - 1) * 3 + 1);
            approved(declare(bar, "corporate_income", start.toString(), start.plusMonths(2).toString(), cents[i]));
        }
    }

    /** 「税费申报登记」页登记弹窗的真实请求形状（蛇形键）；返回复核单号。 */
    private String declare(Bar bar, String taxType, String start, String end, long cent) throws Exception {
        return JsonPath.read(mockMvc.perform(post("/api/v1/finance/entity-taxes").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"eas-" + bar.entity() + "-" + taxType + start + end + "\",\"business_entity_id\":\"" + bar.entity()
                                + "\",\"tax_type\":\"" + taxType + "\",\"period_start_month\":\"" + start + "\",\"period_end_month\":\"" + end
                                + "\",\"declared_amount_cent\":" + cent + ",\"reason\":\"按税务申报表登记\",\"evidence_attachment_ids\":[]," + lines + "}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.review_id");
    }

    /** 「税费申报登记」页已生效行「生成差异调整单」弹窗的真实请求形状（蛇形键）；返回复核单号。 */
    private String adjust(String declaration, long cent) throws Exception {
        return JsonPath.read(mockMvc.perform(post("/api/v1/finance/entity-taxes/" + declaration + "/adjustments").with(finance)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"eas-adj-" + declaration + "\",\"amount_cent\":" + cent
                                + ",\"reason\":\"按更正申报表登记\",\"evidence_attachment_ids\":[]," + lines + "}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.review_id");
    }

    /** 财务、税务、法务三条线的审批人与最高确认各用自己的会话，经真实审批接口逐级批准；返回复核单号。 */
    private String approved(String review) throws Exception {
        for (RequestPostProcessor reviewer : List.of(financeReviewer, taxReviewer, legalReviewer, master)) {
            mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(reviewer).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\":\"approved\",\"comment\":\"已核对申报表\",\"idempotency_key\":\"eas-ap-" + System.nanoTime() + "\"}"))
                    .andExpect(status().isOk());
        }
        return review;
    }

    /** 汇算批准时刻钉到 2026-05-20 10:00（北京时间）。 */
    private void pinApprovedAt(String review) {
        assertThat(jdbc.update("UPDATE entity_tax_declarations SET approved_at = TIMESTAMPTZ '2026-05-20 10:00:00+08'"
                + " WHERE review_id = ? AND status = 'approved'", review)).isEqualTo(1);
    }

    /** 审批人查看复核单（真实接口）里的复核摘要。 */
    private String reviewSummary(String review) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(financeReviewer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.reason");
    }

    /** 分红计算页「正式单」的真实请求形状（蛇形键），出 1 张，返回单号。 */
    private String statement(Bar bar, String label) throws Exception {
        return JsonPath.read(mockMvc.perform(post("/api/v1/finance/dividends/statements/compute").with(dividendAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"eas-c-" + label + "-" + bar.id() + "\",\"period_label\":\"" + label
                                + "\",\"kind\":\"official\",\"merchant_id\":\"" + bar.id() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.computed.length()").value(1))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.computed[0].id");
    }

    private List<Map<String, Object>> corporateIncomeLines(String statement) {
        return jdbc.queryForList("SELECT amount_cent, detail FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'tax_period'"
                + " AND detail LIKE '企业所得税%' ORDER BY seq", statement);
    }
}
