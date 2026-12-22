package com.complex.platform.inventory;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 采购验收时申请新库位：没批的能撤回（第 836 条），最高权限本人提交即登记（第 838 条），盘点期间照常办（第 835 条）。 */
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
class WarehouseLocationRequestProdHttpTests {
    private static final String REQUESTS = "/api/v1/inventory/warehouse-locations/requests";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String suffix = String.valueOf(System.nanoTime());
    private final String project = "project_" + suffix, merchant = "merchant_" + suffix, warehouse = "wh_" + suffix;
    private final String purchase = "pur_" + suffix, location = "loc_" + suffix;
    private WebLoginFixture login;
    private RequestPostProcessor keeper, boss;

    @BeforeEach
    void seed() throws Exception {
        String entity = "be_" + suffix, item = "item_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'mall','新库位综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,'新库位主体','project_company','active',now(),now())", entity);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", entity, project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,'收货门店','retail',?,?,'active',now(),now())", merchant, entity, project);
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,lifecycle_status,allowed_business_scope,created_at,updated_at)"
                + " VALUES(?,?,?,?,current_date-1,current_date+365,'effective','[\"inventory\",\"finance\"]'::jsonb,now(),now())", "ct_" + suffix, merchant, entity, entity);
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,'啤酒','bottled_wine','瓶',0,'active',?,now(),now())", item, merchant);
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'bar','收货库','active',?)",
                warehouse, project, merchant);
        jdbc.update("INSERT INTO inventory_purchase_requests(id,request_no,item_id,quantity,status,project_id,merchant_id,created_at,updated_at)"
                + " VALUES(?,?,?,24,'arrived',?,?,now(),now())", purchase, purchase, item, project, merchant);
        login = new WebLoginFixture(mvc, jdbc);
        keeper = login.staff("keeper_" + suffix, "staff", project, merchant, "inventory.purchase_request.manage", "inventory.stocktake.create");
        boss = login.staff("boss_" + suffix, "staff", project, merchant, "inventory.purchase_request.manage",
                "governance.supervisor_review.approve", "governance.supervisor_review.view");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", "keeper_" + suffix, "boss_" + suffix);
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, ?> body) throws Exception {
        return mvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
    }

    private Map<String, String> body(String key) {
        return Map.of("source_type", "purchase", "source_id", purchase, "warehouse_id", warehouse, "location_id", location, "idempotency_key", key);
    }

    private String pending() throws Exception {
        var response = send(keeper, REQUESTS, body(UUID.randomUUID().toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review")).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).at("/data/review_id").asText();
    }

    private ResultActions withdraw(RequestPostProcessor who, String review) throws Exception {
        return send(who, REQUESTS + "/" + review + "/withdraw", Map.of());
    }

    private ResultActions approve(String review) throws Exception {
        return send(boss, "/api/v1/platform/supervisor-review/" + review + "/approve", Map.of("decision", "approved",
                "idempotency_key", UUID.randomUUID().toString(), "comment", "核实库房与库位", "operator_note", "收货库位申请"));
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject("SELECT count(*) FROM " + sql, Integer.class, args);
    }

    private int registered() {
        return count("warehouse_locations WHERE id=? AND warehouse_id=?", location, warehouse);
    }

    @Test
    void requesterWithdrawsAndTheSameCodeCanBeRequestedAgain() throws Exception {
        String review = pending();
        withdraw(boss, review).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("WAREHOUSE_LOCATION_REQUEST_NOT_REQUESTER"));
        withdraw(keeper, review).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"))
                .andExpect(jsonPath("$.data.location_id").value(location));
        assertThat(count("supervisor_review_decisions WHERE review_id=? AND review_status='withdrawn'", review)).isOne();
        approve(review).andExpect(status().isNotFound());
        assertThat(registered()).isZero();
        withdraw(keeper, review).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("WAREHOUSE_LOCATION_REQUEST_NOT_WITHDRAWABLE"));

        String again = pending();
        assertThat(again).isNotEqualTo(review);
        approve(again).andExpect(status().isOk());
        assertThat(registered()).isOne();
        withdraw(keeper, again).andExpect(status().isConflict());
        assertThat(count("audit_events WHERE actor_id=? AND event_name='inventory.warehouse_location.request_withdrawn' AND business_id=?",
                "keeper_" + suffix, location)).isOne();
        assertThat(count("audit_events WHERE event_name='inventory.warehouse_location.request_withdraw_failed' AND business_id IN (?,?)",
                review, again)).isEqualTo(3);
    }

    @Test
    void masterWithdrawsSomeoneElsesRequest() throws Exception {
        String review = pending();
        withdraw(login.master(), review).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"));
        withdraw(keeper, "review_missing_" + suffix).andExpect(status().isNotFound());
    }

    @Test
    void masterRequestRegistersImmediatelyWithoutAReview() throws Exception {
        var master = login.master();
        var once = body("master_" + suffix);
        for (int i = 0; i < 2; i++) {
            send(master, REQUESTS, once).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("approved"))
                    .andExpect(jsonPath("$.data.location_id").value(location));
        }
        assertThat(registered()).isOne();
        assertThat(count("warehouse_location_requests WHERE location_id=?", location)).isZero();
        assertThat(count("audit_events WHERE event_name='inventory.warehouse_location.registration_approved' AND business_id=?"
                + " AND metadata->>'master_self_initiated'='true'", location)).isOne();
    }

    @Test
    void stocktakeInProgressDoesNotStopRequestingOrApprovingALocation() throws Exception {
        send(keeper, "/api/v1/inventory/stocktakes", Map.of("warehouse_id", warehouse, "business_date", "2026-12-01",
                "idempotency_key", "count_" + suffix)).andExpect(status().isOk());
        String review = pending();
        approve(review).andExpect(status().isOk());
        assertThat(registered()).isOne();
    }
}
