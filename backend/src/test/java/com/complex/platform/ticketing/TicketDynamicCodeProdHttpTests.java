package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 867 条（BSM:585「都不是一张固定的图，而是每隔一段时间自动更新的动态码……旧码过了有效期就作废，验不过」；2026-12-22 操作员定票码 64 位、带防伪验证时间戳、
 * 只用数字和字母）：核销只认动态码；固定票号递到门票核销、游乐入场、游乐出场三个口一律拒绝，后台按票号预览照旧。真实网页登录，夹具随事务回滚。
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
class TicketDynamicCodeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String GATE = "/api/v1/ticketing/verifications";
    private static final String HINT = "请客人打开票码出示动态二维码";

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private MockMvc mockMvc;

    private AmusementTicketJdbcFixture.Data ride;
    private RequestPostProcessor gate;
    private String entry;
    private String entryCode;
    private int requests;

    @BeforeEach
    void setUp() throws Exception {
        ride = AmusementTicketJdbcFixture.seed(jdbc, repository, lifecycle, days, reviews, 3, "per_use", 10);
        SecurityContextHolder.clearContext();
        entry = "ent_dyn_" + ride.key();
        entryCode = "entry_code_" + ride.key();
        jdbc.update("INSERT INTO entitlement_templates(id,name,entitlement_type,default_total_times,default_value_cent,status,created_at,updated_at)"
                + " VALUES(?,'动态码测试入园权益','entry',3,5500,'active',now(),now())", "tpl_dyn_" + ride.key());
        jdbc.update("""
                INSERT INTO issued_entitlements(id,ticket_type_id,order_id,entitlement_template_id,entitlement_code,entitlement_type,total_times,used_times,
                  value_amount_cent,allocated_revenue_cent,status,valid_from,valid_to,parent_ticket_id,slot_index,created_at,updated_at)
                VALUES(?,?,?,?,?,'entry',3,0,5500,0,'active',now()-interval '1 day',now()+interval '7 days',?,1,now(),now())
                """, entry, ride.type(), ride.order(), "tpl_dyn_" + ride.key(), entryCode, ride.parent());
        gate = new WebLoginFixture(mockMvc, jdbc).staff("usr_dyn_" + System.nanoTime(), "platform_admin", ride.complex(), null,
                "amusement.verification.execute", "verification.execute", "ticket.credential.view");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void codeIsSixtyFourDigitsAndUppercaseLettersStartingWithItsIssueTime() throws Exception {
        JsonNode issued = issue(entry);
        String code = issued.path("credential_token").asText();
        assertThat(code).matches("[0-9A-Z]{64}");
        assertThat(code.substring(0, 17)).isEqualTo(DateTimeFormatter.ofPattern("uuuuMMddHHmmssSSS").withZone(ZoneId.of("Asia/Shanghai"))
                .format(Instant.parse(issued.path("issued_at").asText())));
        assertThat(issue(entry).path("credential_token").asText()).as("每次取码都换新码").isNotEqualTo(code);

        verify(GATE, code).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("success"));
        assertThat(used(entry)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT credential_payload FROM ticket_verifications WHERE entitlement_id = ?", String.class, entry))
                .as("核销记录只存散列").startsWith("sha256:");
    }

    @Test
    void fixedTicketNumberIsRefusedAtEveryGateButStillPreviewed() throws Exception {
        for (String number : List.of(entryCode, ride.code(), "P26NOSUCHTICKETNUMBER000")) {
            for (String url : List.of(GATE, "/api/v1/amusement/verifications", "/api/v1/amusement/verifications/exit")) {
                verify(url, number).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.detail_code").value("DYNAMIC_CODE_REQUIRED")).andExpect(jsonPath("$.message").value(HINT));
            }
        }
        assertThat(used(entry)).isZero();
        assertThat(used(ride.entitlement())).isZero();
        verify(GATE + "/preview", entryCode).andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
    }

    @Test
    void codeChangedAtAnyPositionIsRefused() throws Exception {
        String code = issue(entry).path("credential_token").asText();
        assertThat(code).hasSize(64);
        for (int i = 0; i < code.length(); i++) {
            String forged = code.substring(0, i) + (code.charAt(i) == '7' ? '8' : '7') + code.substring(i + 1);
            verify(GATE, forged).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("CREDENTIAL_NOT_FOUND"));
        }
        assertThat(used(entry)).isZero();
        verify(GATE, code).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("success"));
    }

    @Test
    void codePastItsRefreshWindowIsRefusedAtTicketAndAmusementGates() throws Exception {
        String code = issue(entry).path("credential_token").asText();
        String rideCode = issue(ride.entitlement()).path("credential_token").asText();
        assertThat(code).hasSize(64);
        // 刷新间隔最长 60 秒：签发时刻往前挪 61 秒即过窗。
        jdbc.update("UPDATE ticket_credentials SET window_started_at = window_started_at - interval '61 seconds', expires_at = expires_at - interval '61 seconds'"
                + " WHERE entitlement_id IN (?, ?)", entry, ride.entitlement());
        verify(GATE, code).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("failed"))
                .andExpect(jsonPath("$.data.result_reason").value("window_expired"));
        verify("/api/v1/amusement/verifications", rideCode).andExpect(status().isNotFound());
        assertThat(used(entry)).isZero();
        assertThat(used(ride.entitlement())).isZero();
    }

    private JsonNode issue(String entitlement) throws Exception {
        return json.readTree(mockMvc.perform(get("/api/v1/ticketing/tickets/" + entitlement + "/credential").with(gate))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
    }

    private ResultActions verify(String url, String payload) throws Exception {
        return mockMvc.perform(post(url).with(gate).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", "dyn_" + ride.key() + "_" + requests++, "credential_type", "qr",
                        "credential_payload", payload, "device_id", ride.device(), "point_id", ride.point(),
                        "business_context", Map.of("project_id", ride.project(), "session_id", ride.session(), "staff_id", "gate")))));
    }

    private int used(String entitlement) {
        return jdbc.queryForObject("SELECT used_times FROM issued_entitlements WHERE id = ?", Integer.class, entitlement);
    }
}
