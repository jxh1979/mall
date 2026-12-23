package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.TemporaryGrant;
import com.complex.platform.support.StoredValueBatchFixture;
import com.complex.platform.support.TestSecurityActors;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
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

/**
 * 第十八批 EC 段第 637 条（2026-12-01 看-25 落实句「办退卡须客人短信验证码或动态码确认。」；PGM:656「操作被拒绝或失败的不算用掉」）：
 * 码不对时整笔退卡回滚、换对的码用同一编号办成；发码不算用掉单次授权。
 *
 * <p>不开测试事务：回滚与单次授权消耗要真实提交才看得见。商户卡柜台退卡不登记财务待办；储值流水只追加不删（V140），客人、卡与流水按纯数字后缀隔离留库，
 * 其余用例后删除。本档短信用固定码 000000。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
class StoredValueRefundConfirmJdbcIntegrationTests {

    private static final String SMS = "000000";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private AccessRepository access;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService storedValueService;

    private final String s = String.format("%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    private final String merchant = "mch_b153rf_" + s;
    private final String customer = "cus_b153rf_" + s;
    private final String staff = "usr_b153rf_" + s;
    private final String session = "cust_token_b153rf_" + s;
    private final String phone = "135" + s.substring(2);
    private final String card = "svacc_b153rf_" + s;

    @BeforeEach
    void seed() {
        Instant now = Instant.now();
        access.createUser(new AccessUser(staff, "退卡核码员工" + s, "staff", "org", merchant, "active", now));
        grant(false);
        customers.saveCustomer(new CustomerRecord(customer, phone, "135****" + phone.substring(7), "active", null, null, now, now));
        customers.saveSession(new CustomerSessionRecord("sess_b153rf_" + s, customer, session, "miniapp", now, now.plusSeconds(3600), "active"));
        card(card, merchant);
    }

    @AfterEach
    void cleanup() {
        TestSecurityActors.clear();
        jdbc.update("DELETE FROM finance_refund_attempts WHERE refund_id IN (SELECT id FROM finance_refunds WHERE target_id = ?)", card);
        jdbc.update("DELETE FROM finance_refunds WHERE target_id = ?", card);
        jdbc.update("DELETE FROM stored_value_refund_codes WHERE customer_id = ?", customer);
        jdbc.update("DELETE FROM customer_sessions WHERE customer_id = ?", customer);
        jdbc.update("DELETE FROM temporary_permission_grants WHERE subject_id = ?", staff);
        jdbc.update("DELETE FROM access_users WHERE id = ?", staff);
    }

    /** 637-R1：员工给客人发短信码（响应只有掩码手机号与发送时间），客人报码后退卡成功，留痕记短信核验。 */
    @Test
    void anSmsCodeConfirmsTheRefund() throws Exception {
        String sent = body(send("/refund-code", Map.of("merchant_id", merchant, "idempotency_key", "rfc-sms-" + s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phone_masked").value("135****" + phone.substring(7)))
                .andExpect(jsonPath("$.data.requested_at").isNotEmpty()));
        assertThat(sent).doesNotContain(phone);
        refund("a", 2000L, SMS).andExpect(status().isOk());
        assertThat(state()).isEqualTo("3000 3000 1");
        assertThat(jdbc.queryForList("SELECT metadata->>'confirmation_method' FROM audit_events WHERE event_name = 'stored_value.refund_confirmed'"
                + " AND business_id = ?", String.class, card)).containsExactly("sms");
    }

    /** 637-R2：短信码不对 409（不是 401），余额、批次、流水都不变；同一编号换对的码办成，流水只有 1 条。修复前不核码、第一次就退了。 */
    @Test
    void aWrongSmsCodeRollsBackAndTheSameKeySucceedsWithTheRightCode() throws Exception {
        rejected(refund("b", 2000L, "111111"));
        refund("b", 2000L, SMS).andExpect(status().isOk());
        assertThat(state()).isEqualTo("3000 3000 1");
    }

    /** 637-R2：别的卡的码、过期的码、用过的码都是 409，余额、批次、流水都不变。 */
    @Test
    void anotherCardsExpiredOrUsedDynamicCodeIsRejected() throws Exception {
        String otherCard = "svacc_b153rfo_" + s;
        card(otherCard, "mch_b153rfo_" + s);
        rejected(refund("c", 2000L, dynamicCode(otherCard)));

        String expired = dynamicCode(card);
        jdbc.update("UPDATE stored_value_refund_codes SET expires_at = issued_at WHERE account_id = ?", card);
        rejected(refund("d", 2000L, expired));

        String used = dynamicCode(card);
        refund("e", 2000L, used).andExpect(status().isOk());
        assertThat(state()).isEqualTo("3000 3000 1");
        invalid(refund("f", 1000L, used));
        assertThat(state()).isEqualTo("3000 3000 1");
    }

    /** 637-R1：只持一次单次退卡授权的员工先发码再退卡：发码不算用掉，退卡成功后才用掉。 */
    @Test
    void sendingTheCodeDoesNotSpendASingleUseGrant() throws Exception {
        jdbc.update("DELETE FROM temporary_permission_grants WHERE subject_id = ?", staff);
        grant(true);
        send("/refund-code", Map.of("merchant_id", merchant, "idempotency_key", "rfc-one-" + s)).andExpect(status().isOk());
        assertThat(grantSpent()).isFalse();
        rejected(refund("g", 2000L, "111111"));
        assertThat(grantSpent()).as("码不对的退卡没办成，不算用掉").isFalse();
        refund("g", 2000L, SMS).andExpect(status().isOk());
        assertThat(grantSpent()).isTrue();
    }

    /** 637-R2：拉黑关闭账户登记的待退事项同样要客人的码：码不对结不了，短信码对了才结清。 */
    @Test
    void aBlacklistedCustomersPendingItemNeedsTheCodeToo() throws Exception {
        TestSecurityActors.asMasterAuthority();
        storedValueService.closeCardsOnAccountClosure(customer, "拉黑关闭账户");
        TestSecurityActors.clear();
        jdbc.update("UPDATE customers SET status = 'blacklisted' WHERE id = ?", customer);
        rejected(refund("h", 5000L, "111111"));
        assertThat(pendingItem()).isEqualTo("requested");
        refund("h", 5000L, SMS).andExpect(status().isOk());
        assertThat(state()).isEqualTo("0 0 1");
        assertThat(pendingItem()).isEqualTo("success");
    }

    private void rejected(ResultActions actions) throws Exception {
        invalid(actions);
        assertThat(state()).isEqualTo("5000 5000 0");
    }

    private static void invalid(ResultActions actions) throws Exception {
        actions.andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STORED_VALUE_REFUND_CODE_INVALID"));
    }

    /** 卡上本金、批次剩余本金、退款流水条数。 */
    private String state() {
        return jdbc.queryForObject("SELECT principal_cent || ' ' || (SELECT sum(remaining_principal_cent) FROM stored_value_topup_batches b"
                + " WHERE b.account_id = a.id) || ' ' || (SELECT count(*) FROM customer_stored_value_transactions t WHERE t.account_id = a.id"
                + " AND t.txn_type = 'refund') FROM customer_stored_value_accounts a WHERE id = ?", String.class, card);
    }

    private String pendingItem() {
        return jdbc.queryForObject("SELECT status FROM finance_refunds WHERE target_id = ?", String.class, card);
    }

    private Boolean grantSpent() {
        return jdbc.queryForObject("SELECT consumed FROM temporary_permission_grants WHERE subject_id = ?", Boolean.class, staff);
    }

    private void grant(boolean singleUse) {
        Instant now = Instant.now();
        access.createTemporaryGrant(new TemporaryGrant(UUID.randomUUID().toString(), staff, List.of("customer.stored_value.refund"),
                now.minusSeconds(3600), now.plusSeconds(86_400), singleUse, false, "active", "退卡核码回归" + s, "seed-admin", now, null, null));
    }

    private void card(String id, String issuer) {
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(id, customer, null, issuer, 5000L, "active",
                Instant.now(), Instant.now(), "merchant_prepaid", 5000L, 0L));
        StoredValueBatchFixture.topup(customers, id, customer, null, 5000L);
    }

    private String dynamicCode(String account) throws Exception {
        return JsonPath.read(body(mockMvc.perform(get("/api/v1/customer/stored-value/accounts/" + account + "/refund-code")
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", session)).andExpect(status().isOk())), "$.data.code");
    }

    private ResultActions refund(String key, long amountCent, String code) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "rfc-" + key + "-" + s);
        body.put("merchant_id", merchant);
        body.put("amount_cent", amountCent);
        body.put("reason", "客人到店退卡");
        body.put("redemption_voucher_no", "凭证" + key + s);
        body.put("verification_code", code);
        return send("/counter-refund", body);
    }

    private ResultActions send(String action, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/loyalty/stored-value/" + customer + action)
                .with(request -> {
                    request.addHeader("X-Terminal-Type", "web");
                    return authentication(new UsernamePasswordAuthenticationToken(
                            new AccessActor(staff, "退卡核码员工" + s, "staff", "org", merchant, "active"), null,
                            List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
                })
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private static String body(ResultActions actions) throws Exception {
        return actions.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
