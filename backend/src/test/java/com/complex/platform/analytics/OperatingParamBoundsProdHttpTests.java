package com.complex.platform.analytics;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 1091 条 1091-R9：线索未跟进、合同续约两项提醒天数和经营指标异常灵敏度，保存时上下限必填。 */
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
class OperatingParamBoundsProdHttpTests {

    private static final String WINDOWS = "/api/v1/analytics/notification-windows";
    private static final String ANOMALY = "/api/v1/analytics/anomaly-config";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private RequestPostProcessor admin;
    private int seq;

    @BeforeEach
    void setUp() throws Exception {
        admin = new WebLoginFixture(mockMvc, jdbc).staff("usr_opb_" + s, "platform_admin", null, null,
                "analytics.dashboard.view", "platform.notification_window.manage", "analytics.operating_params.manage");
    }

    /** PGM:502「出厂默认三天，须同时配置上下限」；BSM:521「写明取值的上限与下限，超出该区间的配置一律拒绝生效」；别的键不要求。 */
    @Test
    void leadFollowUpAndContractRenewalNeedBoundsWhileOtherWindowsDoNot() throws Exception {
        for (String window : List.of("leasing.lead_follow_up", "contract.renewal")) {
            for (Integer[] bounds : new Integer[][] {{null, null}, {1, null}, {null, 9}, {0, 9}, {6, 9}, {1, 4}, {9, 1}}) {
                assertThat(save(WINDOWS, window(window, bounds[0], bounds[1]))).as(window + List.of(String.valueOf(bounds[0]), String.valueOf(bounds[1])))
                        .isEqualTo(400);
            }
            assertThat(save(WINDOWS, window(window, 1, 9))).isEqualTo(200);
        }
        assertThat(save(WINDOWS, window("inventory.saved_bottle", null, null))).as("别的键照旧不带也能存").isEqualTo(200);

        Map<String, String> shown = new LinkedHashMap<>();
        read(WINDOWS).forEach(row -> shown.put(row.path("window_key").asText(),
                row.path("days").asText() + "|" + row.path("min_days").asText() + "|" + row.path("max_days").asText()));
        assertThat(shown).containsEntry("leasing.lead_follow_up", "5|1|9").containsEntry("contract.renewal", "5|1|9")
                .containsEntry("inventory.saved_bottle", "5|null|null");
    }

    /** BSM:1834「灵敏度可调」；BSM:521 点名「各类预警阈值」：原样保存 50%、80% 也要填上下限。 */
    @Test
    void anomalySensitivityNeedsBoundsAroundBothLines() throws Exception {
        for (String[] bounds : new String[][] {{null, null}, {"0.1", null}, {null, "0.9"}, {"0", "0.9"}, {"0.6", "0.9"}, {"0.1", "0.7"}, {"0.9", "0.1"}}) {
            assertThat(save(ANOMALY, anomaly(bounds[0], bounds[1]))).as(bounds[0] + "～" + bounds[1]).isEqualTo(400);
        }
        assertThat(save(ANOMALY, anomaly("0.1", "0.9"))).isEqualTo(200);
        JsonNode saved = read(ANOMALY);
        assertThat(List.of(saved.path("surge_pct").asDouble(), saved.path("high_pct").asDouble(), saved.path("min_pct").asDouble(),
                saved.path("max_pct").asDouble())).containsExactly(0.5, 0.8, 0.1, 0.9);
    }

    private Map<String, Object> window(String key, Integer min, Integer max) {
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("window_key", key);
        form.put("days", 5);
        form.put("min_days", min);
        form.put("max_days", max);
        return form;
    }

    private Map<String, Object> anomaly(String min, String max) {
        Map<String, Object> form = new LinkedHashMap<>(Map.of("surge_pct", 0.5, "high_pct", 0.8, "enabled", true));
        form.put("min_pct", min == null ? null : Double.valueOf(min));
        form.put("max_pct", max == null ? null : Double.valueOf(max));
        return form;
    }

    private int save(String path, Map<String, Object> form) throws Exception {
        form.put("idempotency_key", "opb-" + s + "-" + ++seq);
        return mockMvc.perform(post(path).with(admin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(form)))
                .andReturn().getResponse().getStatus();
    }

    private JsonNode read(String path) throws Exception {
        return json.readTree(mockMvc.perform(get(path).with(admin)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .path("data");
    }
}
