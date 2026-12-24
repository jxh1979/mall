package com.complex.platform.contract;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 DV 段第 590 条（BSM:1354）：同一合同多次补缴押金，前笔未结清时后笔仍可终审，各按本次变更跟进。 */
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
class ContractDepositAdjustmentProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    private ContractProdFlowFixture flow;
    private final LocalDate start = ContractProdFlowFixture.businessDate().withDayOfMonth(1);
    private final LocalDate expiry = start.plusYears(1).minusDays(1);
    private String contract;
    private long months;

    @BeforeEach
    void activate() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        contract = flow.draft(start, expiry, flow.shop("a", 50));
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        months = jdbc.queryForObject("SELECT deposit_cent FROM contracts WHERE id = ?", Long.class, contract)
                / ContractProdFlowFixture.BASE_RENT_CENT;
        assertThat(months).isPositive();
    }

    @Test
    void twoRenewalsEachRegisterOwnDepositSupplement() throws Exception {
        String first = renew(contract, 120000L, expiry.plusYears(1));
        String second = renew(contract, 150000L, expiry.plusYears(2));

        assertThat(jdbc.queryForObject("SELECT expiry_date FROM contracts WHERE id = ?", LocalDate.class, contract))
                .isEqualTo(expiry.plusYears(2));
        assertSupplements(first, 20000L * months, second, 30000L * months);
    }

    @Test
    void areaChangeThenRenewalOnChildRegistersBoth() throws Exception {
        String area = approveChange(contract, "area_change", Map.of("base_rent_cent", 150000L, "resolved_area_sqm", 150,
                "deposit_deadline", start.plusMonths(1).toString()));
        String child = jdbc.queryForObject("SELECT id FROM contracts WHERE rent_terms->>'parentContractId' = ?", String.class, contract);
        String renewal = renew(child, 180000L, expiry.plusYears(1));

        assertSupplements(area, 50000L * months, renewal, 30000L * months);
    }

    private String renew(String id, long rent, LocalDate until) throws Exception {
        return approveChange(id, "renewal", Map.of("base_rent_cent", rent, "new_expiry_date", until.toString(),
                "deposit_deadline", start.plusMonths(1).toString()));
    }

    private String approveChange(String id, String type, Map<String, Object> payload) throws Exception {
        JsonNode change = flow.post(flow.drafter, "/api/v1/contracts/" + id + "/changes", Map.of("idempotency_key", flow.key(type),
                "change_type", type, "payload", payload, "final_approver_id", flow.gm, "parallel_lines", flow.parallelLines(),
                "reason", "调整合同月租"));
        flow.approveAll(change.path("review_id").asText());
        return change.path("id").asText();
    }

    private void assertSupplements(String first, long firstAmount, String second, long secondAmount) {
        assertThat(jdbc.queryForList("SELECT source_id, amount_cent, unpaid_amount_cent FROM ar_ap_items"
                + " WHERE counterparty_id = ? AND source_type = 'deposit_adjustment' AND direction = 'receivable'", flow.merchant))
                .extracting(row -> row.get("source_id"), row -> row.get("amount_cent"), row -> row.get("unpaid_amount_cent"))
                .containsExactlyInAnyOrder(tuple(first, firstAmount, firstAmount), tuple(second, secondAmount, secondAmount));
    }
}
