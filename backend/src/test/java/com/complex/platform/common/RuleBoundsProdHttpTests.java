package com.complex.platform.common;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 1100 条 1100-R7～R9（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」；规矩 112）：会员等级与生日与签到、铺位到期提前天数、三类时限，保存时连同上下限一起核。 */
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
class RuleBoundsProdHttpTests {

    private static final String LOYALTY = "/api/v1/loyalty/config/";
    private static final String COLORS = "/api/v1/contracts/expiry-color-rules";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b204_rb_" + s;
    private RequestPostProcessor who;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "上下限综合体" + s);
        who = new WebLoginFixture(mvc, jdbc).staff("b204_rb_" + s, "staff", project, null, "customer.loyalty.view", "customer.loyalty.manage",
                "contract.space.color.manage", "merchant.service_work_order.assign", "facility.work_order.manage", "facility.alarm.manage");
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_b204_rb_" + s);
    }

    /** 1100-R7（BSM:1970「会员等级的门槛和倍率」）：门槛、倍率各一对，都要齐；起始等级门槛 0，上下限可以都填 0。 */
    @Test
    void memberLevelThresholdAndMultiplierNeedTheirBounds() throws Exception {
        Map<String, Object> level = Map.of("level_code", "L" + s, "level_name", "等级甲", "level_rank", 1, "status", "active",
                "upgrade_threshold", 100, "min_upgrade_threshold", 50, "max_upgrade_threshold", 200,
                "point_multiplier_basis_points", 15000, "min_point_multiplier_basis_points", 10000, "max_point_multiplier_basis_points", 20000);
        JsonNode saved = bounded(HttpMethod.POST, LOYALTY + "member-levels", level, "customer.member_level.saved",
                "upgrade_threshold", "point_multiplier_basis_points");
        listed(LOYALTY + "member-levels", saved, "min_upgrade_threshold", "max_point_multiplier_basis_points");

        Map<String, Object> starter = with(with(with(level, "upgrade_threshold", 0), "min_upgrade_threshold", 0), "max_upgrade_threshold", 0);
        assertThat(send(HttpMethod.POST, LOYALTY + "member-levels", with(starter, "level_code", "S" + s)).getStatus()).isEqualTo(200);

        Map<String, Object> stopped = Map.of("id", saved.path("id").asText(), "level_code", "L" + s, "level_name", "等级甲", "level_rank", 1,
                "status", "inactive", "upgrade_threshold", 100, "point_multiplier_basis_points", 15000);
        assertThat(send(HttpMethod.POST, LOYALTY + "member-levels", stopped).getStatus()).as("停用不要求上下限").isEqualTo(200);
        refused(HttpMethod.POST, LOYALTY + "member-levels", with(stopped, "min_upgrade_threshold", 50), "停用时只填一边");
    }

    /** 1100-R7（BSM:831「生日倍率与生日窗口全国平台统一规定」）：下限也要大于 1 倍。 */
    @Test
    void birthdayMultiplierNeedsItsBounds() throws Exception {
        Map<String, Object> rule = Map.of("rule_name", "生日双倍" + s, "window_type", "birthday_day", "status", "active",
                "multiplier_basis_points", 20000, "min_multiplier_basis_points", 15000, "max_multiplier_basis_points", 30000);
        refused(HttpMethod.POST, LOYALTY + "birthday-rules", with(rule, "min_multiplier_basis_points", 10000), "下限等于 1 倍");
        JsonNode saved = bounded(HttpMethod.POST, LOYALTY + "birthday-rules", rule, "customer.birthday_rule.saved", "multiplier_basis_points");
        listed(LOYALTY + "birthday-rules", saved, "min_multiplier_basis_points", "max_multiplier_basis_points");
        assertThat(send(HttpMethod.POST, LOYALTY + "birthday-rules", Map.of("id", saved.path("id").asText(), "rule_name", "生日双倍" + s,
                "window_type", "birthday_day", "status", "inactive", "multiplier_basis_points", 20000)).getStatus()).as("停用不要求上下限").isEqualTo(200);
    }

    /** 1100-R7（BSM:830「按连续天数阶梯奖励积分」）。 */
    @Test
    void checkInAwardNeedsItsBounds() throws Exception {
        Map<String, Object> tier = Map.of("project_id", project, "streak_days", 7, "status", "active",
                "award_points", 100, "min_award_points", 0, "max_award_points", 500);
        JsonNode saved = bounded(HttpMethod.POST, LOYALTY + "check-in-tiers", tier, "customer.check_in_tier.saved", "award_points");
        listed(LOYALTY + "check-in-tiers?project_id=" + project, saved, "min_award_points", "max_award_points");
        assertThat(send(HttpMethod.POST, LOYALTY + "check-in-tiers", Map.of("id", saved.path("id").asText(), "project_id", project,
                "streak_days", 7, "status", "inactive", "award_points", 100)).getStatus()).as("停用不要求上下限").isEqualTo(200);
    }

    /** 1100-R8（BSM:1355「分类、颜色和提前天数按综合体后台可配（业务参数，按综合体可配……）」）：移除不要求上下限，原来的两个值留着。 */
    @Test
    void expiryColorDaysNeedTheirBoundsAndRemovalKeepsThem() throws Exception {
        Map<String, Object> rule = Map.of("project_id", project, "category_name", "临期红", "color", "#DC2626",
                "threshold_days", 30, "min_threshold_days", 7, "max_threshold_days", 90);
        refused(HttpMethod.POST, COLORS, with(rule, "min_threshold_days", 0), "下限低于 1 天");
        JsonNode saved = bounded(HttpMethod.POST, COLORS, rule, "contract.color_rule_saved", "threshold_days");
        listed(COLORS + "?project_id=" + project, saved, "min_threshold_days", "max_threshold_days");

        MockHttpServletResponse removed = send(HttpMethod.POST, COLORS, Map.of("id", saved.path("id").asText(), "project_id", project,
                "category_name", "临期红", "color", "#DC2626", "threshold_days", 30, "active", false));
        assertThat(removed.getStatus()).as("移除不要求上下限").isEqualTo(200);
        assertThat(jdbc.queryForMap("SELECT active, min_threshold_days, max_threshold_days FROM space_expiry_color_rules WHERE id = ?",
                saved.path("id").asText())).isEqualTo(Map.of("active", false, "min_threshold_days", 7, "max_threshold_days", 90));
    }

    /** 1100-R9（BSM:1386「响应/处理时限按「工单类型×优先级」矩阵后台配置」）：这张表没有停用，一律要求。 */
    @Test
    void merchantWorkOrderMinutesNeedTheirBounds() throws Exception {
        String path = "/api/v1/merchant-service/work-order-policies";
        JsonNode saved = bounded(HttpMethod.PUT, path, Map.of("work_order_type", "repair", "priority", "high",
                "handle_minutes", 120, "min_handle_minutes", 30, "max_handle_minutes", 240), "merchant_service.work_order_policy_saved", "handle_minutes");
        JsonNode rows = json.readTree(mvc.perform(get(path).with(who)).andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(rows).anySatisfy(row -> {
            assertThat(row.path("work_order_type").asText() + row.path("priority").asText()).isEqualTo("repairhigh");
            assertThat(row.path("min_handle_minutes")).isEqualTo(saved.path("min_handle_minutes"));
            assertThat(row.path("max_handle_minutes")).isEqualTo(saved.path("max_handle_minutes"));
        });
    }

    /** 1100-R9（BSM:1386 同句）：响应、处理两对分别判，一对对一对错也不行；停用的格子不要求。 */
    @Test
    void facilityWorkOrderMinutesNeedBothPairs() throws Exception {
        String path = "/api/v1/facility/work-orders/policies";
        Map<String, Object> cell = Map.of("work_order_type", "repair", "priority", "high", "requires_acceptance", true, "acceptance_by", "supervisor",
                "response_minutes", 60, "min_response_minutes", 10, "max_response_minutes", 120,
                "handle_minutes", 720, "min_handle_minutes", 60, "max_handle_minutes", 1440);
        bounded(HttpMethod.POST, path, cell, "facility.work_order_policy_saved", "response_minutes", "handle_minutes");
        assertThat(jdbc.queryForMap("SELECT min_response_minutes, max_response_minutes, min_handle_minutes, max_handle_minutes"
                + " FROM facility_work_order_policy WHERE id = 'fwop_repair_high'")).isEqualTo(Map.of("min_response_minutes", 10,
                "max_response_minutes", 120, "min_handle_minutes", 60, "max_handle_minutes", 1440));
        assertThat(send(HttpMethod.POST, path, Map.of("work_order_type", "repair", "priority", "high", "requires_acceptance", true,
                "acceptance_by", "supervisor", "active", false, "response_minutes", 60, "handle_minutes", 720)).getStatus())
                .as("停用不要求上下限").isEqualTo(200);
    }

    /** 1100-R9（BSM:1418「超过按告警类型×优先级配置的响应时限」；BSM:1970「设备告警时限」）。 */
    @Test
    void alarmResponseMinutesNeedTheirBounds() throws Exception {
        String path = "/api/v1/facility/alarms/policies";
        bounded(HttpMethod.POST, path, Map.of("alarm_type", "hvac", "priority", "high", "active", true,
                "response_minutes", 15, "min_response_minutes", 5, "max_response_minutes", 60), "facility.alarm_policy_saved", "response_minutes");
        assertThat(jdbc.queryForMap("SELECT min_response_minutes, max_response_minutes FROM facility_alarm_response_policies"
                + " WHERE alarm_type = 'hvac' AND priority = 'high'")).isEqualTo(Map.of("min_response_minutes", 5, "max_response_minutes", 60));
        assertThat(send(HttpMethod.POST, path, Map.of("alarm_type", "hvac", "priority", "high", "active", false, "response_minutes", 15)).getStatus())
                .as("停用不要求上下限").isEqualTo(200);
    }

    /** 每一对依次漏送下限、漏送上限、取值低于下限、取值高于上限都 400；齐全 200，返回和操作记录都带上下限。 */
    private JsonNode bounded(HttpMethod method, String path, Map<String, Object> complete, String event, String... values) throws Exception {
        for (String value : values) {
            int number = (Integer) complete.get(value);
            refused(method, path, with(complete, "min_" + value, null), value + " 漏送下限");
            refused(method, path, with(complete, "max_" + value, null), value + " 漏送上限");
            refused(method, path, with(complete, "min_" + value, number + 1), value + " 低于下限");
            refused(method, path, with(complete, "max_" + value, number - 1), value + " 高于上限");
        }
        MockHttpServletResponse response = send(method, path, complete);
        assertThat(response.getStatus()).isEqualTo(200);
        JsonNode saved = json.readTree(response.getContentAsByteArray()).path("data");
        for (String value : values) {
            for (String field : new String[] {value, "min_" + value, "max_" + value}) {
                assertThat(saved.path(field).asInt(-1)).as(field).isEqualTo(complete.get(field));
                assertThat(jdbc.queryForObject("SELECT metadata->>? FROM audit_events WHERE event_name = ? AND actor_id = ? ORDER BY occurred_at DESC LIMIT 1",
                        String.class, field, event, "b204_rb_" + s)).as("操作记录 " + field).isEqualTo(String.valueOf(complete.get(field)));
            }
        }
        return saved;
    }

    private void listed(String path, JsonNode saved, String... fields) throws Exception {
        JsonNode data = json.readTree(mvc.perform(get(path).with(who)).andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(data.has("items") ? data.path("items") : data).anySatisfy(row -> {
            assertThat(row.path("id")).isEqualTo(saved.path("id"));
            for (String field : fields) {
                assertThat(row.path(field)).as(field).isEqualTo(saved.path(field));
            }
        });
    }

    private void refused(HttpMethod method, String path, Map<String, Object> body, String why) throws Exception {
        MockHttpServletResponse response = send(method, path, body);
        assertThat(response.getStatus()).as(why).isEqualTo(400);
        assertThat(json.readTree(response.getContentAsByteArray()).path("detail_code").asText()).as(why).isEqualTo("VALIDATION_FAILED");
    }

    private MockHttpServletResponse send(HttpMethod method, String path, Map<String, Object> body) throws Exception {
        return mvc.perform(request(method, path).with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(with(body, "idempotency_key", "b204-" + System.nanoTime())))).andReturn().getResponse();
    }

    private static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        Map<String, Object> changed = new HashMap<>(body);
        changed.put(key, value);
        return changed;
    }
}
