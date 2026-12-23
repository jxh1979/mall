package com.complex.platform.dividend;

// 文件版本：V0.01

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.access.AccessActor;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 810、811、813、816 条：退租驳回后恢复计期、关停核实前不批本期分红、转法定清算结案、关停与分红写入口按项目拦。 */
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
class DividendCloseoutRecoveryProdHttpTests {

    private static final String BASE = "/api/v1/finance/dividends";
    private static final String CLOSEOUTS = BASE + "/closeouts";
    private static final YearMonth OCTOBER = YearMonth.of(2025, 10);
    private static final YearMonth NOVEMBER = YearMonth.of(2025, 11);
    private static final LocalDate CLOSED = OCTOBER.atDay(10);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private DividendCloseoutService closeouts;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "dcr_prj_" + s;
    private final String bar = "dcr_bar_" + s;
    private final String plan = "dcr_plan_" + bar;
    private WebLoginFixture web;
    private RequestPostProcessor finance;
    private RequestPostProcessor superior;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        bar(project, bar);
        finance = financeStaff("fin", project);
        superior = web.staff(id("sup"), "staff", project, null, "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", id("fin"), id("sup"));
    }

    @Test
    void resumingBusinessNeedsTheSuperiorThenLaterPeriodsAreIssuedAgain() throws Exception {
        String closeout = rejectedExit("closed");
        markRangeFinal(jdbc, "bar", bar, NOVEMBER.atDay(1), NOVEMBER.atEndOfMonth());

        JsonNode asked = ok(finance, exitReview(closeout), decision("continue"));
        assertThat(asked.path("exit_decision").asText()).as(asked.toString()).isEqualTo("continue");
        assertThat(asked.path("status").asText()).isEqualTo("closed");
        assertThat(asked.path("exit_review_required").asBoolean()).as("没批准前维持现状").isTrue();
        assertThat(compute(NOVEMBER).at("/skipped/0/reason").asText()).contains("关店后的期间不再分红");

        decide(asked.path("resume_review_id").asText(), "approved");
        assertThat(jdbc.queryForMap("SELECT status, exit_review_required, exit_review_note, exit_reviewed_by, closed_by"
                + " FROM dividend_closeouts WHERE id = ?", closeout))
                .containsEntry("status", "voided").containsEntry("exit_review_required", false)
                .containsEntry("exit_review_note", "业主续约，店继续营业").containsEntry("exit_reviewed_by", id("fin"))
                .containsEntry("closed_by", id("fin"));
        assertThat(compute(NOVEMBER).path("computed")).hasSize(1);
        assertThat(register(LocalDate.of(2025, 12, 31)).path("status").asText()).isEqualTo("open");
    }

    @Test
    void refusedOrWithdrawnResumptionKeepsTheClosureInForce() throws Exception {
        String closeout = rejectedExit("closed");
        refused(400, "VALIDATION_FAILED", finance, exitReview(closeout), Map.of("note", "没选去向"));

        String first = ok(finance, exitReview(closeout), decision("continue")).path("resume_review_id").asText();
        assertThat(first).isNotBlank();
        decide(first, "rejected");
        assertThat(jdbc.queryForMap("SELECT status, exit_review_required, resume_review_id FROM dividend_closeouts WHERE id = ?", closeout))
                .containsEntry("status", "closed").containsEntry("exit_review_required", true).containsEntry("resume_review_id", null);

        String second = ok(finance, exitReview(closeout), decision("continue")).path("resume_review_id").asText();
        refused(409, "DIVIDEND_EXIT_REVIEW_PENDING", finance, exitReview(closeout), decision("continue"));
        refused(409, "DIVIDEND_EXIT_REVIEW_PENDING", financeStaff("col", project), exitReview(closeout), decision("keep"));
        JsonNode kept = ok(finance, exitReview(closeout), decision("keep"));
        assertThat(kept.path("exit_decision").asText()).isEqualTo("keep");
        assertThat(kept.path("exit_review_required").asBoolean()).isFalse();
        assertThat(kept.path("status").asText()).isEqualTo("closed");
        assertThat(reviewStatus(second)).as("申请人改选保留关停即撤回").isEqualTo("withdrawn");
        assertThat(compute(NOVEMBER).at("/skipped/0/reason").asText()).contains("关店后的期间不再分红");
    }

    @Test
    void masterResumesAtOnceWithdrawingTheVerificationAndTheShortDraft() throws Exception {
        String closeout = register(CLOSED).path("id").asText();
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), CLOSED);
        String shortDraft = compute(OCTOBER).at("/computed/0/id").asText();
        String verification = submitCloseout(closeout);
        closeouts.exitRejected(bar, "dcr_set_" + s);

        JsonNode resumed = ok(web.master(), exitReview(closeout), decision("continue"));
        assertThat(resumed.path("status").asText()).as(resumed.toString()).isEqualTo("voided");
        assertThat(reviewStatus(verification)).isEqualTo("withdrawn");
        assertThat(statementStatus(shortDraft)).as("只核到关店日的草稿不能再提交").isEqualTo("voided");
        markRangeFinal(jdbc, "bar", bar, CLOSED.plusDays(1), OCTOBER.atEndOfMonth());
        assertThat(compute(OCTOBER).path("computed")).hasSize(1);
    }

    @Test
    void currentStatementStaysDraftUntilTheCloseoutIsVerifiedOrThePeriodEnds() throws Exception {
        String closeout = register(CLOSED).path("id").asText();
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), CLOSED);
        String statement = legallyConfirmedDraft();
        jdbc.update("UPDATE dividend_statements SET period_end = DATE '2099-10-31' WHERE id = ?", statement);
        refused(409, "DIVIDEND_CLOSEOUT_UNVERIFIED", finance, BASE + "/statements/" + statement + "/submit", Map.of());
        assertThat(statementStatus(statement)).isEqualTo("draft");

        verify(closeout);
        jdbc.update("UPDATE dividend_closeouts SET exit_review_required = true WHERE id = ?", closeout);
        refused(409, "DIVIDEND_CLOSEOUT_UNVERIFIED", finance, BASE + "/statements/" + statement + "/submit", Map.of());
        jdbc.update("UPDATE dividend_closeouts SET exit_review_required = false WHERE id = ?", closeout);
        assertThat(ok(finance, BASE + "/statements/" + statement + "/submit", Map.of()).path("status").asText()).isEqualTo("pending_review");
    }

    @Test
    void endedPeriodIsSubmittedWithoutWaitingForTheCloseoutOnceRecomputed() throws Exception {
        register(CLOSED);
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), CLOSED);
        refused(409, "DIVIDEND_CLOSEOUT_UNVERIFIED", finance, BASE + "/statements/" + early(legallyConfirmedDraft()) + "/submit", Map.of());
        assertThat(ok(finance, BASE + "/statements/" + legallyConfirmedDraft() + "/submit", Map.of()).path("status").asText())
                .isEqualTo("pending_review");
    }

    @Test
    void cancellingTheAutomaticCloseoutVoidsTheEarlyDraft() throws Exception {
        String settlement = "dcr_set_" + s;
        jdbc.update("UPDATE dividend_closeouts SET source_settlement_id = ? WHERE id = ?", settlement, register(CLOSED).path("id").asText());
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), CLOSED);
        String draft = legallyConfirmedDraft();

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccessActor(id("sup"), id("sup"), "staff", project, null, "active"), "token", List.of()));
        try {
            closeouts.exitRejected(bar, settlement);
        } finally {
            SecurityContextHolder.clearContext();
        }

        assertThat(jdbc.queryForObject("SELECT status FROM dividend_closeouts WHERE merchant_id = ?", String.class, bar)).isEqualTo("voided");
        assertThat(statementStatus(draft)).as("只核到关店日的草稿不能再提交，期末后出的也一样").isEqualTo("voided");
        assertThat(compute(OCTOBER).at("/skipped/0/reason").asText()).as("剩余天数没标最终").contains("以下营业日数据尚未标记为最终");
        assertThat(jdbc.queryForMap("SELECT s.voided_by, e.metadata->'voided_statement_ids'->>0 AS noted FROM dividend_statements s,"
                + " audit_events e WHERE s.id = ? AND e.event_name = 'dividend.closeout_exit_rejected' AND e.metadata->>'settlement_id' = ?",
                draft, settlement)).as("留得下谁驳回的、作废了哪张").containsEntry("voided_by", id("sup")).containsEntry("noted", draft);
    }

    @Test
    void resumingBusinessVoidsTheEarlyStatementStillAwaitingApproval() throws Exception {
        String closeout = register(CLOSED).path("id").asText();
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), CLOSED);
        String statement = legallyConfirmedDraft();
        verify(closeout);
        ok(finance, BASE + "/statements/" + statement + "/submit", Map.of());
        closeouts.exitRejected(bar, "dcr_set_" + s);

        ok(web.master(), exitReview(closeout), decision("continue"));

        assertThat(statementStatus(statement)).isEqualTo("voided");
    }

    @Test
    void liquidatedCompanyClosesTheCaseWhileUnpaidDividendsStayOnTheLedger() throws Exception {
        ok(finance, BASE + "/holds", Map.of("merchant_id", bar, "period_label", OCTOBER.toString(), "hold_type", "skip",
                "reason", "公司停业", "negotiation_result", "双方同意本期不分"));
        payable("dividend_payout");
        payable("dividend_reserve_withheld");
        List<Map<String, Object>> ledger = ledger();
        String closeout = register(CLOSED).path("id").asText();
        verify(closeout);
        handleAll(closeout);
        refused(409, "DIVIDEND_CLOSEOUT_UNSETTLED", finance, CLOSEOUTS + "/" + closeout + "/close", Map.of());

        MockHttpServletResponse uploaded = mockMvc.perform(MockMvcRequestBuilders.multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "清算公告.png", "image/png", new byte[]{1, 2, 3}))
                .param("business_type", "dividend_closeout").param("attachment_role", "other").with(finance))
                .andReturn().getResponse();
        assertThat(uploaded.getStatus()).as("不挂商户的平台财务能上传：" + uploaded.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        String evidence = body(uploaded).at("/data/id").asText();
        String liquidation = CLOSEOUTS + "/" + closeout + "/liquidation";
        refused(400, "VALIDATION_FAILED", finance, liquidation, Map.of("note", "已成立清算组"));
        refused(400, "VALIDATION_FAILED", finance, liquidation, Map.of("note", " ", "evidence_attachment_ids", List.of(evidence)));
        JsonNode registered = ok(finance, liquidation, Map.of("note", "已成立清算组", "evidence_attachment_ids", List.of(evidence)));
        assertThat(registered.path("status").asText()).as("核实通过后才登记的退回重新送核").isEqualTo("open");
        assertThat(registered.path("liquidation_note").asText()).isEqualTo("已成立清算组");
        assertThat(registered.at("/liquidation_evidence_ids/0").asText()).isEqualTo(evidence);
        assertThat(registered.path("liquidation_registered_by").asText()).isEqualTo(id("fin"));
        assertThat(registered.path("liquidation_registered_at").asText()).isNotBlank();
        refused(409, "DIVIDEND_CLOSEOUT_NOT_VERIFIED", finance, CLOSEOUTS + "/" + closeout + "/close", Map.of());

        String review = verify(closeout);
        assertThat(jdbc.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .contains("已转入公司法定清算：已成立清算组");
        assertThat(fileStatus(finance, evidence)).as("看得到这张单的财务能打开凭证").isEqualTo(200);
        assertThat(fileStatus(web.staff(id("legal_review"), "staff", project, null), evidence))
                .as("核实审批链上的法务能打开凭证").isEqualTo(200);
        String otherProject = "dcr_oth_prj_" + s;
        bar(otherProject, "dcr_oth_bar_" + s);
        assertThat(fileStatus(financeStaff("oth", otherProject), evidence)).as("别的项目的财务打不开").isEqualTo(403);
        refused(409, "DIVIDEND_CLOSEOUT_ITEMS_PENDING", finance, CLOSEOUTS + "/" + closeout + "/close", Map.of());
        handleAll(closeout);
        YearMonth september = OCTOBER.minusMonths(1);
        markRangeFinal(jdbc, "bar", bar, september.atDay(1), september.atEndOfMonth());
        String draft = compute(september).at("/computed/0/id").asText();
        refused(409, "DIVIDEND_CLOSEOUT_UNSETTLED", finance, CLOSEOUTS + "/" + closeout + "/close", Map.of());
        jdbc.update("UPDATE dividend_statements SET status = 'voided' WHERE id = ?", draft);
        assertThat(ok(finance, CLOSEOUTS + "/" + closeout + "/close", Map.of()).path("status").asText()).isEqualTo("closed");
        assertThat(ledger()).as("款项不核销、不改账").isEqualTo(ledger);
    }

    @Test
    void staffOfAnotherProjectIsRefusedAtEveryWriteEntry() throws Exception {
        markRangeFinal(jdbc, "bar", bar, OCTOBER.atDay(1), CLOSED);
        String closeout = register(CLOSED).path("id").asText();
        String statement = compute(OCTOBER).at("/computed/0/id").asText();
        String hold = ok(finance, BASE + "/holds", Map.of("merchant_id", bar, "period_label", NOVEMBER.toString(), "hold_type", "defer",
                "reason", "装修", "negotiation_result", "双方同意缓分")).path("id").asText();
        String ownProject = "dcr_own_prj_" + s;
        String ownBar = "dcr_own_bar_" + s;
        bar(ownProject, ownBar);
        RequestPostProcessor outsider = financeStaff("out", ownProject);

        Map<String, Map<String, Object>> entries = new LinkedHashMap<>();
        entries.put("/closeouts", Map.of("merchant_id", bar, "closed_business_date", "2025-10-10", "reason", "关店"));
        entries.put("/closeouts/" + closeout + "/exit-review", decision("keep"));
        entries.put("/closeouts/" + closeout + "/submit", Map.of("final_approver_id", id("sup"), "items", List.of()));
        entries.put("/closeouts/" + closeout + "/liquidation", Map.of("note", "清算", "evidence_attachment_ids", List.of("x")));
        entries.put("/closeouts/" + closeout + "/items/x/handle", Map.of("handled_note", "已处理"));
        entries.put("/closeouts/" + closeout + "/close", Map.of());
        entries.put("/plans", Map.of("merchant_id", bar, "principal_user_id", "usr_dcr_principal"));
        entries.put("/plans/" + plan, Map.of("note", "改备注"));
        entries.put("/statements/compute", Map.of("merchant_id", bar, "period_label", OCTOBER.toString(), "kind", "official"));
        entries.put("/statements/" + statement + "/legal-confirmation",
                Map.of("legal_distributable_cent", 0, "tax_accounting_ref", "核算", "resolution_ref", "决议"));
        for (String action : List.of("submit", "approve", "reject", "mark-paid", "release-reserve")) {
            entries.put("/statements/" + statement + "/" + action, Map.of("note", "越项目"));
        }
        entries.put("/holds", Map.of("merchant_id", bar, "period_label", "2025-12", "hold_type", "skip", "reason", "装修",
                "negotiation_result", "同意"));
        entries.put("/holds/" + hold + "/lift", Map.of("lift_result", "恢复"));
        entries.put("/loans", Map.of("merchant_id", bar));
        Map<String, String> answers = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : entries.entrySet()) {
            MockHttpServletResponse response = send(entry.getKey().equals("/plans/" + plan) ? HttpMethod.PUT : HttpMethod.POST,
                    outsider, BASE + entry.getKey(), entry.getValue());
            answers.put(entry.getKey(), response.getStatus() + " " + body(response).path("detail_code").asText());
        }
        assertThat(answers).allSatisfy((path, answer) -> assertThat(answer).as(path).isEqualTo("403 CROSS_PROJECT_FORBIDDEN"));

        JsonNode batch = ok(outsider, BASE + "/statements/compute", Map.of("period_label", OCTOBER.toString(), "kind", "official"));
        List<String> merchants = new ArrayList<>();
        batch.path("computed").forEach(row -> merchants.add(row.path("merchant_id").asText()));
        batch.path("skipped").forEach(row -> merchants.add(row.path("merchant_id").asText()));
        assertThat(merchants).as("批量只出可触及的商户").containsExactly(ownBar);
    }

    // ---------- 夹具 ----------

    private String id(String tag) {
        return "usr_dcr_" + tag + "_" + s;
    }

    private RequestPostProcessor financeStaff(String tag, String projectId) throws Exception {
        return web.staff(id(tag), "staff", projectId, null, "finance.dividend.manage", "finance.dividend.view",
                "evidence.attachment.create", "evidence.timeline.view");
    }

    private void bar(String projectId, String barId) {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','关停恢复综合体','active',now(),now())",
                projectId);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,'关停恢复酒吧','bar','active',?,DATE '2020-01-01',now())", barId, projectId);
        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,platform_share_bps,period_type,revenue_domains,"
                + "include_inventory_cost,status,payout_pay_slot,effective_from,reason,period_min_months,period_max_months,principal_type,"
                + "arrears_offset_enabled,platform_share_min_bps,platform_share_max_bps) VALUES(?,?,'usr_dcr_principal',6000,'monthly','bar',TRUE,"
                + "'active',1,DATE '2000-01-01','工商登记持股比例',1,12,'individual',FALSE,5000,9000)", "dcr_plan_" + barId, barId);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, barId);
    }

    /** 财务手工登记过的关停单走到某状态后，退租被驳回。 */
    private String rejectedExit(String status) {
        String id = "dcr_co_" + s;
        jdbc.update("INSERT INTO dividend_closeouts(id,merchant_id,closed_business_date,reason,status,created_by,submitted_by,submitted_at,"
                + "closed_by,closed_at) VALUES(?,?,?,'退租关店',?,?,?,now(),?,now())", id, bar, CLOSED, status, id("fin"), id("fin"), id("fin"));
        closeouts.exitRejected(bar, "dcr_set_" + s);
        return id;
    }

    private void payable(String sourceType) {
        String id = "dcr_" + sourceType + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,due_date,"
                + "status,merchant_id,created_at,updated_at) VALUES(?,?,'payable','usr_dcr_principal',?,?,8000,8000,DATE '2025-11-15',"
                + "'pending_payment',?,now(),now())", id, "DCR-" + sourceType + "-" + s, sourceType, id, bar);
    }

    private List<Map<String, Object>> ledger() {
        return jdbc.queryForList("SELECT id, source_type, status, unpaid_amount_cent FROM ar_ap_items WHERE merchant_id = ? ORDER BY id", bar);
    }

    // ---------- 真实入口 ----------

    private static String exitReview(String closeout) {
        return CLOSEOUTS + "/" + closeout + "/exit-review";
    }

    private static Map<String, Object> decision(String decision) {
        return Map.of("decision", decision, "note", "业主续约，店继续营业");
    }

    private JsonNode register(LocalDate closed) throws Exception {
        return ok(finance, CLOSEOUTS, Map.of("merchant_id", bar, "closed_business_date", closed.toString(), "reason", "退租关店"));
    }

    private JsonNode compute(YearMonth month) throws Exception {
        return ok(finance, BASE + "/statements/compute", Map.of("merchant_id", bar, "period_label", month.toString(), "kind", "official"));
    }

    /** 十月正式草稿并登记依法可分配金额（登记后重出一张草稿）。 */
    private String legallyConfirmedDraft() throws Exception {
        String statement = compute(OCTOBER).at("/computed/0/id").asText();
        return ok(finance, BASE + "/statements/" + statement + "/legal-confirmation", Map.of("legal_distributable_cent", 0,
                "tax_accounting_ref", "2025 年核算报告", "resolution_ref", "股东会决议")).path("id").asText();
    }

    /** 改成关店次日、期末之前就出的单。 */
    private String early(String statement) {
        jdbc.update("UPDATE dividend_statements SET created_at = TIMESTAMPTZ '2025-10-11 12:00:00+08' WHERE id = ?", statement);
        return statement;
    }

    private String statementStatus(String statement) {
        return jdbc.queryForObject("SELECT status FROM dividend_statements WHERE id = ?", String.class, statement);
    }

    private String submitCloseout(String closeout) throws Exception {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (String code : List.of("finance_review", "legal_review")) {
            web.staff(id(code), "staff", project, null, "governance.supervisor_review.approve", "evidence.timeline.view");
            jdbc.update("UPDATE approval_lines SET entry_user_id = ? WHERE line_code = ?", id(code), code);
            lines.add(Map.of("line_code", code, "final_approver_id", id(code)));
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode item : closeoutItems(closeout)) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (String key : List.of("item_type", "statement_id", "ar_ap_item_id")) {
                row.put(key, item.path(key).isTextual() ? item.path(key).asText() : null);
            }
            row.put("legal_nature", "已确认的股东分红应付");
            row.put("handling", "按原分配依据处理");
            items.add(row);
        }
        JsonNode submitted = ok(finance, CLOSEOUTS + "/" + closeout + "/submit",
                Map.of("final_approver_id", id("sup"), "parallel_lines", lines, "items", items));
        assertThat(submitted.path("status").asText()).isEqualTo("pending_review");
        return submitted.path("review_id").asText();
    }

    /** 提交核实并全线通过。 */
    private String verify(String closeout) throws Exception {
        String review = submitCloseout(closeout);
        decide(review, "approved");
        return review;
    }

    private void handleAll(String closeout) throws Exception {
        for (JsonNode item : closeoutItems(closeout)) {
            ok(finance, CLOSEOUTS + "/" + closeout + "/items/" + item.path("id").asText() + "/handle", Map.of("handled_note", "按核实结果处理"));
        }
    }

    private JsonNode closeoutItems(String closeout) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(MockMvcRequestBuilders.get(CLOSEOUTS).param("merchant_id", bar).with(finance))
                .andReturn().getResponse();
        for (JsonNode row : body(response).path("data")) {
            if (closeout.equals(row.path("id").asText())) {
                return row.path("closeout_items");
            }
        }
        throw new AssertionError("列表里没有这张关停单：" + closeout);
    }

    /** 待办节点按各自审批人逐个办（驳回只需第一个）。 */
    private void decide(String review, String decision) throws Exception {
        for (String approver : jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND status = 'pending'"
                + " ORDER BY line_code DESC, seq", String.class, review)) {
            ok(web.staff(approver, "staff", project, null, "governance.supervisor_review.approve"),
                    "/api/v1/platform/supervisor-review/" + review + "/approve", Map.of("decision", decision, "comment", "已核"));
        }
    }

    private String reviewStatus(String review) {
        return jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, review);
    }

    private int fileStatus(RequestPostProcessor who, String attachment) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get("/api/v1/evidence/attachments/" + attachment + "/file").with(who))
                .andReturn().getResponse().getStatus();
    }

    private JsonNode ok(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        MockHttpServletResponse response = send(HttpMethod.POST, who, path, body);
        assertThat(response.getStatus()).as("%s → %s", path, response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return body(response).path("data");
    }

    private void refused(int status, String code, RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        MockHttpServletResponse response = send(HttpMethod.POST, who, path, body);
        assertThat(response.getStatus() + " " + body(response).path("detail_code").asText())
                .as("%s → %s", path, response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status + " " + code);
    }

    private MockHttpServletResponse send(HttpMethod method, RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        Map<String, Object> keyed = new LinkedHashMap<>(body);
        keyed.put("idempotency_key", "dcr-" + (++seq) + "-" + s);
        return mockMvc.perform(MockMvcRequestBuilders.request(method, path).with(who).contentType("application/json")
                .content(json.writeValueAsBytes(keyed))).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response) throws Exception {
        return json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }
}
