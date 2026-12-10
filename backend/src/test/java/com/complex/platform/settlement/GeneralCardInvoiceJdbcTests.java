package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.BlindIndex;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.StoredValueService;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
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
 * 第十八批 DN 段第 533 条（rules-decided 第 9 条「撤销核销单独列追收、按原月重算」；BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」）：通用卡消费
 * 结算跨月撤销的追收并回原消费月组。R1 意见 7：原在 GeneralCardConsumptionSettlementJdbcTests 的一条挪到本类，平台财务与开票清单查看人走 prod 档真实网页登录
 * （浏览器设备编号 Cookie）与真实授权链，断言与造数照旧。夹具随测试事务回滚：通用卡先充一批 20000 分本金（通路费率 1%），客人经真实客人端接口（蛇形键）
 * 用通用卡买游乐票（每张 5000 分）；月度入账作业以固定时刻直调。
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
class GeneralCardInvoiceJdbcTests {

    private static final String SOURCE = "general_card_consume";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService storedValue;
    @Autowired private GeneralCardConsumptionSettlementJob job;
    @Autowired private LedgerInvoiceService ledgerInvoices;
    @Autowired private BlindIndex blindIndex;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private int otp;
    private WebLoginFixture web;
    private RequestPostProcessor finance;

    @BeforeEach
    void seed() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff("usr_gcc_fin_" + s, "platform_admin", null, null,
                "finance.ar_ap.view", "finance.ar_ap.manage", "finance.payment.register");
    }

    @AfterEach
    void clear() {
        TestSecurityActors.clear();
    }

    /**
     * 第十八批 DN 段第 533 条 533-R1（rules-decided 第 9 条「撤销核销单独列追收、按原月重算」；BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」；
     * BSM:1760；JDN-34；控制席判定第 7 点）：2026 年 6 月两笔通用卡游乐票消费经作业入账、付清、开票并已开出；7 月撤销其中一笔，作业挂 7 月追收应收——
     * 追收并回 6 月组：6 月应开降为 49.50 元、列已超开 49.50 元，说明写「2026 年 7 月撤销追收 49.50 元，对应 2026 年 6 月」、要先红冲；7 月不另成组；
     * 6 月那行红冲后按扣后额重开、不再列超开。修前追收落 7 月组、6 月不列超开，第一处断言即红。
     */
    @Test
    void crossMonthRefundListsOverIssueOnOriginalMonth() throws Exception {
        routeRule();
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 6, 1), LocalDate.of(2026, 9, 30));
        CustomerTicketPaymentFixture f = card();
        String a = pay(f, f.createOrderId(1));
        String b = pay(f, f.createOrderId(1));
        AppendOnlyTestBypass.updateOnTable(jdbc, "customer_stored_value_transactions", "trg_append_only_ud",
                "UPDATE customer_stored_value_transactions SET created_at = ? WHERE id IN (?, ?)", Timestamp.from(at(2026, 6, 15, 12)), a, b);
        job.run(at(2026, 7, 2, 10));
        String payable = itemOf(a);
        assertThat(itemOf(b)).isEqualTo(payable);
        PaymentConfirmationFixture.approvedArAp(jdbc, payable);
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + payable + "/payments").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"gcc-pay-dn-" + s + "\",\"amount_cent\":9900,\"payment_method\":\"bank_transfer\","
                                + "\"bank_flow_ref\":\"flow_gcc_dn_" + s + "\"}"))
                .andExpect(status().isOk());
        assertThat(invoice(f.projectId)).isEqualTo(1);
        jdbc.update("UPDATE settlement_invoice_items SET status = 'issued' WHERE project_id = ?", f.projectId);

        String reversal;
        TestSecurityActors.asPlatformAdmin("usr_gcc_rf_" + s);
        try {
            reversal = storedValue.refundConsumption(b, 5_000L, "跨月撤销一张票", "gcc-rf-dn-" + s).id();
        } finally {
            TestSecurityActors.clear();
        }
        AppendOnlyTestBypass.updateOnTable(jdbc, "customer_stored_value_transactions", "trg_append_only_ud",
                "UPDATE customer_stored_value_transactions SET created_at = ? WHERE id = ?", Timestamp.from(at(2026, 7, 10, 12)), reversal);
        job.run(at(2026, 8, 2, 10));
        assertThat(jdbc.queryForObject("SELECT direction || '|' || amount_cent || '|' || accounting_period FROM ar_ap_items WHERE id = ?",
                String.class, itemOf(reversal))).isEqualTo("receivable|4950|2026-07");

        RequestPostProcessor viewer = web.staff("usr_gcc_inv_" + s, "platform_admin", null, null, "settlement.invoice.view");
        summary(viewer, f.projectId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'game')].due_amount_cent", contains(4_950)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'game')].over_issued_cent", contains(4_950)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'game')].retro_note",
                        contains("2026 年 7 月撤销追收 49.50 元，对应 2026 年 6 月")))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'game')].red_reversal_required", contains(true)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.ledger_source = ?"
                + " AND g.project_id = ? AND g.period_start = DATE '2026-07-01'", Integer.class, SOURCE, f.projectId)).isZero();

        jdbc.update("UPDATE settlement_invoice_items SET status = 'reversed' WHERE project_id = ?", f.projectId);
        assertThat(invoice(f.projectId)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM settlement_invoice_items WHERE project_id = ? AND status = 'pending'", Long.class,
                f.projectId)).containsExactly(4_950L);
        summary(viewer, f.projectId).andExpect(status().isOk()).andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'game')]").isEmpty());
    }

    // ---------- 夹具 ----------

    /** 北京时间某日某时整点。 */
    private static Instant at(int year, int month, int day, int hour) {
        return LocalDate.of(year, month, day).atTime(hour, 0).atZone(LocalZone.ID).toInstant();
    }

    /** 开票清单定时作业同一入口（LedgerInvoiceService.groupsToInvoice 后逐组 generate），只生成该综合体的组。 */
    private int invoice(String projectId) {
        int created = 0;
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (projectId.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    private ResultActions summary(RequestPostProcessor viewer, String projectId) throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", projectId).param("periodStart", "2026-06-01")
                .with(viewer));
    }

    /** 一张空通用卡，再充一批 20000 分本金（通路费率 1%）。 */
    private CustomerTicketPaymentFixture card() {
        CustomerTicketPaymentFixture f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        String topup = "svtxn_gcc_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("UPDATE customer_stored_value_accounts SET principal_cent = 20000, balance_cent = 20000 WHERE id = ?", f.accountId);
        jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,"
                + " reason, idempotency_key, created_at, principal_cent, bonus_cent) VALUES (?, ?, ?, 'topup', 20000, 20000, '通用卡充值',"
                + " ?, now(), 20000, 0)", topup, f.accountId, f.customerId, "gcc-topup-" + topup);
        jdbc.update("INSERT INTO stored_value_topup_batches (id, account_id, customer_id, project_id, payment_channel, fee_bps, principal_cent,"
                + " remaining_principal_cent, paid_at) VALUES (?, ?, ?, ?, 'wechat', 100, 20000, 20000, now())", topup, f.accountId, f.customerId,
                f.projectId);
        return f;
    }

    /**
     * 通用卡付清该单，返回储值消费流水号（即该笔储值付款意向号）。prod 档储值付款按平台发码核验短信验证码：先照发码留存的形状落一条已发出、未用的码
     * （库里只存手机号与「编号:验证码」盲索引，明文同夹具请求里的 000000），供本次付款核验消费。
     */
    private String pay(CustomerTicketPaymentFixture f, String orderId) throws Exception {
        String id = "otp_gcc_" + (++otp) + "_" + s;
        jdbc.update("INSERT INTO customer_otp_codes (id, phone_index, scene, code_hash, expires_at, send_status, created_at)"
                + " VALUES (?, ?, 'customer.stored_value.consume', ?, now() + interval '5 minutes', 'sent', now())",
                id, blindIndex.hash(f.phone), blindIndex.hash(id + ":000000"));
        f.payWithStoredValue(orderId, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.issue_status").value("issued"));
        return jdbc.queryForObject("SELECT id FROM ticket_payment_intents WHERE business_order_id = ? AND channel = 'stored_value'",
                String.class, orderId);
    }

    private String itemOf(String txnId) {
        return jdbc.queryForObject("SELECT ar_ap_item_id FROM general_card_consume_lines WHERE txn_id = ?", String.class, txnId);
    }

    /** 财务给钱路 general_card_consume 定一条早已生效的已批规则（次月 1 日出账、指定第 1 个付账日）。 */
    private void routeRule() {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason,
                    submitted_by, decided_by, decided_at)
                VALUES (?, 'route', ?, 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance', 'fixture-approver', now())
                """, "ipdr_gcc_" + s, SOURCE);
    }
}
