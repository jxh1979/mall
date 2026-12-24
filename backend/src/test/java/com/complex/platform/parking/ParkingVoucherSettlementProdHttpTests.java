package com.complex.platform.parking;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.WebLoginFixture;
import java.time.Instant;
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

/** 第 886 条 R9（第十八批裁决 69「公司付款须付款确认」）：停车抵免券结算挂出的台账，财务网页登录后走真实登记收付款接口。 */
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
class ParkingVoucherSettlementProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ParkingCreditCostMonthlyJob job;

    /** 兑换券那笔应付由全国积分结算中心付给城市项目公司：没做付款确认先登记付款 409，确认通过后登记成功；赠券应收直接登记收款。 */
    @Test
    void redeemedPayableNeedsPaymentConfirmationAndGiftReceivableDoesNot() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        ParkingFixture f = new ParkingFixture(jdbc, "pvs");
        String company = f.company();
        f.hourPrice(company, 1_000);
        String customer = "pvs_cus_" + f.suffix;
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())",
                customer, "enc:v1:" + customer);
        String[] bar = f.merchant("bar", "bar"), center = f.merchant("center", "retail");
        Instant from = Instant.parse("2026-06-10T04:00:00Z");
        String gift = f.gift(customer, bar, from, from.plusSeconds(86_400)), redeemed = f.voucher(customer, "points_redemption");
        jdbc.update("UPDATE voucher_instances SET settlement_payer_entity_id=?, settlement_price_cent=2000, settlement_catalog_entry_id=?,"
                + " settlement_issue_date=DATE '2026-06-01' WHERE id=?", center[1], "ipc_pk_" + f.suffix, redeemed);
        String session = f.session("pvs_" + f.suffix, "粤M20001", "2026-06-10T06:00:00Z");
        jdbc.update("UPDATE parking_sessions SET status='exited', exited_at=TIMESTAMPTZ '2026-06-10 18:00:00+08' WHERE id=?", session);
        jdbc.update("UPDATE voucher_instances SET status='redeemed', redeemed_at=TIMESTAMPTZ '2026-06-10 17:50:00+08' WHERE id IN (?,?)", gift, redeemed);
        jdbc.update("UPDATE parking_vouchers SET used_session_id=?, used_at=TIMESTAMPTZ '2026-06-10 17:50:00+08', offset_hours=2, receiver_entity_id=?"
                + " WHERE voucher_instance_id IN (?,?)", session, company, gift, redeemed);
        jdbc.update("UPDATE parking_vouchers SET cost_month=DATE '2026-06-01', hour_price_cent=1000, price_entry_id=?, settlement_cent=2000"
                + " WHERE voucher_instance_id=?", "ipc_pk_" + f.suffix, gift);
        RequestPostProcessor finance = new WebLoginFixture(mockMvc, jdbc).staff("usr_pvs_" + f.suffix, "staff", f.project, null, "finance.payment.register");

        assertThat(job.run(Instant.now())).as("赠券一组、兑换券一张").isGreaterThanOrEqualTo(2);
        String payable = item(f.project, "partner_voucher");
        register(finance, payable, "a").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PAYMENT_CONFIRMATION_REQUIRED"));
        PaymentConfirmationFixture.approvedArAp(jdbc, payable);
        register(finance, payable, "b").andExpect(status().isOk());
        register(finance, item(f.project, "parking_credit_cost"), "c").andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT unpaid_amount_cent FROM ar_ap_items WHERE project_id=?", Long.class, f.project)).containsExactly(0L, 0L);
    }

    private String item(String project, String source) {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE project_id=? AND source_type=?", String.class, project, source);
    }

    private ResultActions register(RequestPostProcessor who, String item, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + item + "/payments").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"pvs-" + key + "-" + item + "\",\"amount_cent\":2000,\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"PVS-"
                        + key + "-" + item + "\"}"));
    }
}
