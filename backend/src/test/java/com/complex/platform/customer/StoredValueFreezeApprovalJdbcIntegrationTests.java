package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EC 段第 638 条（2026-12-01 看-26 操作员原话「必须填原因，并且需要批准」，落实句「冻结、解冻客人通用卡必须填原因并经批准。」；批准人取提交人的
 * 直接上级；最高权限可做所有操作、不需任何人批准；规矩 48 申请人可撤回；PGM:529；BSM:833「账户可冻结/解冻。」）：冻结、解冻综合体通用卡的申请、批准、驳回、
 * 撤回与冻结卡退卡。真库、真实网页登录与授权链、蛇形键，夹具随测试事务回滚。修复前：提交即改卡状态，原因可空，冻结的卡可直接退卡。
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
class StoredValueFreezeApprovalJdbcIntegrationTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String BASE = "/api/v1/loyalty/stored-value/";
    private static final String FREEZE = "customer.stored_value.freeze";
    private static final String REFUND = "customer.stored_value.refund";
    private static final String APPROVE = "governance.supervisor_review.approve";
    private static final String VIEW = "governance.supervisor_review.view";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService storedValue;
    private CustomerTicketPaymentFixture f;
    private WebLoginFixture web;
    private RequestPostProcessor desk;
    private RequestPostProcessor boss;

    @BeforeEach
    void setUp() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 5000L);
        web = new WebLoginFixture(mockMvc, jdbc);
        desk = account("desk", f.projectId, null, FREEZE, REFUND, APPROVE);
        boss = account("boss", f.projectId, null, APPROVE, VIEW);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", user("desk"), user("boss"));
    }

    /** 不填原因（空白也算）：400，不落申请，卡不变。 */
    @Test
    void reasonIsRequired() throws Exception {
        act(desk, "freeze", "a", "  ").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED")).andExpect(jsonPath("$.message").value("请填写原因"));
        act(desk, "freeze", "b", null).andExpect(status().isBadRequest());
        assertThat(cardStatus()).isEqualTo("active");
        assertThat(requests()).isZero();
    }

    /** 提交冻结后卡照常可用，待审单归本综合体、按 3 个工作日；直接上级批准后才冻结、不能再消费，留痕带申请人、批准人与原因。 */
    @Test
    void freezeTakesEffectOnlyAfterTheDirectSuperiorApproves() throws Exception {
        String id = submit("freeze", "f1", "客人报失");
        assertThat(cardStatus()).isEqualTo("active");
        storedValue.consumeInternal(f.customerId, f.projectId, null, 1000L, "待审批期间消费", "frz-c1-" + f.suffix);
        assertThat(events("stored_value.freeze_requested", id)).isEqualTo(1);
        assertThat(events("stored_value.frozen", id)).isZero();

        String review = column("review_id", id);
        assertThat(pendingReviews(boss)).contains(review);
        String far = "project_frz_far_" + f.suffix;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '储值冻结外综合体', 'active',"
                + " now(), now())", far);
        assertThat(pendingReviews(account("far", far, null, VIEW))).doesNotContain(review);
        assertThat(jdbc.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .contains("客人报失");
        List<Map<String, Object>> deadline = JsonPath.read(mockMvc.perform(get("/api/v1/platform/approval-deadlines").with(boss))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data[?(@.action_type == 'customer.stored_value.freeze_change')]");
        assertThat(deadline).singleElement().satisfies(row ->
                assertThat(row).containsEntry("money", false).containsEntry("factory_working_days", 3));

        decide(boss, id, "approved").andExpect(status().isOk());
        assertThat(cardStatus()).isEqualTo("frozen");
        assertThat(column("status", id)).isEqualTo("approved");
        assertThat(column("decided_by", id)).isEqualTo(user("boss"));
        assertThatThrownBy(() -> storedValue.consumeInternal(f.customerId, f.projectId, null, 1000L, "冻结后消费", "frz-c2-" + f.suffix))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STORED_VALUE_ACCOUNT_FROZEN"));
        assertThat(jdbc.queryForMap("SELECT metadata->>'requested_by' AS requester, metadata->>'decided_by' AS decider, metadata->>'reason' AS reason"
                + " FROM audit_events WHERE event_name = 'stored_value.frozen' AND business_id = ?", f.accountId))
                .containsEntry("requester", user("desk")).containsEntry("decider", user("boss")).containsEntry("reason", "客人报失");
    }

    /** 638-R4：批准冻结后不能直接退卡，先办解冻；解冻同样填原因、批准后才生效，之后可退卡。 */
    @Test
    void frozenGeneralCardMustBeUnfrozenWithApprovalBeforeRefund() throws Exception {
        decide(boss, submit("freeze", "u1", "客人报失"), "approved").andExpect(status().isOk());
        refund("r1").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STORED_VALUE_FROZEN_UNFREEZE_FIRST"))
                .andExpect(jsonPath("$.message").value("该卡已冻结，请先办理解冻再退卡"));

        act(desk, "unfreeze", "u2", null).andExpect(status().isBadRequest());
        String id = submit("unfreeze", "u3", "客人找回");
        assertThat(cardStatus()).isEqualTo("frozen");
        decide(boss, id, "approved").andExpect(status().isOk());
        assertThat(cardStatus()).isEqualTo("active");
        assertThat(events("stored_value.unfrozen", id)).isEqualTo(1);
        refund("r2").andExpect(status().isOk());
        assertThat(cardStatus()).isEqualTo("closed");
    }

    /** 驳回：卡不变，查卡带出驳回意见，可以重新申请。 */
    @Test
    void rejectionLeavesTheCardAndShowsTheComment() throws Exception {
        String id = submit("freeze", "j1", "客人报失");
        lookup(desk).andExpect(jsonPath("$.data[0].freeze_request.request_id").value(id))
                .andExpect(jsonPath("$.data[0].freeze_request.action").value("freeze"))
                .andExpect(jsonPath("$.data[0].freeze_request.status").value("pending_approval"))
                .andExpect(jsonPath("$.data[0].freeze_request.reason").value("客人报失"))
                .andExpect(jsonPath("$.data[0].freeze_request.mine").value(true));
        lookup(account("other", f.projectId, null, FREEZE)).andExpect(jsonPath("$.data[0].freeze_request.mine").value(false));

        decide(boss, id, "rejected").andExpect(status().isOk());
        assertThat(cardStatus()).isEqualTo("active");
        assertThat(column("status", id)).isEqualTo("rejected");
        assertThat(events("stored_value.freeze_request_rejected", id)).isEqualTo(1);
        lookup(desk).andExpect(jsonPath("$.data[0].freeze_request.status").value("rejected"))
                .andExpect(jsonPath("$.data[0].freeze_request.decision_comment").value("核对过了"));
        submit("freeze", "j2", "客人又来报失");
    }

    /** 没有直接上级：409，不落申请。 */
    @Test
    void requesterWithoutSuperiorCannotSubmit() throws Exception {
        act(account("alone", f.projectId, null, FREEZE), "freeze", "n1", "客人报失").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_FREEZE_NO_APPROVER"))
                .andExpect(jsonPath("$.message").value("你没有直接上级，冻结或解冻申请无人审批"));
        assertThat(requests()).isZero();
        assertThat(cardStatus()).isEqualTo("active");
    }

    /** 同一张卡只能有一张待审批；本人撤回后可再提，复核单一并撤掉；别人撤不了；提交人批不了自己的单。 */
    @Test
    void onePendingRequestPerCardAndOnlyTheRequesterWithdraws() throws Exception {
        String id = submit("freeze", "p1", "客人报失");
        act(desk, "freeze", "p2", "客人报失").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_FREEZE_REQUEST_PENDING"))
                .andExpect(jsonPath("$.message").value("该卡已有待审批的冻结或解冻申请"));
        decide(desk, id, "approved").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SUPERVISOR_SELF_REVIEW_FORBIDDEN"));
        withdraw(account("other", f.projectId, null, FREEZE), id, "w1").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_FREEZE_REQUEST_NOT_FOUND"));

        withdraw(desk, id, "w2").andExpect(status().isOk()).andExpect(jsonPath("$.data.request_status").value("withdrawn"))
                .andExpect(jsonPath("$.data.account_status").value("active"));
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class,
                column("review_id", id))).isEqualTo("withdrawn");
        assertThat(events("stored_value.freeze_request_withdrawn", id)).isEqualTo(1);
        withdraw(desk, id, "w3").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_FREEZE_REQUEST_NOT_PENDING"));
        submit("freeze", "p3", "客人又来报失");
    }

    /** 批准时卡已不能照办（已销户）：409，本次批准不生效、申请仍待审批，留执行失败痕。 */
    @Test
    void approvalThatCannotBeCarriedOutDoesNotTakeEffect() throws Exception {
        String id = submit("freeze", "x1", "客人报失");
        jdbc.update("UPDATE customer_stored_value_accounts SET status = 'closed' WHERE id = ?", f.accountId);
        decide(boss, id, "approved").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_ACCOUNT_CLOSED"));
        assertThat(column("status", id)).isEqualTo("pending_approval");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'stored_value.freeze_change_failed'"
                + " AND business_id = ? AND event_result = 'failure'", Integer.class, f.accountId)).isEqualTo(1);
    }

    /** 最高权限提交当场生效，不建复核单。 */
    @Test
    void masterTakesEffectImmediately() throws Exception {
        String id = CustomerTicketPaymentFixture.read(act(web.master(), "freeze", "m1", "客人报失").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.account_status").value("frozen"))
                .andExpect(jsonPath("$.data.request_status").value("approved"))
                .andExpect(jsonPath("$.data.review_id").value(nullValue())), "$.data.request_id");
        assertThat(cardStatus()).isEqualTo("frozen");
        assertThat(column("decided_by", id)).isEqualTo(column("requested_by", id));
        assertThat(events("stored_value.frozen", id)).isEqualTo(1);
    }

    /** 商户卡不填原因、当场生效，不建申请。 */
    @Test
    void merchantCardStillTakesEffectImmediatelyWithoutReason() throws Exception {
        String card = "svacc_frzm_" + f.suffix;
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(card, f.customerId, null, f.merchantId, 5000L, "active",
                Instant.now(), Instant.now(), "merchant_prepaid", 5000L, 0L));
        mockMvc.perform(post(BASE + f.customerId + "/freeze").with(account("shop", f.projectId, f.merchantId, FREEZE))
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("merchant_id", f.merchantId,
                                "idempotency_key", "frz-m-" + f.suffix))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.account_id").value(card))
                .andExpect(jsonPath("$.data.account_status").value("frozen")).andExpect(jsonPath("$.data.request_id").value(nullValue()));
        assertThat(jdbc.queryForObject("SELECT status FROM customer_stored_value_accounts WHERE id = ?", String.class, card)).isEqualTo("frozen");
        assertThat(requests()).isZero();
    }

    /** 同一编号重提返回同一张申请，表里只有一行。 */
    @Test
    void sameKeyReturnsTheSameRequest() throws Exception {
        String id = submit("freeze", "s1", "客人报失");
        assertThat(submit("freeze", "s1", "客人报失")).isEqualTo(id);
        assertThat(requests()).isEqualTo(1);
    }

    // ---------- 夹具与请求 ----------

    /** 普通员工提交通用卡冻结或解冻：待审批，返回申请号。 */
    private String submit(String action, String tag, String reason) throws Exception {
        return CustomerTicketPaymentFixture.read(act(desk, action, tag, reason).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.request_status").value("pending_approval"))
                .andExpect(jsonPath("$.data.account_id").value(f.accountId))
                .andExpect(jsonPath("$.data.review_id").isNotEmpty()), "$.data.request_id");
    }

    private ResultActions act(RequestPostProcessor who, String action, String tag, String reason) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("project_id", f.projectId);
        body.put("reason", reason);
        body.put("idempotency_key", "frz-" + tag + "-" + f.suffix);
        return send(who, BASE + f.customerId + "/" + action, body);
    }

    private ResultActions withdraw(RequestPostProcessor who, String id, String tag) throws Exception {
        return send(who, BASE + "freeze-requests/" + id + "/withdraw", Map.of("idempotency_key", "frz-" + tag + "-" + f.suffix));
    }

    private ResultActions decide(RequestPostProcessor who, String id, String decision) throws Exception {
        return send(who, "/api/v1/platform/supervisor-review/" + column("review_id", id) + "/approve",
                Map.of("decision", decision, "comment", "核对过了", "idempotency_key", "frz-ap-" + UUID.randomUUID()));
    }

    /** 第 637 条：本档短信码拿不到明文，客人用小程序取动态退卡码。 */
    private ResultActions refund(String tag) throws Exception {
        String code = CustomerTicketPaymentFixture.read(mockMvc.perform(get("/api/v1/customer/stored-value/accounts/" + f.accountId + "/refund-code")
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", f.token)).andExpect(status().isOk()), "$.data.code");
        return send(desk, BASE + f.customerId + "/refund", Map.of("project_id", f.projectId, "amount_cent", 5000, "reason", "客人退卡",
                "close_account", true, "verification_code", code, "idempotency_key", "frz-" + tag + "-" + f.suffix));
    }

    private ResultActions lookup(RequestPostProcessor who) throws Exception {
        return send(who, BASE + "refund-cards/lookup", Map.of("phone", f.phone)).andExpect(status().isOk());
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private List<String> pendingReviews(RequestPostProcessor who) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*].decision.review_id");
    }

    private RequestPostProcessor account(String tag, String projectId, String merchantId, String... permissions) throws Exception {
        return web.staff(user(tag), "staff", projectId, merchantId, permissions);
    }

    private String user(String tag) {
        return "usr_frz_" + tag + "_" + f.suffix;
    }

    private String cardStatus() {
        return jdbc.queryForObject("SELECT status FROM customer_stored_value_accounts WHERE id = ?", String.class, f.accountId);
    }

    private int requests() {
        return jdbc.queryForObject("SELECT count(*) FROM stored_value_freeze_requests WHERE customer_id = ?", Integer.class, f.customerId);
    }

    private String column(String name, String id) {
        return jdbc.queryForObject("SELECT " + name + " FROM stored_value_freeze_requests WHERE id = ?", String.class, id);
    }

    private int events(String event, String requestId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND business_id = ? AND metadata->>'request_id' = ?",
                Integer.class, event, f.accountId, requestId);
    }
}
