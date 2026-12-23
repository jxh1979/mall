package com.complex.platform.governance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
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
 * 第 775 条：公司（经营主体）改资料、改状态。775-R1（PGM:353「管理商户、运营主体、联系人、合作方式和业务范围。」；规矩 14 填理由）；775-R2（ENUM:238「暂停与列入
 * 黑名单由运营部门决定」；规矩 101 只要运营部门同意；其余目标状态取提交人直接上级；规矩 48 没批的能撤回；规矩 3 最高权限提交即生效）；775-R3（规矩 12、规矩 39：
 * 不在用的公司不能新用，名下在营的店不受影响）。prod 档：网页登录、真实接口与真实授权链；被拒的请求放进保存点。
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
class BusinessEntityMaintenanceProdHttpTests {

    private static final String PLATFORM = "be_ent_platform";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_bem_" + s;
    private final String otherProject = "prj_bem_o_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor ops;       // 能维护公司的平台人员（本人项目＝甲综合体）
    private RequestPostProcessor operation; // 运营部门审批人
    private RequestPostProcessor boss;      // ops 的直接上级
    private String company;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, "公司维护综合体" + id.replaceAll("\\D", ""));
        }
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", PLATFORM, project);
        web = new WebLoginFixture(mockMvc, jdbc);
        ops = web.staff(user("ops"), "staff", project, null, "entity.binding.manage", "entity.binding.view", "merchant.profile.manage",
                "merchant.profile.view", "contract.draft.manage", "bar.payroll.manage", "governance.supervisor_review.approve", "governance.supervisor_review.view");
        operation = web.staff(user("operation"), "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        boss = web.staff(user("boss"), "staff", project, null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", user("ops"), user("boss"));
        jdbc.update("UPDATE approval_lines SET entry_user_id = ? WHERE line_code = 'operation_review'", user("operation"));
        company = company("甲");
    }

    // ---------- 775-R1 改资料 ----------

    @Test
    void profileChangeIsSavedWithReasonAndBankAccountStaysOutOfAudit() throws Exception {
        update(ops, company, "换了法人和开户行").andExpect(status().isOk()).andExpect(jsonPath("$.data.entity_name").value("改名后公司" + s));
        JsonNode row = entity(company);
        assertThat(row.path("entity_name").asText()).isEqualTo("改名后公司" + s);
        assertThat(row.path("legal_representative").asText()).isEqualTo("新法人");
        assertThat(row.path("unified_social_credit_code").asText()).isEqualTo("测试信用代码" + s);
        assertThat(row.path("bank_account_ref").asText()).isEqualTo("测试开户账户" + s);
        assertThat(row.path("status").asText()).isEqualTo("active");
        assertThat(row.path("entity_role").asText()).isEqualTo("management_company");
        String audit = jdbc.queryForObject("SELECT metadata::text FROM audit_events WHERE event_name = 'business_entity.updated' AND business_id = ?",
                String.class, company);
        assertThat(audit).contains("换了法人和开户行", "entity_name", "bank_account_ref").doesNotContain("测试开户账户");
        // 改资料不审批、整份覆盖，原值只有留痕里查得到。
        assertThat(json.readTree(audit).path("before")).isEqualTo(json.valueToTree(Map.of("entity_name", "甲公司" + s,
                "unified_social_credit_code", "", "legal_representative", "")));
        assertThat(json.readTree(audit).path("after")).isEqualTo(json.valueToTree(Map.of("entity_name", "改名后公司" + s,
                "unified_social_credit_code", "测试信用代码" + s, "legal_representative", "新法人")));
    }

    @Test
    void profileChangeNeedsPermissionScopeAndReason() throws Exception {
        RequestPostProcessor viewer = web.staff(user("viewer"), "staff", project, null, "entity.binding.view");
        isolated(() -> update(viewer, company, "想改")).andExpect(status().isForbidden());
        RequestPostProcessor elsewhere = web.staff(user("elsewhere"), "staff", otherProject, null, "entity.binding.manage", "entity.binding.view");
        error(isolated(() -> update(elsewhere, company, "想改")), 403, "PROJECT_SCOPE_MISMATCH");
        error(isolated(() -> update(ops, company, " ")), 400, "VALIDATION_FAILED");
        assertThat(entity(company).path("entity_name").asText()).isEqualTo("甲公司" + s);
    }

    // ---------- 775-R2 改状态 ----------

    /** 规矩 101：暂停只要运营部门同意——单上只有运营审核线，直接上级不用批；没批时公司照旧正常，批完才变暂停。 */
    @Test
    void suspensionTakesEffectOnlyAfterOperationDepartmentApproves() throws Exception {
        JsonNode request = data(requestStatus(ops, company, "suspended", user("operation")).andExpect(status().isOk()));
        assertThat(request.path("status").asText()).isEqualTo("pending_approval");
        assertThat(request.path("pending_approver_id").asText()).isEqualTo(user("operation"));
        String review = request.path("review_id").asText();
        assertThat(jdbc.queryForList("SELECT line_code || '|' || approver_id FROM supervisor_review_nodes WHERE review_id = ?", String.class, review))
                .containsExactly("operation_review|" + user("operation"));
        assertThat(entity(company).path("status").asText()).isEqualTo("active");

        error(isolated(() -> approve(ops, review)), 403, "SUPERVISOR_SELF_REVIEW_FORBIDDEN");
        error(isolated(() -> approve(boss, review)), 403, "SUPERVISOR_NOT_CURRENT_APPROVER");
        approve(operation, review).andExpect(status().isOk());
        assertThat(entity(company).path("status").asText()).isEqualTo("suspended");
        JsonNode done = requests(ops).get(0);
        assertThat(done.path("status").asText()).isEqualTo("approved");
        assertThat(done.path("decided_by").asText()).isEqualTo(user("operation"));
    }

    @Test
    void blacklistingWithoutOperationApproverIsRejected() throws Exception {
        error(isolated(() -> requestStatus(ops, company, "blacklisted", null)), 400, "APPROVAL_LINE_FINAL_APPROVER_REQUIRED");
        assertThat(entity(company).path("status").asText()).isEqualTo("active");
    }

    /** 规矩 101、PGM:528：运营审核线没配起点人就保证不了是运营部门在批，暂停、黑名单先提交不了；配了以后，不在这条线上的人当不了审批人。 */
    @Test
    void suspensionNeedsOperationLineConfiguredAndApproverOnThatLine() throws Exception {
        error(isolated(() -> requestStatus(ops, company, "suspended", user("boss"))), 400, "FINAL_APPROVER_NOT_IN_CHAIN");
        jdbc.update("UPDATE approval_lines SET entry_user_id = NULL WHERE line_code = 'operation_review'");
        ResultActions refused = isolated(() -> requestStatus(ops, company, "suspended", user("operation")));
        error(refused, 409, "APPROVAL_LINE_NOT_CONFIGURED");
        assertThat(text(refused)).contains("运营审核线还没配起点人");
    }

    /** 规矩 48：没批的由申请人撤回，审批人待办里一并没有；同一公司没结论前不能再提第二条，撤回后可再提。 */
    @Test
    void pendingRequestBlocksSecondAndCanBeWithdrawn() throws Exception {
        JsonNode request = data(requestStatus(ops, company, "blacklisted", user("operation")).andExpect(status().isOk()));
        assertThat(pending(operation)).contains(request.path("review_id").asText());
        error(isolated(() -> requestStatus(ops, company, "suspended", user("operation"))), 409, "BUSINESS_ENTITY_STATUS_REQUEST_PENDING");
        String withdraw = "/api/v1/platform/business-entities/status-requests/" + request.path("id").asText() + "/withdraw";
        RequestPostProcessor colleague = web.staff(user("colleague"), "staff", project, null, "entity.binding.manage", "entity.binding.view");
        error(isolated(() -> send(colleague, post(withdraw), Map.of())), 403, "BUSINESS_ENTITY_STATUS_REQUEST_NOT_REQUESTER");
        send(ops, post(withdraw), Map.of()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"));
        assertThat(pending(operation)).doesNotContain(request.path("review_id").asText());
        assertThat(entity(company).path("status").asText()).isEqualTo("active");
        error(isolated(() -> send(ops, post(withdraw), Map.of())), 409, "BUSINESS_ENTITY_STATUS_REQUEST_NOT_WITHDRAWABLE");
        requestStatus(ops, company, "suspended", user("operation")).andExpect(status().isOk());
    }

    /** 名下还有在营的店不能终止：报出本人能看的综合体里的店名，别的综合体只报家数；批准时再核一次。 */
    @Test
    void terminationIsBlockedWhileShopsStillUseTheCompany() throws Exception {
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", company, otherProject);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, settlement_entity_id, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'retail', ?, 'active', ?, now(), now())", "m_bem_o_" + s, "乙综合体的店" + s, company, otherProject);
        ResultActions elsewhere = isolated(() -> requestStatus(ops, company, "terminated", null));
        error(elsewhere, 409, "BUSINESS_ENTITY_IN_USE");
        assertThat(text(elsewhere)).contains("另有 1 家在其他综合体").doesNotContain("乙综合体的店");

        String shop = merchant("甲综合体的店", "retail");
        bind(shop, company).andExpect(status().isOk());
        ResultActions both = isolated(() -> requestStatus(ops, company, "terminated", null));
        error(both, 409, "BUSINESS_ENTITY_IN_USE");
        assertThat(text(both)).contains("甲综合体的店" + s, "另有 1 家在其他综合体").doesNotContain("乙综合体的店");
        JsonNode inUse = data(mockMvc.perform(get("/api/v1/platform/business-entities/" + company + "/shops-in-use").with(ops)).andExpect(status().isOk()));
        assertThat(inUse.path("in_use").asBoolean()).isTrue();
        assertThat(inUse.path("shops").asText()).contains("甲综合体的店" + s, "另有 1 家在其他综合体").doesNotContain("乙综合体的店");

        jdbc.update("UPDATE merchants SET status = 'terminated' WHERE id IN (?, ?)", shop, "m_bem_o_" + s);
        // 签了约、还没到生效日的店，档案上还没有这家公司，只有待生效的绑定。
        String coming = merchant("下月开业的店", "retail");
        send(ops, post("/api/v1/platform/business-entity-bindings"), Map.of("idempotency_key", key("bd"), "merchant_id", coming,
                "operation_entity_id", company, "contract_entity_id", company, "settlement_entity_id", company, "effective_from", "2099-03-02"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("inactive"));
        ResultActions future = isolated(() -> requestStatus(ops, company, "terminated", null));
        error(future, 409, "BUSINESS_ENTITY_IN_USE");
        assertThat(text(future)).contains("下月开业的店" + s);
        jdbc.update("UPDATE merchants SET status = 'terminated' WHERE id = ?", coming);
        String review = data(requestStatus(ops, company, "terminated", null).andExpect(status().isOk())).path("review_id").asText();
        jdbc.update("UPDATE merchants SET status = 'active' WHERE id = ?", shop);
        error(isolated(() -> approve(boss, review)), 409, "BUSINESS_ENTITY_IN_USE");
        jdbc.update("UPDATE merchants SET status = 'terminated' WHERE id = ?", shop);
        approve(boss, review).andExpect(status().isOk());
        assertThat(entity(company).path("status").asText()).isEqualTo("terminated");
    }

    /** 规矩 3：最高权限本人提交即生效，不建复核单；改回正常只走申请人的直接上级。 */
    @Test
    void masterTakesEffectAtOnceAndRestoringOnlyNeedsDirectSuperior() throws Exception {
        requestStatus(web.master(), company, "blacklisted", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved")).andExpect(jsonPath("$.data.review_id").doesNotExist());
        assertThat(entity(company).path("status").asText()).isEqualTo("blacklisted");

        String review = data(requestStatus(ops, company, "active", null).andExpect(status().isOk())).path("review_id").asText();
        assertThat(jdbc.queryForList("SELECT line_code || '|' || approver_id FROM supervisor_review_nodes WHERE review_id = ?", String.class, review))
                .containsExactly("main|" + user("boss"));
        approve(boss, review).andExpect(status().isOk());
        assertThat(entity(company).path("status").asText()).isEqualTo("active");
    }

    // ---------- 775-R3 不在用的公司不能新用，在营的店不受影响 ----------

    @Test
    void companyNotInUseCannotBePickedForNewShopsBindingsOrContracts() throws Exception {
        String fresh = merchant("新店", "retail");
        jdbc.update("UPDATE business_entities SET status = 'suspended' WHERE id = ?", company);
        ResultActions refused = isolated(() -> merchantWith("建档选它的店", company));
        error(refused, 409, "BUSINESS_ENTITY_NOT_ACTIVE");
        assertThat(text(refused)).contains("甲公司" + s, "暂停").doesNotContain(company);
        error(isolated(() -> bind(fresh, company)), 409, "BUSINESS_ENTITY_NOT_ACTIVE");
        error(isolated(() -> contract(fresh)), 409, "BUSINESS_ENTITY_NOT_ACTIVE");

        jdbc.update("UPDATE business_entities SET status = 'active' WHERE id = ?", company);
        merchantWith("恢复后建档的店", company).andExpect(status().isOk());
        bind(fresh, company).andExpect(status().isOk());
        contract(fresh).andExpect(status().isOk());
    }

    /** 公司暂停后，名下在营的酒吧照常替员工代交注册、起草服务费分配规则；新填平台公司的收费规则仍要在用的公司。 */
    @Test
    void openShopsKeepWorkingWhileTheirCompanyIsSuspended() throws Exception {
        String bar = merchant("在营酒吧", "bar");
        bind(bar, company).andExpect(status().isOk());
        RequestPostProcessor shop = web.staff(user("shop"), "staff", project, bar, "staff.profile.submit", "bar.order.create");
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, '在岗服务员', ?, 'approved', 'active', 'employed', now(), now())",
                "staff_bem_" + s, project, bar, user("shop"), company);
        jdbc.update("UPDATE business_entities SET status = 'suspended' WHERE id = ?", company);

        send(shop, post("/api/v1/staff/registrations"), Map.of("idempotency_key", key("reg"), "project_id", project, "merchant_id", bar,
                "name", "新来的服务员")).andExpect(status().isOk());
        Map<String, Object> allocation = Map.of("withheld_bps", 1000, "minimum_withheld_bps", 0, "maximum_withheld_bps", 3000,
                "participants", List.of(Map.of("user_id", user("shop"), "share_units", 1, "partial_cover_method", "full_shift_share")));
        send(ops, post("/api/v1/bar/payroll-rules"), Map.of("idempotency_key", key("alloc"), "rule_kind", "allocation", "project_id", project,
                "merchant_id", bar, "effective_from", "2099-03-01", "values", allocation, "reason", "按班次分配")).andExpect(status().isOk());
        error(isolated(() -> send(ops, post("/api/v1/bar/payroll-rules"), Map.of("idempotency_key", key("charge"), "rule_kind", "charge",
                "project_id", project, "effective_from", "2099-03-01", "values", Map.of("rate_bps", 1000, "minimum_rate_bps", 0, "maximum_rate_bps", 2000),
                "platform_company_id", company, "reason", "收费比例"))), 400, "BAR_PAYROLL_INVALID");
    }

    // ---------- 第 1058 条 1058-R4 哪家公司管哪个综合体（BSM「上线前必须指定的工作」） ----------

    /** 最高权限本人加关联，公司详情随即列出；别的综合体的人只看得到自己够得着的那一个。 */
    @Test
    void linkedProjectsAreListedWithinReachAndOnlyMasterAdds() throws Exception {
        Map<String, Object> link = Map.of("project_id", otherProject, "reason", "乙综合体也归它管");
        assertThat(linkedProjects(ops)).containsExactly(project);
        error(isolated(() -> link(ops, link)), 403, "MASTER_AUTHORITY_REQUIRED");
        RequestPostProcessor elsewhere = web.staff(user("elsewhere"), "staff", otherProject, null, "entity.binding.view");
        error(isolated(() -> mockMvc.perform(get("/api/v1/platform/business-entities/" + company + "/projects").with(elsewhere))), 403, "PROJECT_SCOPE_MISMATCH");

        RequestPostProcessor master = web.master();
        link(master, link).andExpect(status().isOk());
        assertThat(linkedProjects(master)).containsExactlyInAnyOrder(project, otherProject);
        assertThat(linkedProjects(ops)).containsExactly(project);
        assertThat(linkedProjects(elsewhere)).containsExactly(otherProject);
        mockMvc.perform(get("/api/v1/platform/business-entities/" + company + "/projects").with(elsewhere)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("公司维护综合体" + otherProject.replaceAll("\\D", "")));
        RequestPostProcessor stranger = web.staff(user("stranger"), "staff", project, null, "merchant.profile.view");
        isolated(() -> mockMvc.perform(get("/api/v1/platform/business-entities/" + company + "/projects").with(stranger))).andExpect(status().isForbidden());
    }

    private ResultActions link(RequestPostProcessor who, Map<String, Object> body) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>(body);
        request.put("idempotency_key", key("link"));
        return send(who, post("/api/v1/platform/business-entities/" + company + "/projects"), request);
    }

    private List<String> linkedProjects(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get("/api/v1/platform/business-entities/" + company + "/projects").with(who)).andExpect(status().isOk()))
                .findValuesAsText("id");
    }

    // ---------- 请求 ----------

    private String user(String tag) {
        return "usr_bem_" + tag + "_" + s;
    }

    private String company(String tag) throws Exception {
        return data(send(ops, post("/api/v1/platform/business-entities"), Map.of("idempotency_key", key("be"), "entity_name", tag + "公司" + s,
                "entity_role", "management_company", "project_id", project)).andExpect(status().isOk())).path("id").asText();
    }

    private ResultActions update(RequestPostProcessor who, String id, String reason) throws Exception {
        return send(who, put("/api/v1/platform/business-entities/" + id), Map.of("idempotency_key", key("up"), "reason", reason,
                "entity_name", "改名后公司" + s, "unified_social_credit_code", "测试信用代码" + s, "legal_representative", "新法人",
                "bank_account_ref", "测试开户账户" + s));
    }

    private ResultActions requestStatus(RequestPostProcessor who, String id, String to, String approver) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key("st"), "to_status", to, "reason", "经营情况变化"));
        if (approver != null) {
            body.put("final_approver_id", approver);
        }
        return send(who, post("/api/v1/platform/business-entities/" + id + "/status-requests"), body);
    }

    private ResultActions approve(RequestPostProcessor who, String review) throws Exception {
        return send(who, post("/api/v1/platform/supervisor-review/" + review + "/approve"),
                Map.of("idempotency_key", key("ap"), "decision", "approved", "comment", "同意"));
    }

    private String merchant(String name, String type) throws Exception {
        return data(send(ops, post("/api/v1/platform/merchants"), Map.of("idempotency_key", key("m"), "merchant_name", name + s, "merchant_type", type,
                "contact_name", "王", "contact_phone", "13800000000", "cooperation_form", "lease", "project_id", project))
                .andExpect(status().isOk())).path("id").asText();
    }

    private ResultActions merchantWith(String name, String entity) throws Exception {
        return send(ops, post("/api/v1/platform/merchants"), Map.of("idempotency_key", key("m"), "merchant_name", name + s, "merchant_type", "retail",
                "contact_phone", "13800000000", "cooperation_form", "lease", "project_id", project, "business_entity_id", entity));
    }

    private ResultActions bind(String merchant, String entity) throws Exception {
        return send(ops, post("/api/v1/platform/business-entity-bindings"), Map.of("idempotency_key", key("bd"), "merchant_id", merchant,
                "operation_entity_id", entity, "contract_entity_id", entity, "settlement_entity_id", entity));
    }

    private ResultActions contract(String merchant) throws Exception {
        return send(ops, post("/api/v1/contracts"), Map.of("idempotency_key", key("ct"), "merchant_id", merchant, "contract_subject_id", company,
                "operation_subject_id", company, "settlement_subject_id", company, "effective_date", "2099-03-02", "expiry_date", "2100-03-01",
                "project_id", project));
    }

    private JsonNode entity(String id) throws Exception {
        for (JsonNode item : data(mockMvc.perform(get("/api/v1/platform/business-entities").with(ops)).andExpect(status().isOk())).path("items")) {
            if (id.equals(item.path("id").asText())) {
                return item;
            }
        }
        throw new AssertionError("主体列表里没有这家公司");
    }

    private JsonNode requests(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get("/api/v1/platform/business-entities/status-requests").with(who)).andExpect(status().isOk())).path("items");
    }

    private String pending(RequestPostProcessor who) throws Exception {
        return text(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").with(who)).andExpect(status().isOk()));
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private static String text(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(text(result)).path("data");
    }

    private String key(String tag) {
        return "bem-" + tag + "-" + s + "-" + (++seq);
    }

    private static void error(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.detail_code").value(code));
    }

    /** 预期被拒的请求放在保存点里发，被拒即回滚到请求前（同生产整笔回滚）。 */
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
