package com.complex.platform.finance;

// 文件版本：V0.02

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

    /** 第十八批 GZ 段 1318-R1（PGM:287 界面全中文）：台账按页面上看得到的中文搜，总数与分页照常，仍只搜得到本项目的。 */
    @org.junit.jupiter.api.Test
    void searchTakesTheChineseShownOnThePage() throws Exception {
        String mine = "proj_kw_" + suffix;
        String elsewhere = "proj_kwx_" + suffix;
        String shop = "m_kw_" + suffix;
        String far = "m_kwx_" + suffix;
        for (String project : new String[] {mine, elsewhere}) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    project, "搜索项目" + project);
        }
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) "
                + "VALUES(?,'蓝鲸酒吧','bar',?,'active',now(),now()), (?,'蓝鲸分店','bar',?,'active',now(),now())", shop, mine, far, elsewhere);
        var actor = new WebLoginFixture(mockMvc, jdbc).staff("u_kw_" + suffix, "staff", mine, null, "finance.ar_ap.view");
        row("a", "receivable", "pending_collection", "property_fee", shop, mine);
        row("b", "receivable", "settled", "property_fee", shop, mine);
        row("c", "payable", "partial_paid", "bar_deposit_refund", shop, mine);
        row("d", "payable", "pending_payment", "manual", "手填对方" + suffix, mine);
        row("e", "payable", "reversed", "ticket_distribution", "另一对方" + suffix, mine);
        row("x", "receivable", "pending_collection", "property_fee", far, elsewhere);

        assertThat(search(actor, "物业费", 20)).containsExactlyInAnyOrder("a", "b");
        assertThat(search(actor, "待收款", 20)).containsExactly("a");
        assertThat(search(actor, "应收", 20)).containsExactlyInAnyOrder("a", "b");
        assertThat(search(actor, "部分支付", 20)).as("页面上写的部分支付").containsExactly("c");
        assertThat(search(actor, "已冲正", 20)).containsExactly("e");
        assertThat(search(actor, "门票分销", 20)).containsExactly("e");
        assertThat(search(actor, "蓝鲸", 20)).containsExactlyInAnyOrder("a", "b", "c");
        assertThat(search(actor, "手填对方" + suffix, 20)).containsExactly("d");
        assertThat(search(actor, "蓝鲸分店", 20)).as("别的项目的单搜不到").isEmpty();
        assertThat(search(actor, "property_fee", 20)).as("原来的代码照样能搜").containsExactlyInAnyOrder("a", "b");
        assertThat(search(actor, "没有这个词", 20)).isEmpty();
        assertThat(search(actor, "蓝鲸", 1)).as("分页时总数仍是全部").hasSize(1);
    }

    /** 搜一次，返回命中行的短编号；总数不满一页时须等于行数，分页时为 3。 */
    private java.util.List<String> search(org.springframework.test.web.servlet.request.RequestPostProcessor actor, String keyword, int size)
            throws Exception {
        JsonNode data = json.readTree(mockMvc.perform(get("/api/v1/finance/ar-ap-items").param("keyword", keyword)
                .param("size", String.valueOf(size)).with(actor)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
        java.util.List<String> ids = new java.util.ArrayList<>();
        data.path("items").forEach(item -> ids.add(item.path("id").asText().split("_")[1]));
        assertThat(data.path("total").asInt()).as(keyword + "的总数").isEqualTo(size == 1 ? 3 : ids.size());
        return ids;
    }

    private void row(String id, String direction, String status, String type, String party, String project) {
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,"
                + "due_date,status,created_at,updated_at,project_id) VALUES(?,?,?,?,?,?,100,100,DATE '2026-11-30',?,now(),now(),?)",
                "kw_" + id + "_" + suffix, "DZ-" + id + suffix, direction, party, type, "src_" + id + suffix, status, project);
    }

    private void add(String merchant, String project, String type, String party, String source) {
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,"
                + "due_date,status,created_at,updated_at,merchant_id,project_id) VALUES(?,?,'receivable',?,?,?,100,100,current_date,"
                + "'pending_collection',now(),now(),?,?)", type + suffix, "DZ-" + type + suffix, party, type, source, merchant, project);
    }
}
