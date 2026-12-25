package com.complex.platform.access.staff;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 ER 段第 790 条 790-R1（BSM:1480「同一次销假不重复返还」；ENUM:282）：两位主管几乎同时对同一张销假单一批一驳，先提交的生效，
 * 后到的得 409，不改单、不补差。prod 档真实网页登录、真库真提交（不用测试事务），单据与档案用完清掉，后台账号留库（中文名、纯数字后缀）。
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
class StaffLeaveRevokeJdbcIntegrationTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcStaffRepository repository;

    private final String s = String.valueOf(System.nanoTime());
    private final String company = "be_slr_" + s;
    private final String user = "usr_slr_e_" + s;
    private final String leave = "lv_slr_" + s;
    private RequestPostProcessor first;
    private RequestPostProcessor second;

    /** 一张待销假审批的事假；所在月份工资已定格并用到这张假，批准销假会记一条补差。 */
    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'project_company', 'active',"
                + " now(), now())", company, "销假并发公司" + s);
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'staff', ?, 'active', now())",
                user, user, company);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, employment_status, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())", "stf_slr_" + s, company, user, "销假并发员工" + s, company);
        jdbc.update("INSERT INTO staff_leave_requests (id, user_id, leave_type, start_date, end_date, reason, status, reviewed_by, project_id, revoke_requested_by,"
                + " revoke_requested_at, revoke_request_reason) VALUES (?, ?, 'personal', DATE '2025-07-16', DATE '2025-07-16', '事假', 'revoke_requested',"
                + " 'fixture-slr', ?, ?, now(), '已到岗')", leave, user, company, user);
        jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, base_cent, total_cent, status, project_id, payer_company_id, calculation_snapshot)"
                + " VALUES (?, ?, '2025-07', 250000, 250000, 'closed', ?, ?, CAST(? AS jsonb))", "pst_slr_" + s, user, company, company,
                json.writeValueAsString(Map.of("worktime", Map.of("leaveIds", new String[] {leave}))));
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        first = web.staff("usr_slr_a_" + s, "staff", company, null, "staff.shift.manage");
        second = web.staff("usr_slr_b_" + s, "staff", company, null, "staff.shift.manage");
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM staff_payroll_corrections WHERE user_id = ?", user);
        AppendOnlyTestBypass.updateOnTable(jdbc, "staff_payroll_statements", "trg_staff_payroll_statement_immutable",
                "DELETE FROM staff_payroll_statements WHERE user_id = ?", user);
        jdbc.update("DELETE FROM staff_leave_requests WHERE user_id = ?", user);
        jdbc.update("DELETE FROM staff_profiles WHERE user_id = ?", user);
    }

    @Test
    void lateRejectionCannotUndoAnApprovedRevocation() throws Exception {
        // 修复前红：后到的驳回得 200，单子被改回已批准
        assertThat(race("approve", "reject")).isEqualTo("409 LEAVE_REVOKE_ALREADY_HANDLED");
        // 申请销假同样只改已批准的单子
        assertThat(repository.markLeaveRevokeRequested(leave, user, "再申请", Instant.now())).isEmpty();
        assertThat(status()).isEqualTo("revoked");
        assertThat(corrections()).isEqualTo(1);
    }

    @Test
    void lateApprovalCannotRevokeARejectedRequest() throws Exception {
        // 修复前红：后到的批准得 200，已驳回的销假照样生效并补差
        assertThat(race("reject", "approve")).isEqualTo("409 LEAVE_REVOKE_ALREADY_HANDLED");
        assertThat(status()).isEqualTo("approved");
        assertThat(corrections()).isZero();
    }

    /** 第十八批 GU 段 1027-R1（PGM:529「申请人与直接受益人仍不得审批与自己相关的申请」；规矩 14 最高权限除外）：主管批不了自己的请假和销假，单据不变、留失败痕迹。 */
    @Test
    void supervisorCannotDecideHisOwnLeave() throws Exception {
        String supervisor = "usr_slr_a_" + s;
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, employment_status, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())", "stf_slr_a_" + s, company, supervisor, "销假并发主管" + s,
                company);
        jdbc.update("INSERT INTO staff_leave_requests (id, user_id, leave_type, start_date, end_date, reason, status, project_id) VALUES"
                + " (?, ?, 'personal', DATE '2099-07-16', DATE '2099-07-16', '事假', 'pending', ?)", "lv_own_" + s, supervisor, company);
        try {
            assertThat(call(first, "lv_own_" + s, "review", "approve")).isEqualTo("403 SELF_APPROVAL_FORBIDDEN");
            jdbc.update("UPDATE staff_leave_requests SET status = 'revoke_requested' WHERE id = ?", "lv_own_" + s);
            assertThat(call(first, "lv_own_" + s, "revoke", "reject")).isEqualTo("403 SELF_APPROVAL_FORBIDDEN");
            assertThat(jdbc.queryForObject("SELECT status FROM staff_leave_requests WHERE id = ?", String.class, "lv_own_" + s)).isEqualTo("revoke_requested");
            assertThat(jdbc.queryForList("SELECT event_name FROM audit_events WHERE business_id = ?", String.class, "lv_own_" + s))
                    .containsExactlyInAnyOrder("staff.leave.review_failed", "staff.leave.revoke_review_failed");
            assertThat(call(second, "lv_own_" + s, "revoke", "reject")).as("别的主管照批").isEqualTo("200 ");
        } finally {
            jdbc.update("DELETE FROM staff_leave_requests WHERE user_id = ?", supervisor);
            jdbc.update("DELETE FROM staff_profiles WHERE user_id = ?", supervisor);
        }
    }

    /** 最高权限本人的请假自己能批。 */
    @Test
    void masterDecidesHisOwnLeave() throws Exception {
        jdbc.update("INSERT INTO staff_leave_requests (id, user_id, leave_type, start_date, end_date, reason, status, project_id) VALUES"
                + " (?, ?, 'personal', DATE '2099-07-16', DATE '2099-07-16', '事假', 'pending', ?)", "lv_own_" + s, SessionIssuer.MASTER_USER_ID, company);
        try {
            assertThat(call(new WebLoginFixture(mockMvc, jdbc).master(), "lv_own_" + s, "review", "approve")).isEqualTo("200 ");
        } finally {
            jdbc.update("DELETE FROM staff_leave_requests WHERE id = ?", "lv_own_" + s);
            jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID); // 不清，后面直接拼最高权限会话的用例会被判成账号归属已变更
        }
    }

    /** 甲办完未提交时乙办相反的结论，等乙卡在这张单的行锁上再提交甲；返回乙的状态码与错误码。 */
    private String race(String firstDecision, String secondDecision) throws Exception {
        CompletableFuture<String> late = new TransactionTemplate(transactions).execute(tx -> {
            assertThat(decide(first, firstDecision)).isEqualTo("200 ");
            CompletableFuture<String> other = CompletableFuture.supplyAsync(() -> decide(second, secondDecision));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
            while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted AND locktype = 'transactionid'"
                    + " AND transactionid::text = pg_current_xact_id()::xid::text", Integer.class) == 0) {
                assertThat(other).as("乙应卡在甲未提交的单子上").isNotDone();
                assertThat(Instant.now()).as("20 秒内乙没有卡在行锁上").isBefore(deadline);
            }
            return other;
        });
        return late.get(30, TimeUnit.SECONDS);
    }

    private String decide(RequestPostProcessor supervisor, String decision) {
        return call(supervisor, leave, "revoke", decision);
    }

    private String call(RequestPostProcessor supervisor, String leave, String action, String decision) {
        try {
            var response = mockMvc.perform(post("/api/v1/staff/leaves/" + leave + "/" + action).with(supervisor).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("idempotency_key", "slr-" + decision + "-" + s, "decision", decision, "review_note", "已核对"))))
                    .andReturn().getResponse();
            JsonNode body = json.readTree(response.getContentAsByteArray());
            return response.getStatus() + " " + body.path("detail_code").asText("");
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private String status() {
        return jdbc.queryForObject("SELECT status FROM staff_leave_requests WHERE id = ?", String.class, leave);
    }

    private int corrections() {
        return jdbc.queryForObject("SELECT count(*) FROM staff_payroll_corrections WHERE source_adjustment_id = ?", Integer.class, leave);
    }
}
