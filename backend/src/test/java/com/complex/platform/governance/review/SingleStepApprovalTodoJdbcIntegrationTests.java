package com.complex.platform.governance.review;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.LocalZone;
import com.complex.platform.governance.review.SingleStepApprovalFixture.Pending;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 GU 段 1182-R2（PGM:529「超过后台配置的时限……未处理的，系统自动提醒并升级到该节点的上一级，不得默认通过，也不得默认拒绝」）：单步审批待办——
 * 真库、真实授权链，时刻全由传入的当前时刻决定；夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SingleStepApprovalTodoJdbcIntegrationTests {

    private static final String SHIFT = "staff.shift.manage";
    private static final String VOID = "bar.order_item.void_decide";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SingleStepApprovalTodoJob job;
    @Autowired private SupervisorReviewService reviews;

    private final String s = String.valueOf(System.nanoTime());
    private SingleStepApprovalFixture fixture;
    private StaffRequestFixture staffs;

    @BeforeEach
    void seed() {
        fixture = new SingleStepApprovalFixture(jdbc, s);
        staffs = new StaffRequestFixture(jdbc);
    }

    /** 35 类各一张真实待审单都能列入，类型、步、申请人、项目、商户与到期时刻都对；带删除状态列的表一张不漏；只认最高权限的不排提醒。 */
    @Test
    void everyPendingKindIsListed() {
        List<Pending> rows = fixture.all();
        assertThat(rows.stream().map(Pending::kind).distinct()).containsExactlyInAnyOrder(SingleStepApproval.values()).hasSize(35);
        assertThat(rows.stream().filter(row -> row.kind() == SingleStepApproval.ENTITY_DELETE)).hasSize(jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' AND column_name = 'delete_status'", Integer.class));

        job.run(Instant.now());

        for (Pending row : rows) {
            Map<String, Object> todo = todo(row);
            assertThat(todo).as(row.toString()).isNotEmpty().containsEntry("applicant_user_id", row.applicant()).containsEntry("project_id", row.project())
                    .containsEntry("merchant_id", row.merchant()).containsEntry("closed_at", null);
            assertThat(instant(todo, "due_at")).as(row.toString())
                    .isEqualTo(reviews.deadlineFrom(row.kind().actionType(), instant(todo, "submitted_at")));
            assertThat(instant(todo, "next_remind_at")).as(row.toString()).isEqualTo(row.kind().masterOnly(row.step()) ? null : instant(todo, "due_at"));
            assertThat((String) todo.get("summary")).as(row.toString()).isNotBlank();
        }
    }

    /** 请假：到期前不提醒；到期提醒主管并升级给他的直接上级，再到期升到再上一级，到顶后只提醒；单据一直待审；同一时刻连跑两轮不重发。 */
    @Test
    void overdueLeaveRemindsAndClimbsOneLevelPerDeadline() throws Exception {
        String employee = person("e", null, "staff.leave.submit");
        String manager = person("m", null, SHIFT);
        String boss = person("b", null);
        String top = person("t", null);
        fixture.superior(employee, manager);
        fixture.superior(manager, boss);
        fixture.superior(boss, top);
        String leave = submitLeave(employee);

        job.run(Instant.now());
        Pending row = new Pending(SingleStepApproval.STAFF_LEAVE, "", leave, employee, fixture.project, null);
        Instant due = instant(todo(row), "due_at");
        job.run(due.minusSeconds(1));
        assertThat(notices(manager)).isZero();
        assertThat(notices(boss)).isZero();

        job.run(due.plusSeconds(1));
        job.run(due.plusSeconds(1));
        assertThat(List.of(notices(manager), notices(boss), notices(top), notices(employee))).containsExactly(1, 1, 0, 0);
        assertThat(ids(row, "approver_user_ids")).containsExactly(manager);
        assertThat(ids(row, "escalated_to")).containsExactly(boss);
        assertThat(jdbc.queryForObject("SELECT body FROM employee_notices WHERE staff_profile_id = ?", String.class, "stf_" + boss))
                .contains("请假 ", "已超过审批时限", "薪酬与请假", "超时待批", "催办");
        assertThat(instant(todo(row), "due_at")).isEqualTo(due);

        job.run(instant(todo(row), "next_remind_at").plusSeconds(1));
        assertThat(List.of(notices(manager), notices(boss), notices(top))).containsExactly(2, 2, 1);
        assertThat(ids(row, "escalated_to")).containsExactly(boss, top);

        job.run(instant(todo(row), "next_remind_at").plusSeconds(1));
        assertThat(List.of(notices(manager), notices(boss), notices(top))).containsExactly(3, 3, 2);
        assertThat(ids(row, "escalated_to")).containsExactly(boss, top);
        assertThat(jdbc.queryForObject("SELECT status FROM staff_leave_requests WHERE id = ?", String.class, leave)).isEqualTo("pending");
        assertThat(jdbc.queryForList("SELECT event_name FROM audit_events WHERE business_id = ?", String.class, todo(row).get("id")))
                .containsExactlyInAnyOrder("governance.single_step_approval.escalated", "governance.single_step_approval.escalated",
                        "governance.single_step_approval.reminded");
    }

    /** 每次提醒按那一刻批得了的人算：原审批人离职换了人，接手的收到提醒、离职的不再收；先后批得了的都留在原审批人里，代批时都能勾。 */
    @Test
    void replacedApproverIsRemindedFromTheNextDeadline() {
        Pending row = pending(SingleStepApproval.BAR_ITEM_VOID, "");
        String leaver = person("m", fixture.merchant, VOID);
        String boss = person("b", fixture.merchant);
        fixture.superior(leaver, boss);
        job.run(Instant.now());
        job.run(instant(todo(row), "due_at").plusSeconds(1));
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", leaver);
        String successor = person("m2", fixture.merchant, VOID);
        fixture.superior(successor, boss);

        job.run(instant(todo(row), "next_remind_at").plusSeconds(1));
        assertThat(Stream.of(leaver, successor, boss).map(user -> notices(user, row.kind())).toList()).containsExactly(1, 1, 2);
        assertThat(ids(row, "approver_user_ids")).containsExactly(leaver, successor);
        assertThat(ids(row, "escalated_to")).containsExactly(boss);
    }

    /** 原审批人离职、没有上级也没有人接手：交给申请人的直接上级，不会变成谁都收不到。 */
    @Test
    void vacantApproverGoesToTheApplicantsSuperior() {
        Pending row = pending(SingleStepApproval.BAR_ITEM_VOID, "");
        String leaver = person("m", fixture.merchant, VOID);
        String boss = person("b", fixture.merchant);
        fixture.superior(row.applicant(), boss);
        job.run(Instant.now());
        job.run(instant(todo(row), "due_at").plusSeconds(1));
        assertThat(ids(row, "escalated_to")).isEmpty();
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", leaver);

        job.run(instant(todo(row), "next_remind_at").plusSeconds(1));
        assertThat(Stream.of(leaver, boss).map(user -> notices(user, row.kind())).toList()).containsExactly(1, 1);
        assertThat(ids(row, "escalated_to")).containsExactly(boss);
    }

    /** 涉钱的退菜单 1 个工作日到期：周五提的，周日不提醒，过了周一同一时刻才提醒并升级。 */
    @Test
    void moneyKindIsDueAfterOneWorkingDay() {
        Pending row = pending(SingleStepApproval.BAR_ITEM_VOID, "");
        LocalDate friday = LocalDate.of(2025, 8, 1);
        jdbc.update("UPDATE bar_order_item_voids SET created_at = ? WHERE id = ?", Timestamp.from(Instant.parse(friday + "T04:00:00Z")), row.objectId());
        String manager = person("vm", fixture.merchant, VOID);

        job.run(Instant.parse("2025-08-03T04:00:00Z"));
        assertThat(instant(todo(row), "due_at")).isEqualTo(Instant.parse("2025-08-04T04:00:00Z"));
        assertThat(notices(manager)).isZero();
        job.run(Instant.parse("2025-08-04T04:00:01Z"));
        assertThat(notices(manager)).isEqualTo(1);
    }

    /** 只提醒办得了的人：商户侧的单只给本商户持码人，平台侧的单只给平台持码人；自营游乐的单只给平台管理员。 */
    @Test
    void onlyPeopleWhoCanDecideAreReminded() {
        List<Pending> rows = fixture.all();
        fixture.seeding(() -> {
            fixture.amusement("own", null);
            fixture.inspection("owni", "own");
        });
        String[] codes = {VOID, "finance.ar_ap.manage", "amusement.group_booking.approve", "amusement.safety_inspection.approve_reopen"};
        String store = person("s", fixture.merchant, codes);
        String platform = person("p", null, codes);
        String elsewhere = person("o", "mer_gu_other_" + s, codes);
        String admin = "usr_gu_adm_" + s;
        staffs.staff(admin, "platform_admin", fixture.project, null, codes);
        fixture.profile(admin, null);

        job.run(Instant.now());
        job.run(Instant.now().plus(10, ChronoUnit.DAYS));

        assertThat(approversOf(rows, SingleStepApproval.BAR_ITEM_VOID, "")).containsExactly(store);
        assertThat(approversOf(rows, SingleStepApproval.GROUP_BOOKING, "")).containsExactly(store);
        assertThat(approversOf(rows, SingleStepApproval.TRANSFER_DISPOSITION, "")).contains(platform, admin).doesNotContain(store, elsewhere);
        assertThat(approversOf(rows, SingleStepApproval.FROZEN_DEPOSIT, "")).contains(store, platform).doesNotContain(elsewhere);
        assertThat(ids(new Pending(SingleStepApproval.AMUSEMENT_REOPEN, "", fixture.id("owni"), null, null, null), "approver_user_ids"))
                .contains(admin).doesNotContain(store, platform, elsewhere);
        assertThat(notices(elsewhere)).isZero();
    }

    /** 主管自己请假：列入当轮就交给他的直接上级，同级主管不收；上级也超时了再往上一级。 */
    @Test
    void supervisorsOwnLeaveGoesToHisSuperiorInTheSameRound() throws Exception {
        String manager = person("m", null, SHIFT, "staff.leave.submit");
        String peer = person("n", null, SHIFT);
        String boss = person("b", null);
        String top = person("t", null);
        fixture.superior(manager, boss);
        fixture.superior(boss, top);
        Pending row = new Pending(SingleStepApproval.STAFF_LEAVE, "", submitLeave(manager), manager, fixture.project, null);

        job.run(Instant.now());
        assertThat(List.of(notices(manager), notices(peer), notices(boss), notices(top))).containsExactly(0, 0, 1, 0);
        assertThat(ids(row, "approver_user_ids")).containsExactly(boss);
        assertThat(ids(row, "escalated_to")).containsExactly(boss);

        job.run(instant(todo(row), "due_at").plusSeconds(1));
        assertThat(List.of(notices(manager), notices(peer), notices(boss), notices(top))).containsExactly(0, 0, 2, 1);
        assertThat(ids(row, "escalated_to")).containsExactly(boss, top);
    }

    /** 其他类申请人自己持码也等到期：到期时除他以外没人能批的，交给他的直接上级，本轮不再往上。 */
    @Test
    void applicantWhoCouldDecideWaitsForTheDeadline() {
        Pending row = pending(SingleStepApproval.BAR_ITEM_VOID, "");
        String boss = person("b", fixture.merchant);
        String top = person("t", fixture.merchant);
        grant(row.applicant(), VOID);
        fixture.superior(row.applicant(), boss);
        fixture.superior(boss, top);

        job.run(Instant.now());
        assertThat(ids(row, "approver_user_ids")).isEmpty();
        assertThat(notices(boss)).isZero();
        job.run(instant(todo(row), "due_at").plusSeconds(1));
        assertThat(ids(row, "approver_user_ids")).containsExactly(boss);
        assertThat(ids(row, "escalated_to")).containsExactly(boss);
        assertThat(Stream.of(row.applicant(), boss, top).map(user -> notices(user, row.kind())).toList()).containsExactly(0, 1, 0);
    }

    /** 上级链里有申请人本人的，跳过他，升给他的直接上级。 */
    @Test
    void applicantInTheChainIsSkipped() {
        Pending row = pending(SingleStepApproval.BAR_ITEM_VOID, "");
        String clerk = person("c", fixture.merchant, VOID);
        String boss = person("b", fixture.merchant);
        fixture.superior(clerk, row.applicant());
        fixture.superior(row.applicant(), boss);

        job.run(Instant.now());
        job.run(instant(todo(row), "due_at").plusSeconds(1));
        assertThat(ids(row, "approver_user_ids")).containsExactly(clerk);
        assertThat(ids(row, "escalated_to")).containsExactly(boss);
    }

    /** 原审批人办掉的单下一轮关闭，不再提醒；同一张单又回到待审的另起一行。 */
    @Test
    void handledDocumentClosesItsTodo() {
        Pending row = pending(SingleStepApproval.BAR_ITEM_VOID, "");
        String manager = person("m", fixture.merchant, VOID);
        job.run(Instant.now());
        Instant due = instant(todo(row), "due_at");
        jdbc.update("UPDATE bar_order_item_voids SET status = 'approved', reviewed_by_user_id = ?, reviewed_at = now() WHERE id = ?", manager, row.objectId());

        job.run(due.plusSeconds(1));
        assertThat(instant(todo(row), "closed_at")).isEqualTo(due.plusSeconds(1));
        assertThat(notices(manager)).isZero();
        jdbc.update("UPDATE bar_order_item_voids SET status = 'pending', reviewed_by_user_id = NULL, reviewed_at = NULL WHERE id = ?", row.objectId());
        job.run(due.plusSeconds(2));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM single_step_approval_todos WHERE object_id = ?", Integer.class, row.objectId())).isEqualTo(2);
    }

    /** 黑名单第一步认此刻夜班值班经理：没人当夜班不提醒也不推迟，有人当班那一轮再提醒；第一步批完另起第二步，从批准时刻起算。 */
    @Test
    void blacklistFirstStepWaitsForTheNightDutyManager() {
        Pending row = pending(SingleStepApproval.CUSTOMER_BLACKLIST, "night_duty");
        String manager = person("night", null);
        job.run(Instant.now());
        Instant due = instant(todo(row), "due_at");

        job.run(due.plusSeconds(1));
        assertThat(ids(row, "approver_user_ids")).isEmpty();
        assertThat(instant(todo(row), "next_remind_at")).isEqualTo(due);

        nightDuty(manager, due);
        job.run(due.plusSeconds(2));
        assertThat(ids(row, "approver_user_ids")).containsExactly(manager);
        assertThat(notices(manager, row.kind())).isEqualTo(1);

        Instant approvedAt = due.plusSeconds(60).truncatedTo(ChronoUnit.MICROS);
        jdbc.update("UPDATE customer_blacklist_requests SET night_manager_approved_by = ?, night_manager_approved_at = ? WHERE id = ?",
                manager, Timestamp.from(approvedAt), row.objectId());
        job.run(due.plusSeconds(120));
        assertThat(todo(row).get("closed_at")).isNotNull();
        assertThat(instant(todo(new Pending(row.kind(), "final", row.objectId(), null, null, null)), "due_at"))
                .isEqualTo(reviews.deadlineFrom(row.kind().actionType(), approvedAt));
    }

    /** 夜班值班经理每天换人：下一次提醒发给那时当班的，不再发给上一次的；那时没人当班就等有人当班的那一轮。先后当班的都留在原审批人里。 */
    @Test
    void nightDutyReminderFollowsWhoeverIsOnDuty() {
        Pending row = pending(SingleStepApproval.CUSTOMER_BLACKLIST, "night_duty");
        String first = person("night1", null);
        String second = person("night2", null);
        job.run(Instant.now());
        Instant due = instant(todo(row), "due_at");
        nightDuty(first, due);
        job.run(due.plusSeconds(1));
        Instant next = instant(todo(row), "next_remind_at");
        nightDuty(second, next.plus(1, ChronoUnit.HOURS));

        job.run(next.plusSeconds(1));
        assertThat(Stream.of(first, second).map(user -> notices(user, row.kind())).toList()).containsExactly(1, 0);
        assertThat(instant(todo(row), "next_remind_at")).isEqualTo(next);

        job.run(next.plus(1, ChronoUnit.HOURS).plusSeconds(1));
        assertThat(Stream.of(first, second).map(user -> notices(user, row.kind())).toList()).containsExactly(1, 1);
        assertThat(ids(row, "approver_user_ids")).containsExactly(first, second);
    }

    /** 挂起订单取消经理已裁定、在等明细高价值复核的，状态没变也不再算待审。 */
    @Test
    void decidedSuspensionCancelIsNoLongerPending() {
        Pending row = pending(SingleStepApproval.BAR_SUSPENSION_CANCEL, "");
        jdbc.update("UPDATE bar_order_suspensions SET cancel_decided_at = now() WHERE order_id = ?", row.objectId());
        job.run(Instant.now());
        assertThat(todo(row)).isEmpty();
    }

    private Pending pending(SingleStepApproval kind, String step) {
        return fixture.all().stream().filter(row -> row.kind() == kind && row.step().equals(step)).findFirst().orElseThrow();
    }

    /** 从 start 起 8 小时的夜班值班。 */
    private void nightDuty(String user, Instant start) {
        jdbc.update("INSERT INTO staff_shift_schedules (id, user_id, work_date, start_at, end_at, project_id, night_duty_project_id) VALUES (?, ?, ?, ?, ?, ?, ?)",
                "shf_" + user, user, java.sql.Date.valueOf(LocalDate.ofInstant(start, LocalZone.ID)), Timestamp.from(start), Timestamp.from(start.plus(8, ChronoUnit.HOURS)),
                fixture.project, fixture.project);
    }

    /** 建一个带档案的账号，返回账号编号。 */
    private String person(String tag, String merchantId, String... permissions) {
        String user = "usr_gu_" + tag + "_" + s;
        session(user, merchantId, permissions);
        fixture.profile(user, merchantId);
        return user;
    }

    private RequestPostProcessor session(String user, String merchantId, String... permissions) {
        return staffs.staff(user, "staff", fixture.project, merchantId, permissions);
    }

    private void grant(String user, String permission) {
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) VALUES (?, ?, '单步审批回归', 'project', 'active', now())",
                "role_gu_" + s, "单步审批回归角色" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", "role_gu_" + s, permission);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user, "role_gu_" + s);
    }

    private String submitLeave(String user) throws Exception {
        return JsonPath.read(mockMvc.perform(post("/api/v1/staff/leaves").with(session(user, null)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"gu-lv-" + s + "\",\"leave_type\":\"personal\",\"start_date\":\"2099-01-05\",\"end_date\":\"2099-01-05\","
                                + "\"reason\":\"家里有事\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
    }

    /** 该单该步最近一行待办；没有返回空。 */
    private Map<String, Object> todo(Pending row) {
        return jdbc.queryForList("SELECT * FROM single_step_approval_todos WHERE action_type = ? AND object_id = ? AND step = ?"
                + " ORDER BY closed_at DESC NULLS FIRST LIMIT 1", row.kind().actionType(), row.objectId(), row.step()).stream().findFirst().orElse(Map.of());
    }

    private static Instant instant(Map<String, Object> todo, String column) {
        return todo.get(column) == null ? null : ((Timestamp) todo.get(column)).toInstant();
    }

    private List<String> approversOf(List<Pending> rows, SingleStepApproval kind, String step) {
        return ids(rows.stream().filter(row -> row.kind() == kind && row.step().equals(step)).findFirst().orElseThrow(), "approver_user_ids");
    }

    private List<String> ids(Pending row, String column) {
        return jdbc.queryForList("SELECT unnest(" + column + ") FROM single_step_approval_todos WHERE action_type = ? AND object_id = ? AND step = ?",
                String.class, row.kind().actionType(), row.objectId(), row.step()).stream().collect(Collectors.toList());
    }

    private int notices(String user, SingleStepApproval kind) {
        return jdbc.queryForObject("SELECT count(*) FROM employee_notices WHERE staff_profile_id = ? AND title LIKE ?", Integer.class,
                "stf_" + user, "%：" + kind.label());
    }

    private int notices(String user) {
        return jdbc.queryForObject("SELECT count(*) FROM employee_notices WHERE staff_profile_id = ?", Integer.class, "stf_" + user);
    }
}
