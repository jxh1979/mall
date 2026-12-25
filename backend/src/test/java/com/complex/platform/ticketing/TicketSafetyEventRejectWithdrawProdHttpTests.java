package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 通票安全事件的驳回与撤回（PGM:528「任一节点驳回则整单退回起草人」「尚未批准的申请可由申请人主动撤回，相关待批任务同步撤下并保留记录；已执行的动作不得以撤回抹除」；
 * BSM:804 由夜班值班经理及以上批准）：登记错的能驳回、能撤回，同一人份、同一次入场随后可以再登记。
 *
 * <p>prod 档、不开测试事务：员工真实网页登录，登记、批准、驳回、撤回、刷码入场都走真实 HTTP。</p>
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
class TicketSafetyEventRejectWithdrawProdHttpTests {

    private static final String EVENTS = "/api/v1/ticketing/safety-events";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private CustomerRepository customers;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private MockMvc mockMvc;

    private ParkFaultTicketFixture f;
    private String clerkId;
    private String nightId;
    private RequestPostProcessor clerk;
    private RequestPostProcessor night;

    @BeforeEach
    void setUp() throws Exception {
        f = new ParkFaultTicketFixture(mockMvc, jdbc, json, customers, repository, lifecycle, days, reviews);
        businessDays.invalidate();
        clerkId = "usr_tsw_clerk_" + f.s;
        nightId = "usr_tsw_night_" + f.s;
        clerk = f.web.staff(clerkId, "staff", f.complex, null, "ticket.refund.request", "ticket.refund.view");
        night = f.web.staff(nightId, "staff", f.complex, null, "ticket.refund.request", "ticket.refund.approve", "ticket.refund.view");
        jdbc.update("INSERT INTO staff_profiles (id, project_id, name, user_id, status, registration_status) VALUES (?, ?, ?, ?, 'active', 'approved')",
                "sp_tsw_" + f.s, f.complex, "安全事件值班经理" + f.s, nightId);
        jdbc.update("INSERT INTO staff_shift_schedules (id, user_id, work_date, start_at, end_at, project_id, night_duty_project_id, created_at, updated_at)"
                + " VALUES (?, ?, CURRENT_DATE, now() - interval '1 hour', now() + interval '8 hours', ?, ?, now(), now())", "shift_tsw_" + f.s, nightId,
                f.complex, f.complex);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM ticket_safety_events WHERE project_id = ? AND status = 'pending'", f.complex);
        jdbc.update("DELETE FROM staff_shift_schedules WHERE night_duty_project_id = ?", f.complex);
        f.close();
    }

    /** ① 值班经理驳回：状态、说明、办理人与时刻都在，没有退款单；同一人份再登记、再批准，388.00 元只退一次。 */
    @Test
    void rejectedEventLeavesTheShareOpenForAnother() throws Exception {
        String ticket = ticket(f.customer());
        String wrong = register(clerk, ticket, 1);

        JsonNode rejected = f.data(decide(night, wrong, "reject", "登记错了客人"));
        assertThat(rejected.path("status").asText()).isEqualTo("rejected");
        assertThat(rejected.path("closed_by").asText()).isEqualTo(nightId);
        assertThat(rejected.path("closed_at").isTextual()).isTrue();
        assertThat(rejected.path("close_reason").asText()).isEqualTo("登记错了客人");
        assertThat(rejected.path("approved_by").isNull()).isTrue();
        assertThat(refunds(ticket)).isEmpty();
        assertThat(listed(wrong)).as("台账留着这一行").isEqualTo("rejected|登记错了客人");
        assertThat(audits(wrong)).containsExactly("ticket_safety_event.rejected", "ticket_safety_event.requested");

        String right = register(clerk, ticket, 1);
        f.data(decide(night, right, "approve", "核对属实"));
        assertThat(refunds(ticket)).containsExactly(38_800L);
    }

    /** ①续 多次票只恢复 1 次：同一次入场的事件被驳回后还能再登记，批准后恢复一次、不退钱。 */
    @Test
    void rejectedRestoreLeavesTheVisitOpenForAnother() throws Exception {
        String guest = f.customer();
        String ticket = ticket(guest);
        jdbc.update("UPDATE ticket_instances SET total_times = 3 WHERE id = ?", ticket);
        assertThat(f.admit(f.right(ticket, 1, "entry", null, 3, "per_use"), guest)).isEqualTo("success");
        f.data(decide(night, register(clerk, ticket, 1), "reject", "情形没写清楚"));

        JsonNode approved = f.data(decide(night, register(clerk, ticket, 1), "approve", "核对属实"));

        assertThat(approved.path("outcome").asText()).isEqualTo("restore");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_fault_compensation_items WHERE parent_ticket_id = ?", Integer.class, ticket)).isEqualTo(1);
        assertThat(refunds(ticket)).isEmpty();
    }

    /** ② 2 号客人的事登记到了 1 号人份：别人不能撤，登记人撤回后两个人份都能再登记；登记人自己不能驳回。 */
    @Test
    void onlyTheRegistrantWithdraws() throws Exception {
        String ticket = ticket(f.customer(), f.customer());
        String wrong = register(clerk, ticket, 1);
        MvcResult byOther = decide(night, wrong, "withdraw", null);
        assertThat(f.code(byOther)).isEqualTo("FORBIDDEN");
        assertThat(ParkFaultTicketFixture.text(byOther)).contains("只有登记人能撤回");

        JsonNode withdrawn = f.data(decide(clerk, wrong, "withdraw", null));
        assertThat(withdrawn.path("status").asText()).isEqualTo("withdrawn");
        assertThat(withdrawn.path("closed_by").asText()).isEqualTo(clerkId);
        assertThat(withdrawn.path("close_reason").isNull()).isTrue();
        assertThat(audits(wrong)).contains("ticket_safety_event.withdrawn");
        register(clerk, ticket, 2);
        register(clerk, ticket, 1);

        String own = register(night, ticket(f.customer()), 1);
        assertThat(f.code(decide(night, own, "reject", "自己驳回"))).isEqualTo("SELF_APPROVAL_FORBIDDEN");
    }

    /** ③⑤ 有审批权但不在夜班值班、也不在其上的人不能驳回；不写说明的驳回不了。 */
    @Test
    void rejectingNeedsNightDutyAndAReason() throws Exception {
        RequestPostProcessor offDuty = f.web.staff("usr_tsw_off_" + f.s, "staff", f.complex, null, "ticket.refund.approve");
        String event = register(clerk, ticket(f.customer()), 1);

        assertThat(f.code(decide(offDuty, event, "reject", "我来驳回"))).isEqualTo("NIGHT_DUTY_MANAGER_REQUIRED");
        assertThat(decide(night, event, "reject", null).getResponse().getStatus()).isEqualTo(400);
        assertThat(status(event)).isEqualTo("pending");
    }

    /** ④ 已批准的再驳回、再撤回都 409，退款单不变（PGM:528「已执行的动作不得以撤回抹除」）。 */
    @Test
    void approvedEventCanNoLongerBeClosed() throws Exception {
        String ticket = ticket(f.customer());
        String event = register(clerk, ticket, 1);
        f.data(decide(night, event, "approve", "核对属实"));

        assertThat(f.code(decide(night, event, "reject", "反悔"))).isEqualTo("TICKET_SAFETY_EVENT_NOT_PENDING");
        assertThat(f.code(decide(clerk, event, "withdraw", null))).isEqualTo("TICKET_SAFETY_EVENT_NOT_PENDING");
        assertThat(status(event)).isEqualTo("approved");
        assertThat(refunds(ticket)).containsExactly(38_800L);
    }

    /** ⑥ 批准与撤回同时到，只成功一个；批准赢了才有退款单。 */
    @Test
    void approvalAndWithdrawalAtTheSameTimeSettleOnce() throws Exception {
        String ticket = ticket(f.customer());
        String event = register(clerk, ticket, 1);
        CyclicBarrier together = new CyclicBarrier(2);
        List<Callable<String>> calls = List.of(
                () -> outcome(together, night, event, "approve", "核对属实"), () -> outcome(together, clerk, event, "withdraw", null));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<String> outcomes = new java.util.ArrayList<>();
        try {
            for (Future<String> call : pool.invokeAll(calls)) {
                outcomes.add(call.get());
            }
        } finally {
            pool.shutdownNow();
        }

        boolean approved = "200".equals(outcomes.get(0));
        assertThat(outcomes).containsExactlyInAnyOrder("200", "TICKET_SAFETY_EVENT_NOT_PENDING");
        assertThat(status(event)).isEqualTo(approved ? "approved" : "withdrawn");
        assertThat(refunds(ticket)).hasSize(approved ? 1 : 0);
    }

    private String outcome(CyclicBarrier together, RequestPostProcessor who, String event, String action, String reason) throws Exception {
        together.await();
        MvcResult result = decide(who, event, action, reason);
        return result.getResponse().getStatus() == 200 ? "200" : f.code(result);
    }

    /** 一张 388.00 元的通票，每个持有人一个人份、一条酒水权益。 */
    private String ticket(String... holders) {
        String ticket = f.ticket(holders);
        jdbc.update("UPDATE ticket_orders SET amount_cent = 38800 WHERE id = ?", f.orderOf(ticket));
        for (int slot = 1; slot <= holders.length; slot++) {
            f.right(ticket, slot, "drink", f.barA, 1, "per_use");
        }
        return ticket;
    }

    private String register(RequestPostProcessor who, String ticket, int slot) throws Exception {
        return f.data(f.staff(who, EVENTS, Map.of("ticket_instance_id", ticket, "slot_index", slot, "reason", "客人情绪不稳定", "situation",
                "入场后身体不适，家属接走", "responsible_entity_id", "be_amusement"))).path("id").asText();
    }

    private MvcResult decide(RequestPostProcessor who, String event, String action, String reason) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", "tsw-" + action + "-" + System.nanoTime(), "action", action));
        if (reason != null) {
            body.put("reason", reason);
        }
        return f.staff(who, EVENTS + "/" + event + "/" + action, body);
    }

    private String status(String event) {
        return jdbc.queryForObject("SELECT status FROM ticket_safety_events WHERE id = ?", String.class, event);
    }

    private List<Long> refunds(String ticket) {
        return jdbc.queryForList("SELECT refund_amount_cent FROM ticket_refunds WHERE target_id = ?", Long.class, f.orderOf(ticket));
    }

    private List<String> audits(String event) {
        return jdbc.queryForList("SELECT event_name FROM audit_events WHERE business_id = ? AND event_name LIKE 'ticket_safety_event.%' ORDER BY event_name",
                String.class, event);
    }

    private String listed(String event) throws Exception {
        for (JsonNode row : f.data(mockMvc.perform(get(EVENTS).with(night)).andReturn()).path("items")) {
            if (event.equals(row.path("id").asText())) {
                return row.path("status").asText() + "|" + row.path("close_reason").asText();
            }
        }
        return "台账里没有";
    }
}
