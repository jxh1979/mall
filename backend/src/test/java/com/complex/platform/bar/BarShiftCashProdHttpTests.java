package com.complex.platform.bar;

// 文件版本：V0.01

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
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

/** 第十八批 ED 段第 639、640 条：网页登录走开班、班结短款、本人复核被拒、另一财务真实上传凭证补足平账。 */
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
class BarShiftCashProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());

    @Test
    void shortageIsRepaidThroughAnotherFinance() throws Exception {
        String project = "project_bsp_" + s;
        String bar = "bar_bsp_" + s;
        String cashierId = "usr_bsp_a_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '收银补款综合体', 'active', now(), now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '收银补款酒吧', 'bar', 'active', now(), now(), ?)", bar, project);
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,"
                + "lifecycle_status,allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,"
                + "'effective','[\"bar\"]'::jsonb,now(),now())", "bsp_ct_" + s, bar, bar, bar);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        RequestPostProcessor cashier = web.staff(cashierId, "staff", project, bar, "bar.shift.manage", "bar.shift.close",
                "finance.daily_close.manage", "evidence.attachment.create");
        RequestPostProcessor finance = web.staff("usr_bsp_f_" + s, "staff", project, null, "finance.daily_close.manage",
                "evidence.attachment.create");
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'当班收银','approved','active',now(),now())", "prof_bsp_" + s, project, bar, cashierId);

        String shift = CustomerTicketPaymentFixture.read(send(cashier, "open", Map.of("idempotency_key", "bsp-open-" + s, "bar_id", bar,
                "cashier_user_id", cashierId, "opening_cash_cent", 20_000)).andExpect(status().isOk()), "$.data.id");
        send(cashier, shift + "/close", Map.of("idempotency_key", "bsp-close-" + s, "declared_cash_cent", 19_900))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cash_diff_cent").value(-100));

        send(cashier, shift + "/resolve", Map.of("idempotency_key", "bsp-self-" + s)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        send(finance, shift + "/resolve", BarShiftResolveJdbcTests.repayment(mockMvc, finance, shift, "bsp-ok-" + s, 100))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.needs_review").value(false))
                .andExpect(jsonPath("$.data.responsible_user_id").value(cashierId));
        mockMvc.perform(get("/api/v1/bar/shifts").with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].shortage_repaid_cent").value(100))
                .andExpect(jsonPath("$.data.items[0].cashier_name").value("当班收银"));
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/bar/shifts/" + path).with(who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
}
