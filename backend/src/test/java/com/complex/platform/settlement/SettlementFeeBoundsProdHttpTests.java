package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.stream.StreamSupport;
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

/**
 * 第 1100 条 1100-R4、1100-R5（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」；BSM:749「不得减免」；BSM:755「两种逐票计费方式互斥」；
 * 规矩 111、112）：通路费、销售渠道费、门票综合服务费连同下限、上限一起存草案、一起转正，单位跟计费方式走。prod 档真实网页登录、真实接口。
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
class SettlementFeeBoundsProdHttpTests {

    private static final String BASE = "/api/v1/settlement/config/";
    private static final String CHANNEL = "channel-fee";
    private static final String SERVICE = "comprehensive-service-fee";
    private static final String ROUTE = "\"fee_layer\": \"route\", \"channel\": \"wechat\", \"fee_bps\": 60";
    private static final String SALES_FIXED = "\"fee_layer\": \"sales\", \"channel\": \"meituan\", \"fee_bps\": 0, \"fixed_amount_cent\": 12000";
    private static final String SERVICE_RATE = "\"fee_bps\": 500";
    private static final String SERVICE_FIXED = "\"fee_bps\": 0, \"fixed_amount_cent\": 12000";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BusinessDayResolver days;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_1100_" + s;
    private RequestPostProcessor drafter;
    private RequestPostProcessor reviewer;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "费用上下限综合体" + s);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        drafter = web.staff("usr_1100_a_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        reviewer = web.staff("usr_1100_b_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        // 1135-R2：全国通用的配置要有全部项目范围，两人的角色勾「可以查看全部项目」。
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id IN (?, ?)", "role_usr_1100_a_" + s, "role_usr_1100_b_" + s);
    }

    /** 漏填、越界都 400；通路费与指明渠道的销售渠道费下限不能是 0。修前不看上下限、一律 200：状态断言即红。 */
    @Test
    void channelFeeWithoutBoundsOrOutsideThemIsRejected() throws Exception {
        String route = "通路费率（万分比）、下限、上限须同时填写，满足 1 ≤ 下限 ≤ 取值 ≤ 上限 ≤ 10000";
        rejected(CHANNEL, ROUTE, null, null, route);
        rejected(CHANNEL, ROUTE, 40, null, route);
        rejected(CHANNEL, ROUTE, 0, 80, route);
        rejected(CHANNEL, ROUTE, 40, 50, route);
        rejected(CHANNEL, ROUTE, 40, 10001, route);
        String fixed = "每张票固定金额（分）、下限、上限须同时填写，满足 1 ≤ 下限 ≤ 取值 ≤ 上限";
        rejected(CHANNEL, SALES_FIXED, null, null, fixed);
        rejected(CHANNEL, SALES_FIXED, 0, 20000, fixed);
        rejected(CHANNEL, SALES_FIXED, 100, 11999, fixed);
    }

    /**
     * 通路费 0.6%（上下限 0.4%～0.8%）：草案摘要写明上下限、留痕带上，他人转正后生效行仍带；每张票固定 120 元的上限可超过一万分；第三方通用行可填 0。
     * 修前两列一直是空：断言即红。
     */
    @Test
    void approvedChannelFeeKeepsItsBounds() throws Exception {
        String route = saved(CHANNEL, ROUTE, project, 40, 80);
        assertThat(summary(route)).contains("费率 60bps（下限 40，上限 80）");
        assertThat(jdbc.queryForObject("SELECT metadata->>'min_fee_value' || '～' || (metadata->>'max_fee_value') FROM audit_events"
                + " WHERE event_name = 'settlement.config.channel_fee_configs.updated' AND business_id = ?", String.class, route)).isEqualTo("40～80");
        activate("channel_fee", route);
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft || '|' || min_fee_value || '|' || max_fee_value FROM channel_fee_configs"
                + " WHERE id = ?", String.class, route)).isEqualTo("active|false|40|80");

        assertThat(summary(saved(CHANNEL, SALES_FIXED, project, 1, 20000))).contains("每张票固定 12000分（下限 1，上限 20000）");
        saved(CHANNEL, "\"fee_layer\": \"sales\", \"fee_bps\": 0", project, 0, 0);
    }

    /** 比例与固定额两种计费方式各自漏填、越界都 400。修前一律 200：状态断言即红。 */
    @Test
    void serviceFeeWithoutBoundsOrOutsideThemIsRejected() throws Exception {
        String rate = "综合服务费率（万分比）、下限、上限须同时填写，满足 0 ≤ 下限 ≤ 取值 ≤ 上限 ≤ 10000";
        rejected(SERVICE, SERVICE_RATE, null, null, rate);
        rejected(SERVICE, SERVICE_RATE, 501, 800, rate);
        rejected(SERVICE, SERVICE_RATE, 0, 10001, rate);
        String fixed = "综合服务费固定额（分）、下限、上限须同时填写，满足 0 ≤ 下限 ≤ 取值 ≤ 上限";
        rejected(SERVICE, SERVICE_FIXED, null, null, fixed);
        rejected(SERVICE, SERVICE_FIXED, 0, 11999, fixed);
        saved(SERVICE, SERVICE_FIXED, project, 0, 20000);
    }

    /**
     * 出厂的平台默认没填过上下限，概览写「（上下限未配置）」；财务照原比例连同上下限重存、他人转正后，概览当前值带出上下限，固定额的按分写。
     * 修前概览只有费用、不带上下限：断言即红。
     */
    @Test
    void overviewShowsPlatformServiceFeeBounds() throws Exception {
        String platform = "project_id IS NULL AND merchant_id IS NULL AND ticket_type_id IS NULL AND status = 'active' AND NOT is_draft";
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 700, fixed_amount_cent = NULL, min_fee_value = NULL, max_fee_value = NULL WHERE "
                + platform);
        assertThat(currentServiceFee()).isEqualTo("700 万分比（上下限未配置）");

        String draft = saved(SERVICE, "\"fee_bps\": 700", null, 300, 900);
        assertThat(summary(draft)).contains("费=700bps（下限 300，上限 900）");
        activate("comprehensive_service_fee", draft);
        assertThat(currentServiceFee()).isEqualTo("700 万分比（下限 300 万分比～上限 900 万分比）");

        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 0, fixed_amount_cent = 500 WHERE " + platform);
        assertThat(currentServiceFee()).isEqualTo("固定额 500 分（下限 300 分～上限 900 分）");
    }

    private void rejected(String endpoint, String fee, Integer min, Integer max, String message) throws Exception {
        String text = save(endpoint, fee, project, min, max).andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(json.readTree(text).path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(json.readTree(text).path("message").asText()).isEqualTo(message);
    }

    private String saved(String endpoint, String fee, String scope, int min, int max) throws Exception {
        return data(save(endpoint, fee, scope, min, max)).path("draft_id").asText();
    }

    /** 结算配置页「改」→ 保存草案的请求体；项目为空＝平台默认，生效起始日期填今天，没填的上下限不带键。 */
    private ResultActions save(String endpoint, String fee, String scope, Integer min, Integer max) throws Exception {
        LocalDate today = days.businessDate(scope, null, Instant.now());
        return mockMvc.perform(post(BASE + endpoint).with(drafter).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"b1100-" + (++seq) + "-" + s + "\", " + fee + (scope == null ? "" : ", \"project_id\": \"" + scope + "\"")
                        + (min == null ? "" : ", \"min_fee_value\": " + min) + (max == null ? "" : ", \"max_fee_value\": " + max)
                        + ", \"effective_from\": \"" + today + "\"}"));
    }

    private void activate(String configType, String draft) throws Exception {
        data(mockMvc.perform(post(BASE + configType + "/" + draft + "/activate").with(reviewer)));
    }

    private String summary(String draft) throws Exception {
        return pick(overview().path("pending_drafts"), "id", draft).path("summary").asText();
    }

    private String currentServiceFee() throws Exception {
        return pick(overview().path("platform_defaults"), "key", "comprehensive_service_fee").path("value").asText();
    }

    private JsonNode overview() throws Exception {
        return data(mockMvc.perform(get(BASE + "overview").with(reviewer)));
    }

    private static JsonNode pick(JsonNode rows, String field, String value) {
        return StreamSupport.stream(rows.spliterator(), false).filter(row -> value.equals(row.path(field).asText())).findFirst().orElseThrow();
    }

    private JsonNode data(ResultActions sent) throws Exception {
        String text = sent.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(sent.andReturn().getResponse().getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
