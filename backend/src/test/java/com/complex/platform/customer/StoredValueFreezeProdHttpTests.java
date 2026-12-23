package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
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
 * 第十八批 EC 段第 464 条 464-R1（PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」；PGM:528「⑤同一笔操作重复提交不重复生效」；
 * BSM:833「账户可冻结/解冻。」）：储值卡冻结、解冻按提交编号只算一次。商户卡不填原因、当场生效。修复前：重提 409 STORED_VALUE_ALREADY_FROZEN／
 * STORED_VALUE_NOT_FROZEN，不带提交编号也收。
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
class StoredValueFreezeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String FREEZE = "customer.stored_value.freeze";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    private CustomerTicketPaymentFixture f;
    private String card;
    private RequestPostProcessor clerk;
    private RequestPostProcessor otherShop;

    @BeforeEach
    void setUp() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        card = "svacc_frz_" + f.suffix;
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(card, f.customerId, null, f.merchantId, 5000L, "active",
                Instant.now(), Instant.now(), "merchant_prepaid", 5000L, 0L));
        String other = "merchant_frz_other_" + f.suffix;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '储值冻结别家商户', 'amusement', 'active', now(), now(), ?)", other, f.projectId);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff("usr_frz_" + f.suffix, "staff", f.projectId, f.merchantId, FREEZE);
        otherShop = web.staff("usr_frz_o_" + f.suffix, "staff", f.projectId, other, FREEZE);
    }

    /** 同一编号连提两次冻结商户卡：两次都 200，第二次返回第一次的结果并提示已完成，冻结只留痕一次；解冻同样。 */
    @Test
    void sameKeyReturnsTheFirstResult() throws Exception {
        for (String action : new String[] {"freeze", "unfreeze"}) {
            String after = "freeze".equals(action) ? "frozen" : "active";
            act(clerk, action, "k1", "客人报失").andExpect(status().isOk());
            act(clerk, action, "k1", "客人报失").andExpect(status().isOk())
                    .andExpect(jsonPath("$.message").value(containsString("已完成")))
                    .andExpect(jsonPath("$.data.account_id").value(card))
                    .andExpect(jsonPath("$.data.account_status").value(after));
            assertThat(cardStatus()).isEqualTo(after);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND business_id = ?", Integer.class,
                    "freeze".equals(action) ? "stored_value.frozen" : "stored_value.unfrozen", card)).isEqualTo(1);
        }
    }

    /** 同一编号换了原因再提：409，不当成同一次操作。 */
    @Test
    void sameKeyWithAnotherReasonConflicts() throws Exception {
        for (String action : new String[] {"freeze", "unfreeze"}) {
            act(clerk, action, "k2", "客人报失").andExpect(status().isOk());
            act(clerk, action, "k2", "换一个原因").andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail_code").value("IDEMPOTENCY_CONFLICT"));
        }
    }

    /** 他店员工拿同一编号重提：403，不返回第一次的结果。 */
    @Test
    void anotherShopCannotReplay() throws Exception {
        for (String action : new String[] {"freeze", "unfreeze"}) {
            act(clerk, action, "k3", "客人报失").andExpect(status().isOk());
            act(otherShop, action, "k3", "客人报失").andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"))
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    /** 不带提交编号、不带请求体：400，卡不变。 */
    @Test
    void submissionKeyIsRequired() throws Exception {
        act(clerk, "freeze", null, "客人报失").andExpect(status().isBadRequest());
        mockMvc.perform(post(path("freeze")).with(clerk)).andExpect(status().isBadRequest());
        assertThat(cardStatus()).isEqualTo("active");
        jdbc.update("UPDATE customer_stored_value_accounts SET status = 'frozen' WHERE id = ?", card);
        act(clerk, "unfreeze", null, "客人找回").andExpect(status().isBadRequest());
        assertThat(cardStatus()).isEqualTo("frozen");
    }

    private ResultActions act(RequestPostProcessor who, String action, String key, String reason) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchant_id", f.merchantId);
        body.put("reason", reason);
        if (key != null) {
            body.put("idempotency_key", key + "-" + action + "-" + f.suffix);
        }
        return mockMvc.perform(post(path(action)).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String path(String action) {
        return "/api/v1/loyalty/stored-value/" + f.customerId + "/" + action;
    }

    private String cardStatus() {
        return jdbc.queryForObject("SELECT status FROM customer_stored_value_accounts WHERE id = ?", String.class, card);
    }
}
