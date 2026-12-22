package com.complex.platform.facility;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.StaffRequestFixture;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CV 段第 427 条（真库、真实入口、真实授权链、蛇形键）。依据：第十八批裁决 97②「待办＋可配期限升级」：列进楼宇主管的待办；超过可配天数（出厂默认
 * 例如 3 天）先提醒主管，再超期升级给他的直接上级；PGM:529「任一业务审批节点超过后台配置的时限（业务参数，按审批类型可配，出厂默认 3 个工作日……须同时配置
 * 上下限）未处理的，系统自动提醒并升级到该节点的上一级……不得默认通过，也不得默认拒绝」。升级后直接上级本人在该任务上不持楼宇巡检权限、不核项目范围也能
 * 主管确认或转整改工单（同第十八批裁决 37 包厢关台未付清待办升级后店长能办）。
 *
 * <p>夹具随测试事务回滚：项目、物业主管（持 facility.work_order.manage 与 facility.inspection.manage，有员工档案）、其直接上级（不持任何权限，有员工档案，
 * org_hierarchy 一行）、内部巡检人（只持 facility.inspection.manage 与 facility.inspection.record_assigned，有员工档案）。作业每轮扫全库停在发现异常的任务，
 * 共享库里别的任务也会被扫到，断言只看本例任务与收件人。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class FacilityInspectionConfirmTodoJdbcIntegrationTests {

    private static final String BASE = "/api/v1/facility/inspections/tasks/";
    private static final String ACTION = "facility.inspection.supervisor_confirm";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private FacilityInspectionConfirmTodoJob job;
    @Autowired private SupervisorReviewService reviews;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_cv427t_" + s;
    private final String template = "fit_cv427t_" + s;
    private final String supervisorId = "usr_cv427t_sup_" + s;
    private final String superiorId = "usr_cv427t_boss_" + s;
    private final String inspectorId = "usr_cv427t_ins_" + s;
    private RequestPostProcessor supervisor;
    private RequestPostProcessor superior;
    private RequestPostProcessor inspector;
    private RequestPostProcessor admin;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','巡检待办回归综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO facility_inspection_templates(id,name,inspection_type,abnormal_mode,project_id) VALUES(?,'消防栓巡检','fire','light',?)",
                template, project);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        supervisor = staffs.staff(supervisorId, "staff", project, null, "facility.work_order.manage", "facility.inspection.manage");
        superior = staffs.staff(superiorId, "staff", project, null);
        inspector = staffs.staff(inspectorId, "staff", project, null, "facility.inspection.manage", "facility.inspection.record_assigned");
        admin = staffs.staff("usr_cv427t_adm_" + s, "staff", project, null, "admission.policy.manage");
        List.of(supervisorId, superiorId, inspectorId).forEach(this::profile);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", supervisorId, superiorId);
    }

    /** 列进待办通知物业主管（巡检人、上级不收）；到提醒期限提醒物业主管；到升级期限通知其直接上级；同一时刻再跑不重发；三段各留痕一条。 */
    @Test
    void lightRecordListsTodoThenRemindsThenEscalatesOnce() throws Exception {
        String task = submitLight("t1");

        job.run(Instant.now());

        assertThat(todos(task)).isEqualTo(1);
        Instant remindDue = at("remind_due_at", task);
        Instant escalateDue = at("escalate_due_at", task);
        Instant submitted = jdbc.queryForObject("SELECT completed_at FROM facility_inspection_tasks WHERE id=?", Timestamp.class, task).toInstant();
        assertThat(remindDue).isEqualTo(reviews.deadlineFrom(ACTION, submitted));
        assertThat(escalateDue).isEqualTo(reviews.deadlineFrom(ACTION, remindDue));
        assertThat(titles(supervisorId)).containsExactly("楼宇巡检轻记录待主管确认：消防栓巡检 t1");
        assertThat(titles(inspectorId)).isEmpty();
        assertThat(titles(superiorId)).isEmpty();

        job.run(remindDue.plusSeconds(1));
        assertThat(titles(supervisorId)).hasSize(2).contains("楼宇巡检轻记录已超过确认期限仍未确认：消防栓巡检 t1");
        assertThat(titles(superiorId)).isEmpty();

        job.run(escalateDue.plusSeconds(1));
        assertThat(titles(superiorId)).containsExactly("楼宇巡检轻记录待确认已超期，升级由您处理：消防栓巡检 t1");
        job.run(escalateDue.plusSeconds(1));
        assertThat(titles(supervisorId)).hasSize(2);
        assertThat(titles(superiorId)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='facility.inspection_confirm_todo_notified'"
                + " AND metadata->>'project_id'=?", Integer.class, project)).isEqualTo(3);
    }

    /** 到期前主管确认关闭：任务离开发现异常，之后到期不再提醒、不再升级。 */
    @Test
    void confirmedTaskStopsReminding() throws Exception {
        String task = submitLight("t2");
        job.run(Instant.now());
        assertThat(todos(task)).isEqualTo(1);
        Instant escalateDue = at("escalate_due_at", task);

        act(supervisor, task, "supervisor-confirm", "t2").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
        job.run(escalateDue.plusSeconds(1));

        assertThat(titles(supervisorId)).hasSize(1);
        assertThat(titles(superiorId)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM facility_inspection_confirm_todos WHERE task_id=? AND reminded_at IS NULL"
                + " AND escalated_at IS NULL", Integer.class, task)).isEqualTo(1);
    }

    /** 审批时限清单里把「楼宇巡检主管确认」改为 5 个工作日（下限 2、上限 10）后，新进待办的提醒期限＝提交时刻加 5 个工作日。 */
    @Test
    void configuredDeadlineDrivesDue() throws Exception {
        mockMvc.perform(put("/api/v1/platform/approval-deadlines/" + ACTION).with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"cv427t-dl-" + s + "\",\"deadline_working_days\":5,\"min_working_days\":2,\"max_working_days\":10}"))
                .andExpect(status().isOk());
        String task = submitLight("t3");

        job.run(Instant.now());

        assertThat(todos(task)).isEqualTo(1);
        Instant submitted = jdbc.queryForObject("SELECT completed_at FROM facility_inspection_tasks WHERE id=?", Timestamp.class, task).toInstant();
        assertThat(at("remind_due_at", task)).isEqualTo(reviews.addWorkingDays(submitted, 5));
    }

    /** 第十八批 CV 段 A-08②：待办升级后，直接上级不持楼宇巡检权限也能在该任务上主管确认、转整改工单；留痕记上级本人。 */
    @Test
    void escalatedSuperiorWithoutPermissionCanConfirmAndConvert() throws Exception {
        String toConfirm = submitLight("e1");
        String toConvert = submitLight("e2");
        job.run(Instant.now());
        assertThat(todos(toConfirm) + todos(toConvert)).isEqualTo(2);
        Instant due = at("escalate_due_at", toConfirm).isAfter(at("escalate_due_at", toConvert))
                ? at("escalate_due_at", toConfirm) : at("escalate_due_at", toConvert);

        job.run(due.plusSeconds(1));

        act(superior, toConfirm, "supervisor-confirm", "e1").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
        act(superior, toConvert, "convert-to-work-order", "e2").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("rectifying"));
        assertThat(jdbc.queryForObject("SELECT work_order_id FROM facility_inspection_tasks WHERE id=?", String.class, toConvert)).isNotBlank();
        assertThat(actor("facility.inspection_task_closed", toConfirm)).isEqualTo(superiorId);
        assertThat(actor("facility.inspection_task_converted", toConvert)).isEqualTo(superiorId);
    }

    /** A-08②：待办还没升级时，同一上级不持权限照旧被拦（403 PERMISSION_DENIED），任务仍停在发现异常。 */
    @Test
    void notEscalatedSuperiorIsRejected() throws Exception {
        String task = submitLight("n1");
        job.run(Instant.now());

        act(superior, task, "supervisor-confirm", "n1c").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        act(superior, task, "convert-to-work-order", "n1w").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        assertThat(jdbc.queryForObject("SELECT status FROM facility_inspection_tasks WHERE id=?", String.class, task)).isEqualTo("abnormal");
    }

    /** 第十八批 EM 段 473-R2：巡检人本人就是物业主管、本项目另有一位主管——列入与提醒只发给另一位，巡检人一条没有。 */
    @Test
    void inspectorWhoIsSupervisorIsNotNotified() throws Exception {
        String second = "usr_em473t_sup2_" + s;
        new StaffRequestFixture(jdbc).staff(second, "staff", project, null, "facility.work_order.manage");
        profile(second);
        String task = submitLight("s1", supervisor);

        job.run(Instant.now());
        assertThat(titles(supervisorId)).isEmpty();
        assertThat(titles(second)).containsExactly("楼宇巡检轻记录待主管确认：消防栓巡检 s1");

        job.run(at("remind_due_at", task).plusSeconds(1));
        assertThat(titles(supervisorId)).isEmpty();
        assertThat(titles(second)).hasSize(2);
    }

    /** 473-R2：本项目只有巡检人这一位物业主管——列入与提醒不发给任何人，到升级期限照旧升级给他的直接上级。 */
    @Test
    void onlySupervisorWhoInspectedIsEscalatedToSuperior() throws Exception {
        String task = submitLight("s2", supervisor);

        job.run(Instant.now());
        job.run(at("remind_due_at", task).plusSeconds(1));
        assertThat(titles(supervisorId)).isEmpty();
        assertThat(titles(superiorId)).isEmpty();

        job.run(at("escalate_due_at", task).plusSeconds(1));
        assertThat(titles(supervisorId)).isEmpty();
        assertThat(titles(superiorId)).containsExactly("楼宇巡检轻记录待确认已超期，升级由您处理：消防栓巡检 s2");
    }

    /**
     * 473-R2（第十八批裁决 97②；PGM:846「整改后复检、主管确认闭环」）：整改后已复检的同样列待办、提醒、升级，期限从复检时刻起算，与发现异常各一行；
     * 确认关闭后不再提醒；升级后直接上级不持任何设施权限也能确认。
     */
    @Test
    void recheckedTaskIsListedRemindedAndEscalatedFromRecheckTime() throws Exception {
        String task = submitLight("r1");
        String closed = submitLight("r2");
        job.run(Instant.now());
        RequestPostProcessor rechecker = new StaffRequestFixture(jdbc).staff("usr_em473t_pa_" + s, "platform_admin", project, null,
                "facility.inspection.manage");
        for (String id : List.of(task, closed)) {
            act(supervisor, id, "convert-to-work-order", "cv" + id).andExpect(status().isOk());
            act(rechecker, id, "recheck", "re" + id).andExpect(status().isOk());
        }

        job.run(Instant.now());
        assertThat(titles(supervisorId)).contains("楼宇巡检整改已复检，待主管确认：消防栓巡检 r1", "楼宇巡检整改已复检，待主管确认：消防栓巡检 r2");
        assertThat(todos(task)).isEqualTo(2);
        Instant recheckedAt = jdbc.queryForObject("SELECT updated_at FROM facility_inspection_tasks WHERE id=?", Timestamp.class, task).toInstant();
        Instant remindDue = at("remind_due_at", task);
        Instant escalateDue = at("escalate_due_at", task);
        assertThat(remindDue).isEqualTo(reviews.deadlineFrom(ACTION, recheckedAt));
        assertThat(escalateDue).isEqualTo(reviews.deadlineFrom(ACTION, remindDue));

        act(supervisor, closed, "supervisor-confirm", "ok" + closed).andExpect(status().isOk());
        job.run(remindDue.plusSeconds(1));
        assertThat(titles(supervisorId)).contains("楼宇巡检整改已复检，超过确认期限仍未确认：消防栓巡检 r1")
                .doesNotContain("楼宇巡检整改已复检，超过确认期限仍未确认：消防栓巡检 r2");

        job.run(escalateDue.plusSeconds(1));
        assertThat(titles(superiorId)).containsExactly("楼宇巡检整改已复检待确认已超期，升级由您处理：消防栓巡检 r1");
        act(superior, task, "supervisor-confirm", "ok" + task).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** 473-R2：直接上级本人是经手人（这里是复检人）时他确认不了，升级再往上一级——他收不到通知，他的上级收到且能确认。 */
    @Test
    void escalationSkipsSuperiorWhoHandledTheTask() throws Exception {
        String upperId = "usr_em473t_upper_" + s;
        RequestPostProcessor upper = new StaffRequestFixture(jdbc).staff(upperId, "staff", project, null);
        profile(upperId);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", superiorId, upperId);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'facility.inspection.manage')", "role_" + superiorId);
        String task = submitLight("h1");
        act(supervisor, task, "convert-to-work-order", "h1w").andExpect(status().isOk());
        act(superior, task, "recheck", "h1r").andExpect(status().isOk());

        job.run(Instant.now());
        job.run(at("escalate_due_at", task).plusSeconds(1));

        assertThat(titles(superiorId)).isEmpty();
        assertThat(titles(upperId)).containsExactly("楼宇巡检整改已复检待确认已超期，升级由您处理：消防栓巡检 h1");
        act(upper, task, "supervisor-confirm", "h1c").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    private String submitLight(String tag) throws Exception {
        return submitLight(tag, inspector);
    }

    /** 某人对巡检中的任务提交轻记录，返回任务号。 */
    private String submitLight(String tag, RequestPostProcessor who) throws Exception {
        String id = "fitask_cv427t_" + tag + "_" + s;
        jdbc.update("INSERT INTO facility_inspection_tasks(id,template_id,inspection_type,status,title,assignee_id,project_id)"
                + " VALUES(?,?,'fire','in_progress',?,?,?)", id, template, "消防栓巡检 " + tag, inspectorId, project);
        mockMvc.perform(post(BASE + id + "/records").with(who).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"cv427t-rec-" + tag + "-" + s + "\",\"result\":\"abnormal\","
                                + "\"abnormal_note\":\"消防栓箱门松动\",\"abnormal_level\":\"light\"}"))
                .andExpect(status().isOk());
        return id;
    }

    private ResultActions act(RequestPostProcessor who, String task, String action, String tag) throws Exception {
        return mockMvc.perform(post(BASE + task + "/" + action).with(who)
                .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\":\"cv427t-" + tag + "-" + s + "\",\"note\":\"已核\"}"));
    }

    private void profile(String user) {
        jdbc.update("""
                INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, created_at, updated_at)
                VALUES (?, ?, NULL, ?, ?, 'approved', 'active', now(), now())""", "stf_" + user, project, user, "员工" + s);
    }

    private int todos(String task) {
        return jdbc.queryForObject("SELECT count(*) FROM facility_inspection_confirm_todos WHERE task_id=?", Integer.class, task);
    }

    /** 该任务最近列入的那一行待办（发现异常、已复检各一行）。 */
    private Instant at(String column, String task) {
        return jdbc.queryForObject("SELECT " + column + " FROM facility_inspection_confirm_todos WHERE task_id=? ORDER BY listed_at DESC LIMIT 1",
                Timestamp.class, task).toInstant();
    }

    private List<String> titles(String userId) {
        return jdbc.queryForList("""
                SELECT n.title FROM employee_notices n JOIN staff_profiles p ON p.id = n.staff_profile_id
                 WHERE p.user_id = ? ORDER BY n.created_at, n.title""", String.class, userId);
    }

    private String actor(String event, String task) {
        return jdbc.queryForObject("SELECT actor_id FROM audit_events WHERE event_name=? AND business_id=? AND event_result='success'",
                String.class, event, task);
    }
}
