package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 745 条（BSM:1070「免单只有以下三种情形，除此之外不得免单：……（二）发生重大责任事故，或客人在店内受伤、遭受严重骚扰的，可以考虑免单，
 * 须经店长、夜班值班经理与娱乐平台公司负责人三方批准」）：只认三种情形、只能把没付的全部免掉、三方先后批、服务费跟着冲掉。
 * 包厢，出厂 10% 服务费，每瓶 100 元；「1000＋100」即 1000 元酒水加 100 元服务费。
 */
class BarAccidentWaiverProdHttpTests extends BarDepositProdHttpSupport {

    private static final String REVIEWS = "/api/v1/platform/supervisor-review/";

    @Autowired private BarRevenueSourceService revenues;
    @Autowired private SupervisorReviewService reviews;

    private List<RequestPostProcessor> approvers;

    @BeforeEach
    void approversOnDuty() throws Exception {
        chargeTenPercent();
        approvers = waiverApprovers();
    }

    /** 最高权限登录写进库的账号行不清，后面直接拼最高权限会话的用例会被判成账号归属已变更。 */
    @AfterEach
    void dropMaster() {
        jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID);
    }

    // ── 745-R1 三种情形、免掉没付的全部 ────────────────────────────────────────────────

    /** 1000＋100 付了 550：没说情形、说了别的情形、没写原因都不收；只免 500 不行，要免就是剩下的 550。都没去惊动审批人。 */
    @Test
    void onlyTheThreeCasesAndTheWholeUnpaidAmountCanBeWaived() throws Exception {
        String bill = bill(seat(0, 10).order());
        settle(bill, 55_000L);

        rejected(waive(clerk, bill, without(waiver(55_000L), "circumstance")), 400, "BAR_WAIVER_CASE_REQUIRED");
        rejected(waive(clerk, bill, with(waiver(55_000L), "circumstance", "anniversary")), 400, "BAR_WAIVER_CASE_REQUIRED");
        rejected(waive(clerk, bill, without(waiver(55_000L), "reason")), 400, "VALIDATION_FAILED");
        MockHttpServletResponse part = waive(clerk, bill, waiver(50_000L));
        rejected(part, 409, "BAR_WAIVER_AMOUNT_MISMATCH");
        assertThat(part.getContentAsString(StandardCharsets.UTF_8)).contains("550.00");
        assertThat(reviewsOf(bill)).isEmpty();
        submitted(bill, waiver(55_000L));
    }

    /** 点了 800、低消 1000：先补足 200 才能免。 */
    @Test
    void theShortfallIsToppedUpBeforeTheBillCanBeWaived() throws Exception {
        Seat seat = seat(0, 8);
        String bill = bill(seat.order());
        transfer(seat.session(), table(100_000L));

        rejected(waive(clerk, bill, waiver(88_000L)), 409, "BAR_WAIVER_MIN_SPEND_FIRST");
        topUp(bill, 20_000L);
        submitted(bill, waiver(108_000L));
    }

    /** 批完又加了 200 的酒合进来：批的是 1100，现在欠 1320，原样再提交不收，那张批准也没用掉。 */
    @Test
    void theApprovalDoesNotCoverWhatWasAddedLater() throws Exception {
        Seat seat = seat(0, 10);
        String bill = bill(seat.order());
        Map<String, Object> body = waiver(110_000L);
        String review = approved(bill, body);
        mergeBills(bill, bill(order(seat.table(), 2)));

        rejected(waive(clerk, bill, body), 409, "BAR_WAIVER_AMOUNT_MISMATCH");
        assertThat(jdbc.queryForObject("SELECT released_at FROM supervisor_review_decisions WHERE review_id = ?", Timestamp.class, review)).isNull();
        assertThat(payable(bill)).isEqualTo(132_000L);
    }

    @Test
    void aSettledBillCannotBeWaived() throws Exception {
        String bill = bill(seat(0, 10).order());
        settle(bill, 110_000L);
        rejected(waive(clerk, bill, waiver(110_000L)), 409, "BAR_BILL_NOT_ADJUSTABLE");
    }

    /** 送审的策略被停用时也不放行：没有三方批准就免不了。 */
    @Test
    void withoutTheReviewPolicyTheCashierIsStillRefused() throws Exception {
        String bill = bill(seat(0, 10).order());
        String policy = "UPDATE supervisor_review_policies SET enabled = ? WHERE policy_code = 'bar_bill_accident_waiver_block'";
        jdbc.update(policy, false);
        try {
            rejected(waive(clerk, bill, waiver(110_000L)), 403, "BAR_WAIVER_APPROVAL_REQUIRED");
        } finally {
            jdbc.update(policy, true);
        }
        assertThat(payable(bill)).isEqualTo(110_000L);
    }

    /** 最高权限不用等谁批，但一样要说情形、一样只能全免。 */
    @Test
    void theMasterWaivesAtOnce() throws Exception {
        String bill = bill(seat(0, 10).order());
        RequestPostProcessor master = web.master();

        rejected(waive(master, bill, without(waiver(110_000L), "circumstance")), 400, "BAR_WAIVER_CASE_REQUIRED");
        assertThat(ok(waive(master, bill, waiver(110_000L))).path("adjustment_type").asText()).isEqualTo("waiver");
        assertThat(payable(bill)).isZero();
        assertThat(reviewsOf(bill)).isEmpty();
        assertThat(snapshot(bill).path("review_id").asText()).isEmpty();
    }

    // ── 745-R2 店长、夜班值班经理、娱乐平台公司负责人先后批 ───────────────────────────────────

    /** 三个人按顺序批，轮到谁谁才看得到、批得了；批完原样再提交才免，同一张批准只用一次。 */
    @Test
    void theThreePartiesApproveInTurn() throws Exception {
        Seat seat = seat(0, 10);
        String bill = bill(seat.order());
        Map<String, Object> body = waiver(110_000L);
        String review = submitted(bill, body);
        assertThat(nodes(review)).containsExactly(storeManager, nightManager, platformHead);
        assertThat(jdbc.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .isEqualTo("免单（客人在店内受伤） 1100.00 元，理由：客人在包厢里滑倒受伤");

        rejected(decide(1, review, "approved"), 403, "SUPERVISOR_REVIEW_SCOPE_FORBIDDEN");
        for (int turn = 0; turn < approvers.size(); turn++) {
            for (int later = turn + 1; later < approvers.size(); later++) {
                assertThat(pending(later)).as("还没轮到第 " + (later + 1) + " 位").doesNotContain(review);
            }
            assertThat(pending(turn)).as("轮到第 " + (turn + 1) + " 位").contains(review);
            rejected(waive(clerk, bill, body), 409, "ADMISSION_BLOCKED");
            ok(decide(turn, review, "approved"));
        }
        ok(waive(clerk, bill, body));
        assertThat(payable(bill)).isZero();

        // 又合进 1000＋100，欠的还是 1100：上次的批准用掉了，要重新送审。
        mergeBills(bill, bill(order(seat.table(), 10)));
        assertThat(submitted(bill, waiver(110_000L))).isNotEqualTo(review);
        assertThat(payable(bill)).isEqualTo(110_000L);
    }

    /** 免到 0 的账单点结账就关单，没有收款流水。 */
    @Test
    void aWaivedBillIsClosedBySettlingNothing() throws Exception {
        String bill = bill(seat(0, 10).order());
        waive(bill);
        assertThat(ok(requestSettle(bill, 0L)).path("settlement_status").asText()).isEqualTo("settled");
        assertThat(revenues.completedCollections(bar, Instant.EPOCH, Instant.now().plusSeconds(60))).as("营业额").isEmpty();
    }

    /** 第二个人驳回：整单退回，原样再提交另起一张单、从店长重新批。 */
    @Test
    void aRejectionSendsItBackToTheCashier() throws Exception {
        String bill = bill(seat(0, 10).order());
        Map<String, Object> body = waiver(110_000L);
        String review = submitted(bill, body);
        ok(decide(0, review, "approved"));
        ok(decide(1, review, "rejected"));

        String again = submitted(bill, body);
        assertThat(again).isNotEqualTo(review);
        assertThat(nodes(again)).containsExactly(storeManager, nightManager, platformHead);
        assertThat(payable(bill)).isEqualTo(110_000L);
    }

    /** 夜班经理那一班有人顶班：找顶班的人批。 */
    @Test
    void whoeverCoversTheNightShiftApproves() throws Exception {
        String cover = "usr_dep_cover_" + s;
        web.staff(cover, "staff", project, null, REVIEW_CODES);
        Instant now = Instant.now();
        jdbc.update("INSERT INTO staff_shift_schedules(id,user_id,work_date,start_at,end_at,project_id) VALUES(?,?,current_date,?,?,?)",
                "sft_dep_cover_" + s, cover, Timestamp.from(now.minusSeconds(3600)), Timestamp.from(now.plusSeconds(3600)), project);
        jdbc.update("INSERT INTO staff_shift_covers(id,shift_id,original_user_id,cover_user_id,arranged_by,reason,start_at,end_at,handover_note,"
                + "cover_shift_id,source_updated_at) VALUES(?,?,?,?,'usr_dep','临时顶班',?,?,'交接夜班',?,now())", "cov_dep_" + s, "sft_dep_night_" + s,
                nightManager, cover, Timestamp.from(now.minusSeconds(3600)), Timestamp.from(now.plusSeconds(3600)), "sft_dep_cover_" + s);

        assertThat(nodes(submitted(bill(seat(0, 10).order()), waiver(110_000L)))).containsExactly(storeManager, cover, platformHead);
    }

    /** 缺了哪一方就送不出去，说清缺谁，不留复核单；别家娱乐平台公司的负责人级别再高也不算。 */
    @Test
    void nothingIsSentWhenOneOfTheThreeIsMissing() throws Exception {
        String bill = bill(seat(0, 10).order());
        jdbc.update("UPDATE staff_shift_schedules SET end_at = now() - interval '1 hour' WHERE id = ?", "sft_dep_night_" + s);
        missing(clerk, bill, "夜班值班经理");
        jdbc.update("UPDATE staff_shift_schedules SET end_at = now() + interval '4 hours' WHERE id = ?", "sft_dep_night_" + s);

        // 店长自己提交，店里没有第二位店长。
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'bar.bill.adjust')", "role_" + storeManager);
        missing(approvers.getFirst(), bill, "店长");

        String elsewhere = "dep_be2_" + s, stranger = "usr_dep_stranger_" + s;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                elsewhere, "别家娱乐平台公司" + s);
        web.staff(stranger, "staff", project, null, "customer.blacklist.approve", REVIEW_CODES[0], REVIEW_CODES[1]);
        employ(stranger, elsewhere);
        jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id, assigned_by, assigned_at)"
                + " VALUES (?, 'lvl_m2_lower', ?, 'usr_dep', now())", stranger, project);
        assertThat(nodes(submitted(bill, waiver(110_000L)))).containsExactly(storeManager, nightManager, platformHead);
        jdbc.update("UPDATE access_users SET status = 'suspended' WHERE id = ?", platformHead);
        missing(clerk, bill(seat(0, 10).order()), "娱乐平台公司负责人");
    }

    /** 店里有两位店长：找收银上级里最近的那位，不看账号编号。 */
    @Test
    void theCashiersOwnStoreManagerIsAsked() throws Exception {
        web.staff("usr_dep_aaa_" + s, "staff", project, bar, "bar.bill.hang_escalation", REVIEW_CODES[0], REVIEW_CODES[1]);
        assertThat(nodes(submitted(bill(seat(0, 10).order()), waiver(110_000L)))).as("都不是他的上级：编号小的").first().isEqualTo("usr_dep_aaa_" + s);
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", "usr_dep_mgr_" + s, storeManager);
        assertThat(nodes(submitted(bill(seat(0, 10).order()), waiver(110_000L)))).as("上级的上级").first().isEqualTo(storeManager);
    }

    /** 店长到时限没批：升到他的直接上级。 */
    @Test
    void anOverdueStoreManagerIsReplacedByHisSuperior() throws Exception {
        String owner = "usr_dep_owner_" + s;
        web.staff(owner, "staff", project, bar, REVIEW_CODES);
        jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", storeManager, owner);
        String review = submitted(bill(seat(0, 10).order()), waiver(110_000L));
        jdbc.update("UPDATE supervisor_review_nodes SET due_at = '2020-01-01' WHERE review_id = ? AND seq = 1", review);
        jdbc.update("UPDATE supervisor_review_decisions SET due_at = '2020-01-01' WHERE review_id = ?", review);
        reviews.escalateOverdue(Instant.now());

        assertThat(nodes(review)).containsExactly(owner, nightManager, platformHead);
    }

    // ── 745-R3 留痕、成本，服务费跟着冲 ──────────────────────────────────────────────────

    /** 1000＋100 一分没付全免：服务费冲光，月结关得掉、员工 0；情形、成本、谁批的都查得到；同一请求重发不多记。 */
    @Test
    void aFullWaiverTakesTheWholeServiceFeeWithIt() throws Exception {
        shareAll();
        jdbc.update("UPDATE bar_products SET internal_settlement_price_cent = 3000 WHERE id = ?", wine);
        Seat seat = seat(0, 10);
        String bill = bill(seat.order());
        Map<String, Object> body = waiver(110_000L);
        String review = approved(bill, body);
        String waived = ok(waive(clerk, bill, body)).path("id").asText();
        assertThat(ok(waive(clerk, bill, body)).path("id").asText()).as("同一请求重发").isEqualTo(waived);

        assertThat(feeLines()).containsExactlyInAnyOrder(10_000L, -10_000L);
        assertThat(applied("waiver")).isEqualTo(Map.of(bill, 110_000L));
        JsonNode snapshot = snapshot(bill);
        assertThat(snapshot.path("circumstance").asText()).isEqualTo("guest_injury");
        assertThat(snapshot.path("service_fee_cent").asLong()).isEqualTo(10_000L);
        assertThat(snapshot.path("internal_cost_cent").asLong()).isEqualTo(30_000L);
        assertThat(jdbc.queryForList("SELECT decided_by FROM supervisor_review_nodes WHERE review_id = ? AND status = 'approved' ORDER BY seq", String.class,
                snapshot.path("review_id").asText())).as("批准人").containsExactly(storeManager, nightManager, platformHead);
        assertThat(snapshot.path("review_id").asText()).isEqualTo(review);
        assertThat(audits("bar.bill_accident_waived", bill)).isEqualTo(1);

        ok(requestSettle(bill, 0L));
        ok(close(seat.session()));
        assertThat(paidOut()).as("月结").isEqualTo(Map.of(bill, 0L));
    }

    /** 1000＋100 付了一半再免剩下的：服务费冲一半，月结按 50 发，酒吧收入 500。 */
    @Test
    void aHalfPaidBillKeepsHalfTheServiceFee() throws Exception {
        shareAll();
        Seat seat = seat(0, 10);
        String bill = bill(seat.order());
        settle(bill, 55_000L);
        waive(bill);
        ok(requestSettle(bill, 0L));

        assertThat(fees()).isEqualTo(Map.of(bill, 5_000L));
        assertThat(revenues.completedCollections(bar, Instant.EPOCH, Instant.now().plusSeconds(60)))
                .extracting(BarRevenueSourceService.CollectionRevenue::goodsRevenueCent).containsExactly(50_000L);
        ok(close(seat.session()));
        assertThat(paidOut()).as("月结").isEqualTo(Map.of(bill, 5_000L));
    }

    /** 两桌 800＋80、200＋20 合单，付了一半再免：两桌的服务费各冲各的一半，商品也按两桌分。 */
    @Test
    void mergedTablesEachLoseTheirOwnServiceFee() throws Exception {
        String a = bill(seat(0, 8).order());
        String b = bill(seat(0, 2).order());
        mergeBills(a, b);
        settle(a, 55_000L);
        waive(a);

        assertThat(fees()).isEqualTo(Map.of(a, 4_000L, b, 1_000L));
        assertThat(snapshot(a).path("goods_by_source").path(a).asLong()).isEqualTo(40_000L);
        assertThat(snapshot(a).path("goods_by_source").path(b).asLong()).isEqualTo(10_000L);
    }

    /** 先退 2 瓶、剩下 880 全免，退品后来被驳回：客人只补那 2 瓶的 220，免掉的 80 服务费不再收。 */
    @Test
    void aRejectedReturnDoesNotBringTheWaivedFeeBack() throws Exception {
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        String request = voidLine(seat.order(), bill, 2);
        waive(bill);
        rejectVoid(request);

        assertThat(payable(bill)).isEqualTo(22_000L);
        assertThat(fees()).isEqualTo(Map.of(bill, 2_000L));
    }

    /** 付一半、免一半、结清以后再退 200：留下的消费是 300，服务费跟着从 50 退到 30。 */
    @Test
    void aReturnAfterTheWaiverStillGivesBackItsServiceFee() throws Exception {
        allowRefunds();
        Seat seat = seat(0, 8, 2);
        String bill = bill(seat.order());
        settle(bill, 55_000L);
        waive(bill);
        ok(requestSettle(bill, 0L));
        voidLine(seat.order(), bill, 2);

        assertThat(refundDue()).isEqualTo(22_000L);
        assertThat(fees()).isEqualTo(Map.of(bill, 3_000L));
    }

    // ---------- 过程 ----------

    private MockHttpServletResponse waive(RequestPostProcessor who, String bill, Map<String, Object> body) throws Exception {
        return send(who, "/api/v1/bar/bills/" + bill + "/adjustments", body);
    }

    /** 提交、被拦下送审，返回待审的复核单号。 */
    private String submitted(String bill, Map<String, Object> body) throws Exception {
        rejected(waive(clerk, bill, body), 409, "ADMISSION_BLOCKED");
        List<String> open = jdbc.queryForList("SELECT review_id FROM supervisor_review_decisions WHERE object_id = ? AND action_type = 'bar.bill_accident_waiver'"
                + " AND review_status = 'pending_review'", String.class, bill);
        assertThat(open).as("待三方批准的复核单").hasSize(1);
        return open.getFirst();
    }

    /** 送审并由三方依次批完，还没再提交。 */
    private String approved(String bill, Map<String, Object> body) throws Exception {
        String review = submitted(bill, body);
        for (int turn = 0; turn < approvers.size(); turn++) {
            ok(decide(turn, review, "approved"));
        }
        return review;
    }

    private MockHttpServletResponse decide(int approver, String review, String decision) throws Exception {
        return send(approvers.get(approver), REVIEWS + review + "/approve",
                Map.of("idempotency_key", key("review"), "decision", decision, "comment", "核对过现场"));
    }

    private void missing(RequestPostProcessor who, String bill, String party) throws Exception {
        MockHttpServletResponse response = waive(who, bill, waiver(110_000L));
        rejected(response, 409, "BAR_WAIVER_APPROVER_MISSING");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains(party);
        assertThat(reviewsOf(bill)).isEmpty();
    }

    // ---------- 读取 ----------

    private List<String> pending(int approver) throws Exception {
        return ok(mockMvc.perform(get(REVIEWS + "pending").with(approvers.get(approver))).andReturn().getResponse()).findValuesAsText("review_id");
    }

    private List<String> nodes(String review) {
        return jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND line_code = 'main' ORDER BY seq", String.class, review);
    }

    private List<String> reviewsOf(String bill) {
        return jdbc.queryForList("SELECT review_id FROM supervisor_review_decisions WHERE object_id = ?", String.class, bill);
    }

    private JsonNode snapshot(String bill) throws Exception {
        return json.readTree(jdbc.queryForObject("SELECT snapshot_json FROM bar_bill_adjustments WHERE bill_id = ? AND adjustment_type = 'waiver'"
                + " AND snapshot_json->>'circumstance' IS NOT NULL", String.class, bill));
    }

    private Map<String, Long> fees() {
        Map<String, Long> fees = new TreeMap<>();
        jdbc.query("SELECT source_bill_id, sum(amount_cent) AS amount FROM bar_payroll_bill_components WHERE merchant_id = ? AND component_type = 'service_fee'"
                + " GROUP BY source_bill_id", rs -> { fees.put(rs.getString("source_bill_id"), rs.getLong("amount")); }, bar);
        return fees;
    }

    private List<Long> feeLines() {
        return jdbc.queryForList("SELECT amount_cent FROM bar_payroll_bill_components WHERE merchant_id = ? AND component_type = 'service_fee'", Long.class, bar);
    }

    private static Map<String, Object> with(Map<String, Object> body, String field, Object value) {
        Map<String, Object> changed = new LinkedHashMap<>(body);
        changed.put(field, value);
        return changed;
    }

    private static Map<String, Object> without(Map<String, Object> body, String field) {
        Map<String, Object> changed = new LinkedHashMap<>(body);
        changed.remove(field);
        return changed;
    }
}
