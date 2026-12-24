package com.complex.platform.access;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.analytics.LocalLlmClient;
import com.complex.platform.analytics.LocalLlmJson;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 888 条 888-R5（BSM:1634「凡需要大面积人工填写或判断的」由本地 AI 预处理、「由人工逐条确认或修改，全部确认后才能提交」「提交后仍按该事项原有的审批执行」；
 * PGM:586、PGM:591、PGM:600 高危权限先审批后授出；PGM:682 外审只能查看；规矩 36 事先知道必被拒的先写原因）：岗位权限模板与角色的 AI 预填。
 * 经真实网页登录、真实授权链；模型用假客户端。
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
class PermissionPrefillProdHttpTests {

    private static final String BASE = "/api/v1/ai-prefill/batches";
    private static final String TEMPLATES = "/api/v1/access/permission-templates";
    private static final String DICT = "access.permission.view";
    private static final String MANAGE = "access.permission_template.manage";
    private static final String TEMPLATE_VIEW = "access.permission_template.view";
    private static final String ROLE_MANAGE = "access.role.manage";
    private static final String NEEDS_APPROVAL = "须审批的权限，授给人时照旧先审批";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @MockitoBean private LocalLlmClient model;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_ppf_a_" + s;
    private final String otherProject = "prj_ppf_b_" + s;
    /** 查看类、改动类、须审批的、谁都没持有的、已停用的各一个。 */
    private final String view = "ppf" + s + ".lease.view";
    private final String edit = "ppf" + s + ".lease.manage";
    private final String high = "ppf" + s + ".refund.approve";
    private final String alien = "ppf" + s + ".stock.manage";
    private final String off = "ppf" + s + ".old.view";
    /** 假模型对各权限码答勾还是不勾；没列的不答。 */
    private final Map<String, Boolean> ticks = new LinkedHashMap<>();
    private final List<String> prompts = new ArrayList<>();
    private WebLoginFixture web;
    private int seq;

    @BeforeEach
    void seed() {
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                    + " VALUES (?, 'complex', ?, 'active', now(), now())", id, "权限预填综合体" + (id.equals(project) ? "甲" : "乙") + s);
        }
        permission(view, "查看预填租约", "low", false, "active");
        permission(edit, "改预填租约", "medium", false, "active");
        permission(high, "批预填退款", "high", true, "active");
        permission(alien, "改预填库存", "medium", false, "active");
        permission(off, "停用的预填权限", "low", false, "disabled");
        web = new WebLoginFixture(mockMvc, jdbc);
        given(model.available()).willReturn(true);
        given(model.suggestJson(any(), any())).willAnswer(call -> {
            prompts.add(call.getArgument(1));
            List<JsonNode> entries = new ArrayList<>();
            json.readTree(prompts.getLast()).path("权限").forEach(entries::add);
            assertThat(entries).hasSizeLessThanOrEqualTo(20);
            return answers(entries);
        });
    }

    /** 新模板全程：没勾的都是候选，模型建议的才给人看、逐条确认；库里的码等于确认结果，批次办完。 */
    @Test
    void newTemplateHoldsExactlyTheConfirmedCodes() throws Exception {
        RequestPostProcessor admin = staff("admin", project, DICT, MANAGE, TEMPLATE_VIEW);
        ticks.putAll(Map.of(view, true, high, true, edit, false));
        JsonNode batch = data(create(admin, "template:new", "商务专员", "谈租约").andExpect(status().isOk()));
        String id = batch.path("id").asText();
        assertThat(batch.path("rows")).isEmpty();
        assertThat(batch.path("pending_count").asInt()).isEqualTo(jdbc.queryForObject("SELECT count(*) FROM permissions WHERE status = 'active'", Integer.class));
        assertThat(batch.path("options").toString()).contains("\"field_key\":\"checked\"").contains("勾上").contains("不勾");
        submit(admin, id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AI_PREFILL_UNCONFIRMED"));

        batch = suggestAll(admin, id);
        assertThat(asked()).contains(view, edit, high, alien).doesNotContain(off);
        assertThat(codes(batch)).containsExactlyInAnyOrder(view, high);
        assertThat(batch.path("rows")).allSatisfy(row -> {
            assertThat(checked(row, "current").path("label").asText()).isEqualTo("不勾");
            assertThat(checked(row, "suggested").path("label").asText()).isEqualTo("勾上");
            assertThat(row.path("reason").asText()).isEqualTo("岗位要用");
        });
        assertThat(row(batch, view).path("title").asText()).isEqualTo("查看预填租约");
        assertThat(row(batch, view).path("notice").isNull()).isTrue();
        assertThat(row(batch, high).path("notice").asText()).isEqualTo(NEEDS_APPROVAL);
        submit(admin, id).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("还有 2 条没确认，全部确认后才能提交"));

        decide(admin, id, row(batch, view), "yes").andExpect(status().isOk());
        decide(admin, id, row(batch, high), "yes").andExpect(status().isOk());
        submit(admin, id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("submitting"));
        report(admin, id, "tpl_nobody", row(batch, view), row(batch, high)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("没有找到保存好的模板或角色"));
        String template = data(saveTemplate(admin, post(TEMPLATES), "商务专员", List.of(view, high)).andExpect(status().isOk())).path("id").asText();
        report(admin, id, template, row(batch, view), row(batch, high)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
        assertThat(templateCodes(template)).containsExactlyInAnyOrder(view, high);
        assertThat(current(admin, "template:new").path("batch").isNull()).isTrue();
    }

    /** 新建模板的原接口不核建的人自己有没有，所以平台管理员没有的退款码照样能建议、能存。 */
    @Test
    void platformAdminMaySuggestCodesHeDoesNotHold() throws Exception {
        RequestPostProcessor admin = web.staff("usr_ppf_pa_" + s, "platform_admin", null, null, DICT, MANAGE);
        ticks.put(high, true);
        String id = data(create(admin, "template:new", "财务主管", "审退款").andExpect(status().isOk())).path("id").asText();
        assertThat(codes(suggestAll(admin, id))).containsExactly(high);
        saveTemplate(admin, post(TEMPLATES), "财务主管", List.of(high)).andExpect(status().isOk());
    }

    /** 新角色：本人没有的码不送模型；本人有、须审批的能建议，行上写提醒。 */
    @Test
    void newRoleOffersOnlyWhatTheActorHolds() throws Exception {
        RequestPostProcessor admin = staff("role", project, DICT, ROLE_MANAGE, view, high);
        ticks.putAll(Map.of(view, true, high, true));
        String id = data(create(admin, "role:new", "商务角色", "谈租约").andExpect(status().isOk())).path("id").asText();
        JsonNode batch = suggestAll(admin, id);
        assertThat(asked()).contains(view, high).doesNotContain(edit, alien, off);
        assertThat(codes(batch)).containsExactlyInAnyOrder(view, high);
        assertThat(row(batch, high).path("notice").asText()).isEqualTo(NEEDS_APPROVAL);
        decide(admin, id, row(batch, view), "yes").andExpect(status().isOk());
        decide(admin, id, row(batch, high), "no").andExpect(status().isOk()).andExpect(jsonPath("$.data.unchanged").value(true));
        submit(admin, id).andExpect(status().isOk());
        String role = data(send(post("/api/v1/access/roles"), admin, Map.of("idempotency_key", "ppf-role-" + s, "role_name", "商务角色" + s,
                "description", "谈租约", "permission_codes", List.of(view))).andExpect(status().isOk())).path("id").asText();
        report(admin, id, role, row(batch, view)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
    }

    /** 改模板：非最高权限不列须审批的和自己没有的；已勾而模型漏答的写没有建议、确认值仍是勾上；存的结果等于确认结果。 */
    @Test
    void editingOffersWhatTheOriginalSaveWouldAccept() throws Exception {
        RequestPostProcessor admin = staff("admin", project, DICT, MANAGE, view, edit, high);
        String template = template("商务模板", project, null, view);
        ticks.put(edit, true);
        String id = data(create(admin, "template:" + template, "商务专员", "谈租约").andExpect(status().isOk())).path("id").asText();
        JsonNode batch = suggestAll(admin, id);
        assertThat(asked()).contains(view, edit).doesNotContain(high, alien, off);
        assertThat(codes(batch)).containsExactlyInAnyOrder(view, edit);
        assertThat(row(batch, view).path("suggest_status").asText()).isEqualTo("none");
        assertThat(checked(row(batch, view), "value").path("value").asText()).isEqualTo("yes");

        decide(admin, id, row(batch, view), "no").andExpect(status().isOk());
        decide(admin, id, row(batch, edit), "yes").andExpect(status().isOk());
        submit(admin, id).andExpect(status().isOk());
        String other = template("别的模板", project, null, view);
        report(admin, id, other, row(batch, view), row(batch, edit)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("保存的不是这批预填的那份模板"));
        saveTemplate(admin, put(TEMPLATES + "/" + template), "商务模板", List.of(edit)).andExpect(status().isOk());
        report(admin, id, template, row(batch, view), row(batch, edit)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
        assertThat(templateCodes(template)).containsExactly(edit);
    }

    /** BSM:576「最高权限本人发起的操作，不需要经过任何审批」：最高权限改模板，须审批的码也列、也能建议。 */
    @Test
    void masterIsOfferedCodesThatNeedApproval() throws Exception {
        String template = template("商务模板", project, null, view);
        ticks.putAll(Map.of(view, false, high, true));
        RequestPostProcessor master = web.master();
        JsonNode batch = suggestAll(master, data(create(master, "template:" + template, "商务专员", "谈租约").andExpect(status().isOk())).path("id").asText());
        assertThat(asked()).contains(view, edit, high, alien).doesNotContain(off);
        assertThat(codes(batch)).containsExactlyInAnyOrder(view, high);
        assertThat(checked(row(batch, view), "suggested").path("value").asText()).isEqualTo("no");
    }

    /** PGM:682「两类都只能查看、不能修改任何业务数据」：外审模板的复制件、在用员工里有外审账号的模板，不列改动类。 */
    @Test
    void auditTemplatesAreOfferedViewingCodesOnly() throws Exception {
        RequestPostProcessor admin = staff("admin", project, DICT, MANAGE, view, edit);
        String copy = template("外审模板复制件", project, "tpl_auditor_external");
        String inUse = template("在用模板", project, null);
        String auditor = "usr_ppf_auditor_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'staff', ?, 'active', now())",
                auditor, auditor, project);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", auditor);
        apply(inUse, auditor);
        for (String template : List.of(copy, inUse)) {
            prompts.clear();
            suggestAll(admin, data(create(admin, "template:" + template, "审计", "看账").andExpect(status().isOk())).path("id").asText());
            assertThat(asked()).as(template).contains(view).doesNotContain(edit);
        }
    }

    /** 缺管理码、缺字典查看码：建不了，页面事先写中文原因。 */
    @Test
    void missingPermissionsAreExplainedInChinese() throws Exception {
        RequestPostProcessor noDictionary = staff("nodict", project, MANAGE, ROLE_MANAGE);
        RequestPostProcessor noManage = staff("nomanage", project, DICT);
        refused(noDictionary, "template:new", "当前账号没有查看权限字典的权限");
        refused(noDictionary, "role:new", "当前账号没有查看权限字典的权限");
        refused(noManage, "template:new", "当前账号没有管理权限模板的权限");
        refused(noManage, "role:new", "当前账号没有管理角色的权限");
        create(staff("admin", project, DICT, MANAGE), "template", "商务", "谈租约").andExpect(status().isBadRequest());
    }

    /** 规矩 36：保存一定会被拒的模板，页面事先写的原因和原保存接口报的一字不差。 */
    @Test
    void reasonsMatchTheOriginalSave() throws Exception {
        RequestPostProcessor admin = staff("admin", project, DICT, MANAGE, view);
        String far = template("乙综合体模板", otherProject, null, view);
        String denying = template("含禁止规则的模板", project, null, view);
        jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive) VALUES (?, ?, 'deny', 'project', FALSE)",
                denying, edit);
        String stopped = template("停用的模板", project, null, view);
        jdbc.update("UPDATE permission_templates SET status = 'disabled' WHERE id = ?", stopped);
        String shared = template("别处员工在用的模板", project, null, view);
        String stranger = "usr_ppf_stranger_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'staff', ?, 'active', now())",
                stranger, stranger, otherProject);
        apply(shared, stranger);
        String adminHeld = template("平台管理员在用的模板", project, null, view);
        String platformAdmin = "usr_ppf_platform_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'platform_admin', ?, 'active', now())",
                platformAdmin, platformAdmin, project);
        apply(adminHeld, platformAdmin);
        for (String template : List.of(far, denying, stopped, shared, adminHeld, "tpl_nobody")) {
            JsonNode original = json.readTree(saveTemplate(admin, put(TEMPLATES + "/" + template), "改名", List.of(view)).andReturn().getResponse()
                    .getContentAsString(StandardCharsets.UTF_8));
            assertThat(original.path("success").asBoolean()).as(template).isFalse();
            refused(admin, "template:" + template, original.path("message").asText());
        }
    }

    /** BSM:1634「建议值与现有值并排显示」：提交前别人改了模板，只有变了的那行退回来重看。 */
    @Test
    void onlyTheChangedRowComesBack() throws Exception {
        RequestPostProcessor admin = staff("admin", project, DICT, MANAGE, view, edit);
        String template = template("商务模板", project, null, view);
        ticks.put(edit, true);
        String id = data(create(admin, "template:" + template, "商务专员", "谈租约").andExpect(status().isOk())).path("id").asText();
        JsonNode batch = suggestAll(admin, id);
        decide(admin, id, row(batch, view), "no").andExpect(status().isOk());
        decide(admin, id, row(batch, edit), "yes").andExpect(status().isOk());
        item(template, edit);
        submit(admin, id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AI_PREFILL_CURRENT_CHANGED"));
        batch = data(read(admin, id).andExpect(status().isOk()));
        assertThat(row(batch, edit).path("decision").isNull()).isTrue();
        assertThat(checked(row(batch, edit), "current").path("label").asText()).isEqualTo("勾上");
        assertThat(row(batch, view).path("decision").asText()).isEqualTo("accept");
    }

    /** 送模型的只有名称、职责（手机号隐去）、权限和本人看得到的模板与角色名称；没有员工、账号、别的综合体的模板。 */
    @Test
    void theModelSeesOnlyDutiesAndNamesWithinReach() throws Exception {
        RequestPostProcessor admin = staff("admin", project, DICT, MANAGE, TEMPLATE_VIEW, view, edit);
        String template = template("商务模板", project, null, view);
        String holder = "usr_ppf_holder_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'staff', ?, 'active', now())",
                holder, holder, project);
        apply(template, holder);
        IntStream.rangeClosed(1, 6).forEach(i -> template("同岗模板" + i, project, null, edit));
        template("乙综合体模板", otherProject, null, edit);
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) VALUES (?, ?, '权限预填回归', 'project', 'active', now())",
                "role_ppf_peer_" + s, "同岗角色" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", "role_ppf_peer_" + s, edit);
        JsonNode batch = data(create(admin, "template:" + template, " 商务专员 ", "负责人员排班、账号管理，联系 13800000000").andExpect(status().isOk()));
        assertThat(batch.path("input").path("position_name").asText()).isEqualTo("商务专员");
        assertThat(batch.path("input").path("duties").asText()).isEqualTo("负责人员排班、账号管理，联系 （已隐去手机号）");
        suggestAll(admin, batch.path("id").asText());
        String all = String.join("\n", prompts);
        assertThat(all).contains("负责人员排班、账号管理", "商务专员", "查看预填租约").doesNotContain("13800000000", "usr_ppf_", project, "综合体");
        JsonNode peers = entry(edit).path("勾了它的模板和角色");
        assertThat(peers).hasSize(5);
        assertThat(peers.toString()).contains("同岗模板").doesNotContain("乙综合体模板", "同岗角色");
        assertThat(entry(view).path("勾了它的模板和角色")).as("正在改的这份不算").isEmpty();
        assertThat(entry(view).path("现在").asText()).isEqualTo("勾上");
        assertThat(entry(edit).path("现在").asText()).isEqualTo("不勾");

        prompts.clear();
        RequestPostProcessor withRoles = staff("peer", project, DICT, MANAGE, "access.role.view", edit);
        suggestAll(withRoles, data(create(withRoles, "template:" + template, "商务专员", "谈租约").andExpect(status().isOk())).path("id").asText());
        assertThat(entry(edit).path("勾了它的模板和角色").toString()).contains("同岗角色").doesNotContain("同岗模板");
    }

    /** 名称与职责必填、有字数上限；批次留痕只给持操作日志查看权、又能看模板的人，且看不到整批输入。 */
    @Test
    void inputIsRequiredAndOthersNeedTheTemplateView() throws Exception {
        RequestPostProcessor admin = staff("admin", project, DICT, MANAGE, view);
        create(admin, "template:new", " ", "谈租约").andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请填写岗位或角色名称"));
        create(admin, "template:new", "商务", "谈".repeat(2001)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("职责说明最多 2000 字"));
        String id = data(create(admin, "template:new", "商务专员", "谈租约").andExpect(status().isOk())).path("id").asText();

        read(staff("audit1", project, "audit.operation_log.view", DICT), id).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("当前账号没有查看权限模板的权限"));
        read(staff("audit2", project, "audit.operation_log.view", DICT, TEMPLATE_VIEW), id).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.input").isEmpty()).andExpect(jsonPath("$.data.options").isEmpty());
        read(staff("mate", project, DICT, MANAGE, TEMPLATE_VIEW), id).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("AI_PREFILL_OWNER_ONLY"));
    }

    // ── 夹具 ──

    private void permission(String code, String name, String risk, boolean approval, String status) {
        jdbc.update("INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status) VALUES (?, ?, 'ops', ?, ?, ?)",
                code, name, risk, approval, status);
    }

    private RequestPostProcessor staff(String tag, String organization, String... permissions) throws Exception {
        return web.staff("usr_ppf_" + tag + "_" + s, "staff", organization, null, permissions);
    }

    private String template(String name, String owner, String source, String... codes) {
        String id = "tpl_ppf_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO permission_templates (id, template_name, template_code, template_type, source_template_id, owner_scope_type, owner_scope_id,"
                + " usage_mode, single_use, status, created_at, updated_at) VALUES (?, ?, ?, 'base', ?, 'project', ?, 'merge', FALSE, 'active', now(), now())",
                id, name, id, source, owner);
        for (String code : codes) {
            item(id, code);
        }
        return id;
    }

    private void item(String template, String code) {
        jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive) VALUES (?, ?, 'grant', 'project', FALSE)",
                template, code);
    }

    private void apply(String template, String user) {
        jdbc.update("INSERT INTO permission_template_applications (id, template_id, target_type, target_id, status, applied_by, applied_at)"
                + " VALUES (?, ?, 'user', ?, 'active', '权限预填夹具', now())", "app_ppf_" + (++seq) + "_" + s, template, user);
    }

    private List<String> templateCodes(String template) {
        return jdbc.queryForList("SELECT permission_code FROM permission_template_items WHERE template_id = ?", String.class, template);
    }

    private LocalLlmJson answers(List<JsonNode> entries) throws Exception {
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode entry : entries) {
            Boolean tick = ticks.get(entry.path("编码").asText());
            if (tick != null) {
                items.add(Map.of("no", entry.path("序号").asInt(), "checked", tick, "reason", "岗位要用"));
            }
        }
        return new LocalLlmJson(true, json.valueToTree(Map.of("items", items)), null, "假模型");
    }

    private List<String> asked() throws Exception {
        List<String> codes = new ArrayList<>();
        for (String prompt : prompts) {
            json.readTree(prompt).path("权限").forEach(entry -> codes.add(entry.path("编码").asText()));
        }
        return codes;
    }

    private JsonNode entry(String code) throws Exception {
        for (String prompt : prompts) {
            for (JsonNode entry : json.readTree(prompt).path("权限")) {
                if (code.equals(entry.path("编码").asText())) {
                    return entry;
                }
            }
        }
        throw new AssertionError("没送模型：" + code);
    }

    /** 查能不能用、建批，两处说的原因一样。 */
    private void refused(RequestPostProcessor who, String target, String reason) throws Exception {
        JsonNode current = current(who, target);
        assertThat(current.path("can_start").asBoolean()).as(target).isFalse();
        assertThat(current.path("cannot_start_reason").asText()).as(target).isEqualTo(reason);
        create(who, target, "商务", "谈租约").andExpect(jsonPath("$.success").value(false)).andExpect(jsonPath("$.message").value(reason));
    }

    private JsonNode current(RequestPostProcessor who, String target) throws Exception {
        return data(mockMvc.perform(get(BASE + "/current").param("scene", "permission_codes").param("target", target).with(who)).andExpect(status().isOk()));
    }

    private ResultActions create(RequestPostProcessor who, String target, String name, String duties) throws Exception {
        return send(post(BASE), who, Map.of("scene", "permission_codes", "target", target, "input", Map.of("position_name", name, "duties", duties)));
    }

    /** 照页面的做法循环取，直到没有待取的。 */
    private JsonNode suggestAll(RequestPostProcessor who, String id) throws Exception {
        for (int i = 0; i < 60; i++) {
            JsonNode batch = data(send(post(BASE + "/" + id + "/suggest"), who, Map.of()).andExpect(status().isOk()));
            if (batch.path("pending_count").asInt() == 0) {
                return batch;
            }
        }
        throw new AssertionError("取建议没有停下来");
    }

    private ResultActions decide(RequestPostProcessor who, String id, JsonNode row, String checked) throws Exception {
        return send(put(BASE + "/" + id + "/rows/" + row.path("row_key").asText()), who, Map.of("decision", "accept", "values", Map.of("checked", checked)));
    }

    private ResultActions submit(RequestPostProcessor who, String id) throws Exception {
        return send(post(BASE + "/" + id + "/submit"), who, Map.of());
    }

    private ResultActions report(RequestPostProcessor who, String id, String result, JsonNode... rows) throws Exception {
        List<String> keys = java.util.Arrays.stream(rows).map(row -> row.path("row_key").asText()).toList();
        return send(post(BASE + "/" + id + "/submitted"), who, Map.of("row_keys", keys, "result_id", result));
    }

    private ResultActions read(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(get(BASE + "/" + id).with(who));
    }

    private ResultActions saveTemplate(RequestPostProcessor who, MockHttpServletRequestBuilder request, String name, List<String> codes) throws Exception {
        return send(request, who, Map.of("idempotency_key", "ppf-" + (++seq) + "-" + s, "template_name", name, "template_type", "base", "permission_codes", codes));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, RequestPostProcessor who, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private static List<String> codes(JsonNode batch) {
        List<String> codes = new ArrayList<>();
        batch.path("rows").forEach(row -> codes.add(row.path("object_id").asText()));
        return codes;
    }

    private static JsonNode row(JsonNode batch, String code) {
        for (JsonNode row : batch.path("rows")) {
            if (code.equals(row.path("object_id").asText())) {
                return row;
            }
        }
        throw new AssertionError("批次里没有 " + code);
    }

    private static JsonNode checked(JsonNode row, String of) {
        return row.path("fields").get(0).path(of);
    }
}
