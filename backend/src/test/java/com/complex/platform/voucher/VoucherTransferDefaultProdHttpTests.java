package com.complex.platform.voucher;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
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
 * 第 780 条（BSM:826「虚拟券默认不可转赠，券种可明确开放，资格类券强制不可转赠」；ENUM:82）：后台账号真实网页登录建券、发券，客人在小程序里转赠。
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
class VoucherTransferDefaultProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    private CustomerTicketPaymentFixture f;
    private RequestPostProcessor manager;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        manager = new WebLoginFixture(mockMvc, jdbc).staff("usr_vtd_" + f.suffix, "staff", f.projectId, f.merchantId, "customer.voucher.manage");
    }

    /** 建券不带转赠项：发出的券客人转赠被拦、不留转赠单；明确开放的券种照样能转赠。 */
    @Test
    void voucherIsNotTransferableUnlessOpened() throws Exception {
        String closed = id(create(Map.of()).andExpect(status().isOk()).andExpect(jsonPath("$.data.transferable").value(false)));
        String closedVoucher = issue(closed);
        transfer(closedVoucher).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("VOUCHER_KIND_NOT_TRANSFERABLE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM voucher_transfers WHERE voucher_instance_id = ?", Integer.class, closedVoucher)).isZero();

        String open = id(create(Map.of("transferable", true)).andExpect(status().isOk()).andExpect(jsonPath("$.data.transferable").value(true)));
        transfer(issue(open)).andExpect(status().isOk());
    }

    /** 资格限定的券：同时开放转赠 400、不建券；单独建成即不可转赠；库里也不收两样都为真的券种。 */
    @Test
    void qualificationLimitedVoucherCannotOpenTransfer() throws Exception {
        create(Map.of("transferable", true, "qualification_limited", true)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VOUCHER_QUALIFICATION_NOT_TRANSFERABLE"))
                .andExpect(jsonPath("$.message").value("资格限定的券不能开放转赠"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM voucher_definitions WHERE merchant_id = ?", Integer.class, f.merchantId)).isZero();

        create(Map.of("qualification_limited", true)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.qualification_limited").value(true)).andExpect(jsonPath("$.data.transferable").value(false));
        assertThatThrownBy(() -> jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id,"
                + " face_value_cent, status, transferable, qualification_limited) VALUES (?, '会员满减券', 'merchant_discount', 'in_store_staff', 'none', ?,"
                + " 2000, 'active', TRUE, TRUE)", "vdef_vtd_" + f.suffix, f.merchantId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    private ResultActions create(Map<String, Object> extra) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", "vtd-" + (++seq) + "-" + f.suffix, "name", "满百减二十券",
                "voucher_kind", "merchant_discount", "redeem_method", "in_store_staff", "settlement_mode", "none", "merchant_id", f.merchantId,
                "face_value_cent", 2000, "valid_days", 30));
        body.putAll(extra);
        return staffPost("/api/v1/vouchers/definitions", body);
    }

    private String issue(String definition) throws Exception {
        return CustomerTicketPaymentFixture.read(staffPost("/api/v1/vouchers/instances", Map.of("idempotency_key", "vtd-" + (++seq) + "-" + f.suffix,
                "definition_id", definition, "customer_id", f.customerId, "quantity", 1)).andExpect(status().isOk()), "$.data.instances[0].id");
    }

    private ResultActions transfer(String voucher) throws Exception {
        String key = "vtd-" + (++seq) + "-" + f.suffix;
        return mockMvc.perform(post("/api/v1/customer/voucher-transfers").header("X-Terminal-Type", "miniapp").header("X-Customer-Token", f.token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key, "voucher_instance_id", voucher, "channel", "link"))));
    }

    private ResultActions staffPost(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(manager).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private static String id(ResultActions created) throws Exception {
        return CustomerTicketPaymentFixture.read(created, "$.data.id");
    }
}
