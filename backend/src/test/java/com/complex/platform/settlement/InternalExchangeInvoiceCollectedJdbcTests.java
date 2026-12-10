package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.WebLoginFixture;
import java.time.LocalDate;
import java.util.UUID;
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
 * 第十八批 DN 段第 617 条、第 533 条（BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」；改-6「内部往来各类改成与积分月账单同口径」）：商户借调货款与
 * 通票酒水按已收进开票清单，撤销核销的追收并回原月。R1 意见 7：原在 InternalExchangeInvoiceItemsJdbcTests 的两条挪到本类，平台财务走 prod 档真实网页登录
 * （浏览器设备编号 Cookie）与真实授权链，断言与造数照旧。夹具随测试事务回滚：随机后缀的综合体、娱乐平台主体（本综合体通票收入归属）、酒吧主体与酒吧商户，
 * 直接插台账行；收付款、查看走真实接口（蛇形键）；生成走定时作业同一入口 {@link LedgerInvoiceService#groupsToInvoice()}（只取本用例综合体的组）后逐组 generate。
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
class InternalExchangeInvoiceCollectedJdbcTests {

    private static final LocalDate JUNE = LocalDate.of(2026, 6, 1);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LedgerInvoiceService ledgerInvoices;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_iei_" + s;
    private final String platformCo = "be_iei_plat_" + s;
    private final String barCo = "be_iei_bar_" + s;
    private final String bar = "m_iei_bar_" + s;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "内部往来开票综合体" + s);
        entity(platformCo, "通票娱乐平台公司" + s);
        entity(barCo, "出品酒吧经营公司" + s);
        merchant(bar, "出品酒吧" + s, barCo);
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'all_pass_ticket', ?, 'entity', 'active', 'tester', now())", "rsa_iei_" + s, project, platformCo);
        finance = new WebLoginFixture(mockMvc, jdbc).staff("usr_iei_fin_" + s, "staff", project, null,
                "settlement.invoice.manage", "settlement.invoice.view", "finance.payment.register");
    }

    /**
     * 第十八批 DN 段第 617 条 617-R1 ②（BSM:1750「开票金额≤已收−已退−已开」；改-6「内部往来各类改成与积分月账单同口径」）：商户借调货款与通票酒水
     * 一分未付时两组都不出行；借入方付 300 后借调组出 300；通票酒水账面 700（应付 1200 减同一核销的对冲应收 500），应付付 600、对冲应收也收回 500 后出 600——
     * 已收只计应付行已付，对冲应收收回的钱不算（登记时已从账面扣过）。修前按账面出 3000、700 两行，第一处断言即红。
     */
    @Test
    void lendingAndPassDrinkInvoicePaidOnly() throws Exception {
        String lender = merchant("m_iei_lend_" + s, "借出酒吧" + s, entity("be_iei_lend_" + s, "借出酒吧经营公司" + s));
        String borrower = merchant("m_iei_borr_" + s, "借入酒吧" + s, entity("be_iei_borr_" + s, "借入酒吧经营公司" + s));
        String lending = item("payable", lender, "inventory_transfer", null, 3_000, LocalDate.of(2026, 6, 10), null, borrower, project, false);
        String drink = item("payable", bar, "pass_drink_settlement", "ver_iei_" + s, 1_200, JUNE.plusDays(40), "2026-06", bar, project, false);
        String offset = item("receivable", bar, "pass_drink_settlement", "ver_iei_" + s, 500, JUNE.plusDays(40), "2026-06", bar, project, false);

        assertThat(generate()).isZero();

        pay(lending, 300);
        pay(drink, 600);
        pay(offset, 500);
        assertThat(generate()).isEqualTo(2);
        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'inventory_lending')].amount_cent", contains(300)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'pass_drink_settlement')].amount_cent", contains(600)));
    }

    /**
     * 第十八批 DN 段第 533 条 533-R1（rules-decided 第 9 条「撤销核销单独列追收、按原月重算」；BSM:1750「退款后先红冲再重开」；追-63；JDN-34；
     * 控制席判定第 7 点）：6 月通票酒水应付 1200 付清并已开票，7 月撤销那一杯里的 500（同一核销号的对冲应收记 7 月）——追收并回 6 月组：6 月应开 700、
     * 列已超开 500，说明写「2026 年 7 月撤销追收 5.00 元，对应 2026 年 6 月」、要先红冲；7 月不另成组。修前追收落 7 月组、6 月不列超开，第一处断言即红。
     */
    @Test
    void passDrinkCrossMonthReversalReturnsToOriginalMonth() throws Exception {
        String verification = "ver_iei_" + s;
        item("payable", bar, "pass_drink_settlement", verification, 1_200, JUNE.plusDays(40), "2026-06", bar, project, true);
        assertThat(generate()).isEqualTo(1);
        jdbc.update("UPDATE settlement_invoice_items SET status = 'issued' WHERE project_id = ?", project);

        item("receivable", bar, "pass_drink_settlement", verification, 500, JUNE.plusDays(70), "2026-07", bar, project, false);
        summary().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].due_amount_cent", contains(700)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].over_issued_cent", contains(500)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].retro_note",
                        contains("2026 年 7 月撤销追收 5.00 元，对应 2026 年 6 月")))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].red_reversal_required", contains(true)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.ledger_source ="
                + " 'pass_drink_settlement' AND g.project_id = ? AND g.period_start = DATE '2026-07-01'", Integer.class, project)).isZero();
    }

    // ------------------------------------------------------------------

    /** 同定时作业入口，只生成本用例综合体的组。 */
    private int generate() {
        int created = 0;
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (project.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    private ResultActions list(LocalDate periodStart) throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", project).param("periodStart", periodStart.toString())
                .param("size", "200").with(finance));
    }

    private ResultActions summary() throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project).param("periodStart", JUNE.toString())
                .with(finance));
    }

    /** 真实登记收付款（POST /api/v1/finance/ar-ap-items/{id}/payments，蛇形键）；应付先补已通过的付款确认（第十八批裁决 55）。 */
    private void pay(String itemId, long cent) throws Exception {
        if ("payable".equals(jdbc.queryForObject("SELECT direction FROM ar_ap_items WHERE id = ?", String.class, itemId))) {
            PaymentConfirmationFixture.approvedArAp(jdbc, itemId);
        }
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + itemId + "/payments").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"iei-pay-" + s + "-" + (++seq) + "\",\"amount_cent\":" + cent
                                + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"FLOW-IEI-" + s + "-" + seq + "\"}"))
                .andExpect(status().isOk());
    }

    private String entity(String id, String name) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name);
        return id;
    }

    private String merchant(String id, String name, String settlementEntity) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, settlement_entity_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', now(), now())", id, name, project, settlementEntity);
        return id;
    }

    /** 一行台账；sourceId 为空取自身 id；paid 为假即一分未付（先红用例造未付行，再走真实登记收付款）。 */
    private String item(String direction, String counterparty, String source, String sourceId, long amount, LocalDate due, String period,
            String merchant, String projectId, boolean paid) {
        String id = "arap_iei_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CNY', ?, ?, ?, now(), now(), ?, ?)",
                id, "ARAP-IEI-" + s + "-" + seq, direction, counterparty, source, sourceId == null ? id : sourceId, amount, paid ? amount : 0L,
                paid ? 0L : amount, due, period, paid ? "settled" : "payable".equals(direction) ? "pending_payment" : "pending_collection",
                merchant, projectId);
        return id;
    }
}
