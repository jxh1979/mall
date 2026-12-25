package com.complex.platform.settlement;

// 文件版本：V0.09

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CB 段第 394 条 394-R1（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 71）：结算配置中心各转正、
 * 下线与审批闸对最高权限本人起草或提交的放行——单行配置草案转正、生效配置下线、通票分账方案转正、短期经营激励审批、付账日规则审批、收入归因规则转正；
 * 普通结算配置管理人员仍不能自审。394-R2（ENUM:164「调整须最高权限审批并留痕」；BSM:576 同句）：最高权限本人提交的高价值判定阈值提交即批准、
 * 不进最高权限复核单，按生效起始日期生效。结算配置页真实请求（蛇形键）与真实授权链，夹具随测试事务回滚。
 * 第十八批 FS 段第 600 条（BSM:576 同句；第十八批裁决 74「最高权限本人提交即生效」）：各类草案、激励申请与付账日规则由最高权限本人提交即转正（批准），
 * 不用再点一次。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SettlementConfigMasterSelfApproval394Tests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String PAY_DAYS = "/api/v1/settlement/internal-pay-days";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementConfigScheduledActivationService activation;
    @Autowired private JdbcSettlementConfigWriteRepository configs;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_c394_" + s;
    private final String bar = "bar_c394_" + s;
    private RequestPostProcessor staff;
    private int seq;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '最高权限本人转正综合体', 'active', now(), now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "最高权限本人转正酒吧" + s, project);
        staff = new StaffRequestFixture(jdbc).staff("usr_c394_" + s, "staff", project, null,
                "settlement.config.manage", "settlement.config.view");
        // 1135-R3：通票分账钱路全国通用，起草要有全部项目范围，角色勾「可以查看全部项目」。
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_usr_c394_" + s);
    }

    /** ① 最高权限本人提交渠道费用（通路费）草案即批准、待生效，各留一条转正痕迹。第 600 条修复前仍是待复核草案，断言红。 */
    @Test
    void masterChannelFeeDraftIsApprovedOnSave() throws Exception {
        saveRouteFee(master());
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM channel_fee_configs WHERE project_id = ?", String.class, project))
                .isEqualTo("scheduled|false");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events e JOIN channel_fee_configs c ON c.id = e.business_id"
                + " WHERE c.project_id = ? AND e.event_name = 'settlement.config.draft.activated'", Integer.class, project)).isEqualTo(1);
    }

    /** ② 普通结算配置管理人员本人起草的草案仍不能本人转正（403 SELF_ACTIVATION_FORBIDDEN）。 */
    @Test
    void nonMasterStillCannotActivateOwnDraft() throws Exception {
        String draft = routeFeeDraft(staff);
        activate("channel_fee", draft, staff).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SELF_ACTIVATION_FORBIDDEN"));
    }

    /** ③ 最高权限本人提交即批准、到日生效的卡座提成商户特例，本人下线得 200（下线闸比的是该生效行最后更新人＝批准人）。 */
    @Test
    void masterArchivesOwnCommissionRate() throws Exception {
        jdbc.update("INSERT INTO bar_commission_notice_periods(id,merchant_id,project_id,notice_days,min_days,max_days,effective_from,updated_by)"
                + " VALUES(?,?,?,1,1,5,DATE '2020-01-01','fixture')", "notice_" + bar, bar, project);
        LocalDate barTomorrow = businessDays.merchantBusinessDate(project, bar, Instant.now()).plusDays(1);
        postJson(BASE + "/commission-rate", master(), """
                {"idempotency_key": "%s", "project_id": "%s", "merchant_id": "%s", "role_type": "sales", "rate_bp": 2000,
                 "min_rate_bp": 0, "max_rate_bp": 10000, "effective_from": "%s"}""".formatted(key(), project, bar, barTomorrow)).andExpect(status().isOk());
        String draft = jdbc.queryForObject("SELECT id FROM bar_commission_rate_configs WHERE project_id = ? AND merchant_id = ?",
                String.class, project, bar);
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM bar_commission_rate_configs WHERE id = ?", String.class, draft))
                .isEqualTo("scheduled|false");
        activation.activateDue(Instant.now().plus(Duration.ofDays(1)));
        assertThat(jdbc.queryForObject("SELECT status || '|' || updated_by FROM bar_commission_rate_configs WHERE id = ?", String.class, draft))
                .isEqualTo("active|" + SessionIssuer.MASTER_USER_ID);

        postJson(BASE + "/commission_rate/" + draft + "/archive", master(), """
                {"idempotency_key": "%s", "archive_reason": "商户合同改签，特例作废"}""".formatted(key())).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM bar_commission_rate_configs WHERE id = ?", String.class, draft))
                .isEqualTo("active");
        activation.activateDue(Instant.now().plus(Duration.ofDays(2)));
        assertThat(jdbc.queryForObject("SELECT status FROM bar_commission_rate_configs WHERE id = ?", String.class, draft))
                .isEqualTo("inactive");
    }

    /** ④ 最高权限本人提交的通票分账方案草案试算通过即转正、发出通告（试算不过的留草案见 PassPoolOverflowGateProdTests ⑩）。 */
    @Test
    void masterDistributionSchemeIsActivatedOnSave() throws Exception {
        String version = schemeDraft(master());
        assertThat(jdbc.queryForObject("SELECT status || '|' || approved_by FROM ticket_distribution_scheme_versions WHERE id = ?", String.class,
                version)).isEqualTo("notified|" + SessionIssuer.MASTER_USER_ID);
    }

    /** ⑤ 最高权限本人提交短期经营激励申请即批准。 */
    @Test
    void masterIncentiveApplicationIsApprovedOnSubmit() throws Exception {
        postJson(BASE + "/distribution-scheme/" + schemeDraft(staff) + "/incentive-applications", master(), """
                {"idempotency_key": "%s", "reason": "第一段合计高于池金额的短期激励", "term_value": 1, "term_unit": "month"}"""
                .formatted(key())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved"))
                .andExpect(jsonPath("$.data.decided_by").value(SessionIssuer.MASTER_USER_ID));
    }

    /** ⑥ 最高权限本人提交钱路指派规则即批准；普通人提交、本人审批仍 403 SELF_APPROVAL_FORBIDDEN。 */
    @Test
    void masterPayDayRuleIsApprovedOnSubmit() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2041, 1, 1), LocalDate.of(2041, 4, 30));
        postJson(PAY_DAYS + "/rules", master(), routeRule()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved"));

        String own = read(postJson(PAY_DAYS + "/rules", staff, routeRule()).andExpect(status().isOk())).path("data").path("id").asText();
        postJson(PAY_DAYS + "/rules/" + own + "/decision", staff, """
                {"idempotency_key": "%s", "decision": "approve"}""".formatted(key()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SELF_APPROVAL_FORBIDDEN"));
    }

    /** ⑦ 最高权限本人在经营参数页提交收入归因规则即转正；只登记不启用（inactive）的照旧只存不转正。 */
    @Test
    void masterAttributionRuleIsActivatedOnSave() throws Exception {
        JsonNode saved = read(postJson("/api/v1/analytics/revenue-attribution-rules", master(), attributionRule("active"))
                .andExpect(status().isOk())).path("data");
        assertThat(saved.path("is_draft").asBoolean(true)).isFalse();
        assertThat(attributionIsDraft(saved)).isFalse();
        JsonNode inactive = read(postJson("/api/v1/analytics/revenue-attribution-rules", master(), attributionRule("inactive"))
                .andExpect(status().isOk())).path("data");
        assertThat(attributionIsDraft(inactive)).isTrue();
    }

    /** ⑧ 其余各类草案由最高权限本人提交同样即批准：待复核草案队列里不多出他本人的草案，每类各留一条转正痕迹。 */
    @Test
    void masterOtherConfigDraftsAreApprovedOnSave() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        String from = "\"effective_from\": \"" + businessDays.businessDate(null, null, Instant.now()).plusDays(2) + "\"";
        String[][] saves = {
                {BASE + "/distribution-method", "\"project_id\": \"" + project + "\", \"method_type\": \"by_rank_tier\","
                        + " \"special_approval_term_value\": 3, \"special_approval_term_unit\": \"month\", \"special_approval_term_min_value\": 1,"
                        + " \"special_approval_term_max_value\": 6, " + from},
                {BASE + "/merchant-rate", "\"project_id\": \"" + project + "\", \"merchant_id\": \"" + bar + "\", \"per_guest_cent\": 1000"},
                {BASE + "/comprehensive-service-fee", "\"project_id\": \"" + project + "\", \"fee_bps\": 500, \"min_fee_value\": 1, \"max_fee_value\": 10000, " + from},
                {BASE + "/combo-discount", "\"rounding_tolerance_cent\": 500, \"rounding_tolerance_min_cent\": 0,"
                        + " \"rounding_tolerance_max_cent\": 1000, " + from},
                {BASE + "/commission-notice-period", "\"merchant_id\": \"" + bar + "\", \"notice_days\": 3, \"min_days\": 1, \"max_days\": 5, " + from},
                {BASE + "/pass-gift-cost", "\"project_id\": \"" + project + "\", \"prededuct_mode\": \"by_ticket_amount\","
                        + " \"ticket_gift_amount_cent\": 300, \"ticket_gift_amount_min_cent\": 0, \"ticket_gift_amount_max_cent\": 5000, " + from},
                {BASE + "/rank-tiers", "\"project_id\": \"" + project + "\", \"tiers\": [{\"rank_from\": 1, \"rank_to\": 1, \"share_bps\": 10000}]"},
                {BASE + "/revenue-stream-attribution", "\"project_id\": \"" + project + "\", \"revenue_stream\": \"table_dining\","
                        + " \"beneficiary_kind\": \"per_merchant\", " + from},
                {BASE + "/distribution-scheme/notice-period", "\"period_value\": 2, \"period_unit\": \"month\", \"min_value\": 1, \"max_value\": 3, " + from},
                {PAY_DAYS + "/objection-period", "\"project_id\": \"" + project + "\", \"working_days\": 12, \"min_days\": 5, \"max_days\": 15, " + from},
                {BASE + "/bar-discount-rule", "\"project_id\": \"" + project + "\", \"floor_bps\": 7000, \"min_floor_bps\": 6000, \"max_floor_bps\": 9000,"
                        + " \"position_floors\": {\"store_manager\": 7000, \"owner\": 7000, \"marketing_head\": 7000, \"night_duty_manager\": 7000,"
                        + " \"entertainment_company_head\": 7000, \"project_head_or_above\": 7000}, \"reason_categories\": [\"招待\"], " + from}};
        List<String> pendingBefore = masterPending();
        int activatedBefore = masterActivated();
        for (String[] save : saves) {
            postJson(save[0], master(), "{\"idempotency_key\": \"" + key() + "\", " + save[1] + "}").andExpect(status().isOk());
        }
        assertThat(masterPending()).as("待复核草案队列里最高权限本人的草案").isSubsetOf(pendingBefore);
        assertThat(masterActivated() - activatedBefore).isEqualTo(saves.length);
    }

    /** ⑨ 最高权限本人提交营业额抽成规则即转正，成为该合同的生效规则；同一请求重放照旧返回同一条。 */
    @Test
    void masterTurnoverRentRuleIsActivatedOnSave() throws Exception {
        String body = """
                {"idempotency_key": "%s", "contract_id": "ct_c394_%s", "merchant_id": "%s", "rule_name": "最高权限本人定的抽成",
                 "min_amount_cent": 0, "min_amount_min_cent": 0, "min_amount_max_cent": 0, "rate_bps_min": 0, "rate_bps_max": 10000,
                 "effective_from": "2041-01-01", "tiers": [{"rate_bps": 1000}]}""".formatted(key(), s, bar);
        String rule = read(postJson("/api/v1/finance/turnover-rent/rules", master(), body).andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM turnover_rent_rules WHERE id = ?", String.class, rule))
                .isEqualTo("active|false");
        postJson("/api/v1/finance/turnover-rent/rules", master(), body).andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(rule));
    }

    /**
     * 394-R2：最高权限本人提交高价值判定阈值即批准——不进最高权限复核单，该版待生效（按生效起始日期生效），留痕带 master_self_initiated。
     * 修复前提交即进最高权限复核单（发起人又不能复核自己，只能转给别人审批），断言红。
     */
    @Test
    void masterHighValueThresholdNeedsNoReview() throws Exception {
        LocalDate tomorrow = businessDays.businessDate(null, null, Instant.now()).plusDays(1);
        postJson(BASE + "/high-value-threshold", master(), """
                {"idempotency_key": "%s", "high_value_threshold_cent": 612345, "high_value_threshold_min_cent": 100000,
                 "high_value_threshold_max_cent": 1000000, "reason": "最高权限本人按近一年到货价调整", "effective_from": "%s"}"""
                .formatted(key(), tomorrow)).andExpect(status().isOk());
        String id = jdbc.queryForObject("SELECT id FROM high_value_thresholds WHERE updated_by = ? AND high_value_threshold_cent = 612345",
                String.class, SessionIssuer.MASTER_USER_ID);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id = ?", Integer.class, id))
                .as("最高权限本人提交不进最高权限复核单").isZero();
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM high_value_thresholds WHERE id = ?", String.class, id))
                .isEqualTo("scheduled|false");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.draft.activated'"
                + " AND business_id = ? AND metadata->>'master_self_initiated' = 'true'", Integer.class, id)).isEqualTo(1);
    }

    // ---------- helpers ----------

    private List<String> masterPending() {
        return configs.listPendingConfigDrafts().stream().filter(d -> SessionIssuer.MASTER_USER_ID.equals(d.updatedBy()))
                .map(d -> d.configGroup() + ":" + d.id()).toList();
    }

    private int masterActivated() {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.draft.activated' AND actor_id = ?",
                Integer.class, SessionIssuer.MASTER_USER_ID);
    }

    private String attributionRule(String ruleStatus) {
        return """
                {"idempotency_key": "%s", "id": "mrar_c394_%s", "rule_scope": "merchant", "merchant_id": "%s", "revenue_source": "ticket",
                 "attribution_mode": "gross", "refund_attribution": "net_deduct", "status": "%s"}""".formatted(key(), s, bar, ruleStatus);
    }

    private boolean attributionIsDraft(JsonNode rule) {
        return jdbc.queryForObject("SELECT is_draft FROM merchant_revenue_attribution_rules WHERE id = ?", Boolean.class, rule.path("id").asText());
    }

    private String routeFeeDraft(RequestPostProcessor who) throws Exception {
        saveRouteFee(who);
        return jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND fee_layer = 'route' AND channel = 'wechat'"
                + " AND is_draft = TRUE AND status = 'active'", String.class, project);
    }

    private void saveRouteFee(RequestPostProcessor who) throws Exception {
        LocalDate tomorrow = businessDays.businessDate(project, null, Instant.now()).plusDays(1);
        postJson(BASE + "/channel-fee", who, """
                {"idempotency_key": "%s", "project_id": "%s", "fee_layer": "route", "channel": "wechat", "fee_bps": 60, "min_fee_value": 1, "max_fee_value": 10000,
                 "effective_from": "%s"}""".formatted(key(), project, tomorrow)).andExpect(status().isOk());
    }

    private String schemeDraft(RequestPostProcessor who) throws Exception {
        return read(postJson(BASE + "/distribution-scheme", who, """
                {"idempotency_key": "%s", "project_id": "%s",
                 "tiers": [{"participant_count": 1, "rank_no": 1, "share_bps": 10000, "min_bps": 9000, "max_bps": 10000}],
                 "first_segment": []}""".formatted(key(), project)).andExpect(status().isOk())).path("data").asText();
    }

    /** 付账日页提交钱路指派规则（蛇形键，照 InternalPayDayJdbcIntegrationTests.submitRouteRuleWithFrontendSnakeCaseBody）。 */
    private String routeRule() {
        return """
                {"idempotency_key": "%s", "kind": "route", "route": "ticket_distribution", "statement_day": 1, "pay_slot": 2,
                 "effective_from": "2041-01-01", "reason": "按工作负荷统一制定"}""".formatted(key());
    }

    private ResultActions activate(String configType, String id, RequestPostProcessor who) throws Exception {
        return mockMvc.perform(post(BASE + "/" + configType + "/" + id + "/activate").with(who));
    }

    private ResultActions postJson(String path, RequestPostProcessor who, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String key() {
        return "c394-" + (++seq) + "-" + s;
    }

    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
