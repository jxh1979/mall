package com.complex.platform.inventory;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 789 条：库位与所属库房使用同一商户和项目范围。 */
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
class WarehouseLocationScopeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String URL = "/api/v1/inventory/warehouse-locations";
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "ps_" + s, merchant = "ms_" + s;
    private final String own = "own_" + s, adjacent = "adjacent_" + s, outside = "outside_" + s;
    private WebLoginFixture login;

    @BeforeEach
    void seed() {
        login = new WebLoginFixture(mvc, jdbc);
        for (String id : List.of(project, project + "_b")) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    id, id.equals(project) ? "甲综合体" : "乙综合体");
        }
        for (String id : List.of(merchant, merchant + "_b")) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,?,'retail',?,'active',now(),now())",
                    id, id.equals(merchant) ? "甲门店" : "乙门店", project);
        }
        for (String id : List.of(own, adjacent, outside)) {
            jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'main',?,'active',?)",
                    id, outside.equals(id) ? project + "_b" : project, "库存库房" + s, own.equals(id) ? merchant : adjacent.equals(id) ? merchant + "_b" : null);
            jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", "shelf_" + id, id);
        }
    }

    private RequestPostProcessor keeper(String scope) throws Exception {
        return login.staff("keeper_" + s, "staff", project, scope, "inventory.warehouse.manage");
    }

    private List<String> listed(RequestPostProcessor who) throws Exception {
        var response = mvc.perform(get(URL).with(who)).andExpect(status().isOk()).andReturn().getResponse();
        List<String> ids = new ArrayList<>();
        json.readTree(response.getContentAsByteArray()).path("data").path("items").forEach(row -> ids.add(row.path("warehouse_id").asText()));
        return ids;
    }

    private ResultActions add(RequestPostProcessor who, String wh, String key) throws Exception {
        return mvc.perform(post(URL).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                "idempotency_key", key, "location_id", "new_" + wh, "warehouse_id", wh))));
    }

    @Test
    void merchantOnlySeesOwnShelvesAndCannotCreateNextDoor() throws Exception {
        var who = keeper(merchant);
        assertThat(listed(who)).containsExactly(own);
        add(who, own, "own_" + s).andExpect(status().isOk());
        add(who, adjacent, "other_" + s).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM warehouse_locations WHERE id=?", Integer.class, "new_" + adjacent)).isZero();
    }

    @Test
    void projectStaffSeeAllOwnedInReachButNotAnotherProject() throws Exception {
        var who = keeper(null);
        assertThat(listed(who)).contains(own, adjacent).doesNotContain(outside);
        add(who, adjacent, "inside_" + s).andExpect(status().isOk());
        add(who, outside, "outside_" + s).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM warehouse_locations WHERE id=?", Integer.class, "new_" + outside)).isZero();
    }

    @Test
    void sameSubmissionIsRecheckedWhenWarehouseOwnerChanged() throws Exception {
        var who = keeper(merchant);
        String key = "same_" + s;
        add(who, own, key).andExpect(status().isOk());
        add(who, own, key).andExpect(status().isOk());
        jdbc.update("UPDATE warehouses SET merchant_id=? WHERE id=?", merchant + "_b", own);
        add(who, own, key).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
    }

    @Test
    void platformManagerMayManageBothProjects() throws Exception {
        var who = login.staff("admin_" + s, "platform_admin", null, null, "inventory.warehouse.manage");
        assertThat(listed(who)).contains(own, adjacent, outside);
        add(who, outside, "global_" + s).andExpect(status().isOk());
    }
}
