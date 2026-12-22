package com.complex.platform.contract;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.dividend.DividendRecords;
import com.complex.platform.dividend.DividendRepository;
import com.complex.platform.finance.FinanceRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.Map;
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
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 DW 段第 627 条，关停结算须在退租终审之前办结。 */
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
class ContractCloseoutProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;
    @Autowired private DividendRepository dividends;
    @Autowired private FinanceRepository financeRepository;
    private ContractProdFlowFixture flow;
    private final LocalDate day = LocalDate.of(2026, 11, 30);
    private String contract;

    @BeforeEach
    void setup() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        jdbc.update("UPDATE merchants SET merchant_type='bar' WHERE id=?", flow.merchant);
        contract = flow.draft(day.withDayOfMonth(1), day.plusMonths(2), flow.shop("a", 65));
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        com.complex.platform.support.InternalPayDayFixtures.allWorking(jdbc, day, day.plusMonths(7));
        issueMonthlyRent(day);
    }

    // 激活只排计划。退租要求截至退租月齐单，合同到期则还须按月出完剩余两期。
    private void issueMonthlyRent(LocalDate month) {
        LocalDate statement = month.withDayOfMonth(3).plusMonths(1);
        feePlans.issueDue(statement.atTime(18, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM contract_rent_bills WHERE contract_id=? AND period=?"
                + " AND fee_type='rent' AND voided_at IS NULL AND ar_ap_item_id IS NOT NULL",
                Integer.class, contract, java.time.YearMonth.from(month).toString())).isOne();
    }

    private void withPlan() {
        Instant now = Instant.now();
        dividends.insertPlan(new DividendRecords.DividendPlanRecord(flow.key("plan"), flow.merchant, flow.gm, "关停主理人",
                8000, "monthly", List.of("bar", "ticket"), true, List.of("labor"),
                day.minusYears(1), "active", null, flow.gm, now, now, false, false, false, 0, 0L));
    }

    @Test
    void moveOutStartsCloseoutAndBlocksLastApprovalUntilSettled() throws Exception {
        withPlan();
        String review = request("move_out");
        assertThat(countCloseouts()).isZero();
        checkDocuments();
        assertThat(jdbc.queryForList("SELECT closed_business_date FROM dividend_closeouts WHERE merchant_id=? AND status='open'",
                LocalDate.class, flow.merchant)).containsExactly(day);
        assertLastApprovalBlocked(review);
    }

    @Test
    void earlyTerminationReusesTheExistingFinancialCloseout() throws Exception {
        withPlan();
        String id = flow.key("manual");
        jdbc.update("INSERT INTO dividend_closeouts(id,merchant_id,closed_business_date,reason,status,created_by) "
                + "VALUES(?,?,?,'财务已登记','open',?)", id, flow.merchant, day, flow.gm);
        String review = request("early_termination");
        checkDocuments();
        assertThat(jdbc.queryForList("SELECT id FROM dividend_closeouts WHERE merchant_id=?", String.class, flow.merchant))
                .containsExactly(id);
        assertLastApprovalBlocked(review);
    }

    @Test
    void financialCloseoutAllowsFinalApproval() throws Exception {
        withPlan();
        String review = request("move_out");
        checkDocuments();
        // 分红域另测实际结案条件，此处只验证合同收到结案结果后的放行。
        assertThat(jdbc.update("UPDATE dividend_closeouts SET status='closed',closed_by=?,closed_at=now() "
                + "WHERE merchant_id=? AND status='open'", flow.gm, flow.merchant)).isEqualTo(1);
        flow.approveAll(review);
        assertThat(status()).isEqualTo("terminated");
    }

    @Test
    void aBarWithoutProfitSharingCanMoveOutNormally() throws Exception {
        flow.moveOut(contract, day);
        assertThat(status()).isEqualTo("terminated");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dividend_closeouts WHERE merchant_id=?", Integer.class, flow.merchant))
                .isZero();
    }

    @Test
    void rejectedBeforeExitConfirmationDoesNotStopProfitSharing() throws Exception {
        withPlan();
        String review = request("move_out");
        flow.reject(review);
        assertThat(status()).isEqualTo("effective");
        assertThat(countCloseouts()).isZero();
    }

    @Test
    void surrenderingOnlyOneOfTwoLeasesDoesNotCloseTheBar() throws Exception {
        withPlan();
        String other = flow.draft(day.withDayOfMonth(1), day.plusMonths(2), flow.shop("b", 35));
        flow.approveAll(flow.submit(other));
        flow.activate(other);
        flow.moveOut(contract, day);
        assertThat(status()).isEqualTo("terminated");
        assertThat(countCloseouts()).isZero();
        contract = other;
        request("move_out");
        String pending = jdbc.queryForObject("SELECT id FROM contract_settlements WHERE contract_id=? AND status='pending_settlement'",
                String.class, contract);
        var beforeIssue = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/contracts/settlements/" + pending + "/documents-check")
                .with(flow.drafter).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", flow.key("plan-only"))))).andReturn().getResponse();
        assertThat(beforeIssue.getStatus()).isEqualTo(409);
        assertThat(beforeIssue.getContentAsString(StandardCharsets.UTF_8)).contains("CONTRACT_SETTLEMENT_DOCUMENTS_INCOMPLETE");
        assertThat(countCloseouts()).isZero();
        issueMonthlyRent(day);
        checkDocuments();
        assertThat(countCloseouts()).isOne();
    }

    /**
     * 第 812 条（第 627 条「只在最后一份经营租约退出或确认整店关停时发起」）：A 11-30 退、B 12-31 退，B 先办完；轮到 A 成最后一份时，
     * 关店日取两份里较晚的 12-31。改前写成 A 的 11-30：关店日断言红。
     */
    @Test
    void theLeaseFinishedLastClosesTheBarOnItsLatestExitDate() throws Exception {
        withPlan();
        String later = flow.draft(day.withDayOfMonth(1), day.plusMonths(2), flow.shop("c", 35));
        flow.approveAll(flow.submit(later));
        flow.activate(later);
        issueMonthlyRent(day.plusMonths(1));
        request("move_out");
        flow.moveOut(later, LocalDate.of(2026, 12, 31));
        assertThat(countCloseouts()).as("B 办完时 A 还在租").isZero();

        checkDocuments();
        assertThat(jdbc.queryForList("SELECT closed_business_date FROM dividend_closeouts WHERE merchant_id=?",
                LocalDate.class, flow.merchant)).containsExactly(LocalDate.of(2026, 12, 31));
    }

    /** 第 812 条：先退出的那份是到期的，按它的到期日比，关停单关店日取较晚的 12-31。 */
    @Test
    void anExpiredLeaseCountsItsExpiryDateAsTheExitDate() throws Exception {
        withPlan();
        String expired = flow.draft(day.withDayOfMonth(1), LocalDate.of(2026, 12, 31), flow.shop("e", 35));
        flow.approveAll(flow.submit(expired));
        flow.activate(expired);
        jdbc.update("UPDATE contracts SET lifecycle_status = 'expired' WHERE id = ?", expired);
        request("move_out");

        checkDocuments();
        assertThat(jdbc.queryForList("SELECT closed_business_date FROM dividend_closeouts WHERE merchant_id=?",
                LocalDate.class, flow.merchant)).containsExactly(LocalDate.of(2026, 12, 31));
    }

    /** 第 815 条：旧铺退租、同一家店的新铺合同已批待生效，不是最后一份租约，不建关停单、旧约照常终审。改前照建关停单：计数断言红。 */
    @Test
    void anApprovedLeaseWaitingToTakeEffectKeepsTheBarOpen() throws Exception {
        withPlan();
        LocalDate start = LocalDate.of(2027, 2, 1);
        flow.approveAll(flow.submit(flow.draft(start, start.plusYears(1).minusDays(1), flow.shop("d", 45))));
        String review = request("move_out");
        checkDocuments();
        assertThat(countCloseouts()).isZero();
        flow.approveAll(review);
        assertThat(status()).isEqualTo("terminated");
    }

    @Test
    void previouslyConfirmedPermanentClosureStillRequiresSettlementWithTwoLeases() throws Exception {
        withPlan();
        String other = flow.draft(day.withDayOfMonth(1), day.plusMonths(1), flow.shop("b", 35));
        flow.approveAll(flow.submit(other));
        flow.activate(other);
        jdbc.update("INSERT INTO dividend_closeouts(id,merchant_id,closed_business_date,reason,status,created_by) "
                + "VALUES(?,?,?,'财务确认整店永久关停','open',?)", flow.key("confirmed"), flow.merchant, day, flow.gm);
        String review = request("move_out");
        checkDocuments();
        assertLastApprovalBlocked(review);
    }

    @Test
    void expiryOpensOnceAtEndOfLeaseAndChecksClosureBeforePosting() throws Exception {
        issueMonthlyRent(day.plusMonths(1));
        issueMonthlyRent(day.plusMonths(2));
        withPlan();
        var settlement = flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/settle", Map.of(
                "trigger_type", "expiry", "idempotency_key", flow.key("expiry"), "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "到期退场"));
        checkDocuments();
        checkDocuments();
        assertThat(jdbc.queryForList("SELECT closed_business_date FROM dividend_closeouts WHERE merchant_id=?",
                LocalDate.class, flow.merchant)).containsExactly(day.plusMonths(2));
        assertLastApprovalBlocked(settlement.path("review_id").asText());
    }

    @Test
    void rejectedAfterDocumentsVoidsOnlyTheUnsubmittedAutomaticCloseoutAndRestoresBilling() throws Exception {
        withPlan();
        String review = request("move_out");
        checkDocuments();
        assertThat(dividends.closeoutClosedDates()).containsKey(flow.merchant);
        flow.reject(review);
        assertThat(status()).isEqualTo("effective");
        assertThat(jdbc.queryForObject("SELECT status FROM dividend_closeouts WHERE merchant_id=?", String.class, flow.merchant))
                .isEqualTo("voided");
        assertThat(dividends.closeoutClosedDates()).doesNotContainKey(flow.merchant);
        assertThat(financeRepository.findBarFinalMarkUnit(flow.merchant).orElseThrow().closedDay()).isNull();
        request("move_out");
        checkDocuments();
        assertThat(jdbc.queryForList("SELECT status FROM dividend_closeouts WHERE merchant_id=?", String.class, flow.merchant))
                .containsExactlyInAnyOrder("voided", "open");
    }

    @Test
    void rejectedExpiryVoidsOnlyItsUnsubmittedAutomaticCloseout() throws Exception {
        issueMonthlyRent(day.plusMonths(1));
        issueMonthlyRent(day.plusMonths(2));
        withPlan();
        var settlement = flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/settle", Map.of(
                "trigger_type", "expiry", "idempotency_key", flow.key("expiry"), "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "到期撤场"));
        checkDocuments();
        assertThat(dividends.closeoutClosedDates()).containsKey(flow.merchant);
        flow.reject(settlement.path("review_id").asText());
        assertThat(dividends.closeoutClosedDates()).doesNotContainKey(flow.merchant);
        assertThat(financeRepository.findBarFinalMarkUnit(flow.merchant).orElseThrow().closedDay()).isNull();
    }

    @Test
    void closeoutReturnedByFinanceIsStillPreviouslySubmitted() throws Exception {
        withPlan();
        String review = request("move_out");
        checkDocuments();
        jdbc.update("UPDATE dividend_closeouts SET submitted_at=now(), submitted_by=? WHERE merchant_id=?", flow.gm, flow.merchant);
        flow.reject(review);
        assertFinanceReview("open");
    }

    @Test
    void submittedCloseoutIsKeptForFinanceOnRejection() throws Exception {
        withPlan();
        String review = request("early_termination");
        checkDocuments();
        jdbc.update("UPDATE dividend_closeouts SET status='pending_review', submitted_at=now(), submitted_by=? WHERE merchant_id=?",
                flow.gm, flow.merchant);
        flow.reject(review);
        assertFinanceReview("pending_review");
    }

    @Test
    void manuallyConfirmedClosureIsKeptForFinanceOnRejection() throws Exception {
        withPlan();
        jdbc.update("INSERT INTO dividend_closeouts(id,merchant_id,closed_business_date,reason,status,created_by) "
                + "VALUES(?,?,?,'财务确认整店关停','open',?)", flow.key("manual"), flow.merchant, day, flow.gm);
        String review = request("move_out");
        checkDocuments();
        flow.reject(review);
        assertFinanceReview("open");
    }

    @Test
    void manualClosureIsFlaggedAgainWhenASecondExitIsRejected() throws Exception {
        withPlan();
        jdbc.update("INSERT INTO dividend_closeouts(id,merchant_id,closed_business_date,reason,status,created_by) "
                + "VALUES(?,?,?,'已人工确认','open',?)", flow.key("manualagain"), flow.merchant, day, flow.gm);
        var finance = flow.staff("recheck", "finance.dividend.manage", "finance.dividend.view");
        for (int round = 1; round <= 2; round++) {
            String review = request("move_out");
            checkDocuments();
            flow.reject(review);
            String path = "/api/v1/finance/dividends/closeouts";
            var row = flow.get(finance, path + "?merchant_id=" + flow.merchant).get(0);
            assertThat(row.path("exit_review_required").asBoolean()).isTrue();
            flow.post(finance, path + "/" + row.path("id").asText() + "/exit-review",
                    Map.of("idempotency_key", flow.key("review"), "decision", "keep", "note", "第" + round + "次复核保留登记"));
        }
        assertThat(countCloseouts()).isOne();
    }

    @Test
    void submittedAutomaticClosureIsFlaggedAgainOnAnotherRejection() throws Exception {
        withPlan();
        var finance = flow.staff("recheck", "finance.dividend.manage", "finance.dividend.view");
        for (int round = 1; round <= 2; round++) {
            String review = request("move_out");
            checkDocuments();
            if (round == 1) {
                jdbc.update("UPDATE dividend_closeouts SET submitted_at=now(), submitted_by=? WHERE merchant_id=?", flow.gm, flow.merchant);
            }
            flow.reject(review);
            String path = "/api/v1/finance/dividends/closeouts";
            var row = flow.get(finance, path + "?merchant_id=" + flow.merchant).get(0);
            assertThat(row.path("exit_review_required").asBoolean()).isTrue();
            flow.post(finance, path + "/" + row.path("id").asText() + "/exit-review",
                    Map.of("idempotency_key", flow.key("review"), "decision", "keep", "note", "第" + round + "次复核保留登记"));
        }
        assertThat(countCloseouts()).isOne();
    }

    @Test
    void reviewRequiresANoteAndAReachableProject() throws Exception {
        withPlan();
        String review = request("move_out");
        checkDocuments();
        jdbc.update("UPDATE dividend_closeouts SET submitted_at=now(),submitted_by=? WHERE merchant_id=?", flow.gm, flow.merchant);
        flow.reject(review);
        String id = jdbc.queryForObject("SELECT id FROM dividend_closeouts WHERE merchant_id=?", String.class, flow.merchant);
        String path = "/api/v1/finance/dividends/closeouts/" + id + "/exit-review";
        var finance = flow.staff("scope", "finance.dividend.manage");
        var blank = mockMvc.perform(MockMvcRequestBuilders.post(path).with(finance)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "idempotency_key", flow.key("empty"), "decision", "keep", "note", "  ")))).andReturn().getResponse();
        assertThat(blank.getStatus()).isEqualTo(400);
        String otherProject = "prj_other_" + System.nanoTime();
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                otherProject, "其他综合体" + System.nanoTime());
        var outsider = new WebLoginFixture(mockMvc, jdbc).staff("finance_" + System.nanoTime(), "staff", otherProject, null,
                "finance.dividend.manage");
        var denied = mockMvc.perform(MockMvcRequestBuilders.post(path).with(outsider)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "idempotency_key", flow.key("unreachable"), "decision", "keep", "note", "其他项目复核")))).andReturn().getResponse();
        assertThat(denied.getStatus()).isEqualTo(403);
        assertThat(denied.getContentAsString(StandardCharsets.UTF_8)).contains("CROSS_PROJECT_FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT exit_review_required FROM dividend_closeouts WHERE id=?", Boolean.class, id)).isTrue();
    }

    private void assertFinanceReview(String expectedStatus) throws Exception {
        assertThat(dividends.closeoutClosedDates()).containsKey(flow.merchant);
        var finance = flow.staff("fin", "finance.dividend.manage", "finance.dividend.view");
        String path = "/api/v1/finance/dividends/closeouts";
        var row = flow.get(finance, path + "?merchant_id=" + flow.merchant).get(0);
        assertThat(row.path("status").asText()).isEqualTo(expectedStatus);
        assertThat(row.path("exit_review_required").asBoolean()).isTrue();
        String endpoint = path + "/" + row.path("id").asText() + "/exit-review";
        Map<String, Object> request = Map.of("idempotency_key", flow.key("recheck"), "decision", "keep", "note", "已核对，保留原登记继续处理");
        var checked = flow.post(finance, endpoint, request);
        assertThat(flow.post(finance, endpoint, request)).isEqualTo(checked);
        assertThat(checked.path("exit_review_required").asBoolean(true)).isFalse();
        assertThat(checked.path("status").asText()).isEqualTo(expectedStatus);
        assertThat(checked.path("exit_review_note").asText()).contains("保留原登记");
        assertThat(checked.path("exit_reviewed_by").asText()).isNotBlank();
        assertThat(checked.path("exit_reviewed_at").asText()).isNotBlank();
        var retry = mockMvc.perform(MockMvcRequestBuilders.post(endpoint).with(finance)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "idempotency_key", flow.key("again"), "decision", "keep", "note", "重复复核")))).andReturn().getResponse();
        assertThat(retry.getStatus()).isEqualTo(409);
        assertThat(retry.getContentAsString(StandardCharsets.UTF_8)).contains("DIVIDEND_EXIT_REVIEW_NOT_REQUIRED");
    }

    private int countCloseouts() {
        return jdbc.queryForObject("SELECT count(*) FROM dividend_closeouts WHERE merchant_id=?", Integer.class, flow.merchant);
    }

    private String request(String type) throws Exception {
        return flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/changes", Map.of("idempotency_key", flow.key(type),
                "change_type", type, "payload", Map.of("move_out_date", day.toString()), "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "酒吧退租")).path("review_id").asText();
    }

    private void checkDocuments() throws Exception {
        String settlement = jdbc.queryForObject("SELECT id FROM contract_settlements WHERE contract_id=? AND status='pending_settlement'",
                String.class, contract);
        flow.post(flow.drafter, "/api/v1/contracts/settlements/" + settlement + "/documents-check",
                Map.of("idempotency_key", flow.key("check")));
    }

    private void assertLastApprovalBlocked(String review) throws Exception {
        List<String> approvers = jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id=? "
                + "AND status='pending' ORDER BY line_code, seq", String.class, review);
        assertThat(approvers).isNotEmpty();
        String path = "/api/v1/platform/supervisor-review/" + review + "/approve";
        for (String user : approvers.subList(0, approvers.size() - 1)) {
            flow.post(flow.approver(user), path, approval());
        }
        var response = mockMvc.perform(MockMvcRequestBuilders.post(path).with(flow.approver(approvers.getLast()))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(approval()))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(409);
        assertThat(body).contains("DIVIDEND_CLOSEOUT_REQUIRED");
        assertThat(status()).isEqualTo("effective");
    }

    private Map<String, Object> approval() {
        return Map.of("idempotency_key", flow.key("decide"), "decision", "approved", "comment", "同意退租");
    }

    private String status() {
        return jdbc.queryForObject("SELECT lifecycle_status FROM contracts WHERE id=?", String.class, contract);
    }
}
