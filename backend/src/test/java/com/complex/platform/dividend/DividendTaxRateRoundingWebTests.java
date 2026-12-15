package com.complex.platform.dividend;

// 文件版本：V0.01

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.TaxRateFixture;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DS 段第 697 条 697-R1、697-R2（BSM:1758「涉税金额的计算精度、舍入方式……不适用本平台统一的金额舍入规则」；PGM:302；BSM:1777「调整须经财务、
 * 税务、法务三审并由顶层平台公司最终确认……发放时在单据上写清代扣了多少」；DEC-R8-92「不得把本场景硬编码为统一向下截断，也不得以无条件 HALF_UP 替代」；
 * 看-15 同类原则「税率不允许不填，必须填」）：分红代扣个税的舍入方式随全平台统一代扣税率版本由财务填写，出厂版本留空、没填之前不出分红单。
 *
 * <p>prod 档真实网页登录（浏览器设备编号 Cookie），最高确认走 USB 签名破窗登录，都经真实授权链与真实接口（蛇形键）。夹具随测试事务回滚：酒吧 2026-08 五类全标、
 * 经营主体各月有已生效税费登记、已确认分账单里单店门票直付 10,000.06 元；方案自 2000-01-01 起，平台 60%，个人股东「股东乙」10%、公司「丙公司」5%，
 * 个人主理人 25%。财务、税务、法务三条线起点与审批人就位（审批人另授查看复核单）。</p>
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
class DividendTaxRateRoundingWebTests {

    private static final String RATES = "/api/v1/finance/dividends/tax-rates";
    private static final LocalDate AUG_1 = LocalDate.of(2026, 8, 1);
    private static final LocalDate AUG_31 = LocalDate.of(2026, 8, 31);
    private static final long D = 1_000_006L;
    private static final long PRINCIPAL = MoneyRounding.bpsOf(D, 2500);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "dtr_p_" + s;
    private final String bar = "dtr_bar_" + s;
    private final String financeApprover = "usr_dtr_fr_" + s;
    private final String taxApprover = "usr_dtr_tr_" + s;
    private final String legalApprover = "usr_dtr_lr_" + s;
    private RequestPostProcessor finance;
    private RequestPostProcessor financeReviewer;
    private RequestPostProcessor taxReviewer;
    private RequestPostProcessor legalReviewer;
    private RequestPostProcessor master;
    private WebLoginFixture web;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex','分红代扣舍入综合体','active',TIMESTAMPTZ '2026-05-01 00:00:00+08',now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,?,'bar','active',?,?,now())", bar, "分红代扣舍入酒吧" + s, project, Timestamp.from(Instant.parse("2026-04-30T16:00:00Z")));
        markRangeFinal(jdbc, "bar", bar, AUG_1, AUG_31);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'confirmed', now(), now())", "sb_dtr_" + s, project, AUG_1, AUG_31);
        jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent,"
                + " status) VALUES (?, ?, ?, 'exclusive_full', ?, ?, 'draft')", "si_dtr_" + s, "sb_dtr_" + s, bar, D, D);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type)"
                + " VALUES (?, ?, ?, 6000, 'monthly', 'ticket', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual')",
                "divp_dtr_" + s, bar, "usr_dtr_principal_" + s);
        jdbc.update("INSERT INTO dividend_plan_shareholders (id, plan_id, shareholder_name, shareholder_type, share_bps, sort_order)"
                + " VALUES (?, ?, '股东乙', 'individual', 1000, 0), (?, ?, '丙公司', 'company', 500, 1)",
                "dps_dtr_b_" + s, "divp_dtr_" + s, "dps_dtr_c_" + s, "divp_dtr_" + s);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff("usr_dtr_fin_" + s, "platform_admin", project, null, "finance.dividend.manage", "finance.dividend.view");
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
     * 697-R1：「分红代扣个税税率」面板提交新版本不带舍入方式 400（请选择舍入方式）。修复前不认舍入方式、照常进审批 200：断言红。
     */
    @Test
    void submittingVersionWithoutRoundingModeIsRejected() throws Exception {
        String body = submit("rm0", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("请选择舍入方式（按扣缴端口径填写）");
    }

    /**
     * 697-R2（JDS-17）：出单当日已生效的只有出厂版本、舍入方式为空时，列表里出厂版本舍入方式为空，正式单不出，跳过原因写明先去面板报带舍入方式的新版本。
     * 修复前照出正式单（按整除截断）：断言红。
     */
    @Test
    void officialStatementIsSkippedWhileVersionInForceHasNoRoundingMode() throws Exception {
        TaxRateFixture.dividendRounding(jdbc, null);
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get(RATES).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data");
        assertThat(rows).filteredOn(row -> "dtrv_factory".equals(row.get("id"))).singleElement()
                .satisfies(row -> assertThat(row.get("rounding_mode")).isNull());
        compute("sk").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.computed.length()").value(0))
                .andExpect(jsonPath("$.data.skipped[0].merchant_id").value(bar))
                .andExpect(jsonPath("$.data.skipped[0].reason").value("分红代扣税率版本还没有填舍入方式，请先在「分红代扣个税税率」面板提交新版本"
                        + "（税率、上下限、舍入方式），经财务、税务、法务三审与最高确认生效后再出单"));
    }

    /**
     * 697-R2：25% 新版本带舍入方式「四舍五入」经财务、税务、法务三审与最高确认生效后出 8 月正式单：主理人应得 250,002 分 × 25% ＝ 62,500.5 分按四舍五入代扣
     * 62,501 分，个人股东乙 100,001 分 × 25% ＝ 25,000.25 分代扣 25,000 分，公司股东丙代扣 0；代扣明细写舍入方式与所用版本号。修复前一律整除截断（62,500）：断言红。
     */
    @Test
    void withholdingFollowsRoundingModeOfVersionInForce() throws Exception {
        String body = submit("hu", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), "HALF_UP")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String version = JsonPath.read(body, "$.data.id");
        approveAll(JsonPath.read(body, "$.data.review_id"));

        String statement = JsonPath.read(compute("hu").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.computed[0].tax_rate_version_id").value(version))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.computed[0].id");
        assertThat(PRINCIPAL).isEqualTo(250_002L);
        assertThat(jdbc.queryForObject("SELECT tax_cent FROM dividend_statements WHERE id = ?", Long.class, statement)).isEqualTo(62_501L);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'shareholder_tax_withheld'"
                + " ORDER BY seq", Long.class, statement)).containsExactly(-25_000L, 0L);
        assertThat(jdbc.queryForObject("SELECT detail FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'tax_withheld'",
                String.class, statement)).contains("舍入：四舍五入（税率版本 " + version + "）");
    }

    /**
     * 697-R3（JDS-16「四舍五入、直接舍去、见分进一三种，都精确到分」；JDS-18）：面板选「见分进一」的 25% 版本经三审与最高确认生效后出 8 月正式单：主理人
     * 62,500.5 分进一为 62,501 分，个人股东乙 25,000.25 分进一为 25,001 分（四舍五入为 25,000），代扣明细写「舍入：见分进一」。
     */
    @Test
    void withholdingRoundsUpWhenVersionSaysUp() throws Exception {
        String body = submit("up", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), "UP")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rounding_mode").value("UP"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String version = JsonPath.read(body, "$.data.id");
        approveAll(JsonPath.read(body, "$.data.review_id"));

        String statement = JsonPath.read(compute("up").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.computed[0].tax_rate_version_id").value(version))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.computed[0].id");
        assertThat(jdbc.queryForObject("SELECT tax_cent FROM dividend_statements WHERE id = ?", Long.class, statement)).isEqualTo(62_501L);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'shareholder_tax_withheld'"
                + " ORDER BY seq", Long.class, statement)).containsExactly(-25_001L, 0L);
        assertThat(jdbc.queryForObject("SELECT detail FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'tax_withheld'",
                String.class, statement)).contains("舍入：见分进一（税率版本 " + version + "）");
    }

    /**
     * 710-R2（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」；JDS-27、JDS-29）：财务提交的代扣税率版本在审批中，财务线审批人待办
     * 里有这张复核单；提交人撤回 200、版本已撤回，复核单记已撤回、链上没审的节点作废、审批人待办里不再有；同一生效起始日马上重提 200。修复前没有撤回口：断言红。
     */
    @Test
    void submitterWithdrawsPendingVersionAndReviewIsCancelled() throws Exception {
        String body = submit("wd", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), "HALF_UP")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        assertThat(pendingReviews(financeReviewer)).contains(review);

        withdraw(finance, id, "ok").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"));
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(financeReviewer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review_status").value("withdrawn"));
        assertThat(chainStatuses(review)).isNotEmpty().doesNotContain("pending").contains("cancelled");
        assertThat(pendingReviews(financeReviewer)).doesNotContain(review);
        submit("wd2", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), "HALF_UP")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_review"));
    }

    /** 710-R2（JDS-28）：另一位同样能管分红的财务撤 403 DIVIDEND_TAX_RATE_SUBMITTER_ONLY，版本仍审批中、复核单仍待审。修复前 404：断言红。 */
    @Test
    void anotherFinanceCannotWithdrawVersion() throws Exception {
        String body = submit("wx", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), "HALF_UP")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.data.id");
        RequestPostProcessor other = web.staff("usr_dtr_fin2_" + s, "platform_admin", project, null, "finance.dividend.manage", "finance.dividend.view");
        mockMvc.perform(post(RATES + "/" + id + "/withdraw").with(other).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"dtr-wx-x-" + s + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("DIVIDEND_TAX_RATE_SUBMITTER_ONLY"));
        assertThat(jdbc.queryForObject("SELECT status FROM dividend_tax_rate_versions WHERE id = ?", String.class, id)).isEqualTo("pending_review");
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class,
                JsonPath.<String>read(body, "$.data.review_id"))).isEqualTo("pending_review");
    }

    /** 710-R2（规矩 48 只撤「没批的」；JDS-33）：已撤回的版本不在审批中，再撤 409 DIVIDEND_TAX_RATE_NOT_WITHDRAWABLE。修复前 404：断言红。 */
    @Test
    void withdrawnVersionCannotBeWithdrawnAgain() throws Exception {
        String id = JsonPath.read(submit("w2", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), "HALF_UP")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        withdraw(finance, id, "w2a").andExpect(status().isOk());
        withdraw(finance, id, "w2b").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DIVIDEND_TAX_RATE_NOT_WITHDRAWABLE"));
    }

    /**
     * 710-R2（规矩 48 只撤「没批的」；JDS-33、18DS 控制席判定第 3 点「已批准待生效的……税率版本……不能撤」）：代扣税率版本经三审与最高确认生效后，提交人撤
     * 409 DIVIDEND_TAX_RATE_NOT_WITHDRAWABLE，面板列表里该版本仍已生效、复核单仍已批准。现码已对，本用例补回归保护（R1 修复意见 4；变异：闸改成只拦已撤回，本用例即红）。
     */
    @Test
    void approvedVersionCannotBeWithdrawn() throws Exception {
        String body = submit("wa", "\"rate_bps\":2500,\"min_bps\":1000,\"max_bps\":3000", LocalDate.of(2000, 1, 2), "HALF_UP")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        approveAll(review);

        withdraw(finance, id, "wa").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DIVIDEND_TAX_RATE_NOT_WITHDRAWABLE"));
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get(RATES).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data");
        assertThat(rows).filteredOn(row -> id.equals(row.get("id"))).singleElement()
                .satisfies(row -> assertThat(row.get("status")).isEqualTo("approved"));
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(financeReviewer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review_status").value("approved"));
    }

    // ---------- helpers ----------

    /** 「分红代扣个税税率」面板审批中版本「撤回」的真实请求形状（蛇形键）。 */
    private ResultActions withdraw(RequestPostProcessor who, String id, String tag) throws Exception {
        return mockMvc.perform(post(RATES + "/" + id + "/withdraw").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"dtr-w-" + tag + "-" + s + "\"}"));
    }

    /** 审批人待复核清单（真实接口）里的复核单号。 */
    private List<String> pendingReviews(RequestPostProcessor who) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*].decision.review_id");
    }

    /** 审批链（真实接口，财务线审批人查看）各节点状态。 */
    private List<String> chainStatuses(String review) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review + "/chain").with(financeReviewer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data[*].status");
    }

    /** 持股分红页「分红代扣个税税率」面板「提交新税率」的真实请求形状（蛇形键），带财务、税务、法务三条线最终审批人；舍入方式为空即不带 rounding_mode。 */
    private ResultActions submit(String tag, String rate, LocalDate from, String roundingMode) throws Exception {
        return mockMvc.perform(post(RATES).with(finance).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"dtr-" + tag + "-" + s + "\"," + rate
                        + (roundingMode == null ? "" : ",\"rounding_mode\":\"" + roundingMode + "\"") + ",\"effective_from\":\"" + from
                        + "\",\"reason\":\"依据个人所得税法与扣缴端口径调整股息红利代扣\",\"parallel_lines\":["
                        + "{\"line_code\":\"finance_review\",\"final_approver_id\":\"" + financeApprover + "\"},"
                        + "{\"line_code\":\"tax_review\",\"final_approver_id\":\"" + taxApprover + "\"},"
                        + "{\"line_code\":\"legal_review\",\"final_approver_id\":\"" + legalApprover + "\"}]}"));
    }

    /** 财务、税务、法务三条线的审批人与最高确认各用自己的会话，经真实审批接口逐级批准。 */
    private void approveAll(String review) throws Exception {
        for (RequestPostProcessor reviewer : List.of(financeReviewer, taxReviewer, legalReviewer, master)) {
            mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(reviewer).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\":\"approved\",\"comment\":\"已核对税法依据\",\"idempotency_key\":\"dtr-ap-" + System.nanoTime() + "\"}"))
                    .andExpect(status().isOk());
        }
    }

    /** 分红页期间作业「正式单」的真实请求形状（蛇形键）。 */
    private ResultActions compute(String tag) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/dividends/statements/compute").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"dtr-c-" + tag + "-" + s + "\",\"period_label\":\"2026-08\",\"kind\":\"official\","
                        + "\"merchant_id\":\"" + bar + "\"}"));
    }
}
