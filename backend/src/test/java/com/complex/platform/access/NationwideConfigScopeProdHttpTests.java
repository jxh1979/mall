package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1135 条 1135-R6（PGM:659「所有业务数据默认按项目隔离……只有项目之上的获授权岗位才可以跨项目汇总」；PGM:740「开关优先级：全局 > 综合体 > 商户……」；
 * PGM:625「工作手机预装软件清单和网站白名单由后台维护」）：经营参数、终端能力开关、灰度试点、工作手机两张清单，全国一份的须有全部项目范围，
 * 按综合体或商户的须够得着那个综合体。prod 档真实网页登录，夹具随事务回滚。
 */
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
class NationwideConfigScopeProdHttpTests {

    private static final String ANALYTICS = "/api/v1/analytics/";
    private static final String TERMINALS = "/api/v1/terminals/";
    private static final String NATIONWIDE = "PLATFORM_SCOPE_REQUIRED";
    private static final String OTHER_PROJECT = "CROSS_PROJECT_FORBIDDEN";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String a = "ncs_a_" + s;
    private final String b = "ncs_b_" + s;
    private RequestPostProcessor local;
    private RequestPostProcessor wide;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String project : List.of(a, b)) {
            String name = project.equals(a) ? "全国配置甲" : "全国配置乙";
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    project, name + "综合体" + s);
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar(project), name + "酒吧" + s, project);
        }
        jdbc.update("INSERT INTO terminal_capability_canary_rollouts (id, terminal_type, capability_code, active, reason)"
                + " VALUES (?, 'kiosk', ?, TRUE, '灰度试点开始')", "ncs_ro_" + s, "ncs_seed_" + s);
        jdbc.update("INSERT INTO terminal_capability_canary_targets (id, rollout_id, target_type, target_id, reason)"
                + " VALUES (?, ?, 'project', ?, '先试甲综合体')", "ncs_tg_" + s, "ncs_ro_" + s, a);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        String[] permissions = {"analytics.operating_params.manage", "terminal.switch.manage", "mdm.policy.manage"};
        local = web.staff("usr_ncs_a_" + s, "staff", a, null, permissions);
        wide = web.staff("usr_ncs_w_" + s, "staff", a, null, permissions);
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_usr_ncs_w_" + s);
    }

    /** 全国一份的写口：只管本综合体的持码人 403、库里的数不变；勾了「可以查看全部项目」的能改。修前只核权限码加平台域，第一个断言即红。 */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "节假日日历|POST|/api/v1/analytics/holiday-calendar"
                    + "|\"holiday_name\":\"范围节{s}\",\"holiday_year\":2041,\"start_date\":\"2041-05-01\",\"end_date\":\"2041-05-03\""
                    + "|SELECT end_date::text FROM holiday_calendar WHERE holiday_name = '范围节{s}'",
            "异常灵敏度|POST|/api/v1/analytics/anomaly-config"
                    + "|\"surge_pct\":0.31,\"high_pct\":0.71,\"min_pct\":0.11,\"max_pct\":0.91,\"enabled\":true"
                    + "|SELECT surge_pct::text FROM analytics_anomaly_config",
            "AI 阈值|POST|/api/v1/analytics/ai-thresholds"
                    + "|\"local_llm_min_confidence\":0.37,\"benchmark_deviation\":0.23"
                    + "|SELECT local_llm_min_confidence::text FROM analytics_ai_thresholds",
            "默认收入归属规则|POST|/api/v1/analytics/revenue-attribution-rules"
                    + "|\"id\":\"ncs{s}\",\"rule_scope\":\"default\",\"revenue_source\":\"thirdparty\",\"attribution_mode\":\"share_bps\",\"share_bps\":4321,"
                    + "\"refund_attribution\":\"net_deduct\",\"status\":\"active\""
                    + "|SELECT share_bps::text FROM merchant_revenue_attribution_rules WHERE rule_scope = 'default' AND revenue_source = 'thirdparty' AND is_draft",
            "终端能力开关|PUT|/api/v1/terminals/capability-switches/ncs_sw_{s}"
                    + "|\"enabled\":true,\"terminal_type\":\"kiosk\",\"capability_code\":\"ticketing\",\"scope_id\":\"NCS-{s}\""
                    + "|SELECT enabled::text FROM terminal_capability_switches WHERE id = 'ncs_sw_{s}'",
            "结束灰度试点|PUT|/api/v1/terminals/canary-rollouts"
                    + "|\"terminal_type\":\"kiosk\",\"capability_code\":\"ncs_seed_{s}\",\"active\":false,\"reason\":\"灰度试点结束\""
                    + "|SELECT active::text FROM terminal_capability_canary_rollouts WHERE id = 'ncs_ro_{s}'",
            "加试点对象|POST|/api/v1/terminals/canary-rollouts/ncs_ro_{s}/targets"
                    + "|\"target_type\":\"project\",\"target_id\":\"ncs_b_{s}\",\"reason\":\"再试乙综合体\""
                    + "|SELECT count(*)::text FROM terminal_capability_canary_targets WHERE rollout_id = 'ncs_ro_{s}'",
            "移出试点对象|POST|/api/v1/terminals/canary-targets/ncs_tg_{s}/archive"
                    + "|\"reason\":\"试点结束\""
                    + "|SELECT (archived_at IS NULL)::text FROM terminal_capability_canary_targets WHERE id = 'ncs_tg_{s}'",
            "全国预装软件|PUT|/api/v1/terminals/mdm/app-whitelist/ncs_app_{s}"
                    + "|\"package_name\":\"cn.example.ncs{s}\",\"enabled\":true"
                    + "|SELECT scope_type FROM mdm_app_whitelist WHERE id = 'ncs_app_{s}'",
            "某机型的网站|PUT|/api/v1/terminals/mdm/site-whitelist/ncs_site_{s}"
                    + "|\"domain\":\"ncs{s}.example.com\",\"scope_type\":\"device_model\",\"scope_id\":\"NCS-1\",\"enabled\":true"
                    + "|SELECT scope_type FROM mdm_site_whitelist WHERE id = 'ncs_site_{s}'"})
    void nationwideWritesNeedAllProjects(String what, String method, String path, String body, String stored) throws Exception {
        List<String> before = stored(stored);
        assertRefused(what, send(local, method, path, key(), body), NATIONWIDE);
        assertThat(stored(stored)).as(what + "没变").isEqualTo(before);
        assertOk(what, send(wide, method, path, key(), body));
        assertThat(stored(stored)).as(what + "已改").isNotEqualTo(before);
    }

    /** 按网址抓取节假日也写全国那份：只管本综合体的 403，有全部项目范围的走到网址核对（用不受信的域名，不真去抓）。 */
    @Test
    void fetchingHolidaysNeedsAllProjects() throws Exception {
        String body = "\"url\":\"https://holidays.example.com/2041.json\"";
        assertRefused("抓取节假日", send(local, "POST", ANALYTICS + "holiday-calendar/fetch", key(), body), NATIONWIDE);
        MvcResult reached = send(wide, "POST", ANALYTICS + "holiday-calendar/fetch", key(), body);
        assertThat(reached.getResponse().getStatus()).as(text(reached)).isEqualTo(400);
    }

    /** 经营面积按所填综合体、商户收入归属规则按商户所属综合体：本家的能改，别家的 403 且没落库；有全部项目范围的都能改。 */
    @Test
    void operatingAreaAndMerchantAttributionFollowTheProject() throws Exception {
        for (String project : List.of(a, b)) {
            String area = "\"project_id\":\"" + project + "\",\"operating_area_sqm\":1234.5";
            String rule = "\"id\":\"ncs" + s + "\",\"rule_scope\":\"merchant\",\"merchant_id\":\"" + bar(project)
                    + "\",\"revenue_source\":\"bar\",\"attribution_mode\":\"exclude\",\"refund_attribution\":\"ignore\",\"status\":\"active\"";
            String areaStored = "SELECT operating_area_sqm::text FROM complex_operating_params WHERE project_id = '" + project + "'";
            String ruleStored = "SELECT attribution_mode FROM merchant_revenue_attribution_rules WHERE merchant_id = '" + bar(project) + "'";
            if (project.equals(b)) {
                assertRefused("乙的经营面积", send(local, "POST", ANALYTICS + "operating-params", key(), area), OTHER_PROJECT);
                assertRefused("乙酒吧的归属规则", send(local, "POST", ANALYTICS + "revenue-attribution-rules", key(), rule), OTHER_PROJECT);
                assertThat(stored(areaStored)).isEmpty();
                assertThat(stored(ruleStored)).isEmpty();
            }
            RequestPostProcessor who = project.equals(a) ? local : wide;
            assertOk("经营面积", send(who, "POST", ANALYTICS + "operating-params", key(), area));
            assertOk("归属规则", send(who, "POST", ANALYTICS + "revenue-attribution-rules", key(), rule));
            assertThat(stored(areaStored)).containsExactly("1234.50");
            assertThat(stored(ruleStored)).containsExactly("exclude");
        }
    }

    /**
     * 工作手机两张清单：适用本综合体的行本家能建能改；全国行、乙的行改成本家的 403，本家行改成全国的、改给乙的也 403，行都不变；
     * 乙的行存成功后，只管甲的人拿同一请求编号重放仍 403；拒绝留失败痕迹。
     */
    @ParameterizedTest
    @CsvSource({"app-whitelist, mdm_app_whitelist, package_name, mdm.app_whitelist.change_failed",
            "site-whitelist, mdm_site_whitelist, domain, mdm.site_whitelist.change_failed"})
    void whitelistRowsFollowBothTheStoredAndTheRequestedScope(String path, String table, String column, String failed) throws Exception {
        String own = "ncs_wl_a_" + s;
        String other = "ncs_wl_b_" + s;
        String nationwide = "ncs_wl_n_" + s;
        assertOk("本家建", send(local, "PUT", mdm(path, own), key(), row(column, own, "project", a)));
        assertOk("本家改", send(local, "PUT", mdm(path, own), key(), row(column, own, "project", a) + ",\"enabled\":false"));
        String otherKey = key();
        assertOk("乙的行", send(wide, "PUT", mdm(path, other), otherKey, row(column, other, "project", b)));
        assertOk("全国行", send(wide, "PUT", mdm(path, nationwide), key(), row(column, nationwide, "global", "global")));

        String scopes = "SELECT id || '|' || scope_type || '|' || scope_id || '|' || enabled FROM " + table + " WHERE id LIKE 'ncs_wl_%{s}' ORDER BY id";
        List<String> before = stored(scopes);
        assertThat(before).containsExactly(own + "|project|" + a + "|false", other + "|project|" + b + "|true", nationwide + "|global|global|true");
        String key = key();
        assertRefused("全国行改成本家的", send(local, "PUT", mdm(path, nationwide), key, row(column, nationwide, "project", a)), NATIONWIDE);
        assertRefused("乙的行改成本家的", send(local, "PUT", mdm(path, other), key(), row(column, other, "project", a)), OTHER_PROJECT);
        assertRefused("本家行改成全国的", send(local, "PUT", mdm(path, own), key(), row(column, own, "global", "global")), NATIONWIDE);
        assertRefused("本家行改给乙", send(local, "PUT", mdm(path, own), key(), row(column, own, "project", b)), OTHER_PROJECT);
        assertRefused("重放乙的请求", send(local, "PUT", mdm(path, other), otherKey, row(column, other, "project", b)), OTHER_PROJECT);
        assertThat(stored(scopes)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT metadata->>'error_code' FROM audit_events WHERE event_name = ? AND idempotency_key = ?",
                String.class, failed, key)).as("失败留痕").containsExactly(NATIONWIDE);
    }

    private static String bar(String project) {
        return project + "_bar";
    }

    private static String mdm(String path, String id) {
        return TERMINALS + "mdm/" + path + "/" + id;
    }

    private static String row(String column, String id, String scopeType, String scopeId) {
        return "\"" + column + "\":\"cn.example." + id + "\",\"scope_type\":\"" + scopeType + "\",\"scope_id\":\"" + scopeId + "\"";
    }

    private List<String> stored(String sql) {
        return jdbc.queryForList(sql.replace("{s}", s), String.class);
    }

    private String key() {
        return "ncs-" + (++seq) + "-" + s;
    }

    private MvcResult send(RequestPostProcessor who, String method, String path, String key, String fields) throws Exception {
        String body = "{\"idempotency_key\":\"" + key + "\"," + fields.replace("{s}", s) + "}";
        return mockMvc.perform(request(HttpMethod.valueOf(method), path.replace("{s}", s)).with(who)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private void assertOk(String what, MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(what + "：" + text(result)).isEqualTo(200);
    }

    private void assertRefused(String what, MvcResult result, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(what + "：" + text(result)).isEqualTo(403);
        JsonNode body = json.readTree(text(result));
        assertThat(body.path("detail_code").asText()).as(what + "：" + text(result)).isEqualTo(code);
        assertThat(body.path("message").asText()).contains(NATIONWIDE.equals(code) ? "要有全部项目范围的授权" : "所选项目不在本权限可触及的项目范围内");
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
