package com.complex.platform.access.staff;

// 文件版本：V0.01

import static com.complex.platform.access.staff.StaffPayrollModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1141 条 1141-R1、1141-R2（BSM:1490、ENUM:283「由后台配置（业务参数，按经营主体可配，酒吧商户作为独立经营主体同样适用……须同时配置上下限）」
 * 「须经该公司总经理批准后生效，每次改动留痕且只对后续周期生效」；规矩 3、规矩 112）：绩效规则一家公司或一家酒吧一份，由总经理整份批准，
 * 算绩效与扣分取当月生效的那份。
 *
 * <p>prod 档：账号走真实网页登录与真实授权链；员工已批薪资方案、计薪日历与依据、税额认定用夹具直插（另有用例），规则与扣分经真实接口。
 * 预期被拒的写请求放进保存点，夹具随测试事务回滚。</p>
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
class PerformanceRuleByEmployerProdHttpTests {

    private static final String PAYROLL = "/api/v1/staff/payroll";
    private static final String JUNE = "2025-06";
    private static final String JULY = "2025-07";
    private static final PerformanceFact GRADE_A = new PerformanceFact(true, true, "全勤且达标");
    private static final PerformanceFact GRADE_B = new PerformanceFact(false, true, "已达标");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private StaffPayrollService payroll;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_per_a_" + s;
    private final String second = "prj_per_b_" + s;
    private final String company = "ent_per_a_" + s;
    private final String other = "ent_per_b_" + s;
    private final String bar = "mer_per_a_" + s;
    private final String boss = "usr_per_boss_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor hr;
    private RequestPostProcessor manager;
    private RequestPostProcessor master;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String id : List.of(project, second)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, "绩效规则综合体" + id);
        }
        for (String id : List.of(company, other)) {
            jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at)"
                    + " VALUES(?,?,'project_company','active',now(),now())", id, name(id));
        }
        shop(bar, company);
        web = new WebLoginFixture(mockMvc, jdbc);
        // 总经理：归属经营公司，经角色持有批准权限，角色勾选这家公司和发起人所在的综合体。
        manager = web.staff(boss, "staff", company, null, "governance.supervisor_review.view", "governance.supervisor_review.approve",
                "staff.performance.rule.approve");
        jdbc.update("INSERT INTO staff_level_assignments(user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)", boss, company);
        jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?), (?, ?)", "role_" + boss, project, "role_" + boss,
                company);
        hr = drafter("hr", project, null);
        master = web.master();
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    // ---------- 1141-R1：一家一份，整份一张审批单 ----------

    /** 人事给酒吧起草整份规则，总经理批准后生效；已有更早的月份没规则时，过去月份的首份也能批。 */
    @Test
    void theWholeRuleSetIsOneSheetApprovedByTheGeneralManager() throws Exception {
        JsonNode pending = submit(hr, draft(hr, bar, company, "2026-02-01"));
        assertThat(pending.path("status").asText()).isEqualTo("pending_review");
        data(approve(manager, pending.path("review_id").asText()));
        data(approve(manager, pending.path("review_id").asText()));

        JsonNode rule = rules(hr, bar, null).get(0);
        assertThat(rule.path("id").asText()).isEqualTo(pending.path("id").asText());
        assertThat(rule.path("status").asText()).isEqualTo("approved");
        assertThat(rule.has("project_id")).isFalse();
        assertThat(rule.at("/rules/base_points").asInt()).isEqualTo(100);
        assertThat(rule.at("/rules/grade_coefficients/A").asDouble()).isEqualTo(1.3);
        assertThat(rule.at("/deductions/late").asInt()).isEqualTo(30);
    }

    /** 同一家公司在两个综合体都有人：只建一份公司规则，两边的人事读到同一份。 */
    @Test
    void oneCompanyKeepsOneRuleAcrossComplexes() throws Exception {
        RequestPostProcessor first = platformHr("a", project), another = platformHr("b", second);
        String rule = draft(first, null, "be_ent_platform", "2099-01-01");
        assertThat(ids(rules(first, null, "be_ent_platform"))).contains(rule);
        assertThat(ids(rules(another, null, "be_ent_platform"))).contains(rule);
    }

    /** 上下限缺一、取值出界、B 档不是 100%、没有扣分标准，各拒。 */
    @Test
    void incompleteOrOutOfRangeRulesAreRefused() throws Exception {
        Map<String, Object> missing = ruleValues(1.3), above = ruleValues(1.6), base = ruleValues(1.3);
        missing.remove("c_missed_periods_max");
        base.put("grade_coefficients", Map.of("A", 1.3, "B", 1.1, "C", 0.8));
        for (Map<String, Object> values : List.of(missing, above, base)) {
            refusedDraft(request(bar, company, "2025-06-01", values, Map.of("late", 30)), 400);
        }
        refusedDraft(request(bar, company, "2025-06-01", ruleValues(1.3), Map.of()), 400);
        assertThat(rules(hr, bar, null)).isEmpty();
    }

    /** 已有生效中的规则：新的最早从下月起。 */
    @Test
    void aChangeOnlyAppliesToLaterMonths() throws Exception {
        approvedRule(bar, company, "2025-06-01", 1.3, Map.of("late", 30));
        String thisMonth = LocalDate.now(LocalZone.ID).withDayOfMonth(1).toString();
        refusedDraft(request(bar, company, thisMonth, ruleValues(1.2), Map.of("late", 30)), 400);
        assertThat(draft(hr, bar, company, "2099-01-01")).isNotBlank();
        // 更早、还没有规则的月份仍能补。
        assertThat(draft(hr, bar, company, "2025-05-01")).isNotBlank();
    }

    /** 首份被驳回不算已有规则，第二份仍可从当月起。 */
    @Test
    void aRejectedFirstDraftDoesNotPushTheNextOneToLaterMonths() throws Exception {
        String thisMonth = LocalDate.now(LocalZone.ID).withDayOfMonth(1).toString();
        JsonNode pending = submit(hr, draft(hr, bar, company, thisMonth));
        data(send(manager, post("/api/v1/platform/supervisor-review/" + pending.path("review_id").asText() + "/approve"),
                Map.of("idempotency_key", key("rj"), "decision", "rejected", "comment", "分值不合适")));
        assertThat(ruleStatus(pending.path("id").asText())).isEqualTo("rejected");
        assertThat(draft(hr, bar, company, thisMonth)).isNotBlank();
    }

    /** 待批期间生效月已过、这家又已有更早生效的规则：总经理批不下去，单子留在待批。 */
    @Test
    void aLateApprovalCannotReachBackIntoAPastMonth() throws Exception {
        JsonNode pending = submit(hr, draft(hr, bar, company, "2026-02-01"));
        String review = pending.path("review_id").asText();
        data(approve(manager, review));
        jdbc.update("INSERT INTO staff_performance_rule_versions(id,merchant_id,owner_company_id,version,effective_from,rules,deductions,reason,status,"
                + "created_by,approved_at) VALUES(?,?,?,'V0.09',DATE '2026-01-01',?::jsonb,'{\"late\":1}','更早已批的一份','approved',?,now())",
                "psr_per_" + s, bar, company, json.writeValueAsString(ruleValues(1.2)), boss);
        isolated(() -> approve(manager, review)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("绩效规则变更只适用于未来计分周期，请重新填写生效月份"));
        assertThat(ruleStatus(pending.path("id").asText())).isEqualTo("pending_review");
    }

    /** 规矩 3：最高权限本人提交即生效，不出审批链，留痕写本人。 */
    @Test
    void masterSubmitsWithoutApproval() throws Exception {
        JsonNode rule = submit(master, draft(master, bar, company, "2025-06-01"));
        assertThat(rule.path("status").asText()).isEqualTo("approved");
        assertThat(jdbc.queryForObject("SELECT review_status||'|'||(initiated_by=?)||'|'||(SELECT count(*) FROM supervisor_review_nodes n"
                + " WHERE n.review_id=d.review_id) FROM supervisor_review_decisions d WHERE review_id=?", String.class,
                rule.path("created_by").asText(), rule.path("review_id").asText())).isEqualTo("approved|true|0");
    }

    /** 规矩 3：最高权限替总经理批别人提交的规则。 */
    @Test
    void masterApprovesInPlaceOfTheGeneralManager() throws Exception {
        JsonNode pending = submit(hr, draft(hr, bar, company, "2025-06-01"));
        data(approve(manager, pending.path("review_id").asText())); // 直接上级节点；下一节点按角色解析
        data(approve(master, pending.path("review_id").asText()));
        assertThat(ruleStatus(pending.path("id").asText())).isEqualTo("approved");
    }

    /** 别家酒吧、够不着的公司读写都拒；商户挂两个综合体时，管其中一个的人事仍能管。 */
    @Test
    void reachFollowsTheShopOrTheCompany() throws Exception {
        String neighbour = "mer_per_b_" + s;
        shop(neighbour, other);
        RequestPostProcessor shopHr = drafter("shop", project, bar);
        assertThat(draft(shopHr, bar, company, "2025-06-01")).isNotBlank();
        refused(shopHr, request(neighbour, other, "2025-06-01", ruleValues(1.3), Map.of("late", 30)), 403);
        refused(hr, request(null, other, "2025-06-01", ruleValues(1.3), Map.of("late", 30)), 403);
        for (String query : List.of("merchant_id=" + neighbour, "owner_company_id=" + other)) {
            mockMvc.perform(get(PAYROLL + "/performance-rules?" + query).with(shopHr)).andExpect(status().isForbidden());
        }
        mockMvc.perform(get(PAYROLL + "/performance-rules?owner_company_id=" + other).with(hr)).andExpect(status().isForbidden());
        mockMvc.perform(get(PAYROLL + "/performance-rules").with(hr)).andExpect(status().isBadRequest());

        jdbc.update("INSERT INTO merchant_projects(merchant_id,project_id) VALUES(?,?)", bar, second);
        RequestPostProcessor secondHr = drafter("second", second, null);
        String rule = draft(secondHr, bar, company, "2025-06-01");
        assertThat(ids(rules(secondHr, bar, null))).contains(rule);
        refused(secondHr, request(neighbour, other, "2025-06-01", ruleValues(1.3), Map.of("late", 30)), 403);
    }

    /** 下月规则批错了，生效前再批一份更正：取最后批准的，不看谁先起草。 */
    @Test
    void theLastApprovedCorrectionForTheSameMonthComesFirst() throws Exception {
        String correction = draft(master, bar, company, "2099-01-01"), wrong = draft(master, bar, company, "2099-01-01");
        submit(master, wrong);
        submit(master, correction);
        assertThat(ids(rules(hr, bar, null))).startsWith(correction, wrong);
    }

    // ---------- 1141-R2：按当月生效的规则算 ----------

    /** 甲扣 30 分得 70 分（基础分下限 80 不垫），乙扣 10 分按 A 档 130%：700 元、2340 元；丙扣 120 分记 0 分、绩效 0 元，不出负分。 */
    @Test
    void performanceUsesTheShopsRuleAndIsNotRaisedToTheLowerBound() throws Exception {
        JsonNode pending = submit(hr, draft(hr, bar, company, JUNE + "-01"));
        data(approve(manager, pending.path("review_id").asText()));
        data(approve(manager, pending.path("review_id").asText()));
        String first = worker(bar, company), another = worker(bar, company);
        String firstFacts = facts(first, bar, company, JUNE, 100_000, GRADE_B), anotherFacts = facts(another, bar, company, JUNE, 200_000, GRADE_A);
        deduct(first, JUNE, "late");
        deduct(another, JUNE, "phone");

        assertThat(performance(first, JUNE, firstFacts)).isEqualTo(70_000);
        assertThat(performance(another, JUNE, anotherFacts)).isEqualTo(234_000);

        String third = worker(bar, company), thirdFacts = facts(third, bar, company, JUNE, 100_000, GRADE_B);
        for (int i = 0; i < 4; i++) {
            deduct(third, JUNE, "late");
        }
        JsonNode floored = calculate(third, JUNE, "monthly", thirdFacts);
        assertThat(floored.at("/calculation_snapshot/points").asInt(-1)).isZero();
        assertThat(floored.path("before_tax_cent").asLong()).isEqualTo(500_000);
    }

    /** 这家只批了下月起的规则：其余工资照常定格，绩效待处理并写明哪家缺哪个月；批准后按原月份补发一次。 */
    @Test
    void missingRuleHoldsOnlyThePerformanceItemAndIsPaidOnceApproved() throws Exception {
        approvedRule(bar, company, JULY + "-01", 1.3, Map.of("late", 30));
        String user = worker(bar, company), facts = facts(user, bar, company, JUNE, 100_000, GRADE_B);
        StatementDetail wage = settle(user, JUNE, "monthly", facts);
        assertThat(wage.lines()).extracting(Line::componentType).containsExactly("base");
        assertThat(wage.pendingItems()).filteredOn(item -> "PERFORMANCE_BASIS_PENDING".equals(item.code())).singleElement()
                .satisfies(item -> assertThat(item.message()).contains(name(bar) + "还没有覆盖 " + JUNE + " 的已批准绩效规则"));

        approvedRule(bar, company, JUNE + "-01", 1.3, Map.of("late", 30));
        deduct(user, JUNE, "late");
        StatementDetail extra = settle(user, JUNE, "supplemental", facts);
        assertThat(extra.lines()).filteredOn(line -> "performance".equals(line.componentType())).extracting(Line::amountCent).containsExactly(70_000L);
        assertThat(calculate(user, JUNE, "supplemental", facts).path("before_tax_cent").asLong()).isZero();
    }

    /** 新系数与新分值从下月起：1 月仍按旧规则算和扣，2 月按新规则。 */
    @Test
    void eachMonthUsesTheRuleInForceForThatMonth() throws Exception {
        approvedRule(bar, company, "2099-01-01", 1.2, Map.of("late", 30));
        approvedRule(bar, company, "2099-02-01", 1.3, Map.of("late", 10));
        String user = worker(bar, company);
        String january = facts(user, bar, company, "2099-01", 200_000, GRADE_A), february = facts(user, bar, company, "2099-02", 200_000, GRADE_A);
        deduct(user, "2099-01", "late");
        deduct(user, "2099-02", "late");
        assertThat(performance(user, "2099-01", january)).isEqualTo(168_000);
        assertThat(performance(user, "2099-02", february)).isEqualTo(234_000);
    }

    /** 员工 7 月 1 日从甲公司换到乙公司：6 月用甲公司的规则，7 月用乙公司的。 */
    @Test
    void anEmployeeWhoChangesCompanyFollowsTheCompanyOfThatMonthsScheme() throws Exception {
        approvedRule(null, company, JUNE + "-01", 1.2, Map.of("late", 30));
        approvedRule(null, other, JUNE + "-01", 1.3, Map.of("late", 30));
        String user = worker(null, other);
        assertThat(performance(user, JUNE, facts(user, null, company, JUNE, 200_000, GRADE_A))).isEqualTo(240_000);
        assertThat(performance(user, JULY, facts(user, null, other, JULY, 200_000, GRADE_A))).isEqualTo(260_000);
    }

    /** 没有绩效项目的人：不要规则、不列待处理，也不能扣他的绩效分。 */
    @Test
    void anEmployeeWithoutPerformancePayNeedsNoRule() throws Exception {
        String user = worker(bar, company), facts = facts(user, bar, company, JUNE, 0, null);
        assertThat(calculate(user, JUNE, "monthly", facts).at("/calculation_snapshot/pending").toString()).doesNotContain("PERFORMANCE_BASIS_PENDING");
        approvedRule(bar, company, JUNE + "-01", 1.3, Map.of("late", 30));
        isolated(() -> send(master, post(PAYROLL + "/performance-adjustments"), deduction(user, JUNE, "late")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("须选择已批准分值表内的违规事项"));
    }

    /** 酒吧没配、公司配了：不拿公司那份顶替。 */
    @Test
    void aShopWithoutItsOwnRuleDoesNotBorrowTheCompanys() throws Exception {
        approvedRule(null, company, JUNE + "-01", 1.3, Map.of("late", 30));
        String user = worker(bar, company);
        JsonNode calculation = calculate(user, JUNE, "monthly", facts(user, bar, company, JUNE, 100_000, GRADE_B));
        assertThat(calculation.path("before_tax_cent").asLong()).isEqualTo(500_000);
        assertThat(calculation.at("/calculation_snapshot/pending").toString()).contains(name(bar) + "还没有覆盖 " + JUNE + " 的已批准绩效规则");
    }

    // ---------- 造数 ----------

    private static String name(String id) {
        return "绩效规则主体" + id;
    }

    private void shop(String id, String operator) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', ?, now(), now())", id, name(id), operator, project);
    }

    /** 起草规则的人事，直接上级是总经理。 */
    private RequestPostProcessor drafter(String tag, String organization, String merchant) throws Exception {
        String user = "usr_per_" + tag + "_" + s;
        RequestPostProcessor session = web.staff(user, "staff", organization, merchant, "staff.payroll.manage", "evidence.attachment.create");
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", user, boss);
        return session;
    }

    /** 某综合体里管平台公司薪资的人事。 */
    private RequestPostProcessor platformHr(String tag, String organization) throws Exception {
        String user = "usr_per_plat_" + tag + "_" + s;
        RequestPostProcessor session = web.staff(user, "staff", organization, null, "staff.payroll.manage");
        jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, 'be_ent_platform')", "role_" + user);
        return session;
    }

    private String worker(String merchant, String employer) {
        String user = "usr_per_w" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", user, user, project, merchant);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'绩效员工',?,'approved','active','employed',now(),now())", "profile_" + user, project, merchant, user, employer);
        return user;
    }

    /** 已批方案（基础工资 5000 元，绩效金额为 0 时没有绩效项目）与该月计薪依据；不造绩效规则。 */
    private String facts(String user, String merchant, String employer, String month, long performance, PerformanceFact fact) {
        return PayrollApprovedFactsFixture.createForSubject(jdbc, json, user, project, merchant, employer, boss, month, 500_000, 0, fact, Map.of(),
                performance == 0 ? List.of() : List.of(new Component("performance", "绩效工资", "performance", "performance", performance, "month",
                        "proportional", "按本店绩效规则"))).facts();
    }

    private void approvedRule(String merchant, String owner, String from, double a, Map<String, Object> deductions) throws Exception {
        String id = data(send(master, post(PAYROLL + "/performance-rules"), request(merchant, owner, from, ruleValues(a), deductions))).path("id").asText();
        assertThat(submit(master, id).path("status").asText()).isEqualTo("approved");
    }

    private void deduct(String user, String month, String code) throws Exception {
        assertThat(data(send(master, post(PAYROLL + "/performance-adjustments"), deduction(user, month, code))).path("status").asText())
                .isEqualTo("approved");
    }

    private Map<String, Object> deduction(String user, String month, String code) {
        return Map.of("idempotency_key", key("sd"), "user_id", user, "month", month, "rule_code", code, "reason", "当月违规");
    }

    // ---------- 规则 ----------

    /** 基础分只能填 80～120，A 档 100%～150%，C 档 50%～90%。 */
    static Map<String, Object> ruleValues(double a) {
        Map<String, Object> rules = new LinkedHashMap<>();
        rules.put("base_points", 100);
        rules.put("min_points", 80);
        rules.put("max_points", 120);
        rules.put("grade_coefficients", Map.of("A", a, "B", 1, "C", 0.8));
        rules.put("a_condition", "全勤且达标");
        rules.put("a_coefficient_min", 1);
        rules.put("a_coefficient_max", 1.5);
        rules.put("c_coefficient_min", 0.5);
        rules.put("c_coefficient_max", 0.9);
        rules.put("c_missed_periods", 2);
        rules.put("c_missed_periods_min", 1);
        rules.put("c_missed_periods_max", 3);
        rules.put("assessment_period_months", 1);
        rules.put("assessment_period_months_min", 1);
        rules.put("assessment_period_months_max", 3);
        return rules;
    }

    private Map<String, Object> request(String merchant, String owner, String from, Map<String, Object> values, Map<String, Object> deductions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("pr"));
        body.put("merchant_id", merchant);
        body.put("owner_company_id", owner);
        body.put("effective_from", from);
        body.put("rules", values);
        body.put("deductions", deductions);
        body.put("reason", "本店绩效规则");
        return body;
    }

    private String draft(RequestPostProcessor who, String merchant, String owner, String from) throws Exception {
        return data(send(who, post(PAYROLL + "/performance-rules"),
                request(merchant, owner, from, ruleValues(1.3), Map.of("late", 30, "phone", 10)))).path("id").asText();
    }

    private JsonNode submit(RequestPostProcessor who, String rule) throws Exception {
        String proof = data(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "rule.png", "image/png", new byte[]{1}))
                .param("business_type", "staff_performance_rule").param("business_id", rule).param("purpose", "professional_basis").with(who)))
                .path("id").asText();
        return data(send(who, post(PAYROLL + "/performance-rules/" + rule + "/submit"),
                Map.of("idempotency_key", key("ps"), "evidence_attachment_ids", List.of(proof))));
    }

    private ResultActions approve(RequestPostProcessor who, String review) throws Exception {
        return send(who, post("/api/v1/platform/supervisor-review/" + review + "/approve"),
                Map.of("idempotency_key", key("ap"), "decision", "approved", "comment", "同意"));
    }

    private JsonNode rules(RequestPostProcessor who, String merchant, String owner) throws Exception {
        return data(mockMvc.perform(get(PAYROLL + "/performance-rules?" + (merchant == null ? "owner_company_id=" + owner : "merchant_id=" + merchant))
                .with(who)));
    }

    private String ruleStatus(String rule) {
        return jdbc.queryForObject("SELECT status FROM staff_performance_rule_versions WHERE id = ?", String.class, rule);
    }

    private void refusedDraft(Map<String, Object> body, int expected) throws Exception {
        refused(hr, body, expected);
    }

    private void refused(RequestPostProcessor who, Map<String, Object> body, int expected) throws Exception {
        isolated(() -> send(who, post(PAYROLL + "/performance-rules"), body)).andExpect(status().is(expected));
    }

    // ---------- 工资 ----------

    private JsonNode calculate(String user, String month, String kind, String facts) throws Exception {
        return data(send(master, post(PAYROLL + "/calculations"), Map.of("idempotency_key", key("ca"), "user_id", user, "month", month,
                "statement_kind", kind, "facts_id", facts)));
    }

    /** 试算里绩效行的金额（分）。 */
    private long performance(String user, String month, String facts) throws Exception {
        List<Long> amounts = new ArrayList<>();
        JsonNode calculation = calculate(user, month, "monthly", facts);
        calculation.at("/calculation_snapshot/lines").forEach(line -> {
            if ("performance".equals(line.path("componentType").asText())) amounts.add(line.path("amountCent").asLong());
        });
        assertThat(amounts).as(calculation.toString()).hasSize(1);
        return amounts.getFirst();
    }

    /** 定格一张零税工资单（税额认定的审批另有用例）。 */
    private StatementDetail settle(String user, String month, String kind, String facts) {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                jdbc.queryForObject("SELECT organization_id FROM access_users WHERE id = ?", String.class, SessionIssuer.MASTER_USER_ID), null, "active");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, "test", List.of()));
        CalculationDraft calc = payroll.calculate(new SettleRequest(key("c"), user, month, kind, facts, null));
        return payroll.settle(new SettleRequest(key("s"), user, month, kind, facts, null, calc.id(),
                PayrollApprovedCloseFixture.approvedZeroTax(jdbc, json, calc)));
    }

    // ---------- 工具 ----------

    private static List<String> ids(JsonNode rows) {
        List<String> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.path("id").asText()));
        return ids;
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    /** 200 才取 data；失败时把响应正文带进断言信息。 */
    private JsonNode data(ResultActions result) throws Exception {
        String body = result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.andReturn().getResponse().getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }

    private String key(String tag) {
        return "per-" + tag + "-" + s + "-" + (++seq);
    }

    /** 预期被拒的请求放在保存点里发：被拒即回滚到请求前（同生产整笔回滚），测试事务不被标只回滚。 */
    private ResultActions isolated(Request call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                ResultActions result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }
}
