package com.complex.platform.access.staff;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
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
 * 第十八批 EV 段第 771 条 771-R1（PGM:419 域主管公司的定义；PGM:659「所有业务数据默认按项目隔离」、可跨项目角色触及「归属在项目或项目公司下（含在用的
 * 域主管公司）的账号与数据」；规矩 63 非自营店的运营主体必是对方公司；规矩 65 员工所属公司（发薪主体）是商户运营主体；771-J1、771-J2）：登记为
 * management_company 的对方公司不进「可查看项目」候选、不可勾选、其名下账号不被可跨项目角色触及；商户员工的工资、税务、工资付款按员工所在项目与商户核，
 * 不核发薪公司，没有商户的公司自有员工照旧核发薪公司；扣分分值表例外，批准人仍须触及该店的经营公司（BSM:1490）。
 *
 * <p>prod 档：账号走真实网页登录（WebLoginFixture），请求按前端蛇形键经真实接口与真实授权链。对方公司、联营商户、主体绑定经后台接口新建；综合体、员工档案、
 * 已批薪资方案与计薪依据、已批税表、税务认定的批准结果与付款确认为夹具直插（逐级审批另有用例）。预期被拒的请求放进保存点（被拒即回滚到请求前，同生产整笔回滚），
 * 夹具随测试事务回滚，月份写死。</p>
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
class RoleProjectOptionsCounterpartyProdHttpTests {

    private static final String PAYROLL = "/api/v1/staff/payroll";
    private static final String MONTH = "2025-07";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String home = "prj_rpo_a_" + s;     // 甲综合体：办工资、税务、财务的人所在
    private final String project = "prj_rpo_b_" + s;  // 乙综合体：联营店所在
    private WebLoginFixture web;
    private RequestPostProcessor ops;
    private String counterparty;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String id : List.of(home, project)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, "候选范围综合体" + id.charAt(8) + s);
        }
        web = new WebLoginFixture(mockMvc, jdbc);
        ops = web.staff("usr_rpo_ops_" + s, "staff", project, null, "entity.binding.manage", "entity.binding.view",
                "merchant.profile.manage", "merchant.profile.view");
        counterparty = data(send(ops, post("/api/v1/platform/business-entities"), Map.of("idempotency_key", key("be"),
                "entity_name", "候选范围对方公司" + s, "entity_role", "management_company", "project_id", project))).path("id").asText();
    }

    /** 771-R1 ①②（771-J1）：候选清单不列对方公司、照列四家域主管公司与两个综合体；用对方公司编号建角色 400。改前候选列出对方公司：断言红。 */
    @Test
    void counterpartyIsNeitherListedNorSelectableAsViewableProject() throws Exception {
        RequestPostProcessor manager = web.staff("usr_rpo_mgr_" + s, "staff", home, null, "access.role.manage");
        List<String> options = new ArrayList<>();
        data(mockMvc.perform(get("/api/v1/access/role-project-options").with(manager))).path("items").forEach(item -> options.add(item.path("id").asText()));
        assertThat(options).as("对方公司不列").doesNotContain(counterparty);
        assertThat(options).contains(home, project, "be_proj_changsha", "be_ent_platform", "be_amusement", "be_media", "be_central_catering");

        isolated(() -> role(manager, counterparty)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        role(manager, "be_media").andExpect(status().isOk());
    }

    /** 771-R1 ③（PGM:659）：勾了「可以查看全部项目」的人碰不到归属在对方公司下的账号，照旧碰得到传媒公司的。改前对方公司账号 200：状态断言红。 */
    @Test
    void crossProjectRoleDoesNotReachAccountsUnderCounterparty() throws Exception {
        RequestPostProcessor viewer = crossProject("usr_rpo_view_" + s, "access.user.view");
        String outside = account("usr_rpo_cp_" + s, counterparty, null);
        String media = account("usr_rpo_md_" + s, "be_media", null);
        mockMvc.perform(get("/api/v1/access/users/" + media + "/effective-permissions").with(viewer)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/access/users/" + outside + "/effective-permissions").with(viewer))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_ORG_FORBIDDEN"));
    }

    /**
     * 771-R1 ④（771-J2、规矩 63、65）：对方公司名下联营店的员工，由可跨项目的薪资人员起草薪资方案、建计薪期、算薪、结算并在各清单看到，税务人员起草、
     * 传凭据、提交税务认定，财务人员看到并登记该店的工资应付。只做收窄、不改七处判定时第一步就 403 PAYROLL_SCOPE_MISMATCH。
     */
    @Test
    void crossProjectPayrollTaxAndFinanceStillHandleStaffPaidByCounterparty() throws Exception {
        String merchant = lease();
        String worker = worker(project, merchant, counterparty);
        RequestPostProcessor payroll = crossProject("usr_rpo_pay_" + s, "staff.payroll.manage");

        String scheme = data(send(payroll, post(PAYROLL + "/schemes"), scheme(worker))).path("id").asText();
        assertThat(ids(payroll, PAYROLL + "/schemes?user_id=" + worker)).contains(scheme);
        var approved = PayrollApprovedFactsFixture.createForSubject(jdbc, json, worker, project, merchant, counterparty, "usr_rpo_pay_" + s, MONTH, 500_000, 0, null);
        InternalPayDayFixtures.salary(jdbc, project, 5, LocalDate.of(2001, 1, 1));
        String facts = data(send(payroll, post(PAYROLL + "/period-facts"), period(worker, approved))).path("id").asText();
        assertThat(ids(payroll, PAYROLL + "/period-facts?user_id=" + worker + "&month=" + MONTH)).contains(facts, approved.facts());
        String calculation = data(send(payroll, post(PAYROLL + "/calculations"), settle(worker, approved.facts(), null, null))).path("id").asText();
        assertThat(ids(payroll, PAYROLL + "/calculations?user_id=" + worker + "&month=" + MONTH)).contains(calculation);

        String category = "对方公司工资" + s;
        jdbc.update("INSERT INTO payroll_tax_versions(id,category,version,effective_from,applicability_basis,calculation_basis,rounding_rule,brackets,reason,status,"
                + "created_by,created_at,decided_at) VALUES(?,?,'V0.01','2025-01-01','测试已核身份','本用例专业税额原件','truncate_cent_each_step',"
                + "?::jsonb,'已批准输入夹具','approved',?,now(),now())", "ptv_rpo_" + s, category,
                PayrollApprovedFactsFixture.encode(json, List.of(new PayrollTaxVersion.Bracket(1, 0L, null, 10000, 0L, 0, 0L))), "usr_rpo_pay_" + s);
        RequestPostProcessor tax = taxDesk(worker);
        String assessment = data(send(tax, post(PAYROLL + "/tax-assessments"), assessment(worker, category, calculation))).path("id").asText();
        assertThat(ids(tax, PAYROLL + "/tax-assessments?user_id=" + worker + "&month=" + MONTH)).contains(assessment);
        String proof = proof(tax, "payroll_tax_assessment", assessment);
        assertThat(data(send(tax, post(PAYROLL + "/tax-assessments/" + assessment + "/submit"), Map.of("idempotency_key", key("ts"),
                "evidence_attachment_ids", List.of(proof), "parallel_lines", lines()))).path("status").asText()).isEqualTo("pending_review");
        jdbc.update("UPDATE payroll_tax_assessments SET status = 'approved', decided_at = now() WHERE id = ?", assessment);

        JsonNode wage = data(send(payroll, post(PAYROLL + "/settlements"), settle(worker, approved.facts(), calculation, assessment)));
        String statement = wage.at("/statement/id").asText();
        String payable = wage.path("ar_ap_item_id").asText();
        data(mockMvc.perform(get(PAYROLL + "/statements/" + statement).with(payroll)));

        RequestPostProcessor finance = crossProject("usr_rpo_fin_" + s, "finance.ar_ap.view", "finance.payroll.view", "finance.payroll.payment.register");
        assertThat(ids(finance, "/api/v1/finance/ar-ap-items?size=100&keyword=staff_payroll")).contains(payable);
        data(mockMvc.perform(get("/api/v1/finance/payroll/" + statement + "/payment-attempts").with(finance)));
        PaymentConfirmationFixture.approvedArAp(jdbc, payable);
        assertThat(data(send(finance, post("/api/v1/finance/payroll/" + statement + "/payment-attempts"), Map.of("idempotency_key", key("pp"),
                "amount_cent", 500_000))).path("status").asText()).isEqualTo("prepared");
    }

    /**
     * 771-R1 ⑤（PGM:659；M736「项目、城市项目公司、在用的域主管公司各列为独立条目，勾哪条只管哪条，互不连带」）：只到甲综合体的薪资人员办不了、也看不到乙综合体
     * 该店员工的薪资；没有商户的公司自有员工照旧核发薪公司——只勾了乙综合体、没勾城市项目公司的人办不了城市项目公司发薪的员工，办得了同一综合体的店员。
     */
    @Test
    void payrollReachStaysWithinProjectsAndCompanyOwnStaffStillCheckPayer() throws Exception {
        String merchant = lease();
        String worker = worker(project, merchant, counterparty);
        PayrollApprovedFactsFixture.createForSubject(jdbc, json, worker, project, merchant, counterparty, "usr_rpo_ops_" + s, MONTH, 500_000, 0, null);
        RequestPostProcessor local = web.staff("usr_rpo_loc_" + s, "staff", home, null, "staff.payroll.manage");
        isolated(() -> send(local, post(PAYROLL + "/schemes"), scheme(worker)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PAYROLL_SCOPE_MISMATCH"));
        assertThat(ids(local, PAYROLL + "/schemes?user_id=" + worker)).isEmpty();

        String companyOwn = worker(project, null, "be_proj_changsha");
        RequestPostProcessor ticked = web.staff("usr_rpo_tick_" + s, "staff", home, null, "staff.payroll.manage");
        jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_usr_rpo_tick_" + s, project);
        isolated(() -> send(ticked, post(PAYROLL + "/schemes"), scheme(companyOwn)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PAYROLL_SCOPE_MISMATCH"));
        data(send(ticked, post(PAYROLL + "/schemes"), scheme(worker)));
    }

    /**
     * 771-R1 ⑥（BSM:1490、ENUM:283「扣分的分值表由各经营公司自行配置、须经该公司总经理批准后生效」）：自营店的分值表由本项目薪资人员起草，只到本项目的上级批不了，
     * 触及该店经营公司的能批；对方公司的店由本店账号起草、本店上级批。
     */
    @Test
    void deductionScoreTableStillNeedsAnApproverOfTheShopsOperatingCompany() throws Exception {
        String own = "m_rpo_own_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'be_ent_platform', 'active', ?, now(), now())", own, "候选范围自营酒吧" + s, project);
        RequestPostProcessor manager = scoreApprover("own", null);
        String review = scoreTable("own", null, own, "be_ent_platform");
        data(approve(manager, review)); // 直接上级节点；下一节点按角色解析，批完才生效
        isolated(() -> approve(manager, review)).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PAYROLL_SCOPE_MISMATCH"));
        assertThat(scoreTableStatus(review)).isEqualTo("pending_review");
        jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?), (?, 'be_ent_platform')", "role_usr_rpo_own_boss_" + s,
                project, "role_usr_rpo_own_boss_" + s);
        data(approve(manager, review));
        assertThat(scoreTableStatus(review)).isEqualTo("approved");

        String leased = lease();
        RequestPostProcessor shopManager = scoreApprover("shop", leased);
        String shopReview = scoreTable("shop", leased, leased, counterparty);
        data(approve(shopManager, shopReview));
        data(approve(shopManager, shopReview));
        assertThat(scoreTableStatus(shopReview)).isEqualTo("approved");
    }

    // ---------- 造数 ----------

    /** 乙综合体的联营酒吧，三类主体都是对方公司，经后台接口建档与绑定。 */
    private String lease() throws Exception {
        String merchant = data(send(ops, post("/api/v1/platform/merchants"), Map.of("idempotency_key", key("m"), "merchant_name", "候选范围联营酒吧" + s,
                "merchant_type", "bar", "contact_name", "王", "contact_phone", "13800000000", "cooperation_form", "joint_operation", "project_id", project)))
                .path("id").asText();
        assertThat(data(send(ops, post("/api/v1/platform/business-entity-bindings"), Map.of("idempotency_key", key("bd"), "merchant_id", merchant,
                "operation_entity_id", counterparty, "contract_entity_id", counterparty, "settlement_entity_id", counterparty))).path("status").asText())
                .isEqualTo("active");
        return merchant;
    }

    private String worker(String projectId, String merchant, String company) {
        String user = account("usr_rpo_w" + (++seq) + "_" + s, projectId, merchant);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'联营店员工',?,'approved','active','employed',now(),now())", "profile_" + user, projectId, merchant, user, company);
        return user;
    }

    private String account(String id, String organization, String merchant) {
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", id, id, organization, merchant);
        return id;
    }

    /** 甲综合体的人，所持角色勾了「可以查看全部项目」。 */
    private RequestPostProcessor crossProject(String user, String... permissions) throws Exception {
        RequestPostProcessor session = web.staff(user, "staff", home, null, permissions);
        jdbc.update("UPDATE roles SET view_all_projects = true WHERE id = ?", "role_" + user);
        return session;
    }

    /** 税务人员与其上级，财务、税务、法务三条审核线的部门起点。 */
    private RequestPostProcessor taxDesk(String worker) throws Exception {
        String user = "usr_rpo_tax_" + s;
        for (String who : List.of("usr_rpo_boss_" + s, "usr_rpo_fr_" + s, "usr_rpo_tr_" + s, "usr_rpo_lr_" + s)) {
            crossProject(who, "governance.supervisor_review.view", "governance.supervisor_review.approve");
        }
        RequestPostProcessor session = crossProject(user, "staff.tax_bracket.manage", "staff.payroll.manage", "evidence.attachment.create");
        for (String below : List.of(user, worker)) {
            jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", below, "usr_rpo_boss_" + s);
        }
        for (Map<String, String> line : lines()) {
            jdbc.update("INSERT INTO approval_lines(line_code,line_name,min_start_rank,status,entry_user_id) VALUES(?,?,1,'active',?)"
                    + " ON CONFLICT(line_code) DO UPDATE SET status='active',entry_user_id=EXCLUDED.entry_user_id", line.get("line_code"), line.get("line_code"),
                    line.get("final_approver_id"));
        }
        return session;
    }

    private List<Map<String, String>> lines() {
        return List.of(Map.of("line_code", "finance_review", "final_approver_id", "usr_rpo_fr_" + s),
                Map.of("line_code", "tax_review", "final_approver_id", "usr_rpo_tr_" + s),
                Map.of("line_code", "legal_review", "final_approver_id", "usr_rpo_lr_" + s));
    }

    /** 乙综合体里经角色持有分值表批准权限的上级。 */
    private RequestPostProcessor scoreApprover(String tag, String merchant) throws Exception {
        String user = "usr_rpo_" + tag + "_boss_" + s;
        RequestPostProcessor session = web.staff(user, "staff", project, merchant, "governance.supervisor_review.view",
                "governance.supervisor_review.approve", "staff.performance.rule.approve");
        jdbc.update("INSERT INTO staff_level_assignments(user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)", user, project);
        return session;
    }

    /** 由 tag 对应上级的下属起草并提交一张扣分分值表，返回复核单编号。 */
    private String scoreTable(String tag, String actorMerchant, String merchant, String company) throws Exception {
        String user = "usr_rpo_" + tag + "_draft_" + s;
        RequestPostProcessor drafter = web.staff(user, "staff", project, actorMerchant, "staff.payroll.manage", "evidence.attachment.create");
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", user, "usr_rpo_" + tag + "_boss_" + s);
        String rule = data(send(drafter, post(PAYROLL + "/performance-rules"), Map.of("idempotency_key", key("sr"),
                "merchant_id", merchant, "owner_company_id", company, "effective_from", MONTH + "-01",
                "rules", PerformanceRuleByEmployerProdHttpTests.ruleValues(1.3), "deductions", Map.of("late", 1),
                "reason", "迟到扣分"))).path("id").asText();
        return data(send(drafter, post(PAYROLL + "/performance-rules/" + rule + "/submit"), Map.of("idempotency_key", key("ss"),
                "evidence_attachment_ids", List.of(proof(drafter, "staff_performance_rule", rule))))).path("review_id").asText();
    }

    private String scoreTableStatus(String review) {
        return jdbc.queryForObject("SELECT status FROM staff_performance_rule_versions WHERE review_id = ?", String.class, review);
    }

    private ResultActions approve(RequestPostProcessor who, String review) throws Exception {
        return send(who, post("/api/v1/platform/supervisor-review/" + review + "/approve"),
                Map.of("idempotency_key", key("ap"), "decision", "approved", "comment", "同意"));
    }

    private String proof(RequestPostProcessor who, String type, String id) throws Exception {
        return data(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "tax.png", "image/png", new byte[]{1}))
                .param("business_type", type).param("business_id", id).param("purpose", "professional_basis").with(who))).path("id").asText();
    }

    // ---------- 请求体 ----------

    private Map<String, Object> scheme(String worker) {
        return Map.of("idempotency_key", key("sc"), "user_id", worker, "effective_from", MONTH + "-01", "position_code", "test_position",
                "components", List.of(Map.of("code", "base", "label", "基础工资", "type", "base", "method", "fixed_monthly", "amount_cent", 500_000,
                        "unit", "month", "leave_mode", "proportional", "calculation_basis", "测试月薪依据")),
                "worktime_terms", Map.of("system", "standard", "standard_daily_minutes", 480, "standard_weekly_minutes", 2400, "hourly_base_cent", 1000,
                        "ordinary_overtime_bps", 15000, "rest_day_overtime_bps", 20000, "holiday_overtime_bps", 30000, "approval_basis", "测试核定工时制度",
                        "calculation_basis", "测试计薪依据"),
                "payment_basis", "测试支付约定", "reason", "联营店员工起薪");
    }

    private Map<String, Object> period(String worker, PayrollApprovedFactsFixture.Source source) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("pf"));
        body.put("user_id", worker);
        body.put("month", MONTH);
        body.put("scheme_version_id", source.scheme());
        body.put("calendar_version_id", source.calendar());
        body.put("component_facts", List.of());
        body.put("cycle_start", MONTH + "-01");
        body.put("cycle_end", MONTH + "-31");
        body.put("cycle_standard_minutes", 0);
        body.put("rest_compensated_minutes", Map.of());
        body.put("reason", "联营店员工计薪期");
        return body;
    }

    private Map<String, Object> settle(String worker, String facts, String calculation, String assessment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("st"));
        body.put("user_id", worker);
        body.put("month", MONTH);
        body.put("statement_kind", "monthly");
        body.put("facts_id", facts);
        body.put("calculation_id", calculation);
        body.put("tax_assessment_id", assessment);
        return body;
    }

    private Map<String, Object> assessment(String worker, String category, String calculation) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("ta"));
        body.put("user_id", worker);
        body.put("month", MONTH);
        body.put("category", category);
        body.put("tax_date", MONTH + "-31");
        body.put("identity_basis", "员工与发薪主体已核");
        body.put("transaction_basis", "本期全部收入性质已核");
        body.put("professional_basis", "专业税额复核计算书");
        body.put("reason", "联营店员工税额认定");
        body.put("payroll_calculation_id", calculation);
        body.put("professional_tax_cent", 0);
        body.put("professional_calculation_reference", "测试专业计算书");
        return body;
    }

    private ResultActions role(RequestPostProcessor who, String viewable) throws Exception {
        return send(who, post("/api/v1/access/roles"), Map.of("idempotency_key", key("role"), "role_name", "候选范围角色" + key("n"), "data_scope", "project",
                "permission_codes", List.of(), "viewable_project_ids", List.of(viewable)));
    }

    // ---------- 工具 ----------

    private List<String> ids(RequestPostProcessor who, String url) throws Exception {
        JsonNode data = data(mockMvc.perform(get(url).with(who)));
        List<String> ids = new ArrayList<>();
        (data.isArray() ? data : data.path("items")).forEach(item -> ids.add(item.path("id").asText()));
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
        return "rpo-" + tag + "-" + s + "-" + (++seq);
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
