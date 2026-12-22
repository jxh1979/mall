package com.complex.platform.facility;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.StaffRequestFixture;
import java.util.List;
import java.util.Map;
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
 * 第十八批 CG 段第 410 条 410-R1（真库、真实入口、真实授权链、蛇形键）。依据：PGM:846「发现异常支持「轻记录/重转整改工单」分级与「全部转整改工单」两种模式，
 * 整改后复检、主管确认闭环」；PGM:842「发现异常生成整改工单。」。模板 abnormal_mode=light（分级，不挂模板的任务同此）时，异常由巡检人提交时选轻重：
 * light 记录后任务停在发现异常、不建工单，主管确认后关闭（第十八批 CV 段第 427 条 427-R1，第十八批裁决 86）；heavy 转整改中并自动建整改工单；缺分级 400。to_work_order（全部转整改工单）不读分级，异常一律转工单。
 * 修复前分级模式只有「轻」一支：带 heavy 也直接关闭、不建工单；不带分级也照收。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class FacilityInspectionAbnormalLevelJdbcIntegrationTests {

    private static final String BASE = "/api/v1/facility/inspections/tasks/";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private FacilityInspectionRepository inspections;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_cg410_" + s;
    private final String graded = "fit_cg410_light_" + s;
    private final String allToWorkOrder = "fit_cg410_wo_" + s;
    private final String staffId = "usr_cg410_" + s;
    private RequestPostProcessor staff;
    private RequestPostProcessor supervisor;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','巡检分级回归综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO facility_inspection_templates(id,name,inspection_type,abnormal_mode,project_id) VALUES(?,'消防通道巡检','fire','light',?)",
                graded, project);
        jdbc.update("INSERT INTO facility_inspection_templates(id,name,inspection_type,abnormal_mode,project_id) VALUES(?,'消防泵房巡检','fire','to_work_order',?)",
                allToWorkOrder, project);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        staff = staffs.staff(staffId, "staff", project, null, "facility.inspection.manage",
                "facility.inspection.record_assigned");
        supervisor = staffs.staff("usr_cv427_sup_" + s, "staff", project, null, "facility.inspection.manage");
    }

    /** 分级模式选重：任务转整改中并回写整改工单，项目里多一张来源巡检的整改工单。 */
    @Test
    void gradedHeavyRaisesRectificationOrder() throws Exception {
        String task = task(graded, "in_progress");
        record(task, "heavy").andExpect(status().isOk());
        assertRectifying(task);
    }

    /**
     * 第十八批 CV 段第 427 条 427-R1（第十八批裁决 86「只有异常要确认」：记轻记录的停在「发现异常」，等主管确认才关闭；PGM:844「楼宇巡检与游乐设备安全巡检
     * 分开管理，但都要主管确认闭环。」；PGM:846）：分级模式选轻，记录后任务停在发现异常（完成时刻记提交时刻，第十八批裁决 97③）、不建工单；另一主管账号确认后关闭。
     */
    @Test
    void gradedLightStaysAbnormalUntilSupervisorConfirms() throws Exception {
        String task = task(graded, "in_progress");
        record(task, "light").andExpect(status().isOk());
        assertThat(taskStatus(task)).isEqualTo("abnormal");
        assertThat(jdbc.queryForObject("SELECT completed_at FROM facility_inspection_tasks WHERE id=?", java.sql.Timestamp.class, task)).isNotNull();
        assertThat(jdbc.queryForObject("SELECT work_order_id FROM facility_inspection_tasks WHERE id=?", String.class, task)).isNull();
        assertThat(inspectionWorkOrders()).isZero();

        mockMvc.perform(post(BASE + task + "/supervisor-confirm").with(supervisor).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"cv427-confirm-" + s + "\",\"note\":\"主管已核轻记录\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("closed"));
        assertThat(taskStatus(task)).isEqualTo("closed");
    }

    /** 分级模式不选轻重：400，不落记录，任务仍在巡检中。 */
    @Test
    void gradedWithoutLevelRejected() throws Exception {
        String task = task(graded, "in_progress");
        record(task, null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM facility_inspection_records WHERE task_id=?", Integer.class, task)).isZero();
        assertThat(taskStatus(task)).isEqualTo("in_progress");
    }

    /** 不挂模板的任务按分级：选重同样转整改工单。 */
    @Test
    void untemplatedHeavyRaisesRectificationOrder() throws Exception {
        String task = task(null, "in_progress");
        record(task, "heavy").andExpect(status().isOk());
        assertRectifying(task);
    }

    /** 全部转整改工单模式不读分级：带 light 也转整改工单。 */
    @Test
    void allToWorkOrderIgnoresLevel() throws Exception {
        String task = task(allToWorkOrder, "in_progress");
        record(task, "light").andExpect(status().isOk());
        assertRectifying(task);
    }

    /** 平台账号对待巡检任务上报异常、分级选重：同样转整改中并建整改工单。 */
    @Test
    void gradedExceptionReportHeavyRaisesRectificationOrder() throws Exception {
        String task = task(graded, "pending");
        send(BASE + task + "/report-exception",
                "{\"idempotency_key\":\"cg410-exc-" + s + "\",\"abnormal_note\":\"防火门闭门器损坏\",\"abnormal_level\":\"heavy\"}")
                .andExpect(status().isOk());
        assertRectifying(task);
    }

    /** 427-R1：对待巡检任务上报异常、分级选轻（外包上报同走此入口）：任务停在发现异常，不关闭、不建工单。 */
    @Test
    void gradedExceptionReportLightStaysAbnormal() throws Exception {
        String task = task(graded, "pending");
        send(BASE + task + "/report-exception",
                "{\"idempotency_key\":\"cv427-exc-" + s + "\",\"abnormal_note\":\"消防栓箱门松动\",\"abnormal_level\":\"light\"}")
                .andExpect(status().isOk());
        assertThat(taskStatus(task)).isEqualTo("abnormal");
        assertThat(inspectionWorkOrders()).isZero();
    }

    /**
     * 第十八批 CV 段第 427 条（第十八批裁决 97①「主管可转整改工单」：主管在等确认的轻记录上点「转整改工单」，任务转「整改中」并自动建整改工单，之后照旧复检、
     * 主管确认关闭）：做法同巡检人当场选重——工单提单方记原巡检人、说明取该轻记录的异常说明；同编号重发只建一张；任务完成时刻保留巡检人提交时的值（第十八批裁决 97③，外包完成数不因转单倒退）。修复前没有该入口（状态码断言即红）。
     */
    @Test
    void supervisorConvertsLightRecordToRectificationOrder() throws Exception {
        String task = task(graded, "in_progress");
        record(task, "light").andExpect(status().isOk());
        assertThat(taskStatus(task)).isEqualTo("abnormal");
        java.sql.Timestamp submitted = jdbc.queryForObject("SELECT completed_at FROM facility_inspection_tasks WHERE id=?", java.sql.Timestamp.class, task);

        String body = "{\"idempotency_key\":\"cv427-convert-" + s + "\",\"note\":\"轻记录要整改\"}";
        supervisorPost(task, "convert-to-work-order", body).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("rectifying"));
        assertRectifying(task);
        assertThat(jdbc.queryForObject("SELECT completed_at FROM facility_inspection_tasks WHERE id=?", java.sql.Timestamp.class, task))
                .as("转单保留巡检人提交时的完成时刻").isNotNull().isEqualTo(submitted);
        Map<String, Object> order = jdbc.queryForMap("SELECT reporter_id, description FROM facility_work_orders WHERE id ="
                + " (SELECT work_order_id FROM facility_inspection_tasks WHERE id=?)", task);
        assertThat(order).containsEntry("reporter_id", staffId).containsEntry("description", "消防通道被杂物堵住");
        supervisorPost(task, "convert-to-work-order", body).andExpect(status().isOk());
        assertThat(inspectionWorkOrders()).isEqualTo(1);

        supervisorPost(task, "recheck", "{\"idempotency_key\":\"cv427-recheck-" + s + "\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("rechecked"));
        // 第十八批 EM 段 473-R1：复检人不能再做主管确认，换一名主管。
        supervisor = new StaffRequestFixture(jdbc).staff("usr_em473l_" + s, "staff", project, null, "facility.inspection.manage");
        supervisorPost(task, "supervisor-confirm", "{\"idempotency_key\":\"cv427-close-" + s + "\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** 97①：只收发现异常（轻记录）待确认的任务——巡检中、选重后已在整改中的各 400 INVALID_STATE，不建单。 */
    @Test
    void convertRejectsTaskNotWaitingConfirm() throws Exception {
        String inProgress = task(graded, "in_progress");
        String heavy = task(graded, "in_progress", "heavy");
        record(heavy, "heavy").andExpect(status().isOk());

        for (String task : List.of(inProgress, heavy)) {
            supervisorPost(task, "convert-to-work-order", "{\"idempotency_key\":\"cv427-bad-" + task + "\"}")
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("INVALID_STATE"));
        }
        assertThat(inspectionWorkOrders()).isEqualTo(1);
        assertThat(taskStatus(inProgress)).isEqualTo("in_progress");
    }

    /**
     * 第十八批裁决 97③「提交即算做完」：轻记录和转整改工单两支都在巡检人提交时算外包这份做完（完成数加一）——巡检人完成数按完成时刻非空计（PGM:681）。
     * 修复前轻记录与选重都不写完成时刻（得 [2,0]）。
     */
    @Test
    void submittedAbnormalCountsAsAssigneeDone() throws Exception {
        String light = task(graded, "in_progress", "light");
        String heavy = task(graded, "in_progress", "heavy");
        record(light, "light").andExpect(status().isOk());
        record(heavy, "heavy").andExpect(status().isOk());

        assertThat(inspections.countCompletionByAssignees(List.of(staffId), project).get(staffId)).containsExactly(2, 2);
    }

    private ResultActions supervisorPost(String task, String action, String body) throws Exception {
        return mockMvc.perform(post(BASE + task + "/" + action).with(supervisor).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions record(String task, String level) throws Exception {
        String levelField = level == null ? "" : ",\"abnormal_level\":\"" + level + "\"";
        return send(BASE + task + "/records", "{\"idempotency_key\":\"cg410-rec-" + task + "\",\"result\":\"abnormal\","
                + "\"abnormal_note\":\"消防通道被杂物堵住\"" + levelField + "}");
    }

    private ResultActions send(String url, String body) throws Exception {
        return mockMvc.perform(post(url).with(staff).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void assertRectifying(String task) {
        assertThat(taskStatus(task)).isEqualTo("rectifying");
        assertThat(jdbc.queryForObject("SELECT work_order_id FROM facility_inspection_tasks WHERE id=?", String.class, task)).isNotBlank();
        assertThat(inspectionWorkOrders()).isEqualTo(1);
    }

    private int inspectionWorkOrders() {
        return jdbc.queryForObject("SELECT count(*) FROM facility_work_orders WHERE source='inspection' AND work_order_type='rectification'"
                + " AND project_id=?", Integer.class, project);
    }

    private String taskStatus(String task) {
        return jdbc.queryForObject("SELECT status FROM facility_inspection_tasks WHERE id=?", String.class, task);
    }

    private String task(String template, String taskStatus) {
        String id = "fitask_cg410_" + taskStatus + "_" + s;
        jdbc.update("INSERT INTO facility_inspection_tasks(id,template_id,inspection_type,status,title,assignee_id,project_id)"
                + " VALUES(?,?,'fire',?,'消防通道巡检',?,?)", id, template, taskStatus, staffId, project);
        return id;
    }

    /** 同一用例造第二张同状态任务（编号加区分后缀）。 */
    private String task(String template, String taskStatus, String tag) {
        String id = "fitask_cg410_" + taskStatus + "_" + tag + "_" + s;
        jdbc.update("INSERT INTO facility_inspection_tasks(id,template_id,inspection_type,status,title,assignee_id,project_id)"
                + " VALUES(?,?,'fire',?,'消防通道巡检',?,?)", id, template, taskStatus, staffId, project);
        return id;
    }
}
