package com.complex.platform.finance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.settlement.JdbcSettlementInvoiceRepository;
import com.complex.platform.settlement.SettlementInvoiceController;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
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
 * 第十八批 DS 段第 625 条 625-R1（看-15 操作员原话「税率不允许不填，必须填。然后，如果所得税亏损的话，应该是零。」；ENUM:201「每个主体 × 每类收入 × 每种税
 * （增值税/文化事业建设费/附加税）后台各自配“有没有这笔费用 + 收多少”」；规矩 19）与第 698 条 698-R1、698-R2（ENUM:201「所有税费规则和税费调整均须经过财务审核、
 * 税务审核、法务审核，再由顶层平台公司的老板最终确认后生效」；BSM:1761；V858 空即未配置先例）。
 *
 * <p>prod 档真实网页登录（浏览器设备编号 Cookie），最高确认与生成、查看开票清单走 USB 签名破窗登录，都经真实授权链与真实接口（蛇形键）。所属期固定 2026-03：
 * 本主体当月一张已确认月度分账单，门票综合服务费 100.09 元归本主体。夹具随测试事务回滚；开头删掉别的类可能留下的平台默认税率夹具行（stc_fx_*），
 * 只留 V863 之后的真实配置。</p>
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
class EntityTaxRateRequiredWebTests {

    private static final String MARCH = "2026-03";
    private static final long FEE = 10_009L;
    private static final List<String> RETIRED_SEEDS = List.of("stc_ticket_vat", "stc_ticket_cf", "stc_spvsvc_vat", "stc_nonstd_vat", "stc_nonstd_cf",
            "stc_catering_vat", "stc_game_vat", "stc_game_cf", "stc_show_vat", "stc_rent_vat");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcSettlementInvoiceRepository invoices;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "etr_prj_" + s;
    private final String entity = "etr_be_" + s;
    private final String entityName = "税率必填测试公司" + s;
    private final String financeApprover = "usr_etr_fr_" + s;
    private final String taxApprover = "usr_etr_tr_" + s;
    private final String legalApprover = "usr_etr_lr_" + s;
    private RequestPostProcessor finance;
    private RequestPostProcessor financeReviewer;
    private RequestPostProcessor taxReviewer;
    private RequestPostProcessor legalReviewer;
    private RequestPostProcessor master;
    private WebLoginFixture web;
    private final String lines = "\"parallel_lines\":[{\"line_code\":\"finance_review\",\"final_approver_id\":\"" + financeApprover + "\"},"
            + "{\"line_code\":\"tax_review\",\"final_approver_id\":\"" + taxApprover + "\"},"
            + "{\"line_code\":\"legal_review\",\"final_approver_id\":\"" + legalApprover + "\"}]";

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM settlement_tax_configs WHERE id LIKE 'stc_fx_%'");
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','税率必填综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, entityName);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff("usr_etr_fin_" + s, "staff", project, null,
                "finance.entity_tax.manage", "finance.entity_tax.view", "governance.supervisor_review.approve");
        financeReviewer = web.staff(financeApprover, "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        taxReviewer = web.staff(taxApprover, "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        legalReviewer = web.staff(legalApprover, "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        master = web.master();
        for (String[] line : List.of(new String[]{"finance_review", financeApprover}, new String[]{"tax_review", taxApprover},
                new String[]{"legal_review", legalApprover})) {
            jdbc.update("INSERT INTO approval_lines(line_code,line_name,min_start_rank,entry_user_id,status) VALUES(?,?,1,?,'active')"
                    + " ON CONFLICT(line_code) DO UPDATE SET entry_user_id=EXCLUDED.entry_user_id,status='active'", line[0], line[0], line[1]);
        }
        bill(MARCH);
    }

    /**
     * 625-R1（JDS-09、JDS-11）：主体 2026-03 门票综合服务费收入 100.09 元（先经主体收入成本利润读口确认收入取到了），门票增值税没有任何已生效版本时登记增值税
     * 409 ENTITY_TAX_RATE_NOT_CONFIGURED，提示逐项写出缺的主体、月份、收入类型与税种，并指向本页「税率配置」页签；在提交审批之前拦，不建复核单、不落登记行。
     * 修复前没配按 0 算、照常登记 200：断言红。
     */
    @Test
    void vatWithoutRateVersionIsRejectedBeforeReviewAndWritesNothing() throws Exception {
        mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity).param("start_month", MARCH)
                        .param("end_month", MARCH).with(finance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revenue_cent").value(FEE))
                .andExpect(jsonPath("$.data.revenue_items[0].income_type").value("ticket"));
        String body = declare("etr-v1-" + s, "vat").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ENTITY_TAX_RATE_NOT_CONFIGURED"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("以下税率还没有已生效的版本，不能登记：" + entityName + " 2026-03 平台通票 / 门票综合服务费 增值税")
                .contains("请先在本页「税率配置」页签提交税率版本（有没有这笔费用、比例与舍入方式），经财务、税务、法务三审与最高确认生效后再登记");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM entity_tax_declarations WHERE business_entity_id = ?", Integer.class, entity)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = 'entity_tax_declaration' AND reason LIKE ?",
                Integer.class, "%" + entityName + "%")).isZero();
    }

    /** 625-R1（ENUM:201「有没有这笔费用」）：本主体门票增值税配「没有这笔费用」并经三审与最高确认生效后，同一登记算已配：200，系统计算金额 0。 */
    @Test
    void noFeeVersionCountsAsConfigured() throws Exception {
        approveAll(JsonPath.read(rate("etr-nf-" + s, "ticket", "vat", false, 0, "DOWN").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));
        declare("etr-v2-" + s, "vat").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_calculated_amount_cent").value(0))
                .andExpect(jsonPath("$.data.calculation_basis[0].income_cent").value(FEE));
    }

    /** 625-R1（JDS-09「附加税还要求同月同收入类型有增值税版本」）：只配了门票附加税、没配门票增值税时登记附加税 409，提示缺增值税。修复前 200：断言红。 */
    @Test
    void surchargeNeedsVatVersionOfSameMonthAndIncomeType() throws Exception {
        approveAll(JsonPath.read(rate("etr-sc-" + s, "ticket", "surcharge", true, 1200, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));
        String body = declare("etr-s1-" + s, "surcharge").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ENTITY_TAX_RATE_NOT_CONFIGURED"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains(entityName + " 2026-03 平台通票 / 门票综合服务费 增值税").doesNotContain("门票综合服务费 附加税");
    }

    /**
     * 625-R1（JDS-11「一次列全缺项」，不是「只报第一项缺的」；规矩 19）：门票增值税、附加税都没有已生效版本时登记附加税 409，提示同时列出缺的增值税与附加税两项、
     * 以「；」相隔。现码已对，本用例补回归保护（R1 修复意见 1；变异：遇第一项缺失就抛，本用例即红）。
     */
    @Test
    void allMissingRateVersionsAreListedAtOnce() throws Exception {
        String body = declare("etr-s2-" + s, "surcharge").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ENTITY_TAX_RATE_NOT_CONFIGURED"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains(entityName + " 2026-03 平台通票 / 门票综合服务费 增值税；" + entityName + " 2026-03 平台通票 / 门票综合服务费 附加税");
    }

    /** 625-R1（JDS-09「企业所得税不论盈亏，都要有「全部收入」那一版」）：没有全部收入企业所得税版本时登记企业所得税 409。修复前 200：断言红。 */
    @Test
    void corporateIncomeWithoutAllVersionIsRejected() throws Exception {
        String body = declare("etr-c1-" + s, "corporate_income").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ENTITY_TAX_RATE_NOT_CONFIGURED"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains(entityName + " 2026-03 全部收入 企业所得税");
    }

    /** 625-R1（看-15「如果所得税亏损的话，应该是零」；JDS-10）：全部收入企业所得税 25% 生效后，所属期工资成本 10,000 元、利润为负：200，系统计算金额 0。 */
    @Test
    void corporateIncomeOnLossIsZeroOnceRateConfigured() throws Exception {
        jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, total_cent, payer_company_id) VALUES (?, ?, ?, ?, ?)",
                "sps_etr_" + s, "usr_etr_pay_" + s, MARCH, 1_000_000L, entity);
        approveAll(JsonPath.read(rate("etr-ci-" + s, "all", "corporate_income", true, 2500, "DOWN").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));
        declare("etr-c2-" + s, "corporate_income").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_calculated_amount_cent").value(0))
                .andExpect(jsonPath("$.data.calculation_basis[0].profit.profit_cent").value(FEE - 1_000_000L));
    }

    /**
     * 698-R1（JDS-12）：V223 出厂预填、未经三审就转正的 10 行平台默认税率在列表上为已停用（retired），演出票不计文建费那一行保留已生效。修复前为已生效
     * （或停用后误显示为已驳回）：断言红。
     */
    @Test
    void factorySeedsAreRetiredExceptShowCulturalFee() throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/finance/entity-taxes/rates").with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data");
        for (String id : RETIRED_SEEDS) {
            assertThat(rows).as(id).filteredOn(row -> id.equals(row.get("id"))).singleElement()
                    .satisfies(row -> assertThat(row.get("status")).isEqualTo("retired"));
        }
        assertThat(rows).filteredOn(row -> "stc_show_cf".equals(row.get("id"))).singleElement()
                .satisfies(row -> assertThat(row.get("status")).isEqualTo("approved"));
    }

    /**
     * 698-R2（JDS-14；第 698 条补记；规矩 19）：本主体门票没有已生效的增值税与文建费版本时，确认的分账单照常出开票清单行，增值税率、系统计算税额、文建费率为空，
     * 导出这三格写「税率未配置」（与 0%、不计文建费区分）；配好增值税 6%、文建费 3% 并经三审与最高确认生效后，下一张单该行按版本算。修复前为 0、导出「0.00%」
     * 「0.00」「不计」：断言红。
     */
    @Test
    void invoiceLineWithoutRateVersionShowsRateNotConfigured() throws Exception {
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'ticket_service_fee', ?, 'entity', 'active', 'tester', now())", "rsa_etr_" + s, project, entity);
        generate("sb_etr_" + MARCH + "_" + s);
        mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", project).param("periodStart", "2026-03-01").with(master))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].amount_cent").value(FEE))
                .andExpect(jsonPath("$.data.items[0].vat_rate_bps").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].vat_amount_cent").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].cultural_fee_rate_bps").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].tax_difference_cent").doesNotExist());
        List<String> exported = exportRow(invoices.list(project, LocalDate.of(2026, 3, 1), null, null, null, 50, 0).getFirst());
        assertThat(exported.subList(6, 9)).containsExactly("税率未配置", "税率未配置", "税率未配置");

        approveAll(JsonPath.read(rate("etr-iv-" + s, "ticket", "vat", true, 600, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));
        approveAll(JsonPath.read(rate("etr-ic-" + s, "ticket", "cultural_fee", true, 300, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));
        generate(bill("2026-04"));
        mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", project).param("periodStart", "2026-04-01").with(master))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].vat_rate_bps").value(600))
                .andExpect(jsonPath("$.data.items[0].vat_amount_cent").value(567))
                .andExpect(jsonPath("$.data.items[0].cultural_fee_rate_bps").value(300))
                .andExpect(jsonPath("$.data.items[0].cultural_fee_cent").value(300));
    }

    /**
     * 710-R1（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」；JDS-27、JDS-29）：财务提交的门票增值税版本在审批中，财务线审批人待办里
     * 有这张复核单；提交人撤回 200、版本已撤回，复核单记已撤回、链上没审的节点作废、审批人待办里不再有；同主体、同收入类型、同税种、同生效日马上重提 200。
     * 修复前没有撤回口：断言红。
     */
    @Test
    void submitterWithdrawsPendingRateAndReviewIsCancelled() throws Exception {
        String body = rate("etr-wd-" + s, "ticket", "vat", true, 600, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        assertThat(pendingReviews(financeReviewer)).contains(review);

        withdraw(finance, id, "etr-wd-ok-" + s).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("withdrawn"))
                .andExpect(jsonPath("$.data.created_by").value("usr_etr_fin_" + s));
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(financeReviewer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review_status").value("withdrawn"));
        assertThat(chainStatuses(review)).isNotEmpty().doesNotContain("pending").contains("cancelled");
        assertThat(pendingReviews(financeReviewer)).doesNotContain(review);
        rate("etr-wd-re-" + s, "ticket", "vat", true, 600, "HALF_UP").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"));
    }

    /** 710-R1（JDS-28「提交人（起草人）本人或最高权限能撤，其他人（如另一位财务）不能」）：另一位同样能管税率的财务撤 403，版本仍审批中、复核单仍待审。修复前 404：断言红。 */
    @Test
    void anotherFinanceCannotWithdrawRate() throws Exception {
        RequestPostProcessor other = web.staff("usr_etr_fin2_" + s, "staff", project, null, "finance.entity_tax.manage", "finance.entity_tax.view");
        String body = rate("etr-wx-" + s, "ticket", "vat", true, 600, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.data.id");
        withdraw(other, id, "etr-wx-x-" + s).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("ENTITY_TAX_RATE_SUBMITTER_ONLY"));
        assertThat(jdbc.queryForObject("SELECT is_draft AND status = 'active' FROM settlement_tax_configs WHERE id = ?", Boolean.class, id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class,
                JsonPath.<String>read(body, "$.data.review_id"))).isEqualTo("pending_review");
    }

    /** 710-R1（JDS-28；规矩 3「最高权限不需要任何人批准」）：最高权限撤别人提交的审批中版本 200。修复前 404：断言红。 */
    @Test
    void masterWithdrawsOthersPendingRate() throws Exception {
        String id = JsonPath.read(rate("etr-wm-" + s, "ticket", "vat", true, 600, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        withdraw(master, id, "etr-wm-ok-" + s).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"));
    }

    /** 710-R1（规矩 48 只撤「没批的」；JDS-33）：已撤回的版本不在审批中，再撤 409 ENTITY_TAX_RATE_NOT_WITHDRAWABLE。修复前 404：断言红。 */
    @Test
    void withdrawnRateCannotBeWithdrawnAgain() throws Exception {
        String id = JsonPath.read(rate("etr-w2-" + s, "ticket", "vat", true, 600, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        withdraw(finance, id, "etr-w2-a-" + s).andExpect(status().isOk());
        withdraw(finance, id, "etr-w2-b-" + s).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ENTITY_TAX_RATE_NOT_WITHDRAWABLE"));
    }

    /**
     * 710-R1（规矩 48 只撤「没批的」；JDS-33、18DS 控制席判定第 3 点「已批准待生效的……税率版本……不能撤」）：门票增值税版本经三审与最高确认生效后，提交人撤
     * 409 ENTITY_TAX_RATE_NOT_WITHDRAWABLE，税率列表里该版本仍已生效、复核单仍已批准。现码已对，本用例补回归保护（R1 修复意见 4；变异：闸改成只拦已撤回，本用例即红）。
     */
    @Test
    void approvedRateCannotBeWithdrawn() throws Exception {
        String body = rate("etr-wa-" + s, "ticket", "vat", true, 600, "HALF_UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        approveAll(review);

        withdraw(finance, id, "etr-wa-x-" + s).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ENTITY_TAX_RATE_NOT_WITHDRAWABLE"));
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/finance/entity-taxes/rates").with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data");
        assertThat(rows).filteredOn(row -> id.equals(row.get("id"))).singleElement()
                .satisfies(row -> assertThat(row.get("status")).isEqualTo("approved"));
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(financeReviewer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review_status").value("approved"));
    }

    /**
     * 第 1100 条 1100-R3（BSM:521「还必须写明取值的上限与下限，超出该区间的配置一律拒绝生效」，首句点名「各种税率与计税档位」；规矩 112）：有这笔费用的税率版本
     * 漏送下限、下限高于比例、上限超过 100% 都 400 且不留审批单；「没有这笔费用」送了上下限 400、不送 200；送齐后复核单写明上下限，三审与最高确认生效后列表读回。
     */
    @Test
    void applicableRateNeedsBoundsAndNoFeeRejectsThem() throws Exception {
        rate("etr-b1-" + s, "ticket", "vat", true, 600, "HALF_UP", ",\"max_rate_bps\":1300").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        rate("etr-b2-" + s, "ticket", "vat", true, 600, "HALF_UP", ",\"min_rate_bps\":601,\"max_rate_bps\":1300").andExpect(status().isBadRequest());
        rate("etr-b3-" + s, "ticket", "vat", true, 600, "HALF_UP", ",\"min_rate_bps\":300,\"max_rate_bps\":10001").andExpect(status().isBadRequest());
        rate("etr-b4-" + s, "ticket", "vat", false, 0, "HALF_UP", ",\"min_rate_bps\":0,\"max_rate_bps\":0").andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_tax_configs WHERE business_entity_id = ?", Integer.class, entity)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = 'entity_tax_rate' AND reason LIKE ?",
                Integer.class, "%" + entityName + "%")).isZero();
        rate("etr-b5-" + s, "ticket", "cultural_fee", false, 0, "HALF_UP", "").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.min_rate_bps").doesNotExist());

        String body = rate("etr-b6-" + s, "ticket", "vat", true, 600, "HALF_UP", ",\"min_rate_bps\":300,\"max_rate_bps\":1300").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        assertThat(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(financeReviewer)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("→ 新版本 有，6.00%（上下限 3.00%～13.00%），舍入方式");
        approveAll(review);
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/finance/entity-taxes/rates").with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data");
        assertThat(rows).filteredOn(row -> id.equals(row.get("id"))).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("status", "approved").containsEntry("min_rate_bps", 300).containsEntry("max_rate_bps", 1300));
    }

    // ---------- 夹具 ----------

    /** 该月已确认月度分账单：门票综合服务费 100.09 元归本主体。 */
    private String bill(String month) {
        String id = "sb_etr_" + month + "_" + s;
        LocalDate start = LocalDate.parse(month + "-01");
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status,"
                + " fee_beneficiary_entity_id) VALUES (?, ?, ?, ?, ?, 'by_rank_tier', 'confirmed', ?)", id, project, start,
                start.withDayOfMonth(start.lengthOfMonth()), FEE, entity);
        return id;
    }

    /** 经真实开票清单生成接口（最高权限）出条目。 */
    private void generate(String billId) throws Exception {
        mockMvc.perform(post("/api/v1/settlement/invoice-items/generate").param("billId", billId).with(master)).andExpect(status().isOk());
    }

    /** 开票清单导出行（导出文件是带密码的 PDF，直接取导出行写法；方法包内可见，经反射调用）。 */
    @SuppressWarnings("unchecked")
    private static List<String> exportRow(JdbcSettlementInvoiceRepository.SettlementInvoiceItemView view) throws Exception {
        Method method = SettlementInvoiceController.class.getDeclaredMethod("exportRow", JdbcSettlementInvoiceRepository.SettlementInvoiceItemView.class);
        method.setAccessible(true);
        return (List<String>) method.invoke(null, view);
    }

    /** 「税费申报登记」页登记弹窗的真实请求形状（蛇形键），所属期 2026-03。 */
    private ResultActions declare(String key, String taxType) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/entity-taxes").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key + "\",\"business_entity_id\":\"" + entity + "\",\"tax_type\":\"" + taxType
                        + "\",\"period_start_month\":\"" + MARCH + "\",\"period_end_month\":\"" + MARCH + "\",\"declared_amount_cent\":0"
                        + ",\"reason\":\"按税务申报表登记\",\"evidence_attachment_ids\":[]," + lines + "}"));
    }

    /** 有这笔费用的带上下限 0%～100%。 */
    private ResultActions rate(String key, String incomeType, String taxType, boolean applicable, int bps, String roundingMode) throws Exception {
        return rate(key, incomeType, taxType, applicable, bps, roundingMode, applicable ? ",\"min_rate_bps\":0,\"max_rate_bps\":10000" : "");
    }

    /** 「税率配置」页签「提交税率版本」弹窗的真实请求形状（蛇形键），本主体特例、2026-03-01 起生效；bounds 以逗号开头。 */
    private ResultActions rate(String key, String incomeType, String taxType, boolean applicable, int bps, String roundingMode, String bounds)
            throws Exception {
        return mockMvc.perform(post("/api/v1/finance/entity-taxes/rates").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key + "\",\"business_entity_id\":\"" + entity + "\",\"income_type\":\"" + incomeType
                        + "\",\"tax_type\":\"" + taxType + "\",\"applicable\":" + applicable + ",\"rate_bps\":" + bps + bounds + ",\"rounding_mode\":\"" + roundingMode
                        + "\",\"effective_from\":\"2026-03-01\",\"reason\":\"按税务口径配置税率\",\"evidence_attachment_ids\":[]," + lines + "}"));
    }

    /** 「税率配置」页签审批中版本「撤回」的真实请求形状（蛇形键）。 */
    private ResultActions withdraw(RequestPostProcessor who, String id, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/entity-taxes/rates/" + id + "/withdraw").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key + "\"}"));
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

    /** 财务、税务、法务三条线的审批人与最高确认各用自己的会话，经真实审批接口逐级批准。 */
    private void approveAll(String review) throws Exception {
        for (RequestPostProcessor reviewer : List.of(financeReviewer, taxReviewer, legalReviewer, master)) {
            mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(reviewer).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\":\"approved\",\"comment\":\"已核对申报表\",\"idempotency_key\":\"etr-ap-" + System.nanoTime() + "\"}"))
                    .andExpect(status().isOk());
        }
    }
}
