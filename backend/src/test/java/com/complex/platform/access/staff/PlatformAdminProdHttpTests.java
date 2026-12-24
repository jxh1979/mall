package com.complex.platform.access.staff;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1103 条（BSM:588 人数上限后台可配、四类权限逐项单独授予；BSM:576；PGM:528、581、659）：平台管理员人数上限、设为与停用、停岗离职收回、
 * 授权只由平台管理员和最高权限办。prod 档真实登录、真实授权链；人数按本库现有的平台管理员起算。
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
class PlatformAdminProdHttpTests {

    private static final String ADMINS = "/api/v1/access/platform-admins";
    private static final String REVIEWS = "/api/v1/platform/supervisor-review";
    private static final String MASTER = "usr_master_authority";
    private static final String REFUND = "ticket.refund.approve", REFUND_NAME = "审批票务退款";
    private static final String[] MANAGER = {"staff.profile.view", "staff.profile.review", "staff.payroll.manage", "governance.supervisor_review.view",
            "governance.supervisor_review.approve"};

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcStaffRepository staff;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_pad_" + s;
    private final Map<String, RequestPostProcessor> sessions = new HashMap<>();
    private WebLoginFixture web;
    private String boss;
    private int seq;

    // ---------- 1103-R1 人数上限 ----------

    @Test
    void theLimitStartsEmptyAndTheMasterFillsIt() throws Exception {
        signIn();
        String admin = "usr_pad_seed_" + s;
        web.staff(admin, "platform_admin", project, null);
        String clerk = employee("clk");
        web.staff("usr_pad_adm_" + s, "platform_admin", project, null);
        profile("usr_pad_adm_" + s, "平台管理员甲" + s);

        JsonNode before = data(send(MASTER, get(ADMINS), null).andExpect(status().isOk()));
        assertThat(List.of(before.path("limit_value").isNull(), before.path("min_value").isNull(), before.path("max_value").isNull()))
                .containsOnly(true);
        assertThat(before.path("active_count").asInt()).isEqualTo(admins());
        assertThat(item(before, admin).path("has_staff_profile").asBoolean()).isFalse();
        assertThat(item(before, admin).path("username").asText()).isEqualTo(admin);
        assertThat(item(before, "usr_pad_adm_" + s).path("display_name").asText()).isEqualTo("平台管理员甲" + s);
        assertThat(item(before, "usr_pad_adm_" + s).path("has_staff_profile").asBoolean()).isTrue();
        assertThat(item(before, clerk).isMissingNode()).isTrue();

        limit(3, 1, 5).andExpect(status().isOk()).andExpect(jsonPath("$.data.limit_value").value(3))
                .andExpect(jsonPath("$.data.min_value").value(1)).andExpect(jsonPath("$.data.max_value").value(5));
        send(MASTER, get(ADMINS), null).andExpect(jsonPath("$.data.limit_value").value(3)).andExpect(jsonPath("$.data.max_value").value(5));
        // 可以改到比现有人数少，只是不能再新增
        limit(1, 1, 6).andExpect(status().isOk()).andExpect(jsonPath("$.data.active_count").value(admins()));

        JsonNode trace = json.readTree(jdbc.queryForObject("SELECT metadata::text FROM audit_events WHERE event_name = 'access.platform_admin.limit_updated'"
                + " AND idempotency_key = ?", String.class, "pad-lim-" + s + "-" + seq));
        assertThat(trace.path("limit_value_before").asInt()).isEqualTo(3);
        assertThat(trace.path("limit_value").asInt()).isEqualTo(1);
        assertThat(trace.path("max_value_before").asInt()).isEqualTo(5);
        assertThat(trace.path("max_value").asInt()).isEqualTo(6);
        assertThat(trace.path("reason").asText()).isEqualTo("定人数");
    }

    @Test
    void theLimitNeedsThreeNumbersInOrderAndAReason() throws Exception {
        signIn();
        for (Integer[] bad : new Integer[][]{{1, 0, 5}, {6, 1, 5}, {1, 2, 5}, {null, 1, 5}, {3, null, 5}, {3, 1, null}}) {
            error(limit(bad[0], bad[1], bad[2]), 400, "VALIDATION_FAILED");
        }
        error(send(MASTER, put(ADMINS + "/limit"), body("lim", "limit_value", 3, "min_value", 1, "max_value", 5, "reason", " ")), 400, "VALIDATION_FAILED");
        send(MASTER, get(ADMINS), null).andExpect(status().isOk()).andExpect(jsonPath("$.data.limit_value").isEmpty());
    }

    @Test
    void onlyTheMasterMayDoAnyOfIt() throws Exception {
        signIn();
        limit(admins() + 5, 1, admins() + 9).andExpect(status().isOk());
        String clerk = employee("clk");
        String admin = "usr_pad_adm_" + s;
        String governor = "usr_pad_gov_" + s;
        sessions.put(admin, web.staff(admin, "platform_admin", project, null));
        sessions.put(governor, web.staff(governor, "staff", project, null, "access.role.assign", "access.user.manage", "access.user.view",
                "access.role.manage", "access.staff_level.manage"));

        for (String who : List.of(admin, governor)) {
            error(send(who, get(ADMINS), null), 403, "MASTER_AUTHORITY_REQUIRED");
            error(send(who, put(ADMINS + "/limit"), body("lim", "limit_value", 9, "min_value", 1, "max_value", 9, "reason", "越权")), 403,
                    "MASTER_AUTHORITY_REQUIRED");
            error(appoint(who, clerk), 403, "MASTER_AUTHORITY_REQUIRED");
            error(disable(who, admin), 403, "MASTER_AUTHORITY_REQUIRED");
            assertThat(jdbc.queryForList("SELECT event_name FROM audit_events WHERE actor_id = ? AND event_result = 'failure'"
                    + " AND event_name LIKE 'access.platform_admin.%'", String.class, who)).containsExactlyInAnyOrder(
                    "access.platform_admin.limit_update_failed", "access.platform_admin.appoint_failed", "access.platform_admin.disable_failed");
        }
        mockMvc.perform(get(ADMINS)).andExpect(status().isUnauthorized());
        assertThat(accountType(clerk)).isEqualTo("staff");
        assertThat(accountType(admin)).isEqualTo("platform_admin");
    }

    // ---------- 1103-R2 设为、停用 ----------

    @Test
    void anEmployeeIsRaisedAndKeepsHisOwnLogin() throws Exception {
        signIn();
        String phone = "1390" + s.substring(s.length() - 7);
        String clerk = hired(phone);
        String old = token(phone);
        open(old).andExpect(status().isForbidden());
        limit(admins() + 1, 1, admins() + 9).andExpect(status().isOk());
        int before = admins();

        appoint(MASTER, clerk).andExpect(status().isOk()).andExpect(jsonPath("$.data.user_id").value(clerk))
                .andExpect(jsonPath("$.data.account_type").value("platform_admin")).andExpect(jsonPath("$.data.status").value("active"))
                .andExpect(jsonPath("$.data.active_count").value(before + 1)).andExpect(jsonPath("$.data.remaining_high_risk_permissions").doesNotExist());

        mockMvc.perform(get("/api/v1/access/effective-permissions").header("Authorization", old)).andExpect(status().isUnauthorized());
        String fresh = token(phone);
        open(fresh).andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT role_id FROM user_roles WHERE user_id = ?", String.class, clerk))
                .containsExactlyInAnyOrder("role_platform_admin", "role_staff_self");
        assertThat(jdbc.queryForObject("SELECT superior_id FROM org_hierarchy WHERE user_id = ?", String.class, clerk)).isEqualTo(boss);
        JsonNode trace = json.readTree(jdbc.queryForObject("SELECT metadata::text FROM audit_events WHERE event_name = 'access.platform_admin.appointed'"
                + " AND business_id = ? AND actor_id = ?", String.class, clerk, MASTER));
        assertThat(trace.path("active_count").asInt()).isEqualTo(before + 1);
        assertThat(trace.path("reason").asText()).isEqualTo("日常运维");
    }

    @Test
    void whoCannotBeRaised() throws Exception {
        signIn();
        String clerk = employee("clk");
        error(appoint(MASTER, clerk), 409, "PLATFORM_ADMIN_LIMIT_NOT_CONFIGURED");
        web.staff("usr_pad_seed_" + s, "platform_admin", project, null);
        limit(admins(), 1, admins() + 9).andExpect(status().isOk());
        error(appoint(MASTER, clerk), 409, "PLATFORM_ADMIN_LIMIT_REACHED")
                .andExpect(jsonPath("$.message").value(containsString("现有 " + admins() + " 人")));
        limit(admins() + 5, 1, admins() + 9).andExpect(status().isOk());

        String alone = employee("aln");
        jdbc.update("UPDATE org_hierarchy SET superior_id = NULL WHERE user_id = ?", alone);
        refused(alone, "直接上级");
        String left = employee("lef");
        jdbc.update("UPDATE staff_profiles SET employment_status = 'departed' WHERE user_id = ?", left);
        refused(left, "在职");
        String waiting = employee("wai");
        jdbc.update("UPDATE staff_profiles SET registration_status = 'submitted' WHERE user_id = ?", waiting);
        refused(waiting, "审核通过");
        String shop = "usr_pad_shp_" + s;
        web.staff(shop, "staff", project, "mch_pad_" + s);
        profile(shop, "商户员工" + s);
        refused(shop, "商户员工");
        String vendor = "usr_pad_out_" + s;
        web.staff(vendor, "outsourced_vendor", project, null);
        refused(vendor, "外部");
        // 员工挂着外审标记的，升任会让他脱开划定的数据时段（PGM:682）
        String auditor = employee("aud");
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", auditor);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-01-01', DATE '2026-03-31')", auditor);
        refused(auditor, "外审");
        error(appoint(MASTER, "usr_pad_nobody_" + s), 404, "USER_NOT_FOUND");
        error(send(MASTER, post(ADMINS + "/" + clerk), body("apt", "reason", "")), 400, "VALIDATION_FAILED");

        appoint(MASTER, clerk).andExpect(status().isOk());
        refused(clerk, "已经是平台管理员");
    }

    /** 原来凭岗位持有的退款权限，升任后会变成全国有效：先撤掉才能设；还没到生效时间的临时授权同样先撤。设好后去办别的综合体的退款仍拒绝。 */
    @Test
    void highRiskPermissionsMustBeRemovedFirst() throws Exception {
        signIn();
        limit(admins() + 1, 1, admins() + 9).andExpect(status().isOk());
        String clerk = employee("rsk", REFUND, "access.user.view");

        error(appoint(MASTER, clerk), 409, "PLATFORM_ADMIN_HIGH_RISK_HELD").andExpect(jsonPath("$.message").value(containsString(REFUND_NAME)))
                .andExpect(jsonPath("$.message").value(containsString("逐项单独授予")));
        jdbc.update("DELETE FROM role_permissions WHERE role_id = ? AND permission_code = ?", "role_" + clerk, REFUND);
        jdbc.update("INSERT INTO temporary_permission_grants (id, subject_type, subject_id, permission_code, reason, granted_at, expires_at, valid_from,"
                + " grant_group_id) VALUES (gen_random_uuid(), 'user', ?, ?, '下周代班', now(), now() + interval '9 days', now() + interval '7 days', ?)",
                clerk, REFUND, "grp_pad_" + s);
        error(appoint(MASTER, clerk), 409, "PLATFORM_ADMIN_HIGH_RISK_HELD");
        assertThat(accountType(clerk)).isEqualTo("staff");
        jdbc.update("DELETE FROM temporary_permission_grants WHERE subject_id = ?", clerk);

        appoint(MASTER, clerk).andExpect(status().isOk());
        sessions.put(clerk, web.staff(clerk, "staff", project, null));
        error(send(clerk, post("/api/v1/ticketing/refunds/refund_pad_" + s + "/approve"), body("rfd", "reason", "退款")), 403, "PERMISSION_DENIED");
        send(clerk, get("/api/v1/access/users"), null).andExpect(status().isOk());
    }

    @Test
    void theSameRequestIsDoneOnce() throws Exception {
        signIn();
        limit(admins() + 1, 1, admins() + 9).andExpect(status().isOk());
        String clerk = employee("clk");
        for (String path : List.of("", "/disable")) {
            Map<String, Object> same = body("rep", "reason", "日常运维");
            JsonNode first = data(send(MASTER, post(ADMINS + "/" + clerk + path), same).andExpect(status().isOk()));
            assertThat(data(send(MASTER, post(ADMINS + "/" + clerk + path), same).andExpect(status().isOk()))).isEqualTo(first);
        }
        assertThat(jdbc.queryForList("SELECT event_name FROM audit_events WHERE business_id = ? AND event_name LIKE 'access.platform_admin.%'",
                String.class, clerk)).containsExactlyInAnyOrder("access.platform_admin.appointed", "access.platform_admin.disabled");
    }

    /** 只剩一个名额：前一笔没提交，后一笔等着；提交后再数人数，已满即拒。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void twoRequestsCannotShareTheLastPlace() throws Exception {
        boolean masterAlreadyThere = !jdbc.queryForList("SELECT 1 FROM access_users WHERE id = ?", MASTER).isEmpty();
        try {
            signIn();
            String early = employee("甲");
            String late = employee("乙");
            limit(admins() + 1, 1, admins() + 9).andExpect(status().isOk());
            TransactionTemplate tx = new TransactionTemplate(transactions);
            CompletableFuture<ResultActions> later = tx.execute(status -> {
                perform(() -> appoint(MASTER, early).andExpect(status().isOk()));
                CompletableFuture<ResultActions> waiting = CompletableFuture.supplyAsync(() -> perform(() -> appoint(MASTER, late)));
                Assertions.assertThatThrownBy(() -> waiting.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
                return waiting;
            });
            error(later.get(20, TimeUnit.SECONDS), 409, "PLATFORM_ADMIN_LIMIT_REACHED");
            assertThat(List.of(accountType(early), accountType(late))).containsExactly("platform_admin", "staff");
        } finally {
            jdbc.update("DELETE FROM staff_policy_settings WHERE policy_key = 'platform_admin_limit'");
            jdbc.update("DELETE FROM staff_profiles WHERE project_id = ?", project);
            jdbc.update("DELETE FROM access_users WHERE organization_id = ?", project);
            jdbc.update("DELETE FROM approval_lines WHERE line_code = ?", "dept_pad_" + s);
            if (!masterAlreadyThere) {
                jdbc.update("DELETE FROM access_users WHERE id = ?", MASTER);
            }
        }
    }

    /** 员工出身的停用后变回普通员工，照常登录、看自己的工资；任职期间另行单独授予、还留着的高危权限列出来。部署时建的那个停用后登不进。 */
    @Test
    void disablingReturnsTheEmployeeAndClosesTheFactoryAccount() throws Exception {
        signIn();
        String phone = "1391" + s.substring(s.length() - 7);
        String clerk = hired(phone);
        String factory = "usr_pad_seed_" + s;
        RequestPostProcessor factorySession = web.staff(factory, "platform_admin", "platform-company", null);
        limit(admins() + 1, 1, admins() + 9).andExpect(status().isOk());
        appoint(MASTER, clerk).andExpect(status().isOk());
        jdbc.update("INSERT INTO user_permission_overrides (user_id, permission_code, effect, reason) VALUES (?, ?, 'grant', '逐项单独授予')", clerk, REFUND);
        String old = token(phone);
        int before = admins();

        disable(MASTER, clerk).andExpect(status().isOk()).andExpect(jsonPath("$.data.account_type").value("staff"))
                .andExpect(jsonPath("$.data.status").value("active")).andExpect(jsonPath("$.data.active_count").value(before - 1))
                .andExpect(jsonPath("$.data.remaining_high_risk_permissions.length()").value(1))
                .andExpect(jsonPath("$.data.remaining_high_risk_permissions[0].permission_code").value(REFUND))
                .andExpect(jsonPath("$.data.remaining_high_risk_permissions[0].permission_name").value(REFUND_NAME));

        open(old).andExpect(status().isUnauthorized());
        String fresh = token(phone);
        mockMvc.perform(get("/api/v1/staff/payroll/mine").param("month", "2026-03").header("Authorization", fresh)).andExpect(status().isOk());
        open(fresh).andExpect(status().isForbidden());
        assertThat(jdbc.queryForList("SELECT role_id FROM user_roles WHERE user_id = ?", String.class, clerk)).containsExactly("role_staff_self");
        notEligible(disable(MASTER, clerk), "不是在用的平台管理员");

        disable(MASTER, factory).andExpect(status().isOk()).andExpect(jsonPath("$.data.account_type").value("platform_admin"))
                .andExpect(jsonPath("$.data.status").value("disabled")).andExpect(jsonPath("$.data.active_count").value(before - 2))
                .andExpect(jsonPath("$.data.remaining_high_risk_permissions.length()").value(0));
        mockMvc.perform(get("/api/v1/access/effective-permissions").with(factorySession)).andExpect(status().isUnauthorized());
        login(factory).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail_code").value("USER_NOT_ACTIVE"));
        assertThat(jdbc.queryForObject("SELECT status FROM auth_credentials WHERE user_id = ?", String.class, factory)).isEqualTo("disabled");
        notEligible(disable(MASTER, factory), "不是在用的平台管理员");
    }

    /** 同综合体持分配权限的人动不了平台管理员的角色、岗位、范围、单独授权、临时授权、模板，也看不了他的有效权限；对普通员工照旧。人事单仍由直接上级办。 */
    @Test
    void onlyAdminsAndTheMasterChangeAnAdminsGrants() throws Exception {
        signIn();
        limit(admins() + 1, 1, admins() + 9).andExpect(status().isOk());
        String admin = employee("adm");
        String clerk = employee("clk");
        String operator = "usr_pad_opr_" + s;
        sessions.put(operator, web.staff(operator, "staff", project, null, "access.role.assign", "access.user.view", "access.staff_level.manage",
                "access.temporary_grant.create", "access.grant_request.apply", "access.permission_template.apply", "access.permission_template.manage",
                "staff.profile.view"));
        String role = "role_pad_low_" + s;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) VALUES (?, ?, '平台管理员防线', 'project', 'active', now())",
                role, "平台管理员防线角色" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'staff.profile.view')", role);
        String template = "tpl_pad_" + s;
        jdbc.update("INSERT INTO permission_templates (id, template_code, template_name, template_type, owner_scope_type, owner_scope_id, usage_mode, single_use,"
                + " status, reason, created_at, updated_at) VALUES (?, ?, ?, 'base', 'project', ?, 'merge', FALSE, 'active', '平台管理员防线', now(), now())",
                template, template, "平台管理员防线模板" + s, project);
        jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive)"
                + " VALUES (?, 'staff.profile.view', 'grant', 'project', FALSE)", template);
        appoint(MASTER, admin).andExpect(status().isOk());

        for (String target : List.of(admin, clerk)) {
            Map<String, ResultActions> tries = new java.util.LinkedHashMap<>();
            tries.put("分配角色", send(operator, post("/api/v1/access/role-assignments"), body("rol", "user_id", target, "role_id", role)));
            tries.put("取消角色", send(operator, post("/api/v1/access/role-assignments/unassign"), body("unr", "user_id", target, "role_id", role)));
            tries.put("设拒绝", send(operator, post("/api/v1/access/users/" + target + "/permission-overrides"),
                    body("deny", "permission_codes", List.of("staff.profile.view"), "effect", "deny", "reason", "收窄")));
            tries.put("解除拒绝", send(operator, post("/api/v1/access/users/" + target + "/permission-overrides/remove"),
                    body("undo", "permission_codes", List.of("staff.profile.view"), "effect", "deny", "reason", "放开")));
            tries.put("临时授权", send(operator, post("/api/v1/access/temporary-grants"), body("tmp", "target_user_id", target, "permission_codes",
                    List.of("staff.profile.view"), "valid_until", Instant.now().plusSeconds(7200).toString(), "reason", "代班")));
            tries.put("套用模板", send(operator, post("/api/v1/access/permission-templates/" + template + "/apply"),
                    body("apl", "template_id", template, "target_user_ids", List.of(target))));
            tries.put("看有效权限", send(operator, get("/api/v1/access/users/" + target + "/effective-permissions"), null));
            for (var tried : tries.entrySet()) {
                assertThat(outcome(tried.getValue())).as(tried.getKey() + "：" + (target.equals(admin) ? "平台管理员" : "普通员工"))
                        .isEqualTo(target.equals(admin) ? "403 PLATFORM_ADMIN_REQUIRED" : "200 ");
            }
        }
        // 定岗、改范围、改职级、提授权申请对普通员工还要另配岗位，只核平台管理员这一面
        assertThat(outcome(send(operator, put("/api/v1/access/users/" + admin + "/position"), body("pos", "position_code", "pos_pad_" + s,
                "staff_level_id", "lvl_m1_lower")))).isEqualTo("403 PLATFORM_ADMIN_REQUIRED");
        assertThat(outcome(send(operator, put("/api/v1/access/users/" + admin + "/scope"), body("scp", "organization_id", project, "merchant_id", "mch_pad_" + s,
                "position_code", "pos_pad_" + s, "staff_level_id", "lvl_m1_lower", "reason", "改挂")))).isEqualTo("403 PLATFORM_ADMIN_REQUIRED");
        assertThat(outcome(send(operator, put("/api/v1/access/users/" + admin + "/staff-level"), body("lvl", "staff_level_id", "lvl_m1_lower"))))
                .isEqualTo("403 PLATFORM_ADMIN_REQUIRED");
        assertThat(outcome(send(operator, post("/api/v1/access/grant-requests"), body("req", "request_type", "user_permission_grant", "target_user_id", admin,
                "permission_codes", List.of(REFUND), "reason", "单独授予")))).isEqualTo("403 PLATFORM_ADMIN_REQUIRED");
        // 平台管理员也在用的模板，同综合体的人改不了
        jdbc.update("INSERT INTO permission_template_applications (id, template_id, target_type, target_id, applied_at) VALUES (?, ?, 'user', ?, now())",
                "pta_pad_" + s, template, admin);
        assertThat(outcome(send(operator, put("/api/v1/access/permission-templates/" + template), body("edt", "template_name", "平台管理员防线模板" + s,
                "template_type", "base", "permission_codes", List.of("staff.profile.view"))))).isEqualTo("403 PLATFORM_ADMIN_REQUIRED");

        // 最高权限照旧能办；人事单照旧：本综合体人事发起奖励，直接上级批
        send(MASTER, get("/api/v1/access/users/" + admin + "/effective-permissions"), null).andExpect(status().isOk());
        String hr = hr();
        String personnel = employee("per", MANAGER);
        String review = data(send(personnel, post("/api/v1/staff/payroll/adjustments"), body("adj", "user_id", admin, "month", "2026-03", "adj_type", "bonus",
                "amount_cent", 1000, "reason", "本月服务奖励")).andExpect(status().isOk())).path("review_id").asText();
        for (String approver : List.of(boss, MASTER, hr)) {
            approve(approver, review).andExpect(status().isOk());
        }
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM staff_payroll_adjustments WHERE user_id = ?", Long.class, admin)).isEqualTo(1000);
    }

    // ---------- 1103-R3 停岗、离职收回 ----------

    @ParameterizedTest
    @ValueSource(strings = {"suspended", "departed"})
    void stoppingWorkTakesTheIdentityBackForGood(String stop) throws Exception {
        signIn();
        limit(admins() + 1, 1, admins() + 9).andExpect(status().isOk());
        String phone = ("departed".equals(stop) ? "1392" : "1393") + s.substring(s.length() - 7);
        String clerk = hired(phone);
        String hr = hr();
        appoint(MASTER, clerk).andExpect(status().isOk());
        int before = admins();

        String review = employment(clerk, stop);
        for (String approver : List.of(hr, MASTER)) {
            assertThat(accountType(clerk)).isEqualTo("platform_admin");
            approve(approver, review).andExpect(status().isOk());
        }
        assertThat(accountType(clerk)).isEqualTo("staff");
        assertThat(admins()).isEqualTo(before - 1);
        assertThat(jdbc.queryForObject("SELECT metadata->>'review_id' FROM audit_events WHERE event_name = 'access.platform_admin.revoked_on_employment_stop'"
                + " AND business_id = ?", String.class, clerk)).isEqualTo(review);

        String back = employment(clerk, "employed");
        for (String approver : List.of(hr, MASTER)) {
            approve(approver, back).andExpect(status().isOk());
        }
        login(phone).andExpect(status().isOk()).andExpect(jsonPath("$.data.user.account_type").value("staff"));
        open(token(phone)).andExpect(status().isForbidden());
    }

    // ---------- 夹具 ----------

    /** 最高权限登录；直接上级一名，他的上级是最高权限。 */
    private void signIn() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        sessions.put(MASTER, web.master());
        jdbc.update("INSERT INTO approval_lines (line_code, line_name, min_start_rank, status) VALUES (?, ?, 1, 'active') ON CONFLICT DO NOTHING",
                "dept_pad_" + s, "平台管理员测试部门" + s);
        boss = "usr_pad_boss_" + s;
        sessions.put(boss, web.staff(boss, "staff", project, null, MANAGER));
        superior(boss, MASTER);
    }

    /** 已审核通过、在职、有直接上级的平台员工，口令登录。 */
    private String employee(String tag, String... permissions) throws Exception {
        String user = "usr_pad_" + tag + "_" + s;
        sessions.put(user, web.staff(user, "staff", project, null, permissions));
        profile(user, "员工" + s);
        superior(user, boss);
        return user;
    }

    /** 走真实入职审批，用档案手机号登录。 */
    private String hired(String phone) throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "平台管理员测试综合体" + s);
        String profile = staff.saveProfile(new StaffProfileRecord("staff_pad_" + System.nanoTime(), project, null, null, "运维员" + s, phone, null, null,
                "submitted", null, null, null, "active", Instant.now(), Instant.now())).id();
        send(MASTER, post("/api/v1/staff/registrations/" + profile + "/review"), body("reg", "decision", "approve", "initial_password",
                WebLoginFixture.PASSWORD)).andExpect(status().isOk());
        jdbc.update("UPDATE staff_profiles SET employment_status = 'employed' WHERE id = ?", profile);
        superior("usr_" + profile, boss);
        return "usr_" + profile;
    }

    private String hr() throws Exception {
        String user = "usr_pad_hr_" + s;
        sessions.put(user, web.staff(user, "staff", project, null, "staff.hr.review", "governance.supervisor_review.view", "governance.supervisor_review.approve"));
        jdbc.update("UPDATE approval_lines SET hr_final_approver_id = ? WHERE line_code = ?", user, "dept_pad_" + s);
        return user;
    }

    private void profile(String user, String name) {
        staff.saveProfile(new StaffProfileRecord("stf_" + user, project, null, user, name, null, null, null, "approved", null, null, null, "active",
                Instant.now(), Instant.now()));
        jdbc.update("UPDATE staff_profiles SET employment_status = 'employed' WHERE user_id = ?", user);
    }

    private void superior(String user, String above) {
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id, line_code, updated_by) VALUES (?, ?, ?, 'fixture-pad')", user, above, "dept_pad_" + s);
    }

    // ---------- 请求 ----------

    private ResultActions limit(Integer value, Integer min, Integer max) throws Exception {
        return send(MASTER, put(ADMINS + "/limit"), body("lim", "limit_value", value, "min_value", min, "max_value", max, "reason", "定人数"));
    }

    private ResultActions appoint(String who, String user) throws Exception {
        return send(who, post(ADMINS + "/" + user), body("apt", "reason", "日常运维"));
    }

    private ResultActions disable(String who, String user) throws Exception {
        return send(who, post(ADMINS + "/" + user + "/disable"), body("dis", "reason", "换人"));
    }

    private String employment(String user, String to) throws Exception {
        return data(send(boss, post("/api/v1/staff/profiles/" + user.substring("usr_".length()) + "/employment-status"),
                body("emp", "employment_status", to, "reason", "人事变动")).andExpect(status().isOk())).path("review_id").asText();
    }

    private ResultActions approve(String who, String review) throws Exception {
        return send(who, post(REVIEWS + "/" + review + "/approve"), body("apv", "decision", "approved", "comment", "已核对"));
    }

    /** 平台治理接口：全部账号清单。 */
    private ResultActions open(String token) throws Exception {
        return mockMvc.perform(get("/api/v1/access/users").header("Authorization", token));
    }

    private String token(String loginName) throws Exception {
        return "Bearer " + data(login(loginName).andExpect(status().isOk())).path("access_token").asText();
    }

    private ResultActions login(String loginName) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("login_name", loginName, "password", WebLoginFixture.PASSWORD))));
    }

    private ResultActions send(String who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform((body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .with(sessions.get(who)));
    }

    private Map<String, Object> body(String tag, Object... pairs) {
        Map<String, Object> result = new HashMap<>();
        result.put("idempotency_key", "pad-" + tag + "-" + s + "-" + (++seq));
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    // ---------- 读数 ----------

    private int admins() {
        return jdbc.queryForObject("SELECT count(*) FROM access_users WHERE account_type = 'platform_admin' AND status = 'active'", Integer.class);
    }

    private String accountType(String user) {
        return jdbc.queryForObject("SELECT account_type FROM access_users WHERE id = ?", String.class, user);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private static JsonNode item(JsonNode view, String user) {
        for (JsonNode row : view.path("items")) {
            if (user.equals(row.path("user_id").asText())) {
                return row;
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private String outcome(ResultActions result) throws Exception {
        var response = result.andReturn().getResponse();
        return response.getStatus() + " " + json.readTree(response.getContentAsByteArray()).path("detail_code").asText("");
    }

    /** 设不了，账号类型不变。 */
    private void refused(String user, String why) throws Exception {
        String before = accountType(user);
        notEligible(appoint(MASTER, user), why);
        assertThat(accountType(user)).isEqualTo(before);
    }

    private static void notEligible(ResultActions result, String why) throws Exception {
        error(result, 409, "PLATFORM_ADMIN_NOT_ELIGIBLE").andExpect(jsonPath("$.message").value(containsString(why)));
    }

    private static ResultActions error(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status)).andExpect(jsonPath("$.detail_code").value(code));
    }

    private static <T> T perform(java.util.concurrent.Callable<T> call) {
        try {
            return call.call();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
