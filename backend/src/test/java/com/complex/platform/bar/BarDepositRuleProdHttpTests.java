package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1058 条 1058-R4（BSM「上线前必须指定的工作」：「订台定金规则」；BSM:1063「客人自助订台必须支付定金」）：后台按酒吧看现行定金规则、设新的。
 * 同一适用范围只回最新一条；别家酒吧、别的综合体看不到也设不了（PGM:659 按项目隔离，商户只到本店）。
 */
@Transactional
class BarDepositRuleProdHttpTests extends BarDepositProdHttpSupport {

    @Test
    void onlyTheRuleInForceIsListedPerScope() throws Exception {
        RequestPostProcessor manager = web.staff("usr_dep_owner_" + s, "staff", project, bar, "bar.deposit_rule.manage", "bar.reservation.view");
        ok(create(manager, bar, rule(Map.of())));
        ok(create(manager, bar, rule(Map.of("fixed_amount_cent", 20_000, "cancel_free_before_minutes", 120))));
        ok(create(manager, bar, Map.of("scope_type", "table_type", "scope_id", "vip", "mode", "min_consumption_ratio", "ratio_bps", 3000,
                "min_deposit_value", 1000, "max_deposit_value", 5000)));

        JsonNode rules = ok(list(manager, bar)).path("items");
        assertThat(rules).hasSize(2);
        assertThat(rules.get(0).path("scope_id").asText()).isEqualTo("vip");
        assertThat(rules.get(0).path("ratio_bps").asInt()).isEqualTo(3000);
        assertThat(rules.get(1).path("fixed_amount_cent").asLong()).isEqualTo(20_000);
        assertThat(rules.get(1).path("cancel_free_before_minutes").asInt()).isEqualTo(120);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'bar.deposit_rule.viewed' AND actor_id = ?",
                Integer.class, "usr_dep_owner_" + s)).isEqualTo(1);

        // 页面「停用」＝设成 0 元，免费取消时限和它的上下限照旧，定金上下限不用填。
        ok(create(manager, bar, stop(120)));
        JsonNode stopped = ok(list(manager, bar)).path("items").get(1);
        assertThat(stopped.path("fixed_amount_cent").asLong()).isZero();
        assertThat(stopped.path("cancel_free_before_minutes").asInt()).isEqualTo(120);
    }

    /** 上线时由最高权限本人或娱乐平台公司代设：不挂商户、够得着本综合体的都能设、能停用，规则记在所选酒吧名下。 */
    @Test
    void masterAndPlatformStaffCanSetTheRulesForAShop() throws Exception {
        for (RequestPostProcessor who : List.of(web.master(),
                web.staff("usr_dep_plat_" + s, "staff", project, null, "bar.deposit_rule.manage", "bar.reservation.view"))) {
            assertThat(ok(create(who, bar, rule(Map.of()))).path("merchant_id").asText()).isEqualTo(bar);
            assertThat(ok(create(who, bar, stop(60))).path("fixed_amount_cent").asLong()).isZero();
            assertThat(ok(list(who, bar)).at("/items/0/fixed_amount_cent").asLong()).isZero();
        }
    }

    /** 第 1091 条 1091-R10（BSM:1063「取消按时限退还或没收（业务参数，按项目可配，须同时配置上下限）」；规矩 112）：定金、免费取消时限和两组上下限都要填齐，值要在上下限内。 */
    @Test
    void amountAndFreeCancelWindowMustSitInsideFilledBounds() throws Exception {
        RequestPostProcessor manager = web.staff("usr_dep_bound_" + s, "staff", project, bar, "bar.deposit_rule.manage", "bar.reservation.view");
        for (String field : List.of("min_deposit_value", "max_deposit_value", "cancel_free_before_minutes", "min_cancel_free_minutes",
                "max_cancel_free_minutes")) {
            rejected(create(manager, bar, rule(java.util.Collections.singletonMap(field, null))), 400, "VALIDATION_FAILED");
        }
        for (Map<String, Object> wrong : List.<Map<String, Object>>of(
                Map.of("min_deposit_value", 50_000, "max_deposit_value", 5_000), Map.of("min_deposit_value", -1),
                Map.of("fixed_amount_cent", 4_999), Map.of("fixed_amount_cent", 50_001),
                Map.of("min_cancel_free_minutes", 240, "max_cancel_free_minutes", 30), Map.of("min_cancel_free_minutes", -1),
                Map.of("cancel_free_before_minutes", 29), Map.of("cancel_free_before_minutes", 241),
                Map.of("mode", "min_consumption_ratio", "ratio_bps", 4_999))) {
            rejected(create(manager, bar, rule(wrong)), 400, "VALIDATION_FAILED");
        }
        assertThat(ok(list(manager, bar)).path("items")).isEmpty();

        ok(create(manager, bar, rule(Map.of())));
        JsonNode saved = ok(list(manager, bar)).at("/items/0");
        assertThat(saved.path("min_deposit_value").asLong()).isEqualTo(5_000);
        assertThat(saved.path("max_deposit_value").asLong()).isEqualTo(50_000);
        assertThat(saved.path("min_cancel_free_minutes").asInt()).isEqualTo(30);
        assertThat(saved.path("max_cancel_free_minutes").asInt()).isEqualTo(240);

        // 免费取消时限只取全店规则的，台型规则不填。
        JsonNode vip = ok(create(manager, bar, Map.of("scope_type", "table_type", "scope_id", "vip", "mode", "fixed", "fixed_amount_cent", 30_000,
                "min_deposit_value", 5_000, "max_deposit_value", 50_000)));
        assertThat(vip.path("max_deposit_value").asLong()).isEqualTo(50_000);
        assertThat(vip.path("min_cancel_free_minutes").isNull()).isTrue();
    }

    @Test
    void anotherShopOrProjectCanNeitherReadNorSetTheRules() throws Exception {
        String otherBar = "dep_bar_o_" + s;
        String otherProject = "dep_prj_o_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                otherProject, "另一综合体" + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,?,'bar',?,'active',now(),now())",
                otherBar, "另一酒吧" + s, project);
        String[] codes = {"bar.deposit_rule.manage", "bar.reservation.view"};
        RequestPostProcessor shop = web.staff("usr_dep_shop_" + s, "staff", project, otherBar, codes);
        RequestPostProcessor elsewhere = web.staff("usr_dep_else_" + s, "staff", otherProject, null, codes);
        RequestPostProcessor viewer = web.staff("usr_dep_view_" + s, "staff", project, bar, "bar.reservation.view");
        Map<String, Object> rule = rule(Map.of());

        rejected(create(shop, bar, rule), 403, "CROSS_MERCHANT_FORBIDDEN");
        rejected(create(elsewhere, bar, rule), 403, "CROSS_PROJECT_FORBIDDEN");
        rejected(create(viewer, bar, rule), 403, "PERMISSION_DENIED");
        rejected(list(shop, bar), 403, "CROSS_MERCHANT_FORBIDDEN");
        rejected(list(elsewhere, bar), 403, "CROSS_PROJECT_FORBIDDEN");
        assertThat(ok(list(viewer, bar)).path("items")).isEmpty();
    }

    /** 填齐的全店规则：定金 100 元、50～500 元，免费取消 60 分钟、30～240 分钟；change 改其中几项（空＝没填）。 */
    private static Map<String, Object> rule(Map<String, Object> change) {
        Map<String, Object> rule = new java.util.HashMap<>(Map.of("mode", "fixed", "fixed_amount_cent", 10_000,
                "min_deposit_value", 5_000, "max_deposit_value", 50_000, "cancel_free_before_minutes", 60,
                "min_cancel_free_minutes", 30, "max_cancel_free_minutes", 240));
        rule.putAll(change);
        return rule;
    }

    private static Map<String, Object> stop(int minutes) {
        return Map.of("mode", "fixed", "fixed_amount_cent", 0, "cancel_free_before_minutes", minutes,
                "min_cancel_free_minutes", 30, "max_cancel_free_minutes", 240);
    }

    private MockHttpServletResponse create(RequestPostProcessor who, String barId, Map<String, Object> rule) throws Exception {
        Map<String, Object> body = new java.util.HashMap<>(rule);
        body.put("idempotency_key", key("rule"));
        body.put("bar_id", barId);
        return send(who, "/api/v1/bar/deposit-rules", body);
    }

    private MockHttpServletResponse list(RequestPostProcessor who, String barId) throws Exception {
        return mockMvc.perform(get("/api/v1/bar/deposit-rules").queryParam("bar_id", barId).with(who)).andReturn().getResponse();
    }
}
