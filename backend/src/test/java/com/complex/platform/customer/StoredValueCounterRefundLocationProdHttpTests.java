package com.complex.platform.customer;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StoredValueBatchFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EC 段第 607 条（BSM:1631「核销、收款、退款、放行等敏感操作，操作设备定位落在该项目综合体授权范围之外时一律拒绝并留痕」；第十八批裁决 31 列明柜台退卡、
 * 裁决 18「按业务发生地」）：正式环境档位，店员真实网页登录办柜台退卡，按本商户经营的各综合体查位置。
 * 修复前按请求里的项目查，商户卡不带项目，等于没查。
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
class StoredValueCounterRefundLocationProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    /** 本商户主综合体圆心附近（约 70 米）与圆心以北约 2 公里。 */
    private static final String[] IN_RANGE = {"31.2310", "121.4740"};
    private static final String[] FAR = {"31.2484", "121.4737"};

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    private CustomerTicketPaymentFixture f;
    private String card;
    private RequestPostProcessor clerk;

    @BeforeEach
    void setUp() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        card = card("own", f.merchantId);
        range(f.projectId, "31.2304", "121.4737");
        clerk = new WebLoginFixture(mockMvc, jdbc).staff("usr_crl_" + f.suffix, "staff", f.projectId, f.merchantId, "customer.stored_value.refund");
    }

    /** 真实网页登录的会话不查位置（BSM:1877「使用 Web 端不需要打开地理识别，也不查位置。」）：不带坐标照退，不留定位失败痕迹。 */
    @Test
    void aRealWebLoginIsNotLocationChecked() throws Exception {
        refund("k0", f.merchantId, dynamicCode(), null).andExpect(status().isOk());
        assertThat(principal()).isEqualTo(4000L);
        assertThat(rejections(f.projectId)).isZero();
    }

    /** 网页端不查位置，要查位置的用例把会话的登录端改成工作手机（请求仍报 web，改报也绕不过）。 */
    private void onWorkPhone() {
        jdbc.update("UPDATE auth_sessions SET terminal_type = 'staff_work_phone' WHERE user_id = ?", "usr_crl_" + f.suffix);
    }

    /** 设备在范围外 403，余额不变，定位失败留痕 1 条。修复前 200。 */
    @Test
    void outOfRangeIsRejectedAndRecorded() throws Exception {
        onWorkPhone();
        refund("k1", f.merchantId, dynamicCode(), FAR).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SENSITIVE_OPERATION_OUT_OF_RANGE"));
        assertThat(principal()).isEqualTo(5000L);
        assertThat(rejections(f.projectId)).isEqualTo(1);
    }

    /** 不带坐标 403。修复前 200。 */
    @Test
    void missingLocationIsRejected() throws Exception {
        onWorkPhone();
        refund("k2", f.merchantId, dynamicCode(), null).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SENSITIVE_OPERATION_LOCATION_REQUIRED"));
        assertThat(principal()).isEqualTo(5000L);
    }

    /** 设备在本商户已批准经营的第二个综合体内（主综合体范围外）可以退。护栏：只按主综合体判即变红。 */
    @Test
    void anotherOperatingProjectOfTheMerchantIsAccepted() throws Exception {
        onWorkPhone();
        String second = project("第二综合体", "p2");
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", f.merchantId, second);
        range(second, FAR[0], FAR[1]);
        refund("k3", f.merchantId, dynamicCode(), FAR).andExpect(status().isOk());
        assertThat(principal()).isEqualTo(4000L);
    }

    /** 办成后同编号在范围外重提仍 403：闸在幂等之前。修复前 200。 */
    @Test
    void aReplayOutOfRangeIsStillRejected() throws Exception {
        onWorkPhone();
        String code = dynamicCode();
        refund("k4", f.merchantId, code, IN_RANGE).andExpect(status().isOk());
        refund("k4", f.merchantId, code, FAR).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SENSITIVE_OPERATION_OUT_OF_RANGE"));
        assertThat(principal()).isEqualTo(4000L);
    }

    /** 填别家商户编号：403 CROSS_MERCHANT_FORBIDDEN，别家综合体名下没有定位失败留痕。护栏：按请求里填的商户取综合体即变红。 */
    @Test
    void anotherMerchantInTheRequestDoesNotTouchItsProjects() throws Exception {
        onWorkPhone();
        String otherProject = project("别家综合体", "po");
        String other = "merchant_crl_o_" + f.suffix;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '柜台退卡别家商户', 'amusement', 'active', now(), now(), ?)", other, otherProject);
        range(otherProject, "39.9042", "116.4074");
        card("other", other);
        refund("k5", other, "000000", IN_RANGE).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        assertThat(rejections(otherProject)).isZero();
    }

    private String card(String tag, String merchantId) {
        String id = "svacc_crl_" + tag + "_" + f.suffix;
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(id, f.customerId, null, merchantId, 5000L, "active",
                Instant.now(), Instant.now(), "merchant_prepaid", 5000L, 0L));
        StoredValueBatchFixture.topup(customers, id, f.customerId, null, 5000L);
        return id;
    }

    private String project(String name, String tag) {
        String id = "project_crl_" + tag + "_" + f.suffix;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                id, "柜台退卡" + name);
        return id;
    }

    /** 授权半径 500 米（上下限 100～2000）。 */
    private void range(String projectId, String latitude, String longitude) {
        jdbc.update("INSERT INTO project_sensitive_operation_ranges (project_id, center_latitude, center_longitude, radius_meters,"
                + " min_radius_meters, max_radius_meters) VALUES (?, ?::numeric, ?::numeric, 500, 100, 2000)", projectId, latitude, longitude);
    }

    /** 客人出示的动态退卡码（637-R1）。 */
    private String dynamicCode() throws Exception {
        return CustomerTicketPaymentFixture.read(mockMvc.perform(get("/api/v1/customer/stored-value/accounts/" + card + "/refund-code")
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", f.token)).andExpect(status().isOk()), "$.data.code");
    }

    private ResultActions refund(String key, String merchantId, String code, String[] location) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/v1/loyalty/stored-value/" + f.customerId + "/counter-refund").with(clerk)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("idempotency_key", key + "-" + f.suffix,
                        "merchant_id", merchantId, "amount_cent", 1000, "reason", "客人到店退卡", "redemption_voucher_no", "凭证" + key,
                        "verification_code", code)));
        if (location != null) {
            request.header("X-Geo-Latitude", location[0]).header("X-Geo-Longitude", location[1]);
        }
        return mockMvc.perform(request);
    }

    private long principal() {
        return jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE id = ?", Long.class, card);
    }

    private int rejections(String projectId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'sensitive_operation.location_rejected'"
                + " AND business_id = 'counterRefundStoredValueAccount' AND metadata->>'project_id' = ?", Integer.class, projectId);
    }
}
