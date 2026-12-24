package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.RefundAuthorizationService.RefundTier;
import com.complex.platform.finance.dto.RefundAuthorityLimitRequest;
import com.complex.platform.settlement.SettlementConfigScheduledActivationService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1136 条 1136-R3（BSM:521「每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」）：退款额度与
 * 自动放行规则存成草案、另一人转正后按日生效；第 1135 条 1135-R5（PGM:659「所有业务数据默认按项目隔离」）：两个写口按请求里的综合体核范围。
 *
 * <p>prod 档真实网页登录、真实角色、蛇形键，退款走财务退款真实接口。夹具随测试事务回滚；预期失败的请求放进保存点发。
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
class RefundAuthorityConfigProdHttpTests {

    private static final String LIMITS = "/api/v1/finance/refund-authority/limits";
    private static final String RULES = "/api/v1/finance/refund-authority/rules";
    private static final String CONFIG = "/api/v1/settlement/config";
    private static final String NATIONWIDE = "退款额度全国通用的那份，要有全部项目范围的授权";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private RefundAuthorizationService refunds;
    @Autowired private RefundAuthorizationController controller;
    @MockitoSpyBean private SettlementConfigScheduledActivationService activation;

    private final ObjectMapper json = new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final String s = String.valueOf(System.nanoTime());
    private final String a = "rac_a_" + s;
    private final String b = "rac_b_" + s;
    private final String bar = "rac_bar_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor clerk;
    private RequestPostProcessor financeA;
    private RequestPostProcessor secondA;
    private LocalDate today;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String id : List.of(a, b)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, (id.equals(a) ? "退款额度甲综合体" : "退款额度乙综合体") + s);
        }
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "退款额度酒吧" + s, a);
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff(user("clerk"), "staff", a, null, "finance.refund.create", "finance.ar_ap.view");
        financeA = finance("a1", a);
        secondA = finance("a2", a);
        today = LocalDate.parse(data(mockMvc.perform(get(CONFIG + "/business-date?project_id=" + a).with(financeA))).path("business_date").asText());
    }

    /**
     * 1136-R3①：员工额度 500 元在用，财务甲提交 5000 元——转正前该员工退 1000 元仍是超额，甲自己转正 403，乙转正后退得成，旧版下线留库。
     * 修前提交即生效：第一次退款就过，断言红。
     */
    @Test
    void changedLimitWaitsForAnotherPerson() throws Exception {
        limitInUse(50000);
        String payment = payment();
        JsonNode saved = data(limit(financeA, user("clerk"), 500000, a, today));
        refusedOverLimit(isolated(() -> refund(payment, 100000)));
        assertThat(saved.path("is_draft").asBoolean()).isTrue();
        assertThat(saved.path("effective_from").asText()).isEqualTo(today.toString());
        assertThat(saved.path("updated_by").asText()).isEqualTo(user("a1"));

        String draft = saved.path("id").asText();
        assertRefused(isolated(() -> activate(financeA, "refund_authority_limit", draft)), "SELF_ACTIVATION_FORBIDDEN");
        data(activate(secondA, "refund_authority_limit", draft));

        data(refund(payment, 100000));
        assertThat(limits()).containsExactlyInAnyOrder("50000|inactive|false", "500000|active|false");
        JsonNode rows = data(mockMvc.perform(get(LIMITS + "?project_id=" + a).with(financeA))).path("items");
        assertThat(rows.findValuesAsText("limit_amount_cent")).as("列表带全部版本").contains("50000", "500000");
    }

    /** 1136-R3②：停用自动放行规则也要另一人转正——转正前照旧自动放行，转正后不再放行。 */
    @Test
    void disabledRuleWaitsForAnotherPerson() throws Exception {
        jdbc.update("INSERT INTO refund_auto_rules (id, refund_domain, rule_type, enabled, project_id) VALUES (?, 'finance', 'expired_unused', TRUE, ?)",
                "rac_rule_" + s, a);
        JsonNode saved = data(rule(financeA, false, a, today));
        assertThat(ruleTier()).isEqualTo(RefundTier.RULE_AUTO);
        data(activate(secondA, "refund_auto_rule", saved.path("id").asText()));
        assertThat(ruleTier()).isEqualTo(RefundTier.REVIEW_REQUIRED);
    }

    /** 1136-R3③：生效日填明天的，转正后当天仍按旧额度，到日才换。 */
    @Test
    void limitFromTomorrowIsNotUsedToday() throws Exception {
        limitInUse(50000);
        String payment = payment();
        String draft = data(limit(financeA, user("clerk"), 500000, a, today.plusDays(1))).path("id").asText();
        refusedOverLimit(isolated(() -> refund(payment, 100000)));
        data(activate(secondA, "refund_authority_limit", draft));
        refusedOverLimit(isolated(() -> refund(payment, 100000)));
        activation.activateDue(Instant.now().plus(Duration.ofDays(2)));
        data(refund(payment, 100000));
    }

    /** 1136-R3④：只有草案的员工等同没配额度，退 1 分也不行；生效起始日期必填、不得早于今天。 */
    @Test
    void draftAloneGivesNoLimit() throws Exception {
        String payment = payment();
        data(limit(financeA, user("clerk"), 500000, a, today));
        refusedOverLimit(isolated(() -> refund(payment, 1)));
        assertThat(isolated(() -> limit(financeA, user("clerk"), 500000, a, null)).getResponse().getStatus()).isEqualTo(400);
        assertThat(isolated(() -> limit(financeA, user("clerk"), 500000, a, today.minusDays(1))).getResponse().getStatus()).isEqualTo(400);
        assertThat(isolated(() -> rule(financeA, true, a, null)).getResponse().getStatus()).isEqualTo(400);
    }

    /**
     * 1136-R3⑤：最高权限本人提交，转正那一步被拒——草案、成功留痕一起退掉，只剩失败留痕。提交与转正不在同一事务的话这里会留下一份草案。
     * 不能放在测试事务里跑（外层会替它回滚），故挂起测试事务直接调接口，失败时自己清掉落下的行。
     */
    @Test
    void refusedMasterSubmissionLeavesNothingBehind() {
        String subject = "rac_none_" + s;
        doThrow(ApiException.conflict("SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED", "生效起始日期已过")).when(activation).schedule(any(), any(), any(), any());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new AccessActor(SessionIssuer.MASTER_USER_ID,
                SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE, null, null, "active"), "token", List.of()));
        TransactionTemplate outside = new TransactionTemplate(transactions);
        outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        try {
            RefundAuthorityLimitRequest request = json.readValue(("{\"idempotency_key\": \"rac-m-%s\", \"subject_type\": \"staff\", \"subject_id\": \"%s\","
                    + " \"refund_domain\": \"finance\", \"limit_amount_cent\": 100, \"min_limit_amount_cent\": 0, \"max_limit_amount_cent\": 200,"
                    + " \"effective_from\": \"%s\"}").formatted(s, subject, today.plusDays(1)), RefundAuthorityLimitRequest.class);
            Throwable error = catchThrowable(() -> outside.executeWithoutResult(tx -> controller.upsertLimit(request)));
            assertThat(error).isInstanceOf(ApiException.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM refund_authority_limits WHERE subject_id = ?", Integer.class, subject)).isZero();
            assertThat(jdbc.queryForList("SELECT event_name FROM audit_events WHERE idempotency_key = ?", String.class, "rac-m-" + s))
                    .containsExactly("refund_authority.change_failed");
        } catch (com.fasterxml.jackson.core.JsonProcessingException broken) {
            throw new IllegalStateException(broken);
        } finally {
            SecurityContextHolder.clearContext();
            outside.executeWithoutResult(tx -> jdbc.update("DELETE FROM refund_authority_limits WHERE subject_id = ?", subject));
        }
    }

    /**
     * 1135-R5：只管甲的存全国的、存乙的都 403，存甲的成功；没带请求编号也先报范围不够；平台管理员、勾了「可以查看全部项目」的能存全国的；
     * 酒吧商户账号拿着权限码也 403；每次被拒都留失败痕。修前两个写口只核权限码：第一个断言即红。
     */
    @Test
    void writersMustReachTheProject() throws Exception {
        RequestPostProcessor shop = web.staff(user("bar"), "staff", a, bar, "refund.authority.manage");
        RequestPostProcessor admin = web.staff(user("admin"), "platform_admin", null, null, "refund.authority.manage");
        RequestPostProcessor wide = web.staff(user("wide"), "staff", a, null, "refund.authority.manage");
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user("wide"));
        for (String path : List.of(LIMITS, RULES)) {
            assertNationwide(isolated(() -> save(financeA, path, null, today)));
            assertRefused(isolated(() -> save(financeA, path, b, today)), "CROSS_PROJECT_FORBIDDEN");
            assertNationwide(isolated(() -> postJson(financeA, path, "{}")));
            data(save(financeA, path, a, today));
            assertThat(isolated(() -> save(shop, path, a, today)).getResponse().getStatus()).as("酒吧商户账号").isEqualTo(403);
            data(save(admin, path, null, today));
            data(save(wide, path, null, today));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'refund_authority.change_failed' AND actor_id = ?",
                Integer.class, user("a1"))).isEqualTo(6);
    }

    /**
     * 1135-R8：额度与规则列表只给全国通用的加上本人够得着的综合体；指定了够不着的综合体 403；勾了「可以查看全部项目」的都看得到。
     * 修前不带综合体就全给、带了也不核：断言红。
     */
    @Test
    void listsShowOnlyReachableProjects() throws Exception {
        RequestPostProcessor wide = finance("lw", a);
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user("lw"));
        for (String path : List.of(LIMITS, RULES)) {
            String nationwide = data(save(wide, path, null, today)).path("id").asText();
            String ofA = data(save(wide, path, a, today)).path("id").asText();
            String ofB = data(save(wide, path, b, today)).path("id").asText();
            assertThat(ids(financeA, path)).as(path).contains(nationwide, ofA).doesNotContain(ofB);
            assertThat(ids(financeA, path + "?project_id=" + a)).contains(nationwide, ofA).doesNotContain(ofB);
            assertRefused(isolated(() -> mockMvc.perform(get(path + "?project_id=" + b).with(financeA))), "CROSS_PROJECT_FORBIDDEN");
            assertThat(ids(wide, path)).contains(nationwide, ofA, ofB);
            assertThat(ids(wide, path + "?project_id=" + b)).contains(nationwide, ofB).doesNotContain(ofA);
        }
    }

    // ───────── 夹具 ─────────

    private List<String> ids(RequestPostProcessor who, String path) throws Exception {
        return data(mockMvc.perform(get(path).with(who))).path("items").findValuesAsText("id");
    }

    private String user(String tag) {
        return "usr_rac_" + tag + "_" + s;
    }

    private RequestPostProcessor finance(String tag, String project) throws Exception {
        return web.staff(user(tag), "staff", project, null, "refund.authority.view", "refund.authority.manage", "settlement.config.view",
                "settlement.config.manage");
    }

    /** 该员工在甲综合体办财务退款的在用额度（分），上下限 0～1 万元。 */
    private void limitInUse(long cent) {
        jdbc.update("INSERT INTO refund_authority_limits (id, subject_type, subject_id, refund_domain, limit_amount_cent, min_limit_amount_cent,"
                + " max_limit_amount_cent, project_id) VALUES (?, 'staff', ?, 'finance', ?, 0, 1000000, ?)", "rac_l_" + s, user("clerk"), cent, a);
    }

    /** 甲综合体已收 2000 元的一笔应收，返回收款编号。 */
    private String payment() {
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent, unpaid_amount_cent,"
                + " currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, 'receivable', ?, 'manual', ?, 200000, 200000, 0, 'CNY', current_date, '2026-10', 'settled', now(), now(), ?, ?)",
                "rac_i_" + s, "RAC-" + s, bar, "rac_i_" + s, bar, a);
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, bank_flow_ref, created_at)"
                + " VALUES (?, ?, 200000, 'bank_transfer', now(), ?, now())", "rac_p_" + s, "rac_i_" + s, "RAC-FLOW-" + s);
        return "rac_p_" + s;
    }

    private ResultActions refund(String payment, long cent) throws Exception {
        return postJson(clerk, "/api/v1/finance/refunds", """
                {"idempotency_key": "%s", "target_id": "%s", "refund_amount_cent": %d, "reason": "客户申请退款", "refund_direction": "original"}"""
                .formatted(key(), payment, cent));
    }

    private ResultActions limit(RequestPostProcessor who, String staff, long cent, String project, LocalDate from) throws Exception {
        return postJson(who, LIMITS, """
                {"idempotency_key": "%s", "subject_type": "staff", "subject_id": "%s", "refund_domain": "finance", "limit_amount_cent": %d,
                 "min_limit_amount_cent": 0, "max_limit_amount_cent": 1000000, "project_id": %s, "effective_from": %s}"""
                .formatted(key(), staff, cent, quoted(project), quoted(from)));
    }

    private ResultActions rule(RequestPostProcessor who, boolean enabled, String project, LocalDate from) throws Exception {
        return postJson(who, RULES, """
                {"idempotency_key": "%s", "refund_domain": "finance", "rule_type": "expired_unused", "enabled": %s, "project_id": %s,
                 "effective_from": %s}""".formatted(key(), enabled, quoted(project), quoted(from)));
    }

    private ResultActions save(RequestPostProcessor who, String path, String project, LocalDate from) throws Exception {
        return path.equals(LIMITS) ? limit(who, user("clerk"), 100, project, from) : rule(who, true, project, from);
    }

    private static String quoted(Object value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private ResultActions activate(RequestPostProcessor who, String type, String id) throws Exception {
        return mockMvc.perform(post(CONFIG + "/" + type + "/" + id + "/activate").with(who));
    }

    private RefundTier ruleTier() {
        return refunds.classify("finance", 1, null, "expired_unused", a);
    }

    private List<String> limits() {
        return jdbc.queryForList("SELECT concat_ws('|', limit_amount_cent, status, is_draft::text) FROM refund_authority_limits WHERE subject_id = ?",
                String.class, user("clerk"));
    }

    private String key() {
        return "rac-" + (++seq) + "-" + s;
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void refusedOverLimit(MvcResult result) throws Exception {
        assertRefused(result, "REFUND_REVIEW_REQUIRED");
    }

    private void assertNationwide(MvcResult result) throws Exception {
        assertRefused(result, "PLATFORM_SCOPE_REQUIRED");
        assertThat(body(result).path("message").asText()).isEqualTo(NATIONWIDE);
    }

    private void assertRefused(MvcResult result, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(body(result).path("detail_code").asText()).isEqualTo(code);
    }

    /** 预期失败的请求放在保存点里发，不把测试事务标成只能回滚；失败留痕走独立连接，不受保存点回滚影响。 */
    private MvcResult isolated(Request call) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(tx -> {
            try {
                MvcResult result = call.perform().andReturn();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    interface Request {
        ResultActions perform() throws Exception;
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return body(result).path("data");
    }
}
