package com.complex.platform.parking;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * HP-P01 R1 真库、真接口（请求体按前端蛇形键）：BSM L1434「免费时长、超出后按小时计费（不足一小时按一小时）、每日封顶三项均为业务参数
 * （按项目可配，须同时配置上下限；出厂默认值实施前补定）」；L1435 离场宽限、L1436 门槛与抵免时长、L1437 员工免费或折扣同为按项目、
 * 须同时配置上下限的业务参数。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class ParkingPolicyJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private ParkingFixture f;
    private RequestPostProcessor manager;

    @BeforeEach
    void seed() {
        f = new ParkingFixture(jdbc, "pol");
        manager = f.account("mgr", f.role("mgr", "parking.config.manage", "parking.ops.view"), null);
    }

    @Test
    void saveRejectsMissingBounds() throws Exception {
        Map<String, Object> body = body();
        body.remove("daily_cap_cent_max");
        save(manager, f.project, body).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("PARKING_POLICY_BOUNDS_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking_policies WHERE project_id=?", Integer.class, f.project)).isZero();
    }

    @Test
    void saveRejectsValueOutsideBounds() throws Exception {
        Map<String, Object> body = body();
        body.put("free_minutes", 150);
        save(manager, f.project, body).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("PARKING_POLICY_OUT_OF_BOUNDS"));
        Map<String, Object> discount = body();
        discount.put("staff_discount_bp_max", 12000);
        save(manager, f.project, discount).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("PARKING_POLICY_OUT_OF_BOUNDS"));
    }

    @Test
    void projectScopedAccountCannotSaveOtherProject() throws Exception {
        ParkingFixture other = new ParkingFixture(jdbc, "pol2");
        save(manager, other.project, body()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
    }

    @Test
    void unconfiguredProjectIsConflictNotDefault() throws Exception {
        mockMvc.perform(get("/api/v1/parking/policies/" + f.project).with(manager))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PARKING_POLICY_NOT_CONFIGURED"));
    }

    @Test
    void saveWithSnakeCaseBodyLikeAdminClient() throws Exception {
        save(manager, f.project, body()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.free_minutes").value(30))
                .andExpect(jsonPath("$.data.free_minutes_min").value(0))
                .andExpect(jsonPath("$.data.free_minutes_max").value(120))
                .andExpect(jsonPath("$.data.staff_discount_bp").value(5000));
        mockMvc.perform(get("/api/v1/parking/policies/" + f.project).with(manager))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hourly_rate_cent").value(500))
                .andExpect(jsonPath("$.data.exit_grace_minutes_max").value(60));
        // 改值后再存：只改本项目这一行。
        Map<String, Object> changed = body();
        changed.put("hourly_rate_cent", 800);
        save(manager, f.project, changed).andExpect(status().isOk()).andExpect(jsonPath("$.data.hourly_rate_cent").value(800));
        assertThat(jdbc.queryForObject("SELECT hourly_rate_cent FROM parking_policies WHERE project_id=?", Long.class, f.project))
                .isEqualTo(800L);
    }

    /** 1091-R12（BSM L1434 入出场由停车系统回传，没绑接口一条都进不来）：接口编号随停车参数一起存；不填时原绑定不动；换编号只留新的。 */
    @Test
    void vendorEndpointIsBoundWithThePolicyAndKeptWhenLeftBlank() throws Exception {
        f.vendor(false);
        Map<String, Object> bind = body();
        bind.put("vendor_endpoint_key", f.endpoint);
        save(manager, f.project, bind).andExpect(status().isOk()).andExpect(jsonPath("$.data.vendor_endpoint_key").value(f.endpoint));
        save(manager, f.project, body()).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/parking/policies/" + f.project).with(manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.vendor_endpoint_key").value(f.endpoint));
        ParkingFixture replacement = new ParkingFixture(jdbc, "pol3");
        replacement.vendor(false);
        Map<String, Object> change = body();
        change.put("vendor_endpoint_key", replacement.endpoint);
        save(manager, f.project, change).andExpect(status().isOk());
        assertThat(bindings(f.project)).containsExactly(replacement.endpoint);
    }

    @Test
    void vendorEndpointMustBeRegisteredActiveAndNotTakenByAnotherProject() throws Exception {
        f.vendor(false);
        Map<String, Object> unknown = body();
        unknown.put("vendor_endpoint_key", "no-such-endpoint");
        save(manager, f.project, unknown).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("PARKING_ENDPOINT_NOT_REGISTERED"));
        jdbc.update("UPDATE open_endpoint_configs SET status='disabled' WHERE endpoint_key=?", f.endpoint);
        Map<String, Object> disabled = body();
        disabled.put("vendor_endpoint_key", f.endpoint);
        save(manager, f.project, disabled).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("PARKING_ENDPOINT_NOT_REGISTERED"));
        ParkingFixture other = new ParkingFixture(jdbc, "pol4");
        other.vendor(true);
        Map<String, Object> taken = body();
        taken.put("vendor_endpoint_key", other.endpoint);
        save(manager, f.project, taken).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PARKING_ENDPOINT_ALREADY_BOUND"));
        assertThat(bindings(f.project)).isEmpty();
        assertThat(bindings(other.project)).containsExactly(other.endpoint);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking_policies WHERE project_id=?", Integer.class, f.project)).isZero();
    }

    private java.util.List<String> bindings(String project) {
        return jdbc.queryForList("SELECT endpoint_key FROM parking_vendor_bindings WHERE project_id=?", String.class, project);
    }

    private ResultActions save(RequestPostProcessor who, String project, Map<String, Object> body) throws Exception {
        body.putIfAbsent("idempotency_key", "pol_" + java.util.UUID.randomUUID());
        return mockMvc.perform(put("/api/v1/parking/policies/" + project).with(who).contentType(MediaType.APPLICATION_JSON)
                .content(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body)));
    }

    /** 前端 adminClient.mapKeys 后的形状：值与上下限成对、全部蛇形。 */
    private static Map<String, Object> body() {
        Map<String, Object> b = new LinkedHashMap<>();
        pair(b, "free_minutes", 30, 0, 120);
        pair(b, "hourly_rate_cent", 500, 0, 2000);
        pair(b, "daily_cap_cent", 3000, 0, 10000);
        pair(b, "exit_grace_minutes", 15, 0, 60);
        pair(b, "credit_threshold_cent", 20000, 0, 100000);
        pair(b, "credit_minutes", 120, 0, 480);
        pair(b, "staff_discount_bp", 5000, 0, 10000);
        return b;
    }

    private static void pair(Map<String, Object> b, String key, int value, int min, int max) {
        b.put(key, value);
        b.put(key + "_min", min);
        b.put(key + "_max", max);
    }
}
