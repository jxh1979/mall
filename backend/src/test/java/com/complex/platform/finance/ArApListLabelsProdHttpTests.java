package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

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
class ArApListLabelsProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.complex.platform.common.crypto.PiiCipher piiCipher;

    private final String suffix = String.valueOf(System.nanoTime());

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void ledgerShowsNamesAndDocumentNumbersOnlyWithinTheVisiblePage(boolean encrypted) throws Exception {
        String project = "proj_" + suffix;
        String merchant = "m_" + suffix;
        String other = "other_" + suffix;
        String supplier = "s_" + suffix;
        String user = "u_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','台账项目','active',now(),now())", project);
        for (String id : new String[] {merchant, other}) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) "
                    + "VALUES(?,?,'retail',?,'active',now(),now())", id, id.equals(merchant) ? "甲店" : "乙店", project);
        }
        var actor = new WebLoginFixture(mockMvc, jdbc).staff(user, "staff", project, merchant, "finance.ar_ap.view");
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,merchant_id,status,created_at,updated_at) "
                + "VALUES(?,'甲店供应商',?,'active',now(),now())", supplier, merchant);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,registration_status,status,employment_status,created_at,updated_at) "
                + "VALUES(?,?,?,?,?,'approved','active','employed',now(),now())", "p_" + suffix, project, merchant, user,
                encrypted ? piiCipher.encrypt("甲店经办人") : "甲店经办人");
        add(merchant, project, "manual", merchant, "收款单" + suffix);
        add(merchant, project, "purchase_inbound", supplier, "到货单" + suffix);
        add(merchant, project, "employee_commission", user, "提成单" + suffix);
        add(merchant, project, "order", other, "订单" + suffix);
        add(other, project, "refund", other, "退款单" + suffix);

        var result = mockMvc.perform(get("/api/v1/finance/ar-ap-items").param("keyword", suffix).with(actor))
                .andExpect(status().isOk()).andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("total").asInt()).isEqualTo(4);
        assertThat(data.toString()).doesNotContain("乙店", "退款单");
        Map<String,JsonNode> byType = new HashMap<>();
        data.path("items").forEach(item -> byType.put(item.path("source_type").asText(), item));
        assertThat(byType.get("manual").path("counterparty").asText()).isEqualTo("甲店");
        assertThat(byType.get("manual").path("source_doc").asText()).isEqualTo("收款单" + suffix);
        assertThat(byType.get("purchase_inbound").path("counterparty").asText()).isEqualTo("甲店供应商");
        assertThat(byType.get("employee_commission").path("counterparty").asText()).isEqualTo("甲店经办人（" + user + "）");
    }

    private void add(String merchant, String project, String type, String party, String source) {
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,"
                + "due_date,status,created_at,updated_at,merchant_id,project_id) VALUES(?,?,'receivable',?,?,?,100,100,current_date,"
                + "'pending_collection',now(),now(),?,?)", type + suffix, "DZ-" + type + suffix, party, type, source, merchant, project);
    }
}
