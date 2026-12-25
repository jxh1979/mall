package com.complex.platform.finance;

// 文件版本：V0.03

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
import java.util.ArrayList;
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
 * 第 1136 条 1136-R3（BSM:521「每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」）：退款额度
 * 存成草案、另一人转正后按日生效；第 1135 条 1135-R5（PGM:659「所有业务数据默认按项目隔离」）：写口按请求里的综合体核范围。
 *
 * <p>prod 档真实网页登录、真实角色、蛇形键，额度够不够用门票、酒吧退款共用的判断核（财务退款不看个人额度，第 1137 条）。夹具随测试事务回滚；预期失败的请求放进保存点发。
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
        web.staff(user("clerk"), "staff", a, null, "finance.refund.create", "finance.ar_ap.view");
        financeA = finance("a1", a);
        secondA = finance("a2", a);
        today = LocalDate.parse(data(mockMvc.perform(get(CONFIG + "/business-date?project_id=" + a).with(financeA))).path("business_date").asText());
    }

    /**
     * 1136-R3①：员工额度 500 元在用，财务甲提交 5000 元——转正前该员工退 1000 元仍是超额，甲自己转正 403，乙转正后退得成，旧版下线留库。
     * 修前提交即生效：第一次判断就够额度，断言红。
     */
    @Test
    void changedLimitWaitsForAnotherPerson() throws Exception {
        limitInUse(50000);
        JsonNode saved = data(limit(financeA, user("clerk"), 500000, a, today));
        assertThat(tier(100000)).isEqualTo(RefundTier.REVIEW_REQUIRED);
        assertThat(saved.path("is_draft").asBoolean()).isTrue();
        assertThat(saved.path("effective_from").asText()).isEqualTo(today.toString());
        assertThat(saved.path("updated_by").asText()).isEqualTo(user("a1"));

        String draft = saved.path("id").asText();
        assertRefused(isolated(() -> activate(financeA, "refund_authority_limit", draft)), "SELF_ACTIVATION_FORBIDDEN");
        data(activate(secondA, "refund_authority_limit", draft));

        assertThat(tier(100000)).isEqualTo(RefundTier.WITHIN_LIMIT);
        assertThat(limits()).containsExactlyInAnyOrder("50000|inactive|false", "500000|active|false");
        JsonNode rows = data(mockMvc.perform(get(LIMITS + "?project_id=" + a).with(financeA))).path("items");
        assertThat(rows.findValuesAsText("limit_amount_cent")).as("列表带全部版本").contains("50000", "500000");
    }

    /**
     * 1162-R1（BSM:806「符合明确例外的退款仍按金额和风险执行授权与复核」；用户 2026-08-09 裁决删掉「既定规则自动退」）：读写两个口、待复核队列那一组、
     * 库表和权限名称里都没有退款自动放行规则了。修前两个口都是 200：断言红。
     */
    @Test
    void refundAutoRulesAreGone() throws Exception {
        assertThat(isolated(() -> mockMvc.perform(get(RULES).with(financeA))).getResponse().getStatus()).as("读").isEqualTo(404);
        assertThat(isolated(() -> postJson(financeA, RULES, """
                {"idempotency_key": "%s", "refund_domain": "ticket", "rule_type": "expired_unused", "enabled": true, "project_id": "%s", "effective_from": "%s"}"""
                .formatted(key(), a, today))).getResponse().getStatus()).as("写").isEqualTo(404);
        assertThat(data(mockMvc.perform(get(CONFIG + "/overview").with(financeA))).path("pending_drafts").findValuesAsText("config_group"))
                .doesNotContain("refund_auto_rule");
        assertRefused(isolated(() -> activate(secondA, "refund_auto_rule", "none")), 400, "UNKNOWN_CONFIG_TYPE");
        assertThat(jdbc.queryForObject("SELECT to_regclass('refund_auto_rules') IS NULL", Boolean.class)).as("表已删").isTrue();
        assertThat(jdbc.queryForList("SELECT permission_name FROM permissions WHERE permission_code LIKE 'refund.authority.%' ORDER BY permission_code", String.class))
                .containsExactly("创建更新退款自助限额", "查看退款自助限额");
    }

    /**
     * 1146-R1（规矩 40「页面、审批原件、导出文件里写到人，一律写『姓名（账号）』」）：额度每行带员工档案姓名，查询人没有员工档案查看权限也带；
     * 没建档案的账号为空；待复核草案的提交人姓名照旧。修前没有这个字段：断言红。
     */
    @Test
    void limitRowsCarryTheStaffName() throws Exception {
        limitInUse(50000);
        for (String[] who : List.of(new String[] {"clerk", "张小满"}, new String[] {"a1", "李会计"})) {
            jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, 'approved', 'active', now(), now())", "sp_rac_" + who[0] + s, a, user(who[0]), who[1], a);
        }
        data(limit(financeA, user("clerk"), 60000, a, today));
        data(limit(financeA, user("nofile"), 60000, a, today));
        List<String> rows = new ArrayList<>();
        data(mockMvc.perform(get(LIMITS + "?project_id=" + a).with(financeA))).path("items").forEach(row -> rows.add(row.path("subject_id").asText()
                + "|" + row.path("limit_amount_cent").asText() + "|" + row.path("subject_name").asText("无") + "|" + row.path("updated_by_name").asText("无")));
        assertThat(rows).contains(user("clerk") + "|50000|张小满|无", user("clerk") + "|60000|张小满|李会计", user("nofile") + "|60000|无|李会计");
    }

    /**
     * 1197-R1（BSM:1035 同类写法「额度由后台按店按人配置」；PGM:672～675 职级「不能替代功能权限点」）：退款额度只按员工配，直调接口传职级 400、不落草案；
     * 传员工照旧成功。修前职级额度存得下、却没人读：断言红。
     */
    @Test
    void limitIsPerStaffOnly() throws Exception {
        MvcResult refused = isolated(() -> postJson(financeA, LIMITS, """
                {"idempotency_key": "%s", "subject_type": "staff_level", "subject_id": "M5", "refund_domain": "ticket", "limit_amount_cent": 50000,
                 "min_limit_amount_cent": 0, "max_limit_amount_cent": 1000000, "project_id": "%s", "effective_from": "%s"}""".formatted(key(), a, today)));
        assertRefused(refused, 400, "VALIDATION_FAILED");
        assertThat(body(refused).path("message").asText()).isEqualTo("退款额度按员工配");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refund_authority_limits WHERE project_id = ?", Integer.class, a)).isZero();
        data(limit(financeA, user("clerk"), 50000, a, today));
        assertThat(limits()).containsExactly("50000|active|true");
    }

    /** 1136-R3③：生效日填明天的，转正后当天仍按旧额度，到日才换。 */
    @Test
    void limitFromTomorrowIsNotUsedToday() throws Exception {
        limitInUse(50000);
        String draft = data(limit(financeA, user("clerk"), 500000, a, today.plusDays(1))).path("id").asText();
        assertThat(tier(100000)).isEqualTo(RefundTier.REVIEW_REQUIRED);
        data(activate(secondA, "refund_authority_limit", draft));
        assertThat(tier(100000)).isEqualTo(RefundTier.REVIEW_REQUIRED);
        activation.activateDue(Instant.now().plus(Duration.ofDays(2)));
        assertThat(tier(100000)).isEqualTo(RefundTier.WITHIN_LIMIT);
    }

    /** 1136-R3④：只有草案的员工等同没配额度，退 1 分也不行；生效起始日期必填、不得早于今天。 */
    @Test
    void draftAloneGivesNoLimit() throws Exception {
        data(limit(financeA, user("clerk"), 500000, a, today));
        assertThat(tier(1)).isEqualTo(RefundTier.REVIEW_REQUIRED);
        assertThat(isolated(() -> limit(financeA, user("clerk"), 500000, a, null)).getResponse().getStatus()).isEqualTo(400);
        assertThat(isolated(() -> limit(financeA, user("clerk"), 500000, a, today.minusDays(1))).getResponse().getStatus()).isEqualTo(400);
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
     * 酒吧商户账号拿着权限码也 403；每次被拒都留失败痕。修前写口只核权限码：第一个断言即红。
     */
    @Test
    void writersMustReachTheProject() throws Exception {
        RequestPostProcessor shop = web.staff(user("bar"), "staff", a, bar, "refund.authority.manage");
        RequestPostProcessor admin = web.staff(user("admin"), "platform_admin", null, null, "refund.authority.manage");
        RequestPostProcessor wide = web.staff(user("wide"), "staff", a, null, "refund.authority.manage");
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user("wide"));
        assertNationwide(isolated(() -> limit(financeA, user("clerk"), 100, null, today)));
        assertRefused(isolated(() -> limit(financeA, user("clerk"), 100, b, today)), "CROSS_PROJECT_FORBIDDEN");
        assertNationwide(isolated(() -> postJson(financeA, LIMITS, "{}")));
        data(limit(financeA, user("clerk"), 100, a, today));
        assertThat(isolated(() -> limit(shop, user("clerk"), 100, a, today)).getResponse().getStatus()).as("酒吧商户账号").isEqualTo(403);
        data(limit(admin, user("clerk"), 100, null, today));
        data(limit(wide, user("clerk"), 100, null, today));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'refund_authority.change_failed' AND actor_id = ?",
                Integer.class, user("a1"))).isEqualTo(3);
    }

    /**
     * 1135-R8：额度列表只给全国通用的加上本人够得着的综合体；指定了够不着的综合体 403；勾了「可以查看全部项目」的都看得到。
     * 修前不带综合体就全给、带了也不核：断言红。
     */
    @Test
    void listsShowOnlyReachableProjects() throws Exception {
        RequestPostProcessor wide = finance("lw", a);
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user("lw"));
        String nationwide = data(limit(wide, user("clerk"), 100, null, today)).path("id").asText();
        String ofA = data(limit(wide, user("clerk"), 100, a, today)).path("id").asText();
        String ofB = data(limit(wide, user("clerk"), 100, b, today)).path("id").asText();
        assertThat(ids(financeA, LIMITS)).contains(nationwide, ofA).doesNotContain(ofB);
        assertThat(ids(financeA, LIMITS + "?project_id=" + a)).contains(nationwide, ofA).doesNotContain(ofB);
        assertRefused(isolated(() -> mockMvc.perform(get(LIMITS + "?project_id=" + b).with(financeA))), "CROSS_PROJECT_FORBIDDEN");
        assertThat(ids(wide, LIMITS)).contains(nationwide, ofA, ofB);
        assertThat(ids(wide, LIMITS + "?project_id=" + b)).contains(nationwide, ofB).doesNotContain(ofA);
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

    /** 该员工在甲综合体办门票退款的在用额度（分），上下限 0～1 万元。 */
    private void limitInUse(long cent) {
        jdbc.update("INSERT INTO refund_authority_limits (id, subject_type, subject_id, refund_domain, limit_amount_cent, min_limit_amount_cent,"
                + " max_limit_amount_cent, project_id) VALUES (?, 'staff', ?, 'ticket', ?, 0, 1000000, ?)", "rac_l_" + s, user("clerk"), cent, a);
    }

    private ResultActions limit(RequestPostProcessor who, String staff, long cent, String project, LocalDate from) throws Exception {
        return postJson(who, LIMITS, """
                {"idempotency_key": "%s", "subject_type": "staff", "subject_id": "%s", "refund_domain": "ticket", "limit_amount_cent": %d,
                 "min_limit_amount_cent": 0, "max_limit_amount_cent": 1000000, "project_id": %s, "effective_from": %s}"""
                .formatted(key(), staff, cent, quoted(project), quoted(from)));
    }

    private static String quoted(Object value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private ResultActions activate(RequestPostProcessor who, String type, String id) throws Exception {
        return mockMvc.perform(post(CONFIG + "/" + type + "/" + id + "/activate").with(who));
    }

    private RefundTier tier(long cent) {
        return refunds.classify("ticket", cent, user("clerk"), a);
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

    private void assertNationwide(MvcResult result) throws Exception {
        assertRefused(result, "PLATFORM_SCOPE_REQUIRED");
        assertThat(body(result).path("message").asText()).isEqualTo(NATIONWIDE);
    }

    private void assertRefused(MvcResult result, String code) throws Exception {
        assertRefused(result, 403, code);
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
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
