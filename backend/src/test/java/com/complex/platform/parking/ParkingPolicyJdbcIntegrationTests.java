package com.complex.platform.parking;

// 文件版本：V0.03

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
 * （按项目可配，须同时配置上下限；出厂默认值实施前补定）」；L1435 离场宽限、L1437 员工免费或折扣同为按项目、须同时配置上下限的业务参数。
 * 第 886 条 R2（BSM:1437「每张券抵扣的时长、兑换所需积分和售价为业务参数（按项目可配，须同时配置上下限）」）。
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
    @Autowired private ParkingService parking;

    private ParkingFixture f;
    private RequestPostProcessor manager;

    @BeforeEach
    void seed() {
        f = new ParkingFixture(jdbc, "pol");
        manager = f.account("mgr", f.role("mgr", "parking.config.manage", "parking.ops.view"), null);
    }

    @Test
    void saveRejectsMissingBounds() throws Exception {
        for (String missing : java.util.List.of("daily_cap_cent_max", "voucher_price_cent_max", "voucher_points_cost")) {
            Map<String, Object> body = body();
            body.remove(missing);
            save(manager, f.project, body).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail_code").value("PARKING_POLICY_BOUNDS_REQUIRED"));
        }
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
        // 886-R2：抵 0 分钟、要 0 积分、卖 0 元的停车抵免券发不出去，三项的下限都不小于 1。
        for (String param : java.util.List.of("credit_minutes", "voucher_points_cost", "voucher_price_cent")) {
            Map<String, Object> zero = body();
            zero.put(param + "_min", 0);
            save(manager, f.project, zero).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail_code").value("PARKING_POLICY_OUT_OF_BOUNDS"));
        }
    }

    /** 886-R2③④：保存停车参数即有本项目唯一一条停车抵免券定义和一条兑换目录项；改了再存只更新目录项名称与积分，券定义名称不带分钟、
     *  不跟着变（已发的券按发券时的时长抵）；两个项目各一套。 */
    @Test
    void savingKeepsOneVoucherDefinitionAndOneCatalogItemPerProject() throws Exception {
        save(manager, f.project, body()).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_points_cost").value(100))
                .andExpect(jsonPath("$.data.voucher_price_cent_max").value(5000));
        Map<String, Object> first = catalogItem(f.project);
        assertThat(first).containsEntry("item_name", "停车抵免券（停车回归项目，抵 120 分钟）").containsEntry("definition_name", "停车抵免券（停车回归项目）")
                .containsEntry("item_type", "parking_voucher").containsEntry("points_cost", 100L).containsEntry("status", "active")
                .containsEntry("inventory_item_id", null).containsEntry("stock_location_id", null).containsEntry("stock_quantity", null)
                .containsEntry("voucher_kind", "parking").containsEntry("redeem_method", "parking_payment").containsEntry("settlement_mode", "none")
                .containsEntry("merchant_id", null).containsEntry("transferable", false).containsEntry("valid_days", null).containsEntry("valid_until", null);
        Map<String, Object> changed = body();
        changed.put("credit_minutes", 90);
        changed.put("voucher_points_cost", 150);
        save(manager, f.project, changed).andExpect(status().isOk());
        assertThat(catalogItem(f.project)).containsEntry("id", first.get("id")).containsEntry("definition_id", first.get("definition_id"))
                .containsEntry("item_name", "停车抵免券（停车回归项目，抵 90 分钟）").containsEntry("definition_name", "停车抵免券（停车回归项目）")
                .containsEntry("points_cost", 150L);
        ParkingFixture other = new ParkingFixture(jdbc, "pol5");
        save(other.account("mgr", other.role("mgr", "parking.config.manage"), null), other.project, body()).andExpect(status().isOk());
        assertThat(catalogItem(other.project)).doesNotContainEntry("id", first.get("id")).doesNotContainEntry("definition_id", first.get("definition_id"))
                .containsEntry("points_cost", 100L);
        assertThat(catalogItem(f.project)).containsEntry("points_cost", 150L);
    }

    /** 886-R2⑤：停车抵免券三项没填齐的旧参数，停车业务按未配置处理，不补默认值（BSM:1435）。 */
    @Test
    void policyWithoutVoucherParametersIsNotConfigured() {
        f.policy();
        assertThat(parking.requirePolicy(f.project).hourlyRateCent()).isEqualTo(500);
        for (String param : java.util.List.of("voucher_points_cost", "voucher_price_cent")) {
            jdbc.update("UPDATE parking_policies SET voucher_points_cost=100, voucher_points_cost_min=1, voucher_points_cost_max=1000,"
                    + " voucher_price_cent=500, voucher_price_cent_min=1, voucher_price_cent_max=5000 WHERE project_id=?", f.project);
            jdbc.update("UPDATE parking_policies SET __P__=NULL, __P___min=NULL, __P___max=NULL WHERE project_id=?".replace("__P__", param), f.project);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> parking.requirePolicy(f.project)).as(param)
                    .hasMessageContaining("尚未配置停车业务参数");
        }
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
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_redemption_catalog_items WHERE project_id=?", Integer.class, f.project)).isZero();
    }

    /** 本项目唯一的兑换目录项连同它挂的券定义。 */
    private Map<String, Object> catalogItem(String project) {
        java.util.List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT c.id, c.item_name, c.item_type, c.points_cost, c.status, c.inventory_item_id, c.stock_location_id, c.stock_quantity,
                       d.id AS definition_id, d.name AS definition_name, d.voucher_kind, d.redeem_method, d.settlement_mode, d.merchant_id,
                       d.transferable, d.valid_days, d.valid_until
                  FROM customer_redemption_catalog_items c JOIN voucher_definitions d ON d.id=c.voucher_definition_id WHERE c.project_id=?""", project);
        assertThat(rows).as(project).hasSize(1);
        return rows.getFirst();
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
        pair(b, "credit_minutes", 120, 1, 480);
        pair(b, "voucher_points_cost", 100, 1, 1000);
        pair(b, "voucher_price_cent", 500, 1, 5000);
        pair(b, "staff_discount_bp", 5000, 0, 10000);
        return b;
    }

    private static void pair(Map<String, Object> b, String key, int value, int min, int max) {
        b.put(key, value);
        b.put(key + "_min", min);
        b.put(key + "_max", max);
    }
}
