package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1137 条 1137-R2（BSM:806「按金额和风险执行授权与复核，申请人不得审批自己的申请」；BSM:1804 付款确认逐级到指定最终审批人，财务、法务平行线都通过；第十八批裁决 55
 * 「所有应付都先走付款确认」；规矩 3 最高权限可做所有操作、不需任何人批准）：财务退款不按本人额度拒，金额不论多少都先登记待办，付款确认通过后才能执行；
 * 最高权限本人免付款确认。应收 1000.00 元银行转账已收齐，财务甲退款额度 100.00 元。
 *
 * <p>prod 档、真实网页登录与审批链。退款派发网关、登记执行都要求前一步已提交，所以不开测试事务，造数中文名、编号带纳秒后缀留库。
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
class FinanceRefundOverLimitProdHttpTests {

    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
    private static final long RECEIVED = 100_000L;
    private static final long LIMIT = 10_000L;
    private static final long OVER = 20_000L;
    private static final String NOT_PAID_OUT = "requested:渠道未配置或未启用，退款尚未兑付";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "rfl_prj_" + s;
    private final String clerkId = "usr_rfl_jia_" + s;
    private final String verifierId = "usr_rfl_yi_" + s;
    private final String mainId = "usr_rfl_main_" + s;
    private final String financeLineId = "usr_rfl_fin_" + s;
    private final String legalLineId = "usr_rfl_law_" + s;
    private final AtomicInteger seq = new AtomicInteger();
    private WebLoginFixture web;
    private RequestPostProcessor clerk;
    private RequestPostProcessor verifier;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "超额退款综合体" + s);
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff(clerkId, "staff", project, null, "finance.refund.create", "finance.payment.register", "finance.ar_ap.view",
                "evidence.attachment.create", "governance.supervisor_review.view", "governance.supervisor_review.approve");
        verifier = web.staff(verifierId, "staff", project, null, "finance.refund.create", "finance.payment.register", "finance.ar_ap.view",
                "evidence.attachment.create");
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent,project_id,status)"
                + " VALUES(?,'staff',?,'finance',?,NULL,'active')", "ral_rfl_" + s, clerkId, LIMIT);
    }

    /** 最高权限登录写进库的账号行不清，后面直接拼最高权限会话的用例会被判成账号归属已变更。 */
    @AfterEach
    void cleanUp() {
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE id = ?", project);
        jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID);
    }

    /** A、C：超额也登记成待办；付款确认前不能执行，申请人不能批自己的；批完照单执行、另一人核实成功；成功后不能再执行，可退余额照旧。 */
    @Test
    void refundOverTheClerksLimitIsRegisteredAndPaidAfterPaymentConfirmation() throws Exception {
        String payment = receivedPayment("bank_transfer");

        MockHttpServletResponse created = create(clerk, payment, OVER);
        assertThat(created.getStatus() + ":" + refunds(payment)).as("超额退款先登记待办：" + body(created))
                .isEqualTo("200:requested:20000");
        String refund = data(created).path("id").asText();
        rejected(execute(clerk, refund), 409, "PAYMENT_CONFIRMATION_REQUIRED");

        String review = confirmationReview(refund);
        assertThat(approve(clerk, review).getStatus()).as("申请人不能批自己的申请").isEqualTo(403);
        approvedByEveryLine(review);
        assertThat(data(execute(clerk, refund)).path("status").asText()).isEqualTo("processing");
        assertThat(data(verify(verifier, refund, clerkId, OVER)).path("status").asText()).isEqualTo("success");
        assertThat(refunds(payment)).isEqualTo("success:20000");

        rejected(execute(clerk, refund), 409, "REFUND_NOT_RETRYABLE");
        rejected(create(clerk, payment, 90_000L), 400, "VALIDATION_FAILED");
    }

    /** B：付款确认只管它批的那一张：另一张照样不能执行；核实金额必须等于批准的这张。 */
    @Test
    void confirmationIsNotSpentOnAnotherRefundOrAnotherAmount() throws Exception {
        String approved = data(create(clerk, receivedPayment("bank_transfer"), OVER)).path("id").asText();
        String other = data(create(clerk, receivedPayment("bank_transfer"), 30_000L)).path("id").asText();
        approvedByEveryLine(confirmationReview(approved));

        rejected(execute(clerk, other), 409, "PAYMENT_CONFIRMATION_REQUIRED");
        data(execute(clerk, approved));
        rejected(verify(verifier, approved, clerkId, 30_000L), 409, "REFUND_RESULT_AMOUNT_MISMATCH");
    }

    /** D：最高权限没配额度也能建单，不等付款确认直接登记执行；另一人核实成功。 */
    @Test
    void masterRefundsWithoutPaymentConfirmation() throws Exception {
        RequestPostProcessor master = web.master();
        String payment = receivedPayment("bank_transfer");

        String refund = data(create(master, payment, OVER)).path("id").asText();
        assertThat(data(execute(master, refund)).path("status").asText()).isEqualTo("processing");
        String operator = jdbc.queryForObject("SELECT payment_operator_id FROM finance_refund_attempts WHERE refund_id = ? AND operation = 'execution'",
                String.class, refund);
        assertThat(data(verify(verifier, refund, operator, OVER)).path("status").asText()).isEqualTo("success");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_confirmations WHERE object_type = 'finance_refund' AND object_id = ?",
                Integer.class, refund)).isZero();
    }

    /** E：最高权限退线上收款，建单与重试都真的派发到渠道；渠道没接通时如实记「尚未兑付」，仍是待退。 */
    @Test
    void masterRefundOfAnOnlinePaymentIsReallySentToTheChannel() throws Exception {
        RequestPostProcessor master = web.master();

        String refund = data(create(master, receivedPayment("wechat"), OVER)).path("id").asText();
        assertThat(channelResults(refund)).as("建单即派发").containsExactly(NOT_PAID_OUT);
        assertThat(data(retry(master, refund)).path("status").asText()).isEqualTo("requested");
        assertThat(channelResults(refund)).as("重试再派发").containsExactly(NOT_PAID_OUT, NOT_PAID_OUT);
    }

    /** 其他人退线上收款：付款确认前不派发；各线批完后重试才派发到渠道，不是显示办成却没出款。 */
    @Test
    void confirmedRefundOfAnOnlinePaymentIsSentToTheChannelOnRetry() throws Exception {
        String refund = data(create(clerk, receivedPayment("wechat"), OVER)).path("id").asText();
        rejected(retry(clerk, refund), 409, "PAYMENT_CONFIRMATION_REQUIRED");
        approvedByEveryLine(confirmationReview(refund));
        assertThat(channelResults(refund)).as("还没重试").isEmpty();

        assertThat(data(retry(clerk, refund)).path("status").asText()).isEqualTo("requested");
        assertThat(channelResults(refund)).containsExactly(NOT_PAID_OUT);
    }

    /** F：额度内的退款照旧，也要付款确认。 */
    @Test
    void refundWithinTheLimitStillWaitsForPaymentConfirmation() throws Exception {
        String refund = data(create(clerk, receivedPayment("bank_transfer"), 8_000L)).path("id").asText();
        rejected(execute(clerk, refund), 409, "PAYMENT_CONFIRMATION_REQUIRED");
    }

    // ---------- 造数 ----------

    /** 本综合体一笔 1000.00 元应收，已按该渠道收齐；返回收款记录编号。 */
    private String receivedPayment(String method) {
        String item = "rfl_item_" + s + "_" + seq.incrementAndGet();
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,'receivable','rfl_payer','manual',?,?,?,0,'CNY',current_date,'2026-11','settled',now(),now(),NULL,?)
                """, item, "RFL-" + item, item, RECEIVED, RECEIVED, project);
        String payment = "rfl_pay_" + s + "_" + seq.incrementAndGet();
        jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,bank_flow_ref,created_at)"
                + " VALUES(?,?,?,?,now(),?,now())", payment, item, RECEIVED, method, "FLOW-" + payment);
        return payment;
    }

    /** 该收款名下的退款单「状态:金额」。 */
    private String refunds(String payment) {
        return String.join(",", jdbc.queryForList("SELECT status || ':' || refund_amount_cent FROM finance_refunds WHERE target_id = ?",
                String.class, payment));
    }

    /** 渠道对每次派发的回话「状态:说明」。 */
    private List<String> channelResults(String refund) {
        return jdbc.queryForList("SELECT status || ':' || message FROM finance_refund_attempts WHERE refund_id = ? AND operation = 'query'"
                + " ORDER BY created_at", String.class, refund);
    }

    // ---------- 财务退款页与付款确认的真实请求 ----------

    private MockHttpServletResponse create(RequestPostProcessor who, String payment, long cent) throws Exception {
        return send(who, "", Map.of("idempotency_key", key("create"), "target_id", payment, "refund_amount_cent", cent,
                "reason", "多收款项退回", "refund_direction", "original"));
    }

    private MockHttpServletResponse retry(RequestPostProcessor who, String refund) throws Exception {
        return send(who, "/" + refund + "/retry", Map.of("idempotency_key", key("retry"), "operator_note", "重试原路退款"));
    }

    private MockHttpServletResponse execute(RequestPostProcessor who, String refund) throws Exception {
        return send(who, "/" + refund + "/execution", Map.of("idempotency_key", key("execute"), "operator_note", "沿原收款账户退回",
                "evidence_attachment_ids", List.of(receipt(who, refund)), "payment_reference", "RF-" + refund));
    }

    private MockHttpServletResponse verify(RequestPostProcessor who, String refund, String operator, long cent) throws Exception {
        return send(who, "/" + refund + "/confirm", Map.of("idempotency_key", key("verify"), "operator_note", "核对银行回单",
                "evidence_attachment_ids", List.of(receipt(who, refund)), "status", "success", "amount_cent", cent,
                "payment_reference", "RF-" + refund, "payment_operator_id", operator));
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> request) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/refunds" + path).with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(request))).andReturn().getResponse();
    }

    /** 财务甲发起付款确认：主线批到其上级，财务、法务各一条平行线；返回复核单号。 */
    private String confirmationReview(String refund) throws Exception {
        for (String approver : List.of(mainId, financeLineId, legalLineId)) approver(approver);
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", clerkId, mainId);
        return data(send(clerk, "/" + refund + "/payment-confirmations", Map.of("idempotency_key", key("confirm"), "reason", "多收款项退回",
                "final_approver_id", mainId, "parallel_lines", List.of(
                        Map.of("line_code", "finance_review", "final_approver_id", financeLineId),
                        Map.of("line_code", "legal_review", "final_approver_id", legalLineId))))).path("review_id").asText();
    }

    private RequestPostProcessor approver(String user) throws Exception {
        return web.staff(user, "staff", project, null, "governance.supervisor_review.view", "governance.supervisor_review.approve");
    }

    private void approvedByEveryLine(String review) throws Exception {
        for (String user : List.of(mainId, financeLineId, legalLineId)) data(approve(approver(user), review));
    }

    private MockHttpServletResponse approve(RequestPostProcessor who, String review) throws Exception {
        return mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key("approve"), "decision", "approved", "comment", "已核对退款明细"))))
                .andReturn().getResponse();
    }

    private String receipt(RequestPostProcessor who, String refund) throws Exception {
        return data(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "原路退款凭证.png", "image/png", PNG))
                .param("business_type", "finance_refund").param("business_id", refund).with(who)).andReturn().getResponse()).path("id").asText();
    }

    private String key(String action) {
        return "rfl-" + action + "-" + s + "-" + seq.incrementAndGet();
    }

    private JsonNode data(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(200);
        return json.readTree(body(response)).path("data");
    }

    private void rejected(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus() + ":" + json.readTree(body(response)).path("detail_code").asText()).as(body(response))
                .isEqualTo(status + ":" + code);
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}
