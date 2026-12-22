package com.complex.platform.facility;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.RoleRecord;
import com.complex.platform.access.TemporaryGrant;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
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
 * 第十八批 EM 段第 473 条（prod 档、真库、真实网页登录、蛇形键）。依据：操作员 2026-12-01 判-5「三处都拦，不能自己确认自己」（楼宇巡检人不能确认自己巡检的任务，
 * 最高权限除外）；PGM:844「……都要主管确认闭环。」；第十八批裁决 97②「待办＋可配期限升级」。整改人、复检人也不能确认，是比照游乐安全巡检推出。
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
class FacilityInspectionSelfConfirmJdbcIntegrationTests {

    private static final String BASE = "/api/v1/facility/inspections";
    private static final String INSPECT = "facility.inspection.manage";
    private static final String WORK_ORDER = "facility.work_order.manage";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private AccessRepository accessRepository;

    private final String s = String.valueOf(System.nanoTime());
    private final String projectA = "prj_em473_a_" + s;
    private final String projectB = "prj_em473_b_" + s;
    private WebLoginFixture logins;

    @BeforeEach
    void seed() {
        logins = new WebLoginFixture(mockMvc, jdbc);
        for (String project : List.of(projectA, projectB)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','巡检确认回归综合体','active',now(),now())", project);
        }
    }

    /** R1 ①③：员工、平台管理员自己巡检的轻记录都不能自己确认，任务仍停在发现异常；换一名主管能确认。 */
    @Test
    void inspectorCannotConfirmOwnRecordButAnotherSupervisorCan() throws Exception {
        RequestPostProcessor other = staff("other", "staff", INSPECT);
        for (RequestPostProcessor inspector : List.of(staff("ins", "staff", INSPECT), staff("adm", "platform_admin", INSPECT))) {
            String task = abnormal(inspector, projectA);

            assertSelfConfirmRejected(inspector, task);
            assertThat(taskStatus(task)).isEqualTo("abnormal");

            confirm(other, task).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
        }
    }

    /** R1 ②⑥：巡检人能把自己的轻记录转整改工单；整改、复检后，巡检人、整改人（工单处理人）、复检人都不能确认，没经手的主管能确认。 */
    @Test
    void repairerAndRecheckerCannotConfirmEither() throws Exception {
        RequestPostProcessor inspector = staff("ins", "staff", INSPECT);
        RequestPostProcessor repairer = staff("rep", "staff", INSPECT);
        RequestPostProcessor rechecker = staff("rec", "staff", INSPECT);
        RequestPostProcessor other = staff("other", "staff", INSPECT, WORK_ORDER);
        String task = abnormal(inspector, projectA);
        act(inspector, task, "convert-to-work-order").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("rectifying"));
        String order = jdbc.queryForObject("SELECT work_order_id FROM facility_inspection_tasks WHERE id=?", String.class, task);
        send(other, "/api/v1/facility/work-orders/" + order + "/assign", Map.of("assignee_id", user("rep"))).andExpect(status().isOk());
        act(rechecker, task, "recheck").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("rechecked"));

        for (RequestPostProcessor handler : List.of(inspector, repairer, rechecker)) {
            assertSelfConfirmRejected(handler, task);
        }
        assertThat(taskStatus(task)).isEqualTo("rechecked");
        confirm(other, task).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** R1 ④：最高权限本人巡检的可以本人确认（操作员 2026-12-01 判-5「最高权限除外」）。 */
    @Test
    void masterAuthorityMayConfirmOwnRecord() throws Exception {
        RequestPostProcessor master = logins.master();
        confirm(master, abnormal(master, projectA)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** R1 ⑤：待办升级给了直接上级，上级本人就是巡检人时同样不能确认。 */
    @Test
    void escalatedSuperiorWhoInspectedCannotConfirm() throws Exception {
        RequestPostProcessor inspector = staff("ins", "staff", INSPECT);
        String task = abnormal(inspector, projectA);
        escalate(task, projectA, user("ins"));

        assertSelfConfirmRejected(inspector, task);
        assertThat(taskStatus(task)).isEqualTo("abnormal");
    }

    /**
     * R2 ①～④：收到待办的物业主管（只持 facility.work_order.manage）对管得到的项目能确认、能转整改工单，管不到的项目 403；两个码都没有、也没升级给他的 403；
     * 外包账号照旧 403 PLATFORM_SCOPE_REQUIRED。
     */
    @Test
    void propertySupervisorHandlesTasksOfReachableProjectsOnly() throws Exception {
        RequestPostProcessor inspector = staff("ins", "staff", INSPECT);
        RequestPostProcessor supervisor = staff("sup", "staff", WORK_ORDER);
        String first = abnormal(inspector, projectA);
        String second = abnormal(inspector, projectA);
        String elsewhere = abnormal(logins.staff(user("insb"), "staff", projectB, null, INSPECT), projectB);

        confirm(supervisor, first).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
        act(supervisor, second, "convert-to-work-order").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("rectifying"));
        assertDenied(supervisor, elsewhere, "CROSS_PROJECT_FORBIDDEN");
        assertDenied(staff("plain", "staff"), elsewhere, "PERMISSION_DENIED");
        assertDenied(staff("vendor", "outsourced_vendor", "facility.inspection.view_assigned"), elsewhere, "PLATFORM_SCOPE_REQUIRED");
        assertThat(taskStatus(elsewhere)).isEqualTo("abnormal");
    }

    /** R2 ⑤：只有一次性巡检管理授权的人确认第一张即用掉该授权，同编号重发返回第一次的结果，第二张 403。 */
    @Test
    void singleUseGrantConfirmsOneTaskOnly() throws Exception {
        RequestPostProcessor inspector = staff("ins", "staff", INSPECT);
        String first = abnormal(inspector, projectA);
        String second = abnormal(inspector, projectA);
        RequestPostProcessor once = staff("once", "staff");
        Instant now = Instant.now();
        accessRepository.createTemporaryGrant(new TemporaryGrant(UUID.randomUUID().toString(), user("once"), List.of(INSPECT), now.minusSeconds(3600),
                now.plusSeconds(86_400), true, false, "active", "巡检确认回归单次授权", "seed-admin", now, null, null));

        confirm(once, first).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT consumed FROM temporary_permission_grants WHERE subject_id=?", Boolean.class, user("once"))).isTrue();
        confirm(once, first).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true)).andExpect(jsonPath("$.data.id").value(first));
        assertDenied(once, second, "PERMISSION_DENIED");
    }

    /** R2 ⑥：巡检管理权只到甲项目、工单管理权只到乙项目的人，能确认乙项目的任务（逐码判；两码一起传会取交集变 403）。 */
    @Test
    void eachPermissionCodeIsCheckedAgainstItsOwnProjects() throws Exception {
        RequestPostProcessor both = staff("both", "staff");
        ticked("ins", INSPECT, projectA);
        ticked("wo", WORK_ORDER, projectB);
        String task = abnormal(logins.staff(user("insb"), "staff", projectB, null, INSPECT), projectB);

        confirm(both, task).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /**
     * R3：待确认清单只列当前账号能办的——物业主管看到本项目发现异常与已复检两张，看不到别的项目；被升级的直接上级（无任何设施权限码）只看到升级给他的那张；
     * 巡检人本人那行标 self_handled；最高权限都看得到且不标；没有可办任务的员工空表 200；外包、商户账号 403。
     */
    @Test
    void confirmTodosListOnlyWhatTheCurrentAccountCanHandle() throws Exception {
        RequestPostProcessor inspector = staff("ins", "staff", INSPECT);
        profile("ins", "巡检员甲");
        String light = abnormal(inspector, projectA);
        String rechecked = abnormal(inspector, projectA);
        act(inspector, rechecked, "convert-to-work-order").andExpect(status().isOk());
        act(inspector, rechecked, "recheck").andExpect(status().isOk());
        String elsewhere = abnormal(logins.staff(user("insb"), "staff", projectB, null, INSPECT), projectB);
        escalate(light, projectA, user("boss"));

        Map<String, JsonNode> supervisor = todos(staff("sup", "staff", WORK_ORDER));
        assertThat(supervisor.keySet()).containsExactlyInAnyOrder(light, rechecked);
        JsonNode row = supervisor.get(light);
        String inspectorName = "巡检员甲（" + user("ins") + "）";
        assertThat(row.path("title").asText()).isEqualTo("消防栓巡检");
        assertThat(row.path("inspection_type").asText()).isEqualTo("fire");
        assertThat(row.path("status").asText()).isEqualTo("abnormal");
        assertThat(row.path("abnormal_note").asText()).isEqualTo("消防栓箱门松动");
        assertThat(row.path("inspector_name").asText()).isEqualTo(inspectorName);
        assertThat(row.path("rechecked_by_name").isNull()).isTrue();
        assertThat(row.path("submitted_at").asText()).isNotBlank();
        assertThat(row.path("confirm_due_at").asText()).startsWith("2026-07-03T");
        assertThat(row.path("escalated_to_me").asBoolean()).isFalse();
        assertThat(row.path("self_handled").asBoolean()).isFalse();
        assertThat(supervisor.get(rechecked).path("status").asText()).isEqualTo("rechecked");
        assertThat(supervisor.get(rechecked).path("rechecked_by_name").asText()).isEqualTo(inspectorName);
        assertThat(supervisor.get(rechecked).path("confirm_due_at").isNull()).as("作业还没列入时为空").isTrue();

        Map<String, JsonNode> boss = todos(staff("boss", "staff"));
        assertThat(boss.keySet()).containsExactly(light);
        assertThat(boss.get(light).path("escalated_to_me").asBoolean()).isTrue();
        assertThat(todos(inspector).get(light).path("self_handled").asBoolean()).isTrue();
        RequestPostProcessor masterLogin = logins.master();
        String byMaster = abnormal(masterLogin, projectB);
        Map<String, JsonNode> master = todos(masterLogin);
        assertThat(master.keySet()).contains(light, rechecked, elsewhere, byMaster);
        assertThat(master.get(byMaster).path("self_handled").asBoolean()).isFalse();

        assertThat(todos(staff("plain", "staff"))).isEmpty();
        String merchant = "mch_em473_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'巡检回归商户','retail',?,'active',now(),now())",
                merchant, projectA);
        for (RequestPostProcessor outsider : List.of(staff("vendor", "outsourced_vendor", "facility.inspection.view_assigned"),
                logins.staff(user("mch"), "staff", projectA, merchant, WORK_ORDER))) {
            mockMvc.perform(get(BASE + "/confirm-todos").with(outsider)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        }
    }

    private String user(String tag) {
        return "usr_em473_" + tag + "_" + s;
    }

    private RequestPostProcessor staff(String tag, String accountType, String... permissions) throws Exception {
        return logins.staff(user(tag), accountType, projectA, null, permissions);
    }

    private void profile(String tag, String name) {
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,NULL,?,?,'approved','active',now(),now())", "stf_" + user(tag), projectA, user(tag), name);
    }

    /** 给「both」账号挂一个只勾了某项目的可跨项目角色。 */
    private void ticked(String tag, String permission, String project) {
        String role = "role_em473_" + tag + "_" + s;
        accessRepository.createRole(new RoleRecord(role, "巡检确认跨项目角色" + tag + s, null, "project", "active", Instant.now(), List.of(permission), null,
                false, List.of(project)));
        accessRepository.assignUserRole(user("both"), role);
    }

    /** 某人对巡检中的任务提交轻记录，返回停在发现异常的任务号。 */
    private String abnormal(RequestPostProcessor inspector, String project) throws Exception {
        String task = "fitask_em473_" + UUID.randomUUID();
        jdbc.update("INSERT INTO facility_inspection_tasks(id,inspection_type,status,title,project_id) VALUES(?,'fire','in_progress','消防栓巡检',?)", task, project);
        send(inspector, BASE + "/tasks/" + task + "/records",
                Map.of("result", "abnormal", "abnormal_note", "消防栓箱门松动", "abnormal_level", "light")).andExpect(status().isOk());
        return task;
    }

    /** 发现异常阶段的待办已升级给某账号（列入、提醒、升级时刻用固定日期）。 */
    private void escalate(String task, String project, String userId) {
        jdbc.update("INSERT INTO facility_inspection_confirm_todos(task_id,project_id,listed_at,remind_due_at,escalate_due_at,reminded_at,escalated_at,escalated_to)"
                + " VALUES(?,?,'2026-06-30T02:00:00Z','2026-07-03T02:00:00Z','2026-07-08T02:00:00Z','2026-07-03T02:01:00Z','2026-07-08T02:01:00Z',ARRAY[?])",
                task, project, userId);
    }

    private ResultActions confirm(RequestPostProcessor who, String task) throws Exception {
        return act(who, task, "supervisor-confirm");
    }

    private ResultActions act(RequestPostProcessor who, String task, String action) throws Exception {
        return send(who, BASE + "/tasks/" + task + "/" + action, Map.of("note", "已核"));
    }

    /** 请求编号按地址固定：同一人对同一入口再发一次就是同编号重发。 */
    private ResultActions send(RequestPostProcessor who, String url, Map<String, Object> body) throws Exception {
        Map<String, Object> request = new TreeMap<>(body);
        request.put("idempotency_key", "em473-" + UUID.nameUUIDFromBytes(url.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return mockMvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(request)));
    }

    private void assertSelfConfirmRejected(RequestPostProcessor who, String task) throws Exception {
        confirm(who, task).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("本任务的巡检人、整改人、复检人不能自己主管确认，须由其他主管或最高权限确认"));
    }

    private void assertDenied(RequestPostProcessor who, String task, String code) throws Exception {
        for (String action : List.of("supervisor-confirm", "convert-to-work-order")) {
            act(who, task, action).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value(code));
        }
    }

    private Map<String, JsonNode> todos(RequestPostProcessor who) throws Exception {
        Map<String, JsonNode> rows = new TreeMap<>();
        json.readTree(mockMvc.perform(get(BASE + "/confirm-todos").with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).at("/data/items").forEach(item -> rows.put(item.path("task_id").asText(), item));
        return rows;
    }

    private String taskStatus(String task) {
        return jdbc.queryForObject("SELECT status FROM facility_inspection_tasks WHERE id=?", String.class, task);
    }
}
