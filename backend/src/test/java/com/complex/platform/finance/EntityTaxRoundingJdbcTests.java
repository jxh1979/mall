package com.complex.platform.finance;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.TaxRateFixture;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import java.util.HashMap;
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
 * 第十八批 DN 段第 695 条（PGM:302「涉税金额……其计算精度、舍入方式、申报与开票口径，一律按照……专业财税、开票系统要求执行」；ENUM:201「涉税金额的计算精度、
 * 舍入方式……不适用平台统一的金额舍入规则」）：税率版本带舍入方式、开票清单按所用版本的舍入方式算税额与文建费。R1 意见 7：原在 EntityTaxJdbcIntegrationTests
 * 的两条挪到本类，平台财务与财务、税务、法务三条线审批人走 prod 档真实网页登录（浏览器设备编号 Cookie），最高确认与生成开票清单走 USB 签名破窗登录，都经真实
 * 授权链与真实接口（蛇形键），断言与造数照旧。夹具随测试事务回滚。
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
class EntityTaxRoundingJdbcTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "etd_prj_" + s;
    private final String entity = "etd_be_" + s;
    private final String financeApprover = "usr_etd_fr_" + s;
    private final String taxApprover = "usr_etd_tr_" + s;
    private final String legalApprover = "usr_etd_lr_" + s;
    private RequestPostProcessor finance;
    private RequestPostProcessor financeReviewer;
    private RequestPostProcessor taxReviewer;
    private RequestPostProcessor legalReviewer;
    private RequestPostProcessor master;
    private final String lines = "\"parallel_lines\":[{\"line_code\":\"finance_review\",\"final_approver_id\":\"" + financeApprover + "\"},"
            + "{\"line_code\":\"tax_review\",\"final_approver_id\":\"" + taxApprover + "\"},"
            + "{\"line_code\":\"legal_review\",\"final_approver_id\":\"" + legalApprover + "\"}]";

    @BeforeEach
    void setUp() throws Exception {
        // 第十八批 DS 段第 698 条 698-R3：V863 停用出厂预填后，平台默认税率版本按真实配置造（TaxRateFixture）。
        TaxRateFixture.platformDefaults(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','税费登记综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "税费登记酒吧公司" + s);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff("usr_etd_fin_" + s, "staff", project, null,
                "finance.entity_tax.manage", "finance.entity_tax.view", "governance.supervisor_review.approve");
        financeReviewer = web.staff(financeApprover, "staff", project, null, "governance.supervisor_review.approve");
        taxReviewer = web.staff(taxApprover, "staff", project, null, "governance.supervisor_review.approve");
        legalReviewer = web.staff(legalApprover, "staff", project, null, "governance.supervisor_review.approve");
        master = web.master();
        for (String[] line : List.of(new String[]{"finance_review", financeApprover}, new String[]{"tax_review", taxApprover},
                new String[]{"legal_review", legalApprover})) {
            jdbc.update("INSERT INTO approval_lines(line_code,line_name,min_start_rank,entry_user_id,status) VALUES(?,?,1,?,'active')"
                    + " ON CONFLICT(line_code) DO UPDATE SET entry_user_id=EXCLUDED.entry_user_id,status='active'", line[0], line[0], line[1]);
        }
    }

    /**
     * 第十八批 DN 段第 695 条 695-R1（PGM:302「涉税金额……其计算精度、舍入方式、申报与开票口径，一律按照……专业财税、开票系统要求执行。平台必须原样保存依法形成的
     * 涉税结果、计算依据和规则版本」；ENUM:201「涉税金额的计算精度、舍入方式……不适用平台统一的金额舍入规则」）：税率版本必须写明舍入方式（四舍五入、直接舍去、
     * 见分进一），不带或不在这三种里一律 400；带了按版本存、列表带出；出厂种子迁成四舍五入当初值（控制席判定第 11 点）。修复前不认舍入方式、不带也 200：断言红。
     */
    @Test
    void rateVersionRequiresRoundingMode() throws Exception {
        rate("etd-rm1-" + s, entity, "catering", "vat", true, 600, "2026-03-01", null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        rate("etd-rm2-" + s, entity, "catering", "vat", true, 600, "2026-03-01", "HALF_EVEN").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        String id = JsonPath.read(rate("etd-rm3-" + s, entity, "catering", "vat", true, 600, "2026-03-01", "DOWN").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rounding_mode").value("DOWN"))
                .andReturn().getResponse().getContentAsString(), "$.data.id");
        mockMvc.perform(get("/api/v1/finance/entity-taxes/rates").with(finance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == '" + id + "')].rounding_mode").value("DOWN"));
        assertThat(jdbc.queryForList("SELECT DISTINCT rounding_mode FROM settlement_tax_configs WHERE effective_from IS NULL AND business_entity_id IS NULL",
                String.class)).containsExactly("HALF_UP");
    }

    /**
     * 第十八批 DN 段第 695 条 695-R2（PGM:302「涉税金额……不适用本平台统一的金额舍入规则」；BSM:1760「专业财税或开票系统依法形成的结果，作为平台对接、核对和
     * 留痕的依据」）：开票清单的系统计算税额、文建费按所用税率版本的舍入方式到分，不套平台统一四舍五入。本主体门票综合服务费 2026-03-01 起增值税 6% 直接舍去、
     * 文化事业建设费 3% 见分进一，经财务、税务、法务三审加最高确认生效后，含税 100.09 元：3 月税额 10009×600÷10600＝566.55 舍去得 566、文建费
     * 10009×300÷10000＝300.27 进一得 301；2 月仍按出厂种子四舍五入得 567、300。修复前一律四舍五入（3 月 567、300）：断言红。
     */
    @Test
    void referenceTaxFollowsVersionRounding() throws Exception {
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'ticket_service_fee', ?, 'entity', 'active', 'tester', now())", "rsa_etd_" + s, project, entity);
        String feb = bill("02", 10_009);
        String mar = bill("03", 10_009);
        approveAll(JsonPath.read(rate("etd-rr1-" + s, entity, "ticket", "vat", true, 600, "2026-03-01", "DOWN").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));
        approveAll(JsonPath.read(rate("etd-rr2-" + s, entity, "ticket", "cultural_fee", true, 300, "2026-03-01", "UP").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));

        assertThat(vatRates(feb)).containsEntry("ticket", 600);
        assertThat(ticketVatCent(feb)).isEqualTo(567L);
        assertThat(culturalFeeCent(feb)).isEqualTo(300L);
        assertThat(vatRates(mar)).containsEntry("ticket", 600);
        assertThat(ticketVatCent(mar)).isEqualTo(566L);
        assertThat(culturalFeeCent(mar)).isEqualTo(301L);
    }

    /**
     * 第十八批 DS 段第 699 条 699-R1（PGM:302「涉税金额……不适用本平台统一的金额舍入规则……平台必须原样保存依法形成的涉税结果、计算依据和规则版本」；BSM:1761
     * 「税费金额分三个阶段分别保存、互不覆盖：系统计算金额、实际申报金额、实际缴纳金额」）：本主体门票增值税 6%「直接舍去」版本经三审与最高确认生效后，2026-03
     * 门票综合服务费 100.09 元（归本主体）按前端蛇形键登记增值税：计算依据收入 10009 分，系统计算金额 10009×600÷10600＝566.547 舍去得 566。修复前一律
     * 四舍五入得 567：断言红。
     */
    @Test
    void systemCalculatedTaxFollowsVersionRounding() throws Exception {
        bill("03", 10_009);
        approveAll(JsonPath.read(rate("etd-sc1-" + s, entity, "ticket", "vat", true, 600, "2026-03-01", "DOWN").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.review_id"));
        mockMvc.perform(post("/api/v1/finance/entity-taxes").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"etd-sc2-" + s + "\",\"business_entity_id\":\"" + entity + "\",\"tax_type\":\"vat\","
                                + "\"period_start_month\":\"2026-03\",\"period_end_month\":\"2026-03\",\"declared_amount_cent\":566,"
                                + "\"reason\":\"按税务申报表登记\",\"evidence_attachment_ids\":[]," + lines + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.calculation_basis[0].income_cent").value(10_009))
                .andExpect(jsonPath("$.data.calculation_basis[0].tax_amount_cent").value(566))
                .andExpect(jsonPath("$.data.system_calculated_amount_cent").value(566));
    }

    // ---------- 夹具 ----------

    /** 财务、税务、法务三条线的审批人与最高确认各用自己的会话，经真实审批接口逐级批准。 */
    private void approveAll(String review) throws Exception {
        for (RequestPostProcessor reviewer : List.of(financeReviewer, taxReviewer, legalReviewer, master)) {
            mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(reviewer).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\":\"approved\",\"comment\":\"已核对申报表\",\"idempotency_key\":\"etd-ap-" + System.nanoTime() + "\"}"))
                    .andExpect(status().isOk());
        }
    }

    /** 「税率配置」页签「提交税率版本」弹窗的真实请求形状（蛇形键）；舍入方式为空即不带 rounding_mode。 */
    private ResultActions rate(String key, String entityId, String incomeType, String taxType, boolean applicable, int bps, String from,
            String roundingMode) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/entity-taxes/rates").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key + "\"," + (entityId == null ? "" : "\"business_entity_id\":\"" + entityId + "\",")
                        + "\"income_type\":\"" + incomeType + "\",\"tax_type\":\"" + taxType + "\",\"applicable\":" + applicable + ",\"rate_bps\":" + bps
                        + (applicable ? ",\"min_rate_bps\":0,\"max_rate_bps\":10000" : "")
                        + (roundingMode == null ? "" : ",\"rounding_mode\":\"" + roundingMode + "\"")
                        + ",\"effective_from\":\"" + from + "\",\"reason\":\"按税务口径调整税率\",\"evidence_attachment_ids\":[]," + lines + "}"));
    }

    /** 2026 年该月已确认月度结算单：门票综合服务费 compCent（699-R1：综合服务费收入归本主体）。 */
    private String bill(String month, long compCent) {
        String id = "sb_etd_" + month + "_" + s;
        LocalDate start = LocalDate.parse("2026-" + month + "-01");
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status,"
                + " fee_beneficiary_entity_id) VALUES (?, ?, ?, ?, ?, 'by_rank_tier', 'confirmed', ?)", id, project, start,
                start.withDayOfMonth(start.lengthOfMonth()), compCent, entity);
        return id;
    }

    /** 经真实开票清单生成接口（最高权限）出条目，返回各条目的增值税率（分账行键为商户号，单头级键为收入类型）。 */
    private Map<String, Integer> vatRates(String billId) throws Exception {
        mockMvc.perform(post("/api/v1/settlement/invoice-items/generate").param("billId", billId).with(master)).andExpect(status().isOk());
        Map<String, Integer> rates = new HashMap<>();
        jdbc.query("SELECT COALESCE(i.merchant_id, v.income_type), v.vat_rate_bps FROM settlement_invoice_items v"
                + " LEFT JOIN settlement_items i ON i.id = v.settlement_item_id WHERE v.bill_id = ?", rs -> {
                    rates.put(rs.getString(1), rs.getInt(2));
                }, billId);
        return rates;
    }

    private long ticketVatCent(String billId) {
        return jdbc.queryForObject("SELECT vat_amount_cent FROM settlement_invoice_items WHERE bill_id = ? AND income_type = 'ticket'"
                + " AND status = 'pending'", Long.class, billId);
    }

    private long culturalFeeCent(String billId) {
        return jdbc.queryForObject("SELECT cultural_fee_cent FROM settlement_invoice_items WHERE bill_id = ? AND income_type = 'ticket'"
                + " AND status = 'pending'", Long.class, billId);
    }
}
