package com.complex.platform.access.staff;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 FG 段第 830 条（规矩 74「再加域公司审批」；BSM:1478「须经 HR 与该员工直属领导、向上三级复核后生效」；PGM-1.7.1「申请人与直接受益人不得审批与自己相关的
 * 申请」）：链顶是商户老板或最高权限时按实有几级生成；老板发起、剔除本人后主线没人的，由该店所属经营域公司里经角色持有审批权限、管得到该员工的人批；
 * 最高权限本人发起的直接生效（规矩 3）。prod 档真实网页登录，真库、测试事务回滚。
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
class HrDomainCompanyReviewProdHttpTests {

    private static final String REVIEWS = "/api/v1/platform/supervisor-review";
    private static final String MASTER = "usr_master_authority", SELF = "mch_hdc_c_";
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jCYQAAAAASUVORK5CYII=");
    private static final String[] MANAGER = {"staff.profile.view", "staff.profile.review", "staff.payroll.manage", "governance.supervisor_review.view",
            "governance.supervisor_review.approve", "governance.supervisor_review.manage", "evidence.attachment.create", "evidence.timeline.view"};

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private SupervisorReviewService service;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_hdc_" + s;
    private final String ent = "be_hdc_p_" + s;     // 娱乐平台公司：本综合体酒吧域的主管公司
    private final String amu = "be_hdc_g_" + s;     // 游乐公司：别的域
    private final String partner = "be_hdc_x_" + s; // 联营酒吧的对方公司，也是店员的发薪主体
    private final String bar = "mch_hdc_a_" + s;    // 联营酒吧，四层：老板→店长→领班→服务员
    private final String hr = "usr_hdc_hr_" + s;
    private final Map<String, RequestPostProcessor> sessions = new HashMap<>();
    private WebLoginFixture web;
    private String owner;
    private String manager;
    private String leader;
    private String waiter;
    private String domain;
    private String otherDomain;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "人事域公司综合体" + s);
        for (String[] entity : new String[][]{{ent, "人事域公司娱乐平台公司"}, {amu, "人事域公司游乐公司"}, {partner, "人事域公司对方公司"}}) {
            jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'management_company',"
                    + " 'active', now(), now())", entity[0], entity[1] + s);
            jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", entity[0], project);
        }
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'all_pass_ticket', ?, 'entity', 'active', 'fixture-hdc', now())", "rsa_hdc_" + s, project, ent);
        login(hr, project, null, "staff.hr.review", "governance.supervisor_review.view", "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO approval_lines (line_code, line_name, min_start_rank, status, hr_final_approver_id) VALUES (?, ?, 1, 'active', ?)",
                "dept_" + s, "人事域公司测试部门", hr);
        store(bar, "联营", partner);
        owner = staff("own", project, bar, partner, null);
        jdbc.update("UPDATE merchants SET owner_user_id = ? WHERE id = ?", owner, bar);
        manager = staff("mgr", project, bar, partner, owner);
        leader = staff("led", project, bar, partner, manager);
        waiter = staff("wtr", project, bar, partner, leader);
        domain = staff("dom", project, null, ent, null);
        otherDomain = staff("oth", project, null, amu, null);
    }

    // ---------- 主线按实有几级 ----------

    @Test
    void ownerSuspendsTheManagerAndTheDomainCompanyWithHrDecides() throws Exception {
        String review = id(suspend(owner, manager));
        assertThat(line(review, "main")).containsExactly("role/");
        assertThat(line(review, "hr_review")).containsExactly("user/" + hr);
        // 域公司里没有审批权限的、管不到这个综合体的都不算
        String readOnly = staffWith("rdo", project, null, ent, null, "governance.supervisor_review.view");
        String farAway = staff("far", ent, null, ent, null);

        assertThat(pending(domain)).contains(review);
        send(domain, get(REVIEWS + "/" + review), null).andExpect(status().isOk());
        send(domain, get(REVIEWS + "/" + review + "/chain"), null).andExpect(status().isOk()).andExpect(jsonPath("$.data[0].approver_kind").exists());
        for (String outsider : List.of(otherDomain, readOnly, farAway)) {
            assertThat(pending(outsider)).as(outsider).doesNotContain(review);
        }
        for (String outsider : List.of(otherDomain, readOnly, farAway, waiter)) {
            isolated(() -> approve(outsider, review, "approved")).andExpect(status().isForbidden());
        }
        error(isolated(() -> approve(owner, review, "approved")), 403, "SUPERVISOR_SELF_REVIEW_FORBIDDEN");
        error(isolated(() -> approve(manager, review, "approved")), 403, "SUPERVISOR_SELF_REVIEW_FORBIDDEN");

        // 人力会签平行，先后不限
        approve(hr, review, "approved").andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("pending_review"));
        assertThat(employment(manager)).isEqualTo("employed");
        approve(domain, review, "approved").andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(employment(manager)).isEqualTo("suspended");
    }

    @Test
    void domainCompanyRejectionSendsTheOwnersRequestBack() throws Exception {
        String review = id(suspend(owner, manager));
        approve(domain, review, "rejected").andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("rejected"));
        assertThat(employment(manager)).isEqualTo("employed");
    }

    @Test
    void managerSuspendsTheLeaderAndTheOwnerDecides() throws Exception {
        String review = id(suspend(manager, leader));
        assertThat(line(review, "main")).containsExactly("user/" + owner);
        assertThat(pending(domain)).as("主线有老板可批，域公司不参与").doesNotContain(review);
        approve(owner, review, "approved").andExpect(status().isOk());
        approve(hr, review, "approved").andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(employment(leader)).isEqualTo("suspended");
    }

    @Test
    void threeLevelsAboveTheWaiterStayAsTheyWere() throws Exception {
        String review = id(suspend(leader, waiter));
        assertThat(line(review, "main")).containsExactly("user/" + manager, "user/" + owner);
        for (String approver : List.of(manager, owner, hr)) {
            assertThat(employment(waiter)).isEqualTo("employed");
            approve(approver, review, "approved").andExpect(status().isOk());
        }
        assertThat(employment(waiter)).isEqualTo("suspended");
    }

    @Test
    void storeWithOnlyAnOwnerAndAClerk() throws Exception {
        String shop = "mch_hdc_b_" + s;
        store(shop, "两层", partner);
        String boss = staff("bos", project, shop, partner, null);
        jdbc.update("UPDATE merchants SET owner_user_id = ? WHERE id = ?", boss, shop);
        String clerk = staff("clk", project, shop, partner, boss);

        String byBoss = id(bonus(boss, clerk, 1000));
        assertThat(line(byBoss, "main")).containsExactly("role/");
        approve(domain, byBoss, "approved").andExpect(status().isOk());
        assertThat(adjustments(clerk)).isZero();
        approve(hr, byBoss, "approved").andExpect(status().isOk());
        assertThat(adjustments(clerk)).isEqualTo(1000);

        // 平台人事发起的，店里只有老板一级，由老板批
        String personnel = staff("per", project, null, partner, null);
        String byPlatform = id(bonus(personnel, clerk, 2000));
        assertThat(line(byPlatform, "main")).containsExactly("user/" + boss);
        approve(boss, byPlatform, "approved").andExpect(status().isOk());
        approve(hr, byPlatform, "approved").andExpect(status().isOk());
        assertThat(adjustments(clerk)).isEqualTo(3000);
    }

    @Test
    void platformStaffWithoutARecordedSuperiorStillWaits() throws Exception {
        String head = staff("hed", project, null, amu, null);
        String clerk = staff("pcl", project, null, amu, head);
        String review = id(suspend(head, clerk));
        assertThat(chain(review)).isEmpty();
        error(isolated(() -> regenerate(head, review)), 409, "APPROVAL_CHAIN_UNRESOLVED");

        // 上级一路维护到最高权限的，按实有几级生成
        RequestPostProcessor master = web.master();
        superior(head, MASTER);
        regenerate(head, review).andExpect(status().isOk());
        assertThat(line(review, "main")).containsExactly("user/" + MASTER);
        approve(hr, review, "approved").andExpect(status().isOk());
        sessions.put(MASTER, master);
        approve(MASTER, review, "approved").andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(employment(clerk)).isEqualTo("suspended");
    }

    // ---------- 域公司节点的其余各处 ----------

    @Test
    void missingDomainApproverKeepsTheRequestPendingAndSaysWhatIsMissing() throws Exception {
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", domain);
        String review = id(suspend(owner, manager));
        assertThat(chain(review)).isEmpty();
        error(isolated(() -> regenerate(owner, review)), 409, "APPROVAL_CHAIN_UNRESOLVED")
                .andExpect(jsonPath("$.message").value(containsString("所属经营域的公司")));

        jdbc.update("UPDATE access_users SET status = 'active' WHERE id = ?", domain);
        regenerate(owner, review).andExpect(status().isOk());
        assertThat(line(review, "main")).containsExactly("role/");
        approve(domain, review, "approved").andExpect(status().isOk());
        approve(hr, review, "approved").andExpect(status().isOk());
        assertThat(employment(manager)).isEqualTo("suspended");
    }

    // 薪资方案、计薪依据另有财务线，不能就地重新生成，须重新发起；域公司缺人时同样要说明缺什么。
    @Test
    void missingDomainApproverIsAlsoNamedOnTheOwnersPayrollScheme() throws Exception {
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", domain);
        String boss = selfOperatedOwner();
        String finance = staff("fin", ent, SELF + s, ent, boss); // 财务会签人是本店财务，不算域公司的人
        // 人力会签人也是娱乐平台公司的，只有人力会签权限，批不了域公司这一格
        jdbc.update("DELETE FROM role_permissions WHERE permission_code = 'governance.supervisor_review.approve'"
                + " AND role_id IN (SELECT role_id FROM user_roles WHERE user_id = ?)", hr);
        String scheme = scheme(boss, "usr_hdc_scl_" + s);
        String review = json.readTree(submitScheme(boss, scheme, upload(boss, scheme), finance).andReturn().getResponse().getContentAsByteArray())
                .at("/data/review_id").asText();
        assertThat(chain(review)).isEmpty();
        error(isolated(() -> regenerate(boss, review)), 409, "APPROVAL_LINE_FINAL_APPROVER_REQUIRED")
                .andExpect(jsonPath("$.message").value(containsString("所属经营域的公司"))).andExpect(jsonPath("$.message").value(containsString("重新发起")));

        staff("sdo", ent, null, ent, null);
        error(isolated(() -> regenerate(boss, review)), 409, "APPROVAL_LINE_FINAL_APPROVER_REQUIRED")
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("本事项含平行审批线")));
    }

    @Test
    void domainNodeIsForwardedOnlyInsideTheDomainCompany() throws Exception {
        String review = id(suspend(owner, manager));
        String colleague = staff("col", project, null, ent, null);
        error(isolated(() -> forward(otherDomain, review, colleague)), 403, "SUPERVISOR_NOT_CURRENT_APPROVER");
        error(isolated(() -> forward(domain, review, otherDomain)), 403, "HR_APPROVER_SCOPE_INVALID");
        forward(domain, review, colleague).andExpect(status().isOk());
        assertThat(pending(colleague)).contains(review);
        approve(colleague, review, "approved").andExpect(status().isOk());
        approve(hr, review, "approved").andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
    }

    @Test
    void domainNodeOfAStoppedColleagueIsHandedOverInsideTheDomainCompany() throws Exception {
        String review = id(suspend(owner, manager));
        String colleague = staff("col", project, null, ent, null);
        forward(domain, review, colleague).andExpect(status().isOk());
        sessions.put(MASTER, web.master());
        suspend(MASTER, colleague).andExpect(jsonPath("$.data.review_status").value("approved"));
        error(isolated(() -> handOver(colleague, review, otherDomain)), 403, "HR_APPROVER_SCOPE_INVALID");
        handOver(colleague, review, domain).andExpect(status().isOk());
        approve(domain, review, "approved").andExpect(status().isOk());
    }

    @Test
    void overdueDomainNodeIsOnlyReminded() throws Exception {
        String review = id(suspend(owner, manager));
        assertThat(service.escalateOverdue(Instant.now().plus(60, ChronoUnit.DAYS))).isPositive();
        assertThat(line(review, "main")).containsExactly("role/");
        approve(domain, review, "approved").andExpect(status().isOk());
    }

    @Test
    void ownersPayrollSchemeAtTheSelfOperatedBarGoesToTheDomainCompany() throws Exception {
        String boss = selfOperatedOwner();
        String approver = staff("sdo", ent, null, ent, null);
        String finance = staff("fin", ent, null, ent, null);

        String scheme = scheme(boss, "usr_hdc_scl_" + s);
        String file = upload(boss, scheme);
        String review = submitScheme(boss, scheme, file, finance).andExpect(jsonPath("$.data.status").value("pending_review"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String reviewId = json.readTree(review).at("/data/review_id").asText();
        assertThat(line(reviewId, "main")).containsExactly("role/");
        // 域公司审批人能看方案原件
        send(approver, get("/api/v1/evidence/attachments/" + file + "/file"), null).andExpect(status().isOk());
        // 财务会签人也是娱乐平台公司的人：先批点名给他的那一格，不占掉域公司的主线
        for (String who : List.of(finance, approver, hr)) {
            assertThat(schemeStatus(scheme)).isEqualTo("pending_review");
            approve(who, reviewId, "approved").andExpect(status().isOk());
        }
        assertThat(schemeStatus(scheme)).isEqualTo("approved");
    }

    // ---------- 最高权限本人发起的直接生效 ----------

    @Test
    void masterAuthorityHrRequestsTakeEffectAtOnce() throws Exception {
        sessions.put(MASTER, web.master());
        suspend(MASTER, manager).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(employment(manager)).isEqualTo("suspended");
        bonus(MASTER, waiter, 3000).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(adjustments(waiter)).isEqualTo(3000);
        String scheme = scheme(MASTER, waiter);
        submitScheme(MASTER, scheme, upload(MASTER, scheme), null).andExpect(jsonPath("$.data.status").value("approved"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_nodes n JOIN supervisor_review_decisions d ON d.review_id = n.review_id"
                + " WHERE d.initiated_by = ? AND d.object_id = ?", Integer.class, MASTER, scheme)).isZero();
    }

    // ---------- 夹具 ----------

    /** 自营酒吧，老板加一名店员（scl）：本人自助注册的员工，登记项目与账号机构都是娱乐平台公司，发薪主体也是它。返回老板。 */
    private String selfOperatedOwner() throws Exception {
        String self = SELF + s;
        store(self, "自营", ent);
        String boss = staff("sbo", ent, self, ent, null);
        jdbc.update("UPDATE merchants SET owner_user_id = ? WHERE id = ?", boss, self);
        staff("scl", ent, self, ent, boss);
        jdbc.update("UPDATE staff_profiles SET registration_source = 'company_self' WHERE merchant_id = ?", self);
        jdbc.update("UPDATE access_users SET organization_id = ? WHERE id = ?", ent, hr);
        return boss;
    }

    private void store(String id, String tag, String company) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, business_entity_id, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, ?, 'active', now(), now())", id, "人事域公司" + tag + "酒吧" + s, ent.equals(company) ? "self_operated" : "joint_operation",
                company, project);
    }

    private String staff(String tag, String org, String store, String company, String boss) throws Exception {
        return staffWith(tag, org, store, company, boss, MANAGER);
    }

    /** 在职员工：账号、已批准档案；部门线都配同一位人力会签人。 */
    private String staffWith(String tag, String org, String store, String company, String boss, String... permissions) throws Exception {
        String user = "usr_hdc_" + tag + "_" + s;
        login(user, org, store, permissions);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_source, registration_status, status,"
                + " employment_status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'merchant_submitted', 'approved', 'active', 'employed', now(), now())",
                "stf_" + user, org, store, user, "人事域公司员工" + (++seq) + s, company);
        superior(user, boss);
        return user;
    }

    private void login(String user, String org, String store, String... permissions) throws Exception {
        sessions.put(user, web.staff(user, "staff", org, store, permissions));
    }

    private void superior(String user, String boss) {
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id, line_code, updated_by) VALUES (?, ?, ?, 'fixture-hdc')"
                + " ON CONFLICT (user_id) DO UPDATE SET superior_id = EXCLUDED.superior_id", user, boss, "dept_" + s);
    }

    // ---------- 请求 ----------

    private ResultActions suspend(String who, String employee) throws Exception {
        return send(who, post("/api/v1/staff/profiles/stf_" + employee + "/employment-status"),
                Map.of("idempotency_key", key("sus"), "employment_status", "suspended", "reason", "停岗核查")).andExpect(status().isOk());
    }

    private ResultActions bonus(String who, String employee, long cent) throws Exception {
        return send(who, post("/api/v1/staff/payroll/adjustments"), Map.of("idempotency_key", key("adj"), "user_id", employee, "month", "2026-03",
                "adj_type", "bonus", "amount_cent", cent, "reason", "本月服务奖励")).andExpect(status().isOk());
    }

    private String scheme(String who, String employee) throws Exception {
        ResultActions draft = send(who, post("/api/v1/staff/payroll/schemes"), Map.of("idempotency_key", key("sch"), "user_id", employee,
                "effective_from", "2026-03-01", "position_code", "test_position",
                "components", List.of(Map.of("code", "base", "label", "基础工资", "type", "base", "method", "fixed_monthly", "amount_cent", 500000,
                        "unit", "month", "leave_mode", "proportional", "calculation_basis", "合同月薪")),
                "worktime_terms", Map.of("system", "standard", "standard_daily_minutes", 480, "standard_weekly_minutes", 2400, "hourly_base_cent", 1000,
                        "ordinary_overtime_bps", 15000, "rest_day_overtime_bps", 20000, "holiday_overtime_bps", 30000, "approval_basis", "核定工时制度",
                        "calculation_basis", "计薪基数"),
                "payment_basis", "每月五日发薪", "reason", "确定薪资方案")).andExpect(status().isOk());
        return json.readTree(draft.andReturn().getResponse().getContentAsByteArray()).at("/data/id").asText();
    }

    private String upload(String who, String scheme) throws Exception {
        String body = mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "scheme.png", "image/png", PNG))
                        .param("business_type", "staff_payroll_scheme").param("business_id", scheme).with(sessions.get(who)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).at("/data/id").asText();
    }

    private ResultActions submitScheme(String who, String scheme, String file, String finance) throws Exception {
        List<Map<String, Object>> lines = finance == null ? List.of() : List.of(Map.of("line_code", "finance_review", "final_approver_id", finance));
        return send(who, post("/api/v1/staff/payroll/schemes/" + scheme + "/submit"), Map.of("idempotency_key", key("sub"),
                "evidence_attachment_ids", List.of(file), "parallel_lines", lines)).andExpect(status().isOk());
    }

    private ResultActions approve(String who, String review, String decision) throws Exception {
        return send(who, post(REVIEWS + "/" + review + "/approve"), Map.of("idempotency_key", key("apv"), "decision", decision, "comment", "已核对"));
    }

    private ResultActions forward(String who, String review, String target) throws Exception {
        return send(who, post(REVIEWS + "/" + review + "/forward"), Map.of("idempotency_key", key("fwd"), "forwarded_to", target, "comment", "请代为核对"));
    }

    private ResultActions handOver(String from, String review, String target) throws Exception {
        String node = jdbc.queryForObject("SELECT node_id FROM supervisor_review_nodes WHERE review_id = ? AND approver_kind = 'role'", String.class, review);
        return send(MASTER, post("/api/v1/staff/profiles/stf_" + from + "/handover"), Map.of("idempotency_key", key("hov"),
                "business_type", "approval_node", "business_id", node, "target_user_id", target, "reason", "停岗交接"));
    }

    private ResultActions regenerate(String who, String review) throws Exception {
        return send(who, post(REVIEWS + "/" + review + "/chain/regenerate"), Map.of());
    }

    private ResultActions send(String who, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, Map<String, Object> body)
            throws Exception {
        return mockMvc.perform((body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .with(sessions.get(who)));
    }

    // ---------- 读数 ----------

    private List<String> pending(String who) throws Exception {
        List<String> ids = new ArrayList<>();
        JsonNode rows = json.readTree(send(who, get(REVIEWS + "/pending"), null).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        rows.at("/data").findValuesAsText("review_id").forEach(ids::add);
        return ids;
    }

    private List<String> chain(String review) {
        return jdbc.queryForList("SELECT node_id FROM supervisor_review_nodes WHERE review_id = ?", String.class, review);
    }

    private List<String> line(String review, String line) {
        return jdbc.queryForList("SELECT approver_kind || '/' || COALESCE(approver_id, '') FROM supervisor_review_nodes WHERE review_id = ? AND line_code = ?"
                + " ORDER BY seq", String.class, review, line);
    }

    private String employment(String user) {
        return jdbc.queryForObject("SELECT employment_status FROM staff_profiles WHERE user_id = ?", String.class, user);
    }

    private long adjustments(String user) {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM staff_payroll_adjustments WHERE user_id = ?", Long.class, user);
    }

    private String schemeStatus(String scheme) {
        return jdbc.queryForObject("SELECT status FROM staff_payroll_scheme_versions WHERE id = ?", String.class, scheme);
    }

    private String id(ResultActions result) throws Exception {
        JsonNode data = json.readTree(result.andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("review_status").asText()).isEqualTo("pending_review");
        return data.path("review_id").asText();
    }

    private String key(String tag) {
        return "hdc-" + tag + "-" + s + "-" + (++seq);
    }

    private static ResultActions error(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status)).andExpect(jsonPath("$.detail_code").value(code));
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
