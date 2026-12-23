package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.support.DailyCloseFixture;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 EI 段第 742 条（BSM:1037「该订台最终未开台的……已入场的被邀请人保留入场记录并转异常复核，系统不自动向其补收票款，也不撤销其与本次订台
 * 无关的其他入场资格」；ENUM:221「必须由主管在系统内选择“更正后恢复”或“作废并冲正”两种方式之一处置，填写原因并留痕」「异常单据未处置完毕，
 * 所属日结不得确认锁定」）：人工取消、超时释放、到店未达最低消费释放三条路都转复核；开过台的取消不了，不会混进来。
 */
class BarInvitationEntryReviewProdHttpTests extends BarDepositProdHttpSupport {

    private static final String LIST = "/api/v1/bar/invitation-entry-reviews";

    @Autowired private BarEntryService entry;
    @Autowired private BarInvitationTokenSigner signer;
    @Autowired private CustomerRepository customers;
    @Autowired private FinanceRepository financeRows;
    @Autowired private PlatformTransactionManager transactions;

    private final String supervisorId = "usr_dep_sup_" + s;
    private RequestPostProcessor door;
    private RequestPostProcessor supervisor;

    @BeforeEach
    void seedStaff() throws Exception {
        door = web.staff("usr_dep_door_" + s, "staff", project, bar, "bar.reservation.invitation.manage", "bar.table.guest_checkin");
        supervisor = web.staff(supervisorId, "staff", project, bar, "bar.bill.anomaly.resolve");
    }

    /** 742-R1①②：店长取消订台后，已进场的订台人与朋友都转待复核，入场记录原样保留；只接受没进场的不转；不补收、不核销。 */
    @Test
    void cancellingSendsEveryoneWhoEnteredToReview() throws Exception {
        String reservation = reservation(table(MIN));
        issue(reservation);
        String holder = jdbc.queryForObject("SELECT id FROM bar_reservation_invitation_members WHERE reservation_id = ? AND is_holder",
                String.class, reservation);
        String friend = friend(reservation);
        String absent = friend(reservation);
        enter(reservation, holder);
        enter(reservation, friend);
        Object enteredAt = member(friend).get("entered_at");

        ok(cancel(reservation));

        assertThat(member(friend)).containsEntry("review_status", "pending").containsEntry("review_cause", "cancelled")
                .containsEntry("status", "entered").containsEntry("entered_at", enteredAt);
        assertThat(member(holder)).containsEntry("review_status", "pending").containsEntry("status", "entered");
        assertThat(member(absent)).containsEntry("review_status", null).containsEntry("status", "confirmed");
        assertThat(audits("bar.invitation_entry_review.raised", reservation)).isEqualTo(1);
        assertNoMoneyMoved();
    }

    /** 742-R1③：开过台的订台取消不了，已进场的客人不转复核。 */
    @Test
    void anOpenedTableNeverRaisesAReview() throws Exception {
        Seat seat = seat(MIN, 7);
        issue(seat.reservation());
        String friend = friend(seat.reservation());
        enter(seat.reservation(), friend);
        rejected(cancel(seat.reservation()), 409, "BAR_RESERVATION_ALREADY_OPENED");
        assertThat(member(friend)).containsEntry("review_status", null).containsEntry("status", "entered");

        String cancelled = entered("cancelled");
        assertThat(member(cancelled)).as("对照：没开台的会转").containsEntry("review_status", "pending");
    }

    /** 742-R1④：超时作业释放台位同样转复核；到店顺延届满的记「到店未达最低消费」，过了最晚到店时间才进场的记「超时释放」。 */
    @Test
    void theTimeoutJobAlsoRaisesReviews() throws Exception {
        assertThat(member(entered("arrived_min_spend_not_met"))).containsEntry("review_status", "pending")
                .containsEntry("review_cause", "arrived_min_spend_not_met");
        assertThat(member(entered("timeout_released"))).containsEntry("review_status", "pending")
                .containsEntry("review_cause", "timeout_released");
    }

    /** 742-R2①：本店主管看到待复核名单，填原因「更正后恢复」→ 记下处置人、原因、时间，名单里不再有；再处置一次 409。 */
    @Test
    void theSupervisorRestoresTheEntryOnce() throws Exception {
        String member = entered("cancelled");
        JsonNode row = listed(supervisor, member);
        assertThat(row).as("待复核名单").isNotNull();
        assertThat(row.path("reservation_id").asText()).isEqualTo(member(member).get("reservation_id"));
        assertThat(row.path("bar_name").asText()).isEqualTo("定金酒吧" + s);
        assertThat(row.path("table_name").asText()).isEqualTo("包厢");
        assertThat(row.path("is_holder").asBoolean(true)).isFalse();
        assertThat(row.path("masked_phone").asText()).startsWith("136****");
        assertThat(row.path("entered_at").asText()).isNotBlank();
        assertThat(row.path("review_cause").asText()).isEqualTo("cancelled");

        assertThat(ok(resolve(supervisor, member, "restored", "客人已改到散台，入场属实")).path("resolution").asText()).isEqualTo("restored");
        assertThat(member(member)).containsEntry("review_status", "restored").containsEntry("review_reason", "客人已改到散台，入场属实")
                .containsEntry("reviewed_by", supervisorId).containsEntry("status", "entered");
        assertThat(((Timestamp) member(member).get("reviewed_at")).toInstant()).isBetween(Instant.now().minusSeconds(120), Instant.now().plusSeconds(1));
        assertThat(listed(supervisor, member)).isNull();
        assertThat(jdbc.queryForMap("SELECT metadata->>'resolution' AS resolution, metadata->>'reason' AS reason FROM audit_events"
                + " WHERE event_name = 'bar.invitation_entry_review.resolved' AND business_id = ?", member))
                .containsEntry("resolution", "restored").containsEntry("reason", "客人已改到散台，入场属实");
        rejected(resolve(supervisor, member, "voided_reversed", "改成作废"), 409, "BAR_INVITATION_ENTRY_NOT_PENDING");
        assertThat(member(member)).containsEntry("review_status", "restored");
    }

    /** 742-R2②：没挂商户的对应财务「作废并冲正」→ 入场记录仍在，没有收款、应收或核销流水。 */
    @Test
    void voidingKeepsTheEntryAndMovesNoMoney() throws Exception {
        String member = entered("cancelled");
        RequestPostProcessor finance = web.staff("usr_dep_bp_" + s, "staff", project, null, "bar.bill.anomaly.resolve");
        assertThat(listed(finance, member)).isNotNull();
        ok(resolve(finance, member, "voided_reversed", "误扫，本人没有进场"));
        assertThat(member(member)).containsEntry("review_status", "voided_reversed").containsEntry("status", "entered");
        assertThat(member(member).get("entered_at")).isNotNull();
        assertNoMoneyMoved();
    }

    /** 742-R2③：原因必填，处理方式只能二选一。 */
    @Test
    void aReasonAndOneOfTheTwoResolutionsAreRequired() throws Exception {
        String member = entered("cancelled");
        rejected(resolve(supervisor, member, "restored", " "), 400, "VALIDATION_FAILED");
        rejected(resolve(supervisor, member, "ignored", "先放着"), 400, "VALIDATION_FAILED");
        assertThat(member(member)).containsEntry("review_status", "pending");
    }

    /** 742-R2⑤⑥：别家酒吧、别的综合体的人看不到也不能处置；没有权限的 403。 */
    @Test
    void onlyThisBarsSupervisorOrFinanceMayResolve() throws Exception {
        String member = entered("cancelled");
        String otherProject = "dep_prj2_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                otherProject, "另一综合体" + s);
        RequestPostProcessor nextDoor = web.staff("usr_dep_sup2_" + s, "staff", project, otherBar(), "bar.bill.anomaly.resolve");
        RequestPostProcessor otherComplex = web.staff("usr_dep_bp2_" + s, "staff", otherProject, null, "bar.bill.anomaly.resolve");
        assertThat(listed(supervisor, member)).isNotNull();
        assertThat(listed(nextDoor, member)).isNull();
        assertThat(listed(otherComplex, member)).isNull();
        rejected(resolve(nextDoor, member, "restored", "同意"), 403, "CROSS_MERCHANT_FORBIDDEN");
        rejected(resolve(otherComplex, member, "restored", "同意"), 403, "CROSS_PROJECT_FORBIDDEN");
        assertThat(mockMvc.perform(get(LIST).with(clerk)).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(resolve(clerk, member, "restored", "同意").getStatus()).isEqualTo(403);
        assertThat(member(member)).containsEntry("review_status", "pending");
    }

    /** 742-R3：进场时间所属的那个酒吧营业日，复核没处置完日结确认不了；次日与别家酒吧不受影响；处置后同一请求通过。 */
    @Test
    void anOpenReviewBlocksOnlyThatBarsBusinessDay() throws Exception {
        String member = entered("cancelled");
        LocalDate day = LocalDate.of(2026, 8, 12);
        // 凌晨两点进场，仍算前一个营业日。
        jdbc.update("UPDATE bar_reservation_invitation_members SET entered_at = ? WHERE id = ?",
                OffsetDateTime.parse("2026-08-13T02:00:00+08:00"), member);
        RequestPostProcessor closer = web.staff("usr_dep_close_" + s, "platform_admin", project, null,
                "finance.daily_close.lock", "finance.daily_close.manage");
        String close = dailyClose(closer, bar, day);
        MockHttpServletResponse blocked = confirm(closer, close);
        rejected(blocked, 409, "DAY_CLOSE_ANOMALY_PENDING");
        assertThat(blocked.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("已入场未开台");
        ok(confirm(closer, dailyClose(closer, bar, day.plusDays(1))));
        ok(confirm(closer, dailyClose(closer, otherBar(), day)));

        ok(resolve(supervisor, member, "restored", "入场属实"));
        assertThat(ok(confirm(closer, close)).path("status").asText()).isEqualTo("confirmed");
    }

    // ---------- 夹具 ----------

    /** 一位朋友已进场、订台没开成：取消／超时释放／到店未达最低消费释放。返回成员编号。 */
    private String entered(String cause) throws Exception {
        String reservation = reservation(table(MIN));
        issue(reservation);
        String friend = friend(reservation);
        if ("timeout_released".equals(cause)) {
            jdbc.update("UPDATE bar_reservations SET latest_arrival_at = now() - interval '1 minute' WHERE id = ?", reservation);
        }
        enter(reservation, friend);
        if ("cancelled".equals(cause)) {
            ok(cancel(reservation));
        } else {
            // 超时作业（BarReservationTimeoutJob）逐笔一个事务；最晚到店在两小时后，到店的再顺延出厂 60 分钟。
            Instant at = Instant.now().plus("timeout_released".equals(cause) ? Duration.ZERO : Duration.ofMinutes(182));
            Boolean released = new TransactionTemplate(transactions).execute(status -> entry.expireOverdue(reservation, at));
            assertThat(released).as("前置：已释放").isTrue();
        }
        return friend;
    }

    private void issue(String reservation) throws Exception {
        ok(send(door, "/api/v1/bar/reservations/" + reservation + "/invitation", Map.of("idempotency_key", key("issue"))));
    }

    /** 已接受邀请、还没进场的朋友（会员）。 */
    private String friend(String reservation) {
        int n = seq.incrementAndGet();
        String customer = "cus_dep_" + s + "_" + n;
        String phone = "136" + String.format("%02d", n % 100) + s.substring(s.length() - 6);
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(customer, phone, "136****" + phone.substring(7), "active", null, null, now, now));
        String member = "invm_dep_" + s + "_" + n;
        jdbc.update("INSERT INTO bar_reservation_invitation_members(id,reservation_id,bar_id,member_identifier,member_customer_id,is_holder,status,"
                + "confirmed_at,created_at,updated_at) VALUES(?,?,?,?,?,FALSE,'confirmed',now(),now(),now())", member, reservation, bar, customer, customer);
        return member;
    }

    /** 门口扫本人的动态入场码。 */
    private void enter(String reservation, String member) throws Exception {
        assertThat(ok(send(door, "/api/v1/bar/reservations/" + reservation + "/invitation/entry-verify", Map.of(
                "idempotency_key", key("entry"),
                "credential_payload", signer.entryCode(member, reservation, Instant.now().plusSeconds(60)),
                "point_id", bar, "business_context", Map.of("bar_id", bar)))).path("status").asText()).isEqualTo("entered");
    }

    private Map<String, Object> member(String id) {
        return jdbc.queryForMap("SELECT * FROM bar_reservation_invitation_members WHERE id = ?", id);
    }

    private JsonNode listed(RequestPostProcessor who, String member) throws Exception {
        for (JsonNode row : ok(mockMvc.perform(get(LIST).with(who)).andReturn().getResponse()).path("items")) {
            if (member.equals(row.path("member_id").asText())) {
                return row;
            }
        }
        return null;
    }

    private MockHttpServletResponse resolve(RequestPostProcessor who, String member, String resolution, String reason) throws Exception {
        return send(who, LIST + "/" + member + "/resolve",
                Map.of("idempotency_key", key("review"), "resolution", resolution, "reason", reason));
    }

    private String otherBar() {
        String id = "dep_bar2_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", id, "隔壁酒吧" + s, company, company, company, project);
        return id;
    }

    /** 生成一张日结并标齐五类最终标记，只剩确认。 */
    private String dailyClose(RequestPostProcessor who, String barId, LocalDate day) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key("day-close"), "operator_note", "日结",
                "business_date", day.toString(), "scope_type", "merchant", "scope_id", barId));
        String id = ok(send(who, "/api/v1/finance/daily-closes", body)).path("id").asText();
        DailyCloseFixture.markAllFinal(financeRows, id);
        return id;
    }

    private MockHttpServletResponse confirm(RequestPostProcessor who, String dailyClose) throws Exception {
        return send(who, "/api/v1/finance/daily-closes/" + dailyClose + "/confirm", Map.of("idempotency_key", key("day-confirm")));
    }

    /** 没有收款、应收应付与票务核销记录。 */
    private void assertNoMoneyMoved() {
        assertThat(jdbc.queryForObject("SELECT (SELECT count(*) FROM ar_ap_items WHERE merchant_id = ?)"
                + " + (SELECT count(*) FROM bar_bill_settlements WHERE merchant_id = ?)"
                + " + (SELECT count(*) FROM ticket_verifications WHERE merchant_id = ?)", Integer.class, bar, bar, bar)).isZero();
    }
}
