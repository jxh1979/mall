package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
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

/** 第十八批 ED 段第 641 条：两个网页登录账号走登记、确认、班结；待退的取消退款单直接落库（订台与取消的真实入口见 BarDepositCashRefundJdbcTests）。 */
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
class BarDepositCashRefundProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());

    @Test
    void cashierRegistersColleagueConfirmsAndTheShiftBalances() throws Exception {
        String project = "project_dcp_" + s;
        String bar = "bar_dcp_" + s;
        String table = "table_dcp_" + s;
        String booking = "reservation_dcp_" + s;
        String cashierId = "usr_dcp_a_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '现金退定金综合体', 'active', now(), now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '现金退定金酒吧', 'bar', 'active', now(), now(), ?)", bar, project);
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,"
                + "lifecycle_status,allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,"
                + "'effective','[\"bar\"]'::jsonb,now(),now())", "dcp_ct_" + s, bar, bar, bar);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'A1', '卡座', 'card_seat', 6, 2, 0, 'CNY', 'active', now(), now())", table, bar, bar);
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, status, deposit_amount_cent,"
                + " deposit_status, deposit_channel, deposit_paid_at, order_source, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, now(), 2, 'cancelled', 20000, 'paid', 'cash', now() - interval '1 day', 'kiosk', now(), now())",
                booking, bar, bar, table);
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id,"
                + " merchant_id, source_type, requested_by, created_at, updated_at) VALUES (?, ?, 20000, 'cash', 'original',"
                + " '免费时限内取消订台，定金原路退回', 'requested', ?, ?, 'bar_deposit_rejection', 'system', now(), now())", "refund_dcp_" + s, booking, project, bar);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        RequestPostProcessor cashier = web.staff(cashierId, "staff", project, bar, "bar.shift.manage", "bar.shift.close");
        RequestPostProcessor colleague = web.staff("usr_dcp_b_" + s, "staff", project, bar, "bar.shift.manage");
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'当班收银','approved','active',now(),now())", "prof_dcp_" + s, project, bar, cashierId);

        String shift = CustomerTicketPaymentFixture.read(send(cashier, "shifts/open", Map.of("idempotency_key", "dcp-open-" + s, "bar_id", bar,
                "cashier_user_id", cashierId, "opening_cash_cent", 50_000)).andExpect(status().isOk()), "$.data.id");
        send(cashier, "reservations/" + booking + "/deposit-cash-refund", Map.of("idempotency_key", "dcp-reg-" + s))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/bar/deposit-cash-refunds").with(colleague)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].reservation_id").value(booking))
                .andExpect(jsonPath("$.data.items[0].registered_by_name").value("当班收银"));
        send(colleague, "reservations/" + booking + "/deposit-cash-refund/confirm", Map.of("idempotency_key", "dcp-ok-" + s))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT deposit_settlement FROM bar_reservations WHERE id = ?", String.class, booking)).isEqualTo("refunded");
        send(cashier, "shifts/" + shift + "/close", Map.of("idempotency_key", "dcp-close-" + s, "declared_cash_cent", 30_000))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_cash_cent").value(-20_000))
                .andExpect(jsonPath("$.data.cash_diff_cent").value(0));
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/bar/" + path).with(who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
}
