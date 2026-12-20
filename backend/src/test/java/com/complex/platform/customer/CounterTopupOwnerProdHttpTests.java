package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.dividend.DividendRecords;
import com.complex.platform.dividend.DividendRepository;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/** PGM:528，商户老板不能经本店或综合体柜台办理充值，旧错充走正常退卡。 */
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
class CounterTopupOwnerProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String BASE = "/api/v1/loyalty/stored-value";
    private static final String TOPUP = "customer.stored_value.topup";
    private static final String BLOCKED = "商户老板不办理柜台充值，请由有权限的员工办理。已发生错充需退款的，请走正常退卡流程。";
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private DividendRepository dividends;
    @Autowired private com.complex.platform.finance.FinanceRepository finance;
    private CustomerTicketPaymentFixture f;
    private WebLoginFixture web;
    private RequestPostProcessor clerk;
    private String user;

    @BeforeEach
    void setUp() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        web = new WebLoginFixture(mockMvc, jdbc);
        user = "usr_shop_" + f.suffix;
        clerk = web.staff(user, "staff", f.projectId, f.merchantId, TOPUP, "customer.stored_value.refund");
        jdbc.update("INSERT INTO stored_value_merchant_refund_rules (merchant_id, card_issuance_enabled, consume_order, refund_allowed,"
                + " refund_ratio_bps) VALUES (?, TRUE, 'bonus_first', TRUE, 8000)", f.merchantId);
    }

    @Test
    void registeredOwnerCannotCollectCashOrOpenCard() throws Exception {
        makeOwner();
        topup(clerk, false).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("COUNTER_TOPUP_OWNER_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value(BLOCKED));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_accounts WHERE merchant_id = ?",
                Integer.class, f.merchantId)).isZero();
    }

    @Test
    void effectiveBarPrincipalWithoutMerchantCannotCreditGeneralCard() throws Exception {
        String id = "usr_principal_" + f.suffix;
        var principal = web.staff(id, "staff", f.projectId, null, TOPUP);
        appointBarPrincipal(id);
        mockMvc.perform(get(BASE + "/counter-topup-rules").param("project_id", f.projectId).with(principal))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.counter_topup_blocked_reason").value(BLOCKED));
        topup(principal, true).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("COUNTER_TOPUP_OWNER_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE id=?",
                Long.class, f.accountId)).isZero();
    }

    @Test
    void newOwnerCanReadOwnHistoryAndUseRefundLookupButCannotRequestReversal() throws Exception {
        String tx = json.readTree(topup(clerk, false).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsByteArray()).path("data").path("id").asText();
        makeOwner();
        mockMvc.perform(get(BASE + "/counter-topup-rules").with(clerk))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.counter_topup_blocked_reason").value(BLOCKED));
        mockMvc.perform(get(BASE + "/counter-topups/mine").with(clerk)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].txn_id").value(tx))
                .andExpect(jsonPath("$.data.items[0].reversible").value(false))
                .andExpect(jsonPath("$.data.items[0].counter_topup_blocked_reason").value(BLOCKED));
        mockMvc.perform(post(BASE + "/refund-cards/lookup").with(clerk).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("phone", f.phone))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0]").exists());
        mockMvc.perform(post(BASE + "/counter-topups/" + tx + "/reversal-requests").with(clerk)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "idempotency_key", "ctr_" + f.suffix, "reason", "录错金额"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("COUNTER_TOPUP_OWNER_FORBIDDEN"));
    }

    @Test
    void employeeBecomingOwnerCanReplayAnEarlierTopupButCannotCreateANewOne() throws Exception {
        String tx = json.readTree(topup(clerk, false).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsByteArray()).path("data").path("id").asText();
        makeOwner();
        var other = web.staff("usr_second_" + f.suffix, "staff", f.projectId, f.merchantId, TOPUP);
        topup(other, false).andExpect(status().isOk());
        topup(clerk, false).andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(tx));
        topup(clerk, false, "new_" + f.suffix).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("COUNTER_TOPUP_OWNER_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_value_counter_topups WHERE cashier_staff_id=?", Integer.class, user))
                .isOne();
    }

    @Test
    void financeDeskPreservesPriorConfirmationAndOtherPaymentTypes() throws Exception {
        String staffId = "usr_desk_" + f.suffix;
        var desk = web.staff(staffId, "staff", f.projectId, null, "finance.payment.register");
        String first = payment("first", "stored_value_topup");
        confirm(desk, first).andExpect(status().isOk());
        appointBarPrincipal(staffId);
        confirm(desk, first).andExpect(status().isOk());
        confirm(desk, payment("other", "manual")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE id=?",
                Long.class, f.accountId)).isEqualTo(5000L);
    }

    @Test
    void financeDeskBlocksNewOfflineTopupForPrincipal() throws Exception {
        String staffId = "usr_desk_" + f.suffix;
        var desk = web.staff(staffId, "staff", f.projectId, null, "finance.payment.register");
        appointBarPrincipal(staffId);
        String next = payment("later", "stored_value_topup");
        confirm(desk, next).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("COUNTER_TOPUP_OWNER_FORBIDDEN"));
        assertThat(finance.findPaymentIntentById(next).orElseThrow().status()).isEqualTo("created");
        assertThat(jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE id=?",
                Long.class, f.accountId)).isZero();
    }

    private String payment(String ref, String type) {
        String id = "pos_" + ref + f.suffix;
        Instant now = Instant.now();
        finance.savePaymentIntent(new com.complex.platform.finance.PaymentIntentRecord(id, type, f.customerId, 5000L,
                "CNY", "pos", "created", now, now));
        if ("stored_value_topup".equals(type)) {
            jdbc.update("INSERT INTO stored_value_topup_intents(payment_intent_id, customer_id, project_id, created_at) "
                    + "VALUES(?,?,?,now())", id, f.customerId, f.projectId);
        }
        return id;
    }

    private ResultActions confirm(RequestPostProcessor desk, String id) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/payments/" + id + "/confirm-offline").with(desk)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "idempotency_key", "confirm_" + id, "payment_id", id, "payment_method", "pos", "amount_cent", 5000))));
    }

    private void appointBarPrincipal(String id) {
        jdbc.update("UPDATE merchants SET merchant_type='bar' WHERE id=?", f.merchantId);
        Instant now = Instant.now();
        dividends.insertPlan(new DividendRecords.DividendPlanRecord("plan_" + f.suffix, f.merchantId, id, "平台主理人",
                8000, "monthly", List.of("bar", "ticket"), true, List.of("labor"), LocalDate.of(2000, 1, 1),
                "active", null, user, now, now, false, false, false, 0, 0L));
    }

    private void makeOwner() {
        jdbc.update("UPDATE merchants SET owner_user_id=? WHERE id=?", user, f.merchantId);
    }

    private ResultActions topup(RequestPostProcessor who, boolean general) throws Exception {
        return topup(who, general, (who == clerk ? "self_" : "other_") + f.suffix);
    }

    private ResultActions topup(RequestPostProcessor who, boolean general, String key) throws Exception {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("idempotency_key", key);
        body.put("phone", f.phone);
        body.put("amount_cent", 10000L);
        body.put("payment_method", general ? "pos" : "cash");
        if (general) {
            body.put("pos_transaction_no", "POS-TEST-" + f.suffix);
            body.put("project_id", f.projectId);
        }
        return mockMvc.perform(post(BASE + "/counter-topup").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }
}
