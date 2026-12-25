package com.complex.platform.governance.review;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffProfileRecord;
import com.complex.platform.evidence.EvidenceFileStorage;
import com.complex.platform.governance.review.SingleStepApproval.Side;
import com.complex.platform.governance.review.SingleStepApproval.Trait;
import com.complex.platform.governance.review.SingleStepApprovalFixture.Pending;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 GU 段 1182-R3（PGM:529「上一级收到后须先催办原审批人……可以在系统中选择「催办不成功，代批」，选择时须写明是用什么方式催办的……不写明不能代批」）：
 * 真库、真实 HTTP 与授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SingleStepApprovalTakeoverJdbcIntegrationTests {

    private static final String BASE = "/api/v1/platform/escalated-approvals";
    private static final String VOID = "bar.order_item.void_decide";
    private static final String SHIFT = "staff.shift.manage";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SingleStepApprovalTodoJob job;
    @Autowired private JdbcStaffRepository staffRepository;
    @Autowired private EvidenceFileStorage files;

    private String file;
    /** 最近一次请求的提示文字，失败时看。 */
    private String message;
    private final String s = String.valueOf(System.nanoTime());
    private SingleStepApprovalFixture fixture;
    private StaffRequestFixture staffs;

    @BeforeEach
    void seed() {
        fixture = new SingleStepApprovalFixture(jdbc, s);
        staffs = new StaffRequestFixture(jdbc);
    }

    @AfterEach
    void dropFile() {
        files.delete(file);
    }

    /** 能代批的 32 类每一步各一张真实待审单，能批能驳的两样各办一遍：没有任何业务权限码的上一级代批成功——商户侧由本商户的上级办，平台侧由平台的上级办。 */
    @ParameterizedTest
    @EnumSource(value = SingleStepApproval.class, mode = EnumSource.Mode.EXCLUDE, names = {"DIVIDEND_STATEMENT", "DATA_CLEANUP", "ENTITY_DELETE"})
    void superiorWithoutThePermissionDecides(SingleStepApproval kind) throws Exception {
        // 退款、团体包场批准前还要过准入闸（见 admissionGateStillApplies），这里只看代批链
        jdbc.update("UPDATE supervisor_review_policies SET enabled = false WHERE action_type IN ('ticketing.refund_approve', 'amusement.group_booking_approve')");
        file = files.store(new MockMultipartFile("file", "a.png", "image/png", new byte[] {1})).objectKey();
        for (String decision : kind.has(Trait.APPROVE_ONLY) ? List.of("approve") : List.of("approve", "reject")) {
            takeOverEveryStep(kind, decision);
        }
    }

    private void takeOverEveryStep(SingleStepApproval kind, String decision) throws Exception {
        boolean approve = "approve".equals(decision);
        fixture = new SingleStepApprovalFixture(jdbc, s + (approve ? "1" : "2"));
        // 主管那一步驳回，整张单就结束了，财务那一步不再待审
        List<Pending> rows = fixture.all().stream().filter(row -> row.kind() == kind && !kind.masterOnly(row.step())
                && (approve || !"finance".equals(row.step()))).toList();
        fixture.attachments(file, 1);
        if (kind == SingleStepApproval.STAFF_REGISTRATION && approve) {
            givePhone(rows.getFirst());
        }
        job.run(Instant.now());
        assertThat(rows).isNotEmpty();
        for (Pending row : rows) {
            String boss = person(decision + row.step(), kind.side() == Side.PLATFORM ? null : row.merchant());
            if (kind == SingleStepApproval.TICKET_SAFETY) {
                nightDuty(person("night" + decision, null), boss);
            }
            String todo = escalate(row, boss);
            Map<String, Object> body = body(decision);
            body.put("initial_password", "Gu" + s + "aA!");
            body.put("valid_until", "2099-01-01");
            body.put("dealer_documents_reviewed", true);
            if (approve && !reasonOnApprove().contains(kind)) {
                body.remove("reason");
            }
            assertThat(decide(boss, todo, body)).as(row + message).startsWith("200 ");
            assertThat(jdbc.queryForMap("SELECT decided_by, closed_at IS NOT NULL AS closed FROM single_step_approval_todos WHERE id = ?", todo))
                    .as(row.toString()).containsEntry("decided_by", boss).containsEntry("closed", true);
            job.run(Instant.now());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM single_step_approval_todos WHERE action_type = ? AND object_id = ? AND step = ?"
                    + " AND closed_at IS NULL", Integer.class, kind.actionType(), row.objectId(), row.step())).as("办完不再待审：" + row).isZero();
        }
    }

    /** 批准也要写办理意见的几类，与超时待批页 EscalatedApprovalsPage.tsx 的 REASON_ON_APPROVE 同一份名单；其余批准时可以空着。 */
    static Set<SingleStepApproval> reasonOnApprove() {
        return Set.of(SingleStepApproval.TICKET_REFUND, SingleStepApproval.TICKET_SAFETY, SingleStepApproval.TRANSFER_DISPOSITION,
                SingleStepApproval.FROZEN_DEPOSIT, SingleStepApproval.GROUP_BOOKING, SingleStepApproval.AMUSEMENT_REOPEN);
    }

    @ParameterizedTest
    @MethodSource("reasonOnApprove")
    void approvalWithoutAReasonIsRejectedForTheseKinds(SingleStepApproval kind) throws Exception {
        jdbc.update("UPDATE supervisor_review_policies SET enabled = false WHERE action_type IN ('ticketing.refund_approve', 'amusement.group_booking_approve')");
        Pending row = pending(kind, "");
        job.run(Instant.now());
        String boss = person("b", kind.side() == Side.PLATFORM ? null : row.merchant());
        nightDuty(person("night", null), boss);
        Map<String, Object> body = body("approve");
        body.remove("reason");
        assertThat(decide(boss, escalate(row, boss), body)).as(row + message).startsWith("400 ");
        assertThat(message).contains("未填写");
    }

    /** 初始密码只传给原办理方法开账号，待办、留痕与幂等记录里都没有。 */
    @Test
    void initialPasswordIsNotRecorded() throws Exception {
        Pending row = pending(SingleStepApproval.STAFF_REGISTRATION, "");
        givePhone(row);
        job.run(Instant.now());
        String boss = person("boss", null);
        Map<String, Object> body = body("approve");
        body.put("initial_password", "Gu" + s + "aA!");
        assertThat(decide(boss, escalate(row, boss), body)).as(message).startsWith("200 ");
        for (String table : List.of("single_step_approval_todos", "audit_events", "idempotency_records")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " t WHERE t::text LIKE ?", Integer.class, "%Gu" + s + "%")).as(table).isZero();
        }
    }

    /** 代批照常过准入闸：退款批准被闸拦下，单据与待办都不动。复核单走独立事务，看不见本测试事务里的组织层级，故报没有可审批的上级。 */
    @Test
    void admissionGateStillApplies() throws Exception {
        Pending row = pending(SingleStepApproval.TICKET_REFUND, "");
        job.run(Instant.now());
        String boss = person("boss", row.merchant());
        String todo = escalate(row, boss);
        assertThat(decide(boss, todo, body("approve"))).isEqualTo("409 DIRECT_SUPERIOR_REQUIRED");
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_refunds WHERE id = ?", String.class, row.objectId())).isEqualTo("requested");
        assertThat(jdbc.queryForObject("SELECT closed_at IS NULL FROM single_step_approval_todos WHERE id = ?", Boolean.class, todo)).isTrue();
    }

    /** 自营游乐（没有商户）的恢复营业：平台管理员的上级代批。 */
    @Test
    void selfRunAmusementReopenIsDecidedByAPlatformSuperior() throws Exception {
        fixture.seeding(() -> {
            fixture.amusement("own", null);
            fixture.inspection("owni", "own");
        });
        job.run(Instant.now());
        String boss = person("boss", null);
        String todo = escalate(new Pending(SingleStepApproval.AMUSEMENT_REOPEN, "", fixture.id("owni"), null, null, null), boss);
        assertThat(decide(boss, todo, body("approve"))).startsWith("200 ");
    }

    /** 不写催办方式、勾了不相干的人都不能代批；写对才批成，单上审批人是上一级，待办与留痕记着催过谁、怎么催的。 */
    @Test
    void takeoverNeedsTheUrgedPersonAndMethod() throws Exception {
        Overdue due = overdueVoid();
        JsonNode mine = list(due.boss);
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).path("object_id").asText()).isEqualTo(due.row.objectId());
        assertThat(mine.get(0).path("original_approvers").findValuesAsText("user_id")).containsExactly(due.manager);
        assertThat(mine.get(0).path("urge_required").asBoolean()).isTrue();
        assertThat(mine.get(0).path("applicant").path("user_id").asText()).isEqualTo(due.row.applicant());
        assertThat(list(due.manager)).isEmpty();

        assertThat(decide(due.boss, due.todo, body("approve"))).isEqualTo("400 URGE_METHOD_REQUIRED");
        assertThat(decide(due.boss, due.todo, urged("approve", due.boss, "电话"))).isEqualTo("400 VALIDATION_FAILED");
        assertThat(decide(due.boss, due.todo, urged("approve", due.manager, "  "))).isEqualTo("400 URGE_METHOD_REQUIRED");
        assertThat(decide(due.boss, due.todo, urged("approve", due.manager, "长".repeat(201)))).isEqualTo("400 VALIDATION_FAILED");
        assertThat(decide(due.boss, due.todo, urged("approve", due.manager, "电话催了两次"))).startsWith("200 ");

        assertThat(jdbc.queryForMap("SELECT status, reviewed_by_user_id FROM bar_order_item_voids WHERE id = ?", due.row.objectId()))
                .containsEntry("status", "approved").containsEntry("reviewed_by_user_id", due.boss);
        assertThat(jdbc.queryForMap("SELECT decided_by, decision, urge_method, array_to_string(urged_user_ids, ',') AS urged"
                + " FROM single_step_approval_todos WHERE id = ?", due.todo)).containsEntry("decided_by", due.boss).containsEntry("decision", "approve")
                .containsEntry("urge_method", "电话催了两次").containsEntry("urged", due.manager);
        assertThat(jdbc.queryForObject("SELECT metadata::text FROM audit_events WHERE event_name = 'governance.escalated_approval.decided'"
                + " AND business_id = ?", String.class, due.todo)).contains(due.manager, "员工" + s, "电话催了两次", due.row.objectId(), "已核对，代为办理");
        assertThat(list(due.boss)).isEmpty();
    }

    /** 放行只在代批那一下生效：代批前后、代批失败抛错之后，上一级直接调原接口都是 403；拿没升级给他的单 403。 */
    @Test
    void passDoesNotLeak() throws Exception {
        Overdue due = overdueVoid();
        String original = "/api/v1/bar/order-item-voids/" + due.row.objectId() + "/decision";
        Map<String, Object> direct = Map.of("idempotency_key", "gu-direct-" + s, "decision", "approved", "reason", "直接办");
        assertThat(call(due.boss, original, direct)).startsWith("403 ");
        // 先审后行的退菜批准要有照片和视频，这张没有：原方法报错
        jdbc.update("UPDATE bar_order_item_voids SET approval_mode = 'approval_first', reason_code = 'other', evidence_attachment_ids = '[\"missing\"]'"
                + " WHERE id = ?", due.row.objectId());
        assertThat(decide(due.boss, due.todo, urged("approve", due.manager, "电话"))).startsWith("400 ");
        assertThat(call(due.boss, original, direct)).startsWith("403 ");
        assertThat(decide(person("other", "mer_gu_other_" + s), due.todo, urged("approve", due.manager, "电话")))
                .isEqualTo("403 ESCALATED_APPROVAL_NOT_YOURS");
        assertThat(decide(due.boss, "ssat_missing", body("approve"))).isEqualTo("404 ESCALATED_APPROVAL_NOT_FOUND");
    }

    /** 同一请求编号重发返回首次结果；换一个编号、或原审批人先办掉的，409。 */
    @Test
    void decidesOnlyOnce() throws Exception {
        Overdue due = overdueVoid();
        Map<String, Object> first = urged("approve", due.manager, "电话");
        String result = decide(due.boss, due.todo, first);
        assertThat(result).startsWith("200 ");
        assertThat(decide(due.boss, due.todo, first)).isEqualTo(result);
        assertThat(decide(due.boss, due.todo, urged("approve", due.manager, "电话"))).isEqualTo("409 ESCALATED_APPROVAL_ALREADY_HANDLED");
    }

    @Test
    void originalApproverMayStillDecideFirst() throws Exception {
        Overdue due = overdueVoid();
        assertThat(call(due.manager, "/api/v1/bar/order-item-voids/" + due.row.objectId() + "/decision",
                Map.of("idempotency_key", "gu-orig-" + s, "decision", "approved", "reason", "原审批人先办"))).startsWith("200 ");
        assertThat(decide(due.boss, due.todo, urged("approve", due.manager, "电话"))).startsWith("409 ");
    }

    /** 申请人就算在升级名单里，也被原办理方法拦。 */
    @Test
    void applicantStillCannotDecideHisOwn() throws Exception {
        Overdue due = overdueVoid();
        jdbc.update("UPDATE single_step_approval_todos SET escalated_to = escalated_to || ?::text WHERE id = ?", due.row.applicant(), due.todo);
        assertThat(decide(due.row.applicant(), due.todo, urged("approve", due.manager, "电话"))).isEqualTo("409 BAR_ORDER_ITEM_VOID_SELF_APPROVAL");
    }

    /** 主管自己请假：直接上级就是原审批人，不用填催办；他也没批升到再上一级的，再上一级须写明催了谁。 */
    @Test
    void ownLeaveSuperiorNeedsNoUrgeButTheNextOneDoes() throws Exception {
        String manager = person("m", null, SHIFT);
        String boss = person("b", null);
        String top = person("t", null);
        fixture.superior(manager, boss);
        fixture.superior(boss, top);
        fixture.seeding(() -> {
            fixture.leave("own", manager, "status", "pending");
            fixture.leave("own2", manager, "status", "pending");
        });
        job.run(Instant.now());
        String first = todoOf(SingleStepApproval.STAFF_LEAVE, fixture.id("own"));
        assertThat(list(boss).get(0).path("urge_required").asBoolean()).isFalse();
        assertThat(decide(boss, first, body("approve"))).startsWith("200 ");
        assertThat(jdbc.queryForMap("SELECT status, reviewed_by FROM staff_leave_requests WHERE id = ?", fixture.id("own")))
                .containsEntry("status", "approved").containsEntry("reviewed_by", boss);

        job.run(Instant.now().plus(20, ChronoUnit.DAYS));
        String second = todoOf(SingleStepApproval.STAFF_LEAVE, fixture.id("own2"));
        assertThat(decide(top, second, body("reject"))).isEqualTo("400 URGE_METHOD_REQUIRED");
        assertThat(decide(top, second, urged("reject", boss, "内部通讯系统"))).startsWith("200 ");
    }

    /** 黑名单第一步由值班经理的上级代批；同一个人再批第二步，被原规则拦。 */
    @Test
    void blacklistFirstStepCanBeTakenOverOnceByTheSamePerson() throws Exception {
        Pending row = pending(SingleStepApproval.CUSTOMER_BLACKLIST, "night_duty");
        String boss = person("b", null);
        job.run(Instant.now());
        assertThat(decide(boss, escalate(row, boss), body("approve"))).startsWith("200 ");
        assertThat(jdbc.queryForObject("SELECT night_manager_approved_by FROM customer_blacklist_requests WHERE id = ?", String.class, row.objectId()))
                .isEqualTo(boss);
        job.run(Instant.now());
        String second = escalate(new Pending(row.kind(), "final", row.objectId(), null, null, null), boss);
        assertThat(decide(boss, second, body("approve"))).isEqualTo("403 CUSTOMER_BLACKLIST_SELF_APPROVAL");
    }

    /** 冻结定金：批准＝原路退回，只生成一笔退款；驳回＝没收，不生成退款。 */
    @Test
    void frozenDepositRefundsOnceOrForfeits() throws Exception {
        for (String decision : List.of("approve", "reject")) {
            SingleStepApprovalFixture each = new SingleStepApprovalFixture(jdbc, s + ("approve".equals(decision) ? "1" : "2"));
            Pending row = each.all().stream().filter(one -> one.kind() == SingleStepApproval.FROZEN_DEPOSIT).findFirst().orElseThrow();
            job.run(Instant.now());
            String boss = person("b" + decision, row.merchant());
            assertThat(decide(boss, escalate(row, boss), body(decision))).startsWith("200 ");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE target_id = ? AND source_type = 'bar_deposit_rejection'", Integer.class,
                    row.objectId())).as(decision).isEqualTo("approve".equals(decision) ? 1 : 0);
        }
    }

    /** 只有批准的类不给驳回；只认最高权限的不在这里办；最高权限看全部已超时的，自己办不用填催办。 */
    @Test
    void approveOnlyAndMasterOnlyKinds() throws Exception {
        List<Pending> rows = fixture.all();
        job.run(Instant.now());
        String boss = person("b", fixture.merchant);
        Pending pickup = find(rows, SingleStepApproval.MANUAL_PICKUP, "");
        assertThat(decide(boss, escalate(pickup, boss), body("reject"))).isEqualTo("400 VALIDATION_FAILED");
        Pending cleanup = find(rows, SingleStepApproval.DATA_CLEANUP, "");
        assertThat(decide(boss, escalate(cleanup, boss), body("approve"))).isEqualTo("400 VALIDATION_FAILED");
        list(boss).forEach(row -> {
            boolean masterOnly = "governance.data_cleanup.approve".equals(row.path("action_type").asText());
            assertThat(row.path("can_decide").asBoolean()).isEqualTo(!masterOnly);
            assertThat(row.path("can_reject").asBoolean()).isEqualTo(masterOnly);
        });
    }

    private record Overdue(Pending row, String todo, String manager, String boss) {
    }

    /** 店员提的退菜超时：原审批人是店长，升级给没有退菜审批权的店长上级。 */
    private Overdue overdueVoid() {
        Pending row = pending(SingleStepApproval.BAR_ITEM_VOID, "");
        String manager = person("m", fixture.merchant, VOID);
        String boss = person("b", fixture.merchant);
        fixture.superior(manager, boss);
        job.run(Instant.now());
        job.run(Instant.now().plus(20, ChronoUnit.DAYS));
        return new Overdue(row, todoOf(row.kind(), row.objectId()), manager, boss);
    }

    private Pending pending(SingleStepApproval kind, String step) {
        return find(fixture.all(), kind, step);
    }

    private static Pending find(List<Pending> rows, SingleStepApproval kind, String step) {
        return rows.stream().filter(row -> row.kind() == kind && row.step().equals(step)).findFirst().orElseThrow();
    }

    /** 直接把待办写成已升级给他、他就是原审批人（不用填催办），返回待办编号。 */
    private String escalate(Pending row, String boss) {
        jdbc.update("UPDATE single_step_approval_todos SET approver_user_ids = ARRAY[?], escalated_to = ARRAY[?], due_at = ? WHERE action_type = ?"
                        + " AND object_id = ? AND step = ? AND closed_at IS NULL", boss, boss, Timestamp.from(Instant.now().minusSeconds(60)),
                row.kind().actionType(), row.objectId(), row.step());
        return jdbc.queryForObject("SELECT id FROM single_step_approval_todos WHERE action_type = ? AND object_id = ? AND step = ? AND closed_at IS NULL",
                String.class, row.kind().actionType(), row.objectId(), row.step());
    }

    private String todoOf(SingleStepApproval kind, String objectId) {
        return jdbc.queryForObject("SELECT id FROM single_step_approval_todos WHERE action_type = ? AND object_id = ? AND closed_at IS NULL", String.class,
                kind.actionType(), objectId);
    }

    private String person(String tag, String merchantId, String... permissions) {
        String user = "usr_gu_" + tag + "_" + s;
        staffs.staff(user, "staff", fixture.project, merchantId, permissions);
        fixture.profile(user, merchantId);
        return user;
    }

    /** 手机号列加密存，经仓储写。 */
    private void givePhone(Pending registration) {
        staffRepository.saveProfile(new StaffProfileRecord(registration.objectId(), fixture.project, null, null, "待注册员工" + s,
                "1390" + s.substring(s.length() - 7), null, null, "submitted", null, null, null, "active", Instant.now(), Instant.now()));
    }

    /** 此刻在班的夜班值班经理与他的直接上级。 */
    private void nightDuty(String manager, String superior) {
        fixture.superior(manager, superior);
        jdbc.update("INSERT INTO staff_shift_schedules (id, user_id, work_date, start_at, end_at, project_id, night_duty_project_id)"
                + " VALUES (?, ?, DATE '2099-01-01', now() - interval '1 hour', now() + interval '8 hours', ?, ?)", "shf_" + manager, manager,
                fixture.project, fixture.project);
    }

    /** 会话主体照库里的账号取。 */
    private RequestPostProcessor as(String user) {
        Map<String, Object> row = jdbc.queryForMap("SELECT account_type, organization_id, merchant_id FROM access_users WHERE id = ?", user);
        AccessActor actor = new AccessActor(user, user, (String) row.get("account_type"), (String) row.get("organization_id"),
                (String) row.get("merchant_id"), "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null, List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF"))))
                    .postProcessRequest(request);
        };
    }

    private Map<String, Object> body(String decision) {
        return new HashMap<>(Map.of("idempotency_key", "gu-" + System.nanoTime(), "decision", decision, "reason", "已核对，代为办理"));
    }

    private Map<String, Object> urged(String decision, String user, String method) {
        Map<String, Object> body = body(decision);
        body.put("urged_user_ids", List.of(user));
        body.put("urge_method", method);
        return body;
    }

    private String decide(String user, String todo, Map<String, Object> body) throws Exception {
        return call(user, BASE + "/" + todo + "/decision", body);
    }

    /** 返回状态码与错误码；成功返回状态码与结果正文。 */
    private String call(String user, String path, Map<String, Object> body) throws Exception {
        JsonNode[] node = new JsonNode[1];
        int status = exchange(post(path).with(as(user)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)), node);
        return status + " " + (status == 200 ? node[0].path("data") : node[0].path("detail_code").asText());
    }

    private JsonNode list(String user) throws Exception {
        JsonNode[] node = new JsonNode[1];
        assertThat(exchange(get(BASE).with(as(user)), node)).isEqualTo(200);
        return node[0].path("data").path("items");
    }

    private int exchange(MockHttpServletRequestBuilder request, JsonNode[] body) throws Exception {
        var response = mockMvc.perform(request).andReturn().getResponse();
        body[0] = json.readTree(response.getContentAsByteArray());
        message = body[0].path("message").asText();
        return response.getStatus();
    }
}
