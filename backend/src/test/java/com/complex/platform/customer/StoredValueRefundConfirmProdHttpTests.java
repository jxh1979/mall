package com.complex.platform.customer;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StoredValueBatchFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * 第十八批 EC 段第 637 条（2026-12-01 看-25 落实句「办退卡须客人短信验证码或动态码确认。」；BSM:585「凡是出示出来给人验证的二维码……都不是一张固定的图」；
 * PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：正式环境档位，店员真实网页登录、客人持小程序会话，都走真实接口。本档短信码只存摘要、测试拿不到明文，退卡用动态退卡码。
 * 修复前没有取码入口，退卡不核客人。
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
class StoredValueRefundConfirmProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String REFUND = "customer.stored_value.refund";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private com.complex.platform.notification.ScaffoldSmsSender smsSender;
    private CustomerTicketPaymentFixture f;
    private WebLoginFixture web;
    private String card;
    private RequestPostProcessor clerk;

    @BeforeEach
    void setUp() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        card = "svacc_rfc_" + f.suffix;
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(card, f.customerId, null, f.merchantId, 5000L, "active",
                Instant.now(), Instant.now(), "merchant_prepaid", 5000L, 0L));
        StoredValueBatchFixture.topup(customers, card, f.customerId, null, 5000L);
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff("usr_rfc_" + f.suffix, "staff", f.projectId, f.merchantId, REFUND);
    }

    @AfterEach
    void restoreSms() {
        smsSender.reset();
    }

    /**
     * 第 1290 条（PGM:287「提示、报错……必须全部为中文」；同第 328 条员工侧口径）：已登录客人付款核码错、报的手机号不是会员，都回 409 带中文原因，订单与卡不变；
     * 登录核码错仍回 401。修复前付款也回 401，客人端当成登录失效，把人送回登录页。
     */
    @Test
    void aWrongPaymentCodeIsAConflictWhileAWrongLoginCodeStaysUnauthorized() throws Exception {
        String order = f.createOrderId(1);
        f.payWithStoredValue(order, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("CUSTOMER_OTP_INVALID"))
                .andExpect(jsonPath("$.message").value("短信验证码不正确或已过期"));
        assertThat(f.order(order)).containsEntry("pay_status", "unpaid");
        f.customerPost("/api/v1/customer/stored-value/sms", Map.of("phone", "10000000001")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("CUSTOMER_OTP_INVALID"));
        f.customerPost("/api/v1/customer/auth/phone-login", Map.of("phone", f.phone, "sms_code", "000000")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail_code").value("CUSTOMER_OTP_INVALID"))
                .andExpect(jsonPath("$.message").value("短信验证码不正确或已过期"));
    }

    /** 637-R1：客人取到 svrf_ 开头的动态码与失效时间；再取一枚，旧码作废、拿旧码退卡 409；库里只存摘要。 */
    @Test
    void aNewCodeReplacesTheOldOneAndOnlyItsDigestIsStored() throws Exception {
        ResultActions first = code(card, f.token).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.account_id").value(card))
                .andExpect(jsonPath("$.data.expires_at").isNotEmpty())
                .andExpect(jsonPath("$.data.refresh_interval_seconds").isNumber());
        String old = CustomerTicketPaymentFixture.read(first, "$.data.code");
        assertThat(old).matches("svrf_[0-9a-f]{32}");
        String fresh = freshCode();
        assertThat(fresh).isNotEqualTo(old);
        assertThat(jdbc.queryForList("SELECT status FROM stored_value_refund_codes WHERE account_id = ? ORDER BY issued_at", String.class, card))
                .containsExactly("revoked", "active");
        assertThat(jdbc.queryForList("SELECT code_hash FROM stored_value_refund_codes WHERE account_id = ?", String.class, card))
                .allMatch(hash -> hash.matches("[0-9a-f]{64}"));
        refund("k1", 1000L, old).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_REFUND_CODE_INVALID"))
                .andExpect(jsonPath("$.message").value("验证码不正确或已过期，请客人重新出示"));
    }

    /** 637-R1：别人的卡取不到码（404），已销户的卡 409。 */
    @Test
    void onlyTheHoldersOpenCardGetsACode() throws Exception {
        CustomerTicketPaymentFixture other = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        code(card, other.token).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("STORED_VALUE_ACCOUNT_NOT_FOUND"));
        jdbc.update("UPDATE customer_stored_value_accounts SET status = 'closed' WHERE id = ?", card);
        code(card, f.token).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STORED_VALUE_ACCOUNT_CLOSED"));
    }

    /** 637-R1：发码只回掩码手机号；没配短信时 409；别家商户的员工给本店客人发码 403；已销户的卡 409。 */
    @Test
    void theStaffSmsRequestChecksScopeStatusAndProvider() throws Exception {
        sms(clerk, "s0").andExpect(status().isOk()).andExpect(jsonPath("$.data.phone_masked").value(containsString("****")));
        smsSender.fail("SMS_PROVIDER_NOT_CONFIGURED");
        sms(clerk, "s1").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("CUSTOMER_OTP_PROVIDER_UNAVAILABLE"));
        String other = "merchant_rfc_o_" + f.suffix;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '退卡发码别家商户', 'amusement', 'active', now(), now(), ?)", other, f.projectId);
        sms(web.staff("usr_rfc_o_" + f.suffix, "staff", f.projectId, other, REFUND), "s2").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        jdbc.update("UPDATE customer_stored_value_accounts SET status = 'closed' WHERE id = ?", card);
        sms(clerk, "s3").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STORED_VALUE_ACCOUNT_CLOSED"));
    }

    /** 637-R2：柜台退卡、线上退卡不带验证码都是 400，余额不变。修复前 200。 */
    @Test
    void theCodeIsRequired() throws Exception {
        for (String path : List.of("/counter-refund", "/refund")) {
            send(clerk, f.customerId + path, body("k2", 1000L, null)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.message").value(containsString("验证码")));
        }
        assertThat(principal()).isEqualTo(5000L);
        assertThat(refunds()).isZero();
    }

    /** 637-R2：用动态码退成功，码随即用掉，留痕写明核验方式、不写码；同编号重提不再核码，返回第一次的流水并提示已完成。 */
    @Test
    void aDynamicCodeConfirmsTheRefundAndAReplayNeedsNoCode() throws Exception {
        String code = freshCode();
        String txn = CustomerTicketPaymentFixture.read(refund("k3", 2000L, code).andExpect(status().isOk()), "$.data.id");
        assertThat(principal()).isEqualTo(3000L);
        assertThat(jdbc.queryForList("SELECT status FROM stored_value_refund_codes WHERE account_id = ? AND consumed_at IS NOT NULL",
                String.class, card)).containsExactly("consumed");
        assertThat(jdbc.queryForList("SELECT metadata::text FROM audit_events WHERE event_name = 'stored_value.refund_confirmed'"
                + " AND business_id = ?", String.class, card)).singleElement().satisfies(
                        text -> assertThat(text).contains(txn, "dynamic_code").doesNotContain(code));
        refund("k3", 2000L, code).andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value(containsString("已完成")))
                .andExpect(jsonPath("$.data.id").value(txn));
        assertThat(refunds()).isEqualTo(1);
        assertThat(principal()).isEqualTo(3000L);
    }

    /** 637-R2：金额不对先报金额错，这枚动态码没有用掉、改对金额还能用。 */
    @Test
    void aWrongAmountIsReportedFirstAndTheCodeStaysUsable() throws Exception {
        String code = freshCode();
        refund("k4", 9000L, code).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STORED_VALUE_INSUFFICIENT"));
        refund("k4", 5000L, code).andExpect(status().isOk());
        assertThat(principal()).isZero();
    }

    private ResultActions code(String account, String token) throws Exception {
        return mockMvc.perform(get("/api/v1/customer/stored-value/accounts/" + account + "/refund-code")
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token));
    }

    private String freshCode() throws Exception {
        return CustomerTicketPaymentFixture.read(code(card, f.token).andExpect(status().isOk()), "$.data.code");
    }

    private ResultActions sms(RequestPostProcessor who, String key) throws Exception {
        return send(who, f.customerId + "/refund-code", Map.of("merchant_id", f.merchantId, "idempotency_key", key + "-" + f.suffix));
    }

    private ResultActions refund(String key, long amountCent, String code) throws Exception {
        return send(clerk, f.customerId + "/counter-refund", body(key, amountCent, code));
    }

    private Map<String, Object> body(String key, long amountCent, String code) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key + "-" + f.suffix);
        body.put("merchant_id", f.merchantId);
        body.put("amount_cent", amountCent);
        body.put("reason", "客人到店退卡");
        body.put("redemption_voucher_no", "凭证" + key);
        if (code != null) {
            body.put("verification_code", code);
        }
        return body;
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/loyalty/stored-value/" + path).with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private long principal() {
        return jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE id = ?", Long.class, card);
    }

    private int refunds() {
        return jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_transactions WHERE account_id = ? AND txn_type = 'refund'",
                Integer.class, card);
    }
}
