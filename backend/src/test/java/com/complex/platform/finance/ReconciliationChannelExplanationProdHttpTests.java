package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.LocalZone;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1121 条（ENUM:202「两者与渠道对账单不符的由渠道限期说明（限期为业务参数，按渠道可配，出厂默认 1 个工作日……）；渠道逾期未说明的，按本表「差异处理状态」
 * 条的终局出口处理」；ENUM:191「长期无法取得渠道凭证或渠道逾期不说明的差异（含挂为待补凭证的录入），经审批后……单方认定后关闭，关闭原因与依据永久留痕」）：
 * 差异上请渠道说明、到期提醒负责人、逾期或拿不到原件的送审后单方认定关闭。prod 档、真实网页登录与审批链；到期扫描调定时作业的业务入口。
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
@Transactional
class ReconciliationChannelExplanationProdHttpTests {

    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
    private static final String DIFFERENCES = "/api/v1/finance/reconciliation/differences";
    private static final Instant REQUESTED = ZonedDateTime.of(2026, 3, 11, 10, 0, 0, 0, LocalZone.ID).toInstant();
    private static final Instant DUE = ZonedDateTime.of(2026, 3, 12, 10, 0, 0, 0, LocalZone.ID).toInstant();
    private static final String CONCLUSION = "以平台核销与银行到账为准";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private FinanceReconciliationDifferenceService differences;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "rce_pa_" + s;
    private final String otherProject = "rce_pb_" + s;
    private final String bar = "rce_m_" + s;
    private final String batch = "rce_b_" + s;
    private final String financeId = "usr_rce_fin_" + s;
    private final String superiorId = "usr_rce_sup_" + s;
    private final LocalDate businessDay = LocalDate.of(2026, 3, 10);
    private final LocalDate restDay = LocalDate.now(LocalZone.ID).plusDays(1);
    private final AtomicInteger seq = new AtomicInteger();
    private WebLoginFixture web;
    private RequestPostProcessor finance;
    private RequestPostProcessor superior;

    /** 明天记为休息日，之后逐日上班：到期时刻一定跨过一个休息日。 */
    @BeforeEach
    void seed() throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, restDay.minusDays(1), restDay.plusDays(9));
        jdbc.update("UPDATE ticket_points_calendar_days SET working_day = (calendar_date <> ?) WHERE calendar_date BETWEEN ? AND ?",
                restDay, restDay.minusDays(1), restDay.plusDays(9));
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','渠道说明综合体','active',now(),now())", id);
        }
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,created_at,updated_at,project_id)"
                + " VALUES(?,'渠道说明酒吧','bar','active',now(),now(),?)", bar, project);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff(financeId, "staff", project, null, "finance.reconciliation.view", "finance.reconciliation.difference.create",
                "finance.reconciliation.resolve", "finance.reconciliation.policy.manage", "finance.daily_close.lock", "finance.daily_close.manage",
                "evidence.attachment.create", "governance.supervisor_review.view");
        superior = web.staff(superiorId, "staff", project, null, "governance.supervisor_review.view", "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", financeId, superiorId);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, NULL, ?, '对账财务', 'approved', 'active', now(), now())", "stf_" + financeId, project, financeId);
        jdbc.update("INSERT INTO finance_reconciliation_batches(id,batch_no,scope_type,scope_id,business_date,status,created_at)"
                + " VALUES(?,?,'merchant',?,?,'created',now())", batch, "RCE-" + s, bar, businessDay);
    }

    /** 请美团说明：记渠道与当刻，到期按该项目该渠道的时限顺延工作日；期限改成 2 后新请的按 2 天，在等的与别的渠道不变。 */
    @Test
    void dueMomentFollowsTheChannelLimitInWorkingDays() throws Exception {
        String first = registered(List.of());
        String body = ask(first, "meituan").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_identification"))
                .andExpect(jsonPath("$.data.explanation_channel").value("meituan"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String firstDue = JsonPath.read(body, "$.data.explanation_due_at");
        assertThat(firstDue).isEqualTo(due(body, 1));

        send(finance, put("/api/v1/finance/reconciliation/stage-limits/" + project), Map.of("idempotency_key", key(), "stage", "channel:meituan",
                "working_days", 2, "min_working_days", 1, "max_working_days", 5)).andExpect(status().isOk());

        String second = ask(registered(List.of()), "meituan").andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat((String) JsonPath.read(second, "$.data.explanation_due_at")).isEqualTo(due(second, 2));
        String douyin = ask(registered(List.of()), "douyin").andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat((String) JsonPath.read(douyin, "$.data.explanation_due_at")).isEqualTo(due(douyin, 1));
        assertThat(listed(first, "explanation_due_at")).as("已经在等的不变").isEqualTo(firstDue);
    }

    /** 到期前不提醒；到期一轮当前负责人恰好一条，写明渠道、期限与两条出路；再跑不重发。 */
    @Test
    void overdueExplanationRemindsTheResponsibleOnce() throws Exception {
        String diff = registered(List.of());
        ask(diff, "meituan").andExpect(status().isOk());
        elapsed(diff);

        differences.escalateOverdue(DUE.minusSeconds(60));
        assertThat(notices(diff)).isEmpty();
        differences.escalateOverdue(DUE);
        differences.escalateOverdue(DUE.plusSeconds(60));

        assertThat(notices(diff)).singleElement().asString().contains("美团", "2026-03-12 10:00", "登记渠道说明", "单方认定");
        assertThat(listed(diff, "responsible_user_id")).isEqualTo(financeId);
    }

    /** 期限内登记了说明的不提醒；说明可以在待识别、待处理时填，进了待复核不能再填。 */
    @Test
    void explanationInTimeStopsTheReminderAndIsLockedOnceUnderReview() throws Exception {
        String diff = handled(List.of(upload()));
        explain(diff, "渠道漏传一笔").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RECONCILIATION_EXPLANATION_NOT_REQUESTED"));
        ask(diff, "meituan").andExpect(status().isOk());
        ask(diff, "douyin").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RECONCILIATION_EXPLANATION_ALREADY_REQUESTED"));
        explain(diff, "渠道漏传一笔").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.channel_explanation").value("渠道漏传一笔"))
                .andExpect(jsonPath("$.data.status").value("pending_handling"));
        elapsed(diff);

        differences.escalateOverdue(DUE.plusSeconds(60));
        assertThat(notices(diff)).isEmpty();

        submit(diff, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_review"));
        explain(diff, "渠道改口").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RECONCILIATION_DIFFERENCE_STATUS_CONFLICT"));
        String fresh = handled(List.of(upload()));
        submit(fresh, null).andExpect(status().isOk());
        ask(fresh, "meituan").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RECONCILIATION_DIFFERENCE_STATUS_CONFLICT"));
    }

    /** 渠道不在清单 400；够不着该批次的财务两个动作都 403。 */
    @Test
    void unknownChannelAndOutOfReachFinanceAreRejected() throws Exception {
        String diff = registered(List.of());
        ask(diff, "cash").andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        RequestPostProcessor other = web.staff("usr_rce_oth_" + s, "staff", otherProject, null, "finance.reconciliation.resolve");
        send(other, post(DIFFERENCES + "/" + diff + "/channel-explanation-request"), Map.of("idempotency_key", key(), "channel", "meituan"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        send(other, post(DIFFERENCES + "/" + diff + "/channel-explanation"), Map.of("idempotency_key", key(), "explanation", "越权说明"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(listed(diff, "explanation_channel")).isNull();
    }

    /** 待补凭证的人工录入：没请过、没到期都不能单方认定；到期后可以，系统写明渠道与期限，上级通过才关闭；没勾入账的不入台账。高价值差异关闭前日结确认不了，关闭后能。 */
    @Test
    void overdueWithoutStatementIsClosedByUnilateralFindingAfterApproval() throws Exception {
        String close = DailyCloseFixture.closeWithMarks(jdbc, "merchant", bar, businessDay, DailyCloseFixture.FINAL_MARK_CATEGORIES);
        String diff = handled(List.of());
        submit(diff, true).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("RECONCILIATION_UNILATERAL_NOT_ALLOWED"));
        ask(diff, "meituan").andExpect(status().isOk());
        submit(diff, true).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("RECONCILIATION_UNILATERAL_NOT_ALLOWED"));
        elapsed(diff);
        submit(diff, null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("RECONCILIATION_EVIDENCE_PENDING"));
        confirm(close).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DAY_CLOSE_DIFFERENCE_PENDING"));

        String written = "单方认定（美团，2026-03-11 请其说明，期限 2026-03-12，逾期未说明，未取得对账单原件）：" + CONCLUSION;
        String review = reviewOf(submit(diff, true).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"))
                .andExpect(jsonPath("$.data.close_reason").value(written)));
        String summary = JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(superior))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.reason");
        assertThat(summary).contains(written, "核销以平台在线核销记录为准、资金以银行实际到账为准", "平台记录 7000.00 元", "实际到账 1000.00 元", "差 6000.00 元");
        decide(review, key(), "approved").andExpect(status().isOk());

        assertThat(listed(diff, "status")).isEqualTo("closed");
        assertThat(listed(diff, "close_reason")).isEqualTo(written);
        assertThat(listed(diff, "explanation_channel")).isEqualTo("meituan");
        assertThat(posted(diff)).isZero();
        confirm(close).andExpect(status().isOk());
    }

    /** 渠道说明了又有原件的走正常复核；说明了但仍没有原件的可以单方认定。 */
    @Test
    void explainedDifferenceIsUnilateralOnlyWhileTheStatementIsMissing() throws Exception {
        String diff = handled(List.of());
        ask(diff, "meituan").andExpect(status().isOk());
        elapsed(diff);
        explain(diff, "渠道称账单已过期").andExpect(status().isOk());

        submit(diff, true, List.of(upload()), CONCLUSION).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RECONCILIATION_UNILATERAL_NOT_ALLOWED"));
        submit(diff, true).andExpect(status().isOk()).andExpect(jsonPath("$.data.close_reason")
                .value("单方认定（美团，2026-03-11 请其说明，期限 2026-03-12，未取得对账单原件）：" + CONCLUSION));
    }

    /** 驳回后回待处理：不勾单方认定仍按旧规则拦，重新勾的整句重写；勾了入账的通过后向原往来方恰好记一笔，同一审批重放不再记。 */
    @Test
    void rejectedUnilateralIsRewrittenAndLedgerIsPostedOnce() throws Exception {
        String diff = handled(List.of());
        ask(diff, "meituan").andExpect(status().isOk());
        elapsed(diff);
        decide(reviewOf(submit(diff, true).andExpect(status().isOk())), key(), "rejected").andExpect(status().isOk());
        assertThat(listed(diff, "status")).isEqualTo("pending_handling");
        submit(diff, null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("RECONCILIATION_EVIDENCE_PENDING"));

        String review = reviewOf(send(finance, post(DIFFERENCES + "/" + diff + "/close"), Map.of("idempotency_key", key(),
                "close_reason", "重写结论", "evidence_attachment_ids", List.of(), "ledger_entry", true, "unilateral", true)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.close_reason").value(
                        "单方认定（美团，2026-03-11 请其说明，期限 2026-03-12，逾期未说明，未取得对账单原件）：重写结论")));
        String approval = key();
        decide(review, approval, "approved").andExpect(status().isOk());
        decide(review, approval, "approved").andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT direction || ':' || counterparty_id || ':' || amount_cent FROM ar_ap_items"
                + " WHERE source_type = 'reconciliation_difference' AND source_id = ?", String.class, diff)).containsExactly("receivable:" + bar + ":600000");
    }

    /** 系统取数的差异渠道逾期没说明也能单方认定；结论加上系统写的那句超过 1000 字的拒 400，差异不动。 */
    @Test
    void systemDifferenceCanBeUnilateralAndTheWrittenReasonHasALimit() throws Exception {
        String diff = handled("system", List.of(upload()));
        ask(diff, "wechat").andExpect(status().isOk());
        elapsed(diff);
        submit(diff, true, List.of(), "长".repeat(1000)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(listed(diff, "status")).isEqualTo("pending_handling");
        submit(diff, true).andExpect(status().isOk()).andExpect(jsonPath("$.data.close_reason")
                .value("单方认定（微信，2026-03-11 请其说明，期限 2026-03-12，逾期未说明）：" + CONCLUSION));
    }

    // ---------- 对账差异页的真实请求 ----------

    private ResultActions ask(String diff, String channel) throws Exception {
        return send(finance, post(DIFFERENCES + "/" + diff + "/channel-explanation-request"), Map.of("idempotency_key", key(), "channel", channel));
    }

    private ResultActions explain(String diff, String text) throws Exception {
        return send(finance, post(DIFFERENCES + "/" + diff + "/channel-explanation"), Map.of("idempotency_key", key(), "explanation", text));
    }

    private ResultActions submit(String diff, Boolean unilateral) throws Exception {
        return submit(diff, unilateral, List.of(), CONCLUSION);
    }

    private ResultActions submit(String diff, Boolean unilateral, List<String> attachments, String conclusion) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "close_reason", conclusion, "evidence_attachment_ids", attachments));
        if (unilateral != null) {
            body.put("unilateral", unilateral);
        }
        return send(finance, post(DIFFERENCES + "/" + diff + "/close"), body);
    }

    private ResultActions decide(String review, String key, String decision) throws Exception {
        return send(superior, post("/api/v1/platform/supervisor-review/" + review + "/approve"),
                Map.of("idempotency_key", key, "decision", decision, "comment", "已核对平台记录与银行到账"));
    }

    private ResultActions confirm(String close) throws Exception {
        return send(finance, post("/api/v1/finance/daily-closes/" + close + "/confirm"), Map.of("idempotency_key", key()));
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String registered(List<String> attachments) throws Exception {
        return registered("manual", attachments);
    }

    /** 「登记差异」：平台收款 7000.00 元、实际到账 1000.00 元，差额过了出厂高价值阈值。 */
    private String registered(String source, List<String> attachments) throws Exception {
        return JsonPath.read(send(finance, post(DIFFERENCES), Map.of("idempotency_key", key(), "batch_id", batch, "difference_type", "amount",
                "business_ref", payment(), "source", source, "actual_amount_cent", 100_000L, "evidence_attachment_ids", attachments))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    private String handled(List<String> attachments) throws Exception {
        return handled("manual", attachments);
    }

    private String handled(String source, List<String> attachments) throws Exception {
        String diff = registered(source, attachments);
        send(finance, post(DIFFERENCES + "/" + diff + "/identify"), Map.of("idempotency_key", key(), "cause_note", "银行到账与平台收款不符"))
                .andExpect(status().isOk());
        return diff;
    }

    private String upload() throws Exception {
        return JsonPath.read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "渠道对账单.png", "image/png", PNG))
                        .param("business_type", "finance_reconciliation_difference")
                        .param("attachment_role", "reconciliation_statement").with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    // ---------- 造数与取数 ----------

    /** 把请说明与到期时刻拨到过去：2026-03-11 10:00 请，2026-03-12 10:00 到期。 */
    private void elapsed(String diff) {
        jdbc.update("UPDATE finance_reconciliation_differences SET explanation_requested_at = ?, explanation_due_at = ? WHERE id = ?",
                Timestamp.from(REQUESTED), Timestamp.from(DUE), diff);
    }

    /** 本酒吧一笔已收齐的应收 7000.00 元，返回收款记录号。 */
    private String payment() {
        String item = "rce_item_" + s + "_" + seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,'receivable',?,'manual',?,700000,700000,0,'CNY',current_date,'2026-03','settled',now(),now(),?,?)
                """, item, "RCE-" + item, bar, item, bar, project);
        jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,bank_flow_ref,created_at)"
                + " VALUES(?,?,700000,'bank_transfer',now(),?,now())", "pay_" + item, item, "FLOW-" + item);
        return "pay_" + item;
    }

    /** 从返回里的请说明时刻起第 n 个工作日的同一时刻（只有明天休息）。 */
    private String due(String body, int days) {
        ZonedDateTime at = Instant.parse(JsonPath.read(body, "$.data.explanation_requested_at")).atZone(LocalZone.ID);
        for (int left = days; left > 0; left -= at.toLocalDate().equals(restDay) ? 0 : 1) {
            at = at.plusDays(1);
        }
        return at.toInstant().toString();
    }

    private String listed(String diff, String field) throws Exception {
        List<String> values = JsonPath.read(mockMvc.perform(get(DIFFERENCES).with(finance)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[?(@.id == '" + diff + "')]." + field);
        return values.isEmpty() ? null : values.get(0);
    }

    private List<String> notices(String diff) {
        return jdbc.queryForList("SELECT body FROM employee_notices WHERE staff_profile_id = ? AND title = ?", String.class,
                "stf_" + financeId, "渠道逾期未说明：" + diff);
    }

    private int posted(String diff) {
        return jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'reconciliation_difference' AND source_id = ?",
                Integer.class, diff);
    }

    private static String reviewOf(ResultActions submitted) throws Exception {
        return JsonPath.read(submitted.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.review_id");
    }

    private String key() {
        return "rce-" + s + "-" + seq.incrementAndGet();
    }
}
