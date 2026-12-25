package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1184 条（BSM:833「录错手机号、该笔充值从未使用，而原办理人已离职、停岗等无法办理的，由原办理人的直接上级凭原收款凭据发起，经再上一级批准、财务复核后，
 * 把该笔充值的本金与赠送金改到正确的充值人名下，不退钱，并全程留痕」；PGM:528、PGM:529；裁决 71、79）：正式环境档位，真实网页登录与真实接口。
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
class StoredValueCounterTopupCorrectionProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String BASE = "/api/v1/loyalty/stored-value";
    private static final String REVIEW = "/api/v1/platform/supervisor-review/";
    private static final String EVIDENCE = "stored_value_counter_topup_correction";
    private static final String OBJECT = "stored_value_counter_topup_reversal_request";
    private static final String TOPUP = "customer.stored_value.topup";
    private static final String APPROVE = "governance.supervisor_review.approve";
    private static final String VIEW = "governance.supervisor_review.view";
    private static final String UPLOAD = "evidence.attachment.create";
    private static final String LOOK = "evidence.timeline.view";
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService storedValue;

    private final AtomicInteger seq = new AtomicInteger();
    private CustomerTicketPaymentFixture f;
    private WebLoginFixture web;
    private String s;
    private String rightId;
    private String rightPhone;
    private RequestPostProcessor desk;
    private RequestPostProcessor boss;
    private RequestPostProcessor top;
    private RequestPostProcessor cw;

    /** 服务台 desk → 直接上级 boss → 再上一级 top，财务复核人 cw；f.customerId 是录错的号码，right 是正确的充值人。 */
    @BeforeEach
    void seed() throws Exception {
        f = new CustomerTicketPaymentFixture(mvc, jdbc, json, customers, 0L);
        web = new WebLoginFixture(mvc, jdbc);
        s = f.suffix;
        rightId = "cus_svfix_" + s;
        rightPhone = "136" + f.phone.substring(3);
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(rightId, rightPhone, "136****" + rightPhone.substring(7), "active", null, null, now, now));
        desk = staff("desk", f.projectId, null, TOPUP);
        profile("desk", null, "服务台甲");
        boss = staff("boss", f.projectId, null, TOPUP, APPROVE, VIEW, UPLOAD, LOOK);
        top = staff("top", f.projectId, null, APPROVE, VIEW, LOOK);
        cw = staff("cw", f.projectId, null, APPROVE, VIEW, LOOK);
        superior("desk", "boss");
        superior("boss", "top");
    }

    /**
     * ① 通用卡全程：给错号充 1000.00 元送 100.00 元后离职，直接上级发起，上一级与财务各批一次才生效。错卡减 1100.00，正确客人（原来没有这种卡，自动开）多
     * 1000.00 本金与 100.00 赠送金，两边各一条调整流水；批次改挂新卡、剩余不变；充值流水、预收台账不动，没有退款单。
     */
    @Test
    void generalCardMovesToTheRightCustomerAfterSuperiorAndFinanceApprove() throws Exception {
        bonus("stored_value_bonus", f.projectId, null, 1000);
        String txn = topup(desk, f.projectId, 100_000, "pos");
        String prepaid = prepaid(txn);
        assertThat(prepaid).startsWith("1:100000:");
        depart("desk");
        String proof = upload(boss, EVIDENCE);
        Map<String, Object> body = body(rightPhone, List.of(proof), user("cw"));

        JsonNode created = ok(correct(boss, txn, body));
        String id = created.path("id").asText();
        String review = created.path("review_id").asText();
        assertThat(created.path("status").asText()).isEqualTo("pending_approval");
        assertThat(created.path("txn_id").asText()).isEqualTo(txn);
        assertThat(created.path("principal_cent").asLong()).isEqualTo(100_000);
        assertThat(created.path("bonus_cent").asLong()).isEqualTo(10_000);
        assertThat(created.path("requested_by").asText()).isEqualTo(user("boss"));
        assertThat(ok(correct(boss, txn, body)).path("id").asText()).as("重复提交返回第一次的结果").isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT correct_customer_id || ':' || evidence_attachment_ids::text FROM stored_value_counter_topup_reversal_requests"
                + " WHERE id = ?", String.class, id)).isEqualTo(rightId + ":[\"" + proof + "\"]");
        assertThat(nodes(review)).containsExactly("finance_review:" + user("cw") + ":pending", "main:" + user("top") + ":pending");
        String detail = ok(read(top, REVIEW + review)).toString();
        assertThat(detail).contains("服务台甲（" + user("desk") + "）", mask(f.phone), mask(rightPhone), "1000.00", "100.00", "POS-", proof)
                .doesNotContain(f.phone, rightPhone);

        ok(decide(top, review, "approved"));
        assertThat(card(f.accountId)).as("只有上一级批，不生效").isEqualTo("100000/10000/active");
        ok(decide(cw, review, "approved"));

        assertThat(card(f.accountId)).isEqualTo("0/0/active");
        String rightCard = jdbc.queryForObject("SELECT id FROM customer_stored_value_accounts WHERE customer_id = ? AND project_id = ?", String.class,
                rightId, f.projectId);
        assertThat(card(rightCard)).isEqualTo("100000/10000/active");
        assertThat(flows(f.accountId)).containsExactly("topup:110000:100000:10000:110000:柜台充值",
                "adjust:-110000:-100000:-10000:0:录错手机号更正（转出）");
        assertThat(flows(rightCard)).containsExactly("adjust:110000:100000:10000:110000:录错手机号更正（转入）");
        assertThat(batch(txn)).isEqualTo(rightCard + ":" + rightId + ":100000:100000:pos");
        assertThat(prepaid(txn)).isEqualTo(prepaid);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE target_id IN (?, ?, ?)", Integer.class, f.accountId, rightCard, txn)).isZero();
        assertThat(state(id)).isEqualTo("approved");
        assertThat(events("stored_value.counter_topup_correction_requested", id)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT business_id || metadata::text FROM audit_events WHERE event_name = 'stored_value.counter_topup_corrected'"
                + " AND metadata->>'request_id' = ?", String.class, id)).singleElement().satisfies(text -> assertThat(text)
                        .startsWith(f.accountId).contains(rightCard, proof, review, mask(f.phone), mask(rightPhone)).doesNotContain(f.phone, rightPhone));
    }

    /** ② 只有财务批不生效；任一条线驳回整单结案、两张卡不变，之后可以重新发起。 */
    @Test
    void eitherLineRejectingClosesTheRequestAndItCanBeSubmittedAgain() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "cash");
        depart("desk");
        String proof = upload(boss, EVIDENCE);
        String first = ok(correct(boss, txn, rightPhone, proof)).path("id").asText();
        ok(decide(cw, reviewOf(first), "approved"));
        assertThat(state(first) + card(f.accountId)).isEqualTo("pending_approval30000/0/active");
        ok(decide(top, reviewOf(first), "rejected"));
        assertThat(state(first) + card(f.accountId)).isEqualTo("rejected30000/0/active");
        assertThat(events("stored_value.counter_topup_correction_rejected", first)).isEqualTo(1);

        String second = ok(correct(boss, txn, rightPhone, proof)).path("id").asText();
        ok(decide(cw, reviewOf(second), "rejected"));
        assertThat(state(second) + card(f.accountId)).isEqualTo("rejected30000/0/active");
        assertThat(ok(correct(boss, txn, rightPhone, proof)).path("status").asText()).isEqualTo("pending_approval");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_accounts WHERE customer_id = ?", Integer.class, rightId)).isZero();
    }

    /** ③ 商户卡（裁决 79）：本店上一级加本店财务批准后生效；平台员工与最高权限在待审清单、复核详情、留痕、凭据里都看不到，也发起不了。 */
    @Test
    void merchantCardIsHandledInsideTheShopAndStaysInvisibleToThePlatform() throws Exception {
        RequestPostProcessor shop = shop();
        RequestPostProcessor manager = staff("mgr", f.projectId, f.merchantId, TOPUP, APPROVE, VIEW, UPLOAD, LOOK);
        String txn = topup(shop, null, 20_000, "cash");
        String account = accountOf(txn);
        depart("shop");
        String proof = upload(manager, EVIDENCE);
        JsonNode created = ok(correct(manager, txn, body(rightPhone, List.of(proof), user("shopcw"))));
        String id = created.path("id").asText();
        String review = created.path("review_id").asText();
        assertThat(nodes(review)).containsExactly("main:" + user("owner") + ":pending", "merchant_finance_review:" + user("shopcw") + ":pending");

        RequestPostProcessor platform = web.staff(user("pf"), "platform_admin", null, null, VIEW, APPROVE, "audit.operation_log.view", LOOK, TOPUP);
        for (RequestPostProcessor outside : List.of(platform, web.master())) {
            assertThat(ok(read(outside, REVIEW + "pending")).toString()).doesNotContain(review);
            refused(read(outside, REVIEW + review), 403, "SUPERVISOR_REVIEW_SCOPE_FORBIDDEN");
            assertThat(audits(outside, account)).isEmpty();
            assertThat(read(outside, file(proof)).getStatus()).isEqualTo(403);
            refused(correct(outside, txn, rightPhone, proof), 404, "STORED_VALUE_COUNTER_TOPUP_NOT_FOUND");
        }
        RequestPostProcessor owner = staff("owner", f.projectId, f.merchantId, APPROVE, VIEW, LOOK);
        assertThat(read(owner, file(proof)).getStatus()).isEqualTo(200);
        assertThat(read(staff("cross", f.projectId, otherShop(), LOOK, TOPUP), file(proof)).getStatus()).isEqualTo(403);

        ok(decide(owner, review, "approved"));
        assertThat(card(account)).isEqualTo("20000/0/active");
        ok(decide(staff("shopcw", f.projectId, f.merchantId, APPROVE, VIEW), review, "approved"));
        assertThat(card(account)).isEqualTo("0/0/active");
        String rightCard = jdbc.queryForObject("SELECT id FROM customer_stored_value_accounts WHERE customer_id = ? AND merchant_id = ?", String.class,
                rightId, f.merchantId);
        assertThat(card(rightCard)).isEqualTo("20000/0/active");
        assertThat(batch(txn)).startsWith(rightCard + ":" + rightId + ":20000:20000");
        assertThat(state(id)).isEqualTo("approved");
        assertThat(audits(web.master(), account)).isEmpty();
    }

    /** ④ 从未使用才能更正：花过一笔、花了又全额退回、商户卡只花到赠送金，都不行。 */
    @Test
    void anyUseSinceTheTopupBlocksTheCorrection() throws Exception {
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(f.accountId, f.customerId, f.projectId, null, 50_000L, "active",
                Instant.now(), Instant.now(), null, 50_000L, 0L));
        String txn = topup(desk, f.projectId, 30_000, "cash");
        depart("desk");
        String proof = upload(boss, EVIDENCE);
        String spent = storedValue.consumeInternal(f.customerId, f.projectId, null, 1_000L, "到店消费", "svfix-use-" + s).id();
        refused(correct(boss, txn, rightPhone, proof), 409, "STORED_VALUE_COUNTER_TOPUP_USED");
        storedValue.refundConsumption(spent, 1_000L, "全额退回", "svfix-back-" + s);
        assertThat(card(f.accountId) + batch(txn)).as("前置：钱和批次都退回来了").contains("80000/0/active", ":30000:30000");
        refused(correct(boss, txn, rightPhone, proof), 409, "STORED_VALUE_COUNTER_TOPUP_USED");

        RequestPostProcessor shop = shop();
        jdbc.update("UPDATE stored_value_merchant_refund_rules SET consume_order = 'bonus_first' WHERE merchant_id = ?", f.merchantId);
        bonus("merchant_card_bonus", null, f.merchantId, 1000);
        String shopTxn = topup(shop, null, 20_000, "cash");
        depart("shop");
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(new com.complex.platform.access.AccessActor(
                        user("shop"), user("shop"), "staff", f.projectId, f.merchantId, "active"), null, List.of()));
        try {
            storedValue.consumeInternal(f.customerId, null, f.merchantId, 500L, "到店消费", "svfix-bonus-" + s);
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        assertThat(card(accountOf(shopTxn))).as("前置：只花到赠送金").isEqualTo("20000/1500/active");
        RequestPostProcessor manager = staff("mgr", f.projectId, f.merchantId, TOPUP, UPLOAD);
        refused(correct(manager, shopTxn, body(rightPhone, List.of(upload(manager, EVIDENCE)), user("shopcw"))), 409, "STORED_VALUE_COUNTER_TOPUP_USED");
        assertThat(requests(txn) + requests(shopTxn)).isZero();
    }

    /** ⑤ 谁能发起：原办理人在岗、发起人不是他的直接上级、发起人自己没有直接上级、发起人是商户老板，都拒绝且不留申请；账号停用而档案在岗的可以。 */
    @Test
    void onlyTheDirectSuperiorOfAnUnavailableCashierMayStart() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "cash");
        String proof = upload(boss, EVIDENCE);
        refused(correct(boss, txn, rightPhone, proof), 409, "STORED_VALUE_COUNTER_TOPUP_CASHIER_AVAILABLE");
        depart("desk");
        RequestPostProcessor other = staff("other", f.projectId, null, TOPUP, UPLOAD);
        superior("other", "top");
        refused(correct(other, txn, rightPhone, proof), 403, "STORED_VALUE_COUNTER_TOPUP_NOT_SUPERIOR");
        refused(correct(boss, "svtxn_none", rightPhone, proof), 404, "STORED_VALUE_COUNTER_TOPUP_NOT_FOUND");
        jdbc.update("DELETE FROM org_hierarchy WHERE user_id = ?", user("boss"));
        refused(correct(boss, txn, rightPhone, proof), 409, "STORED_VALUE_COUNTER_TOPUP_REVERSAL_NO_APPROVER");
        superior("boss", "top");

        String shopTxn = topup(shop(), null, 20_000, "cash");
        depart("shop");
        RequestPostProcessor manager = staff("mgr", f.projectId, f.merchantId, TOPUP, UPLOAD);
        String shopProof = upload(manager, EVIDENCE);
        jdbc.update("UPDATE merchants SET owner_user_id = ? WHERE id = ?", user("mgr"), f.merchantId);
        refused(correct(manager, shopTxn, body(rightPhone, List.of(shopProof), user("shopcw"))), 403, "COUNTER_TOPUP_OWNER_FORBIDDEN");
        refused(correct(manager, txn, body(rightPhone, List.of(shopProof), user("shopcw"))), 403, "COUNTER_TOPUP_OWNER_FORBIDDEN");
        assertThat(requests(txn) + requests(shopTxn)).isZero();

        jdbc.update("UPDATE staff_profiles SET employment_status = 'employed' WHERE user_id = ?", user("desk"));
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", user("desk"));
        assertThat(ok(correct(boss, txn, rightPhone, proof)).path("status").asText()).isEqualTo("pending_approval");
    }

    /** ⑥ 最高权限更正通用卡（裁决 71）：不要求是直接上级、不填财务复核人、当场生效、不建复核单；原办理人还在岗的照样拒绝。 */
    @Test
    void masterCorrectsAGeneralCardAtOnce() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "cash");
        RequestPostProcessor master = web.master();
        String proof = upload(master, EVIDENCE);
        refused(correct(master, txn, body(rightPhone, List.of(proof), null)), 409, "STORED_VALUE_COUNTER_TOPUP_CASHIER_AVAILABLE");
        depart("desk");
        refused(correct(master, txn, body(rightPhone, List.of(), null)), 400, "VALIDATION_FAILED");
        JsonNode done = ok(correct(master, txn, body(rightPhone, List.of(proof), null)));
        assertThat(done.path("status").asText() + ":" + done.path("decided_by").asText()).isEqualTo("approved:" + SessionIssuer.MASTER_USER_ID);
        assertThat(done.path("review_id").isNull()).isTrue();
        assertThat(card(f.accountId)).isEqualTo("0/0/active");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = ? AND object_id = ?", Integer.class, OBJECT,
                done.path("id").asText())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'stored_value.counter_topup_corrected'"
                + " AND metadata->>'request_id' = ? AND metadata->>'master_self_initiated' = 'true'", Integer.class, done.path("id").asText())).isEqualTo(1);
    }

    /** ⑦ 撤销与更正互斥：一边待审另一边不能提；更正完成后两边都不能再提。 */
    @Test
    void reversalAndCorrectionOfTheSameTopupExcludeEachOther() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "cash");
        String proof = upload(boss, EVIDENCE);
        String reversal = ok(reverse(txn)).path("id").asText();
        depart("desk");
        refused(correct(boss, txn, rightPhone, proof), 409, "STORED_VALUE_COUNTER_TOPUP_REVERSAL_PENDING");
        ok(decide(boss, reviewOf(reversal), "rejected"));

        String correction = ok(correct(boss, txn, rightPhone, proof)).path("id").asText();
        jdbc.update("UPDATE staff_profiles SET employment_status = 'employed' WHERE user_id = ?", user("desk"));
        MockHttpServletResponse pending = reverse(txn);
        refused(pending, 409, "STORED_VALUE_COUNTER_TOPUP_REVERSAL_PENDING");
        assertThat(pending.getContentAsString(StandardCharsets.UTF_8)).contains("撤销或更正申请");
        depart("desk");
        ok(decide(top, reviewOf(correction), "approved"));
        ok(decide(cw, reviewOf(correction), "approved"));
        MockHttpServletResponse again = correct(boss, txn, rightPhone, proof);
        refused(again, 409, "STORED_VALUE_COUNTER_TOPUP_REVERSED");
        assertThat(again.getContentAsString(StandardCharsets.UTF_8)).contains("这笔柜台充值已撤销或已更正");
        jdbc.update("UPDATE staff_profiles SET employment_status = 'employed' WHERE user_id = ?", user("desk"));
        refused(reverse(txn), 409, "STORED_VALUE_COUNTER_TOPUP_REVERSED");
    }

    /** ⑧ 审批期间客人花了钱：第二位审批人批准时 409，两张卡、批次、申请、复核单都保持原样，另留一条失败痕（不开测试事务，看真正回滚后的库）。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void spendingDuringApprovalFailsTheLastApprovalAndLeavesEverythingUnchanged() throws Exception {
        Timestamp started = jdbc.queryForObject("SELECT now()", Timestamp.class);
        try {
            String txn = topup(desk, f.projectId, 30_000, "cash");
            depart("desk");
            String id = ok(correct(boss, txn, rightPhone, upload(boss, EVIDENCE))).path("id").asText();
            String review = reviewOf(id);
            ok(decide(top, review, "approved"));
            storedValue.consumeInternal(f.customerId, f.projectId, null, 1_000L, "到店消费", "svfix-mid-" + s);
            String before = card(f.accountId) + batch(txn) + flows(f.accountId);

            refused(decide(cw, review, "approved"), 409, "STORED_VALUE_COUNTER_TOPUP_USED");

            assertThat(card(f.accountId) + batch(txn) + flows(f.accountId)).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_accounts WHERE customer_id = ?", Integer.class, rightId)).isZero();
            assertThat(state(id)).isEqualTo("pending_approval");
            assertThat(nodes(review)).containsExactly("finance_review:" + user("cw") + ":pending", "main:" + user("top") + ":approved");
            assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                    .isEqualTo("pending_review");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'stored_value.counter_topup_correction_failed'"
                    + " AND business_id = ? AND event_result = 'failure'", Integer.class, f.accountId)).isEqualTo(1);
        } finally {
            // 手机号与短信日志按本类密钥加密，留库会让别的用例解不开。
            jdbc.update("DELETE FROM notification_send_log WHERE domain = 'stored_value' AND created_at >= ?", started);
            jdbc.update("UPDATE customers SET phone = NULL, phone_hash = NULL WHERE id IN (?, ?)", f.customerId, rightId);
            jdbc.update("UPDATE ticket_types SET status = 'draft' WHERE id = ?", f.ticketTypeId);
            jdbc.update("UPDATE merchants SET status = 'inactive' WHERE id = ?", f.merchantId);
            jdbc.update("UPDATE projects SET status = 'suspended' WHERE id = ?", f.projectId);
            jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id LIKE ?", "usr\\_svfix\\_%\\_" + s);
        }
    }

    /** ⑨ 正确手机号没注册的先请客人注册；与原客人相同、理由没填的退回。 */
    @Test
    void theRightPhoneMustBelongToAnotherRegisteredCustomer() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "cash");
        depart("desk");
        String proof = upload(boss, EVIDENCE);
        refused(correct(boss, txn, "135" + f.phone.substring(3), proof), 404, "CUSTOMER_NOT_FOUND");
        refused(correct(boss, txn, f.phone, proof), 400, "VALIDATION_FAILED");
        Map<String, Object> blank = body(rightPhone, List.of(proof), user("cw"));
        blank.put("reason", " ");
        assertThat(correct(boss, txn, blank).getStatus()).isEqualTo(400);
        assertThat(requests(txn)).isZero();
    }

    /** ⑩ 正确客人的通用卡以前退过、已关：更正后恢复可用，旧批次剩余归零，卡上只剩转进来的这笔批次。 */
    @Test
    void theRightCustomersClosedCardIsReopenedWithOnlyThisBatch() throws Exception {
        String oldTxn = topup(desk, f.projectId, 5_000, "cash", rightPhone);
        String rightCard = accountOf(oldTxn);
        jdbc.update("UPDATE customer_stored_value_accounts SET status = 'closed', balance_cent = 0, principal_cent = 0, bonus_cent = 0 WHERE id = ?", rightCard);
        String txn = topup(desk, f.projectId, 30_000, "cash");
        depart("desk");
        String id = ok(correct(boss, txn, rightPhone, upload(boss, EVIDENCE))).path("id").asText();
        ok(decide(top, reviewOf(id), "approved"));
        ok(decide(cw, reviewOf(id), "approved"));
        assertThat(card(rightCard)).isEqualTo("30000/0/active");
        assertThat(jdbc.queryForList("SELECT id FROM stored_value_topup_batches WHERE account_id = ? AND remaining_principal_cent > 0", String.class, rightCard))
                .containsExactly(txn);
    }

    /** R3 财务复核人：没填、填发起人本人、填停用账号、通用卡填商户账号、商户卡填外店或平台账号，都退回且不留申请；复核时限按涉钱 1 个工作日。 */
    @Test
    void theFinanceReviewerMustBeAnActiveColleagueOfTheSameScope() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "cash");
        depart("desk");
        String proof = upload(boss, EVIDENCE);
        RequestPostProcessor shop = shop();
        staff("stopped", f.projectId, null, APPROVE);
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", user("stopped"));
        List<String> wrong = new ArrayList<>(List.of(user("boss"), user("stopped"), user("shopcw"), "usr_none"));
        wrong.add(null);
        for (String finance : wrong) {
            refused(correct(boss, txn, body(rightPhone, List.of(proof), finance)), 400, "VALIDATION_FAILED");
        }
        String shopTxn = topup(shop, null, 20_000, "cash");
        depart("shop");
        RequestPostProcessor manager = staff("mgr", f.projectId, f.merchantId, TOPUP, UPLOAD);
        String shopProof = upload(manager, EVIDENCE);
        staff("crosscw", f.projectId, otherShop(), APPROVE);
        for (String finance : List.of(user("crosscw"), user("cw"), user("mgr"))) {
            refused(correct(manager, shopTxn, body(rightPhone, List.of(shopProof), finance)), 400, "VALIDATION_FAILED");
        }
        assertThat(requests(txn) + requests(shopTxn)).isZero();

        List<String> limits = new ArrayList<>();
        ok(read(top, "/api/v1/platform/approval-deadlines")).forEach(row -> {
            if ("customer.stored_value.counter_topup_correction".equals(row.path("action_type").asText())) {
                limits.add(row.path("money").asBoolean() + ":" + row.path("factory_working_days").asInt());
            }
        });
        assertThat(limits).containsExactly("true:1");
    }

    /** R4 凭据：缺、别的业务类型、别家商户传的、没有真实上传的都不收；通用卡凭据只有发起人、本单审批人、最高权限和管得到该综合体的储值办理人能看。 */
    @Test
    void theReceiptIsCheckedOnSubmitAndOnlyItsOwnPeopleCanOpenIt() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "cash");
        depart("desk");
        RequestPostProcessor shopper = staff("shopper", f.projectId, f.merchantId, UPLOAD, LOOK, TOPUP);
        String proof = upload(boss, EVIDENCE);
        refused(correct(boss, txn, body(rightPhone, List.of(), user("cw"))), 400, "VALIDATION_FAILED");
        refused(correct(boss, txn, rightPhone, upload(shopper, EVIDENCE)), 400, "VALIDATION_FAILED");
        refused(correct(boss, txn, rightPhone, upload(boss, "manual_backfill")), 400, "VALIDATION_FAILED");
        assertThat(correct(boss, txn, rightPhone, "att_none").getStatus()).isEqualTo(400);
        refused(send(boss, "/api/v1/evidence/attachments/upload-intents", Map.of("idempotency_key", key(), "file_name", "收款凭据.png",
                "content_type", "image/png", "business_type", EVIDENCE)), 400, "REAL_UPLOAD_REQUIRED");
        assertThat(requests(txn)).isZero();
        assertThat(read(top, file(proof)).getStatus()).as("还没提交申请").isEqualTo(403);

        ok(correct(boss, txn, rightPhone, proof));
        String far = "project_svfix_far_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '更正外综合体', 'active', now(), now())", far);
        for (RequestPostProcessor who : List.of(boss, top, cw, web.master(), staff("near", f.projectId, null, LOOK, TOPUP))) {
            assertThat(read(who, file(proof)).getStatus()).isEqualTo(200);
        }
        for (RequestPostProcessor who : List.of(staff("far", far, null, LOOK, TOPUP), staff("plain", f.projectId, null, LOOK), shopper)) {
            assertThat(read(who, file(proof)).getStatus()).isEqualTo(403);
        }
    }

    /** R5 清单：直接上级只看到已无法办理的直接下属办的，不含在岗的、隔级的、外店的；最高权限只看到通用卡；不能更正的带原因；撤回后可以重新发起。 */
    @Test
    void candidatesListOnlyTopupsOfUnavailableDirectReports() throws Exception {
        String txn = topup(desk, f.projectId, 30_000, "pos");
        RequestPostProcessor working = staff("working", f.projectId, null, TOPUP);
        profile("working", null, "服务台乙");
        superior("working", "boss");
        String inService = topup(working, f.projectId, 1_000, "cash");
        RequestPostProcessor junior = staff("junior", f.projectId, null, TOPUP);
        profile("junior", null, "服务台丙");
        superior("junior", "working");
        String skipLevel = topup(junior, f.projectId, 2_000, "cash");
        String shopTxn = topup(shop(), null, 20_000, "cash");
        depart("desk");
        depart("junior");
        depart("shop");

        JsonNode rows = candidates(boss, "");
        assertThat(ids(rows)).containsExactly(txn);
        JsonNode row = rows.get(0);
        assertThat(row.path("cashier_name").asText()).isEqualTo("服务台甲（" + user("desk") + "）");
        assertThat(row.path("masked_phone").asText()).isEqualTo(mask(f.phone));
        assertThat(row.path("card_scope").asText() + row.path("payment_method").asText() + row.path("principal_cent").asLong()).isEqualTo("generalpos30000");
        assertThat(row.path("correctable").asBoolean()).isTrue();
        assertThat(ids(candidates(staff("mgr", f.projectId, f.merchantId, TOPUP), ""))).containsExactly(shopTxn);
        assertThat(ids(candidates(web.master(), ""))).contains(txn, skipLevel).doesNotContain(inService, shopTxn);
        String today = java.time.LocalDate.now(com.complex.platform.common.LocalZone.ID).toString();
        String tomorrow = java.time.LocalDate.parse(today).plusDays(1).toString();
        assertThat(ids(candidates(boss, "?from=" + today + "&to=" + today))).containsExactly(txn);
        assertThat(ids(candidates(boss, "?from=" + tomorrow))).isEmpty();

        String proof = upload(boss, EVIDENCE);
        String id = ok(correct(boss, txn, rightPhone, proof)).path("id").asText();
        JsonNode pending = candidates(boss, "").get(0);
        assertThat(pending.path("correctable").asBoolean()).isFalse();
        assertThat(pending.path("correct_blocked_reason").asText()).isEqualTo("这笔柜台充值已有待审批的撤销或更正申请");
        assertThat(pending.path("reversal_request_id").asText() + pending.path("reversal_request_status").asText() + pending.path("mine").asBoolean())
                .isEqualTo(id + "pending_approvaltrue");
        ok(send(boss, BASE + "/counter-topup-reversal-requests/" + id + "/withdraw", Map.of("idempotency_key", key())));
        assertThat(state(id)).isEqualTo("withdrawn");
        String again = ok(correct(boss, txn, rightPhone, proof)).path("id").asText();
        ok(decide(top, reviewOf(again), "rejected"));
        assertThat(candidates(boss, "").get(0).path("reject_comment").asText()).isEqualTo("核对属实");

        storedValue.consumeInternal(f.customerId, f.projectId, null, 1_000L, "到店消费", "svfix-cand-" + s);
        JsonNode used = candidates(boss, "").get(0);
        assertThat(used.path("correctable").asBoolean() + used.path("correct_blocked_reason").asText()).isEqualTo("false这笔钱已经用掉，只能走退卡");
    }

    // ---------- 造数 ----------

    /** 本店收银 shop → 店长 mgr → 店主 owner，本店财务 shopcw；返回收银。 */
    private RequestPostProcessor shop() throws Exception {
        jdbc.update("INSERT INTO stored_value_merchant_refund_rules (merchant_id, card_issuance_enabled) VALUES (?, TRUE)", f.merchantId);
        RequestPostProcessor shop = staff("shop", f.projectId, f.merchantId, TOPUP);
        profile("shop", f.merchantId, "本店收银");
        staff("mgr", f.projectId, f.merchantId, TOPUP, APPROVE, VIEW, UPLOAD, LOOK);
        staff("owner", f.projectId, f.merchantId, APPROVE, VIEW, LOOK);
        staff("shopcw", f.projectId, f.merchantId, APPROVE, VIEW);
        superior("shop", "mgr");
        superior("mgr", "owner");
        return shop;
    }

    private String otherShop() {
        String id = "merchant_svfix_" + seq.incrementAndGet() + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '更正外店', 'amusement', 'active', now(), now(), ?)", id, f.projectId);
        return id;
    }

    private RequestPostProcessor staff(String tag, String projectId, String merchantId, String... permissions) throws Exception {
        return web.staff(user(tag), "staff", projectId, merchantId, permissions);
    }

    private String user(String tag) {
        return "usr_svfix_" + tag + "_" + s;
    }

    private void superior(String tag, String superiorTag) {
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", user(tag), user(superiorTag));
    }

    private void profile(String tag, String merchantId, String name) {
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, employment_status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())", "pro_" + tag + "_" + s, f.projectId, merchantId, user(tag), name);
    }

    private void depart(String tag) {
        assertThat(jdbc.update("UPDATE staff_profiles SET employment_status = 'departed' WHERE user_id = ?", user(tag))).isEqualTo(1);
    }

    private void bonus(String kind, String projectId, String merchantId, int bps) {
        Instant effective = Instant.now().minusSeconds(600);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id, kind, project_id, merchant_id, version, payload, effective_at, status, created_by,"
                        + " created_at, approved_at) VALUES (?, ?, ?, ?, 'V0.01', ?::jsonb, ?, 'approved', 'test', now(), ?)",
                "trcv_svfix_" + seq.incrementAndGet() + "_" + s, kind, projectId, merchantId,
                "{\"fixedValue\":" + bps + ",\"minimumValue\":0,\"maximumValue\":10000}", Timestamp.from(effective), Timestamp.from(effective.minusSeconds(60)));
    }

    // ---------- 请求 ----------

    private String topup(RequestPostProcessor who, String projectId, long amountCent, String method) throws Exception {
        return topup(who, projectId, amountCent, method, f.phone);
    }

    private String topup(RequestPostProcessor who, String projectId, long amountCent, String method, String phone) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key(), "phone", phone, "amount_cent", amountCent, "payment_method", method));
        if ("pos".equals(method)) {
            body.put("pos_transaction_no", "POS-" + s);
        }
        if (projectId != null) {
            body.put("project_id", projectId);
        }
        return ok(send(who, BASE + "/counter-topup", body)).path("id").asText();
    }

    private MockHttpServletResponse reverse(String txn) throws Exception {
        return send(desk, BASE + "/counter-topups/" + txn + "/reversal-requests", Map.of("idempotency_key", key(), "reason", "手机号录错"));
    }

    /** 通用卡默认写法：财务复核人 cw。 */
    private MockHttpServletResponse correct(RequestPostProcessor who, String txn, String phone, String proof) throws Exception {
        return correct(who, txn, body(phone, List.of(proof), user("cw")));
    }

    private MockHttpServletResponse correct(RequestPostProcessor who, String txn, Map<String, Object> body) throws Exception {
        return send(who, BASE + "/counter-topups/" + txn + "/correction-requests", body);
    }

    private Map<String, Object> body(String phone, List<String> proofs, String finance) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key());
        body.put("correct_phone", phone);
        body.put("reason", "收银把手机号录错了");
        body.put("evidence_attachment_ids", proofs);
        body.put("finance_reviewer_id", finance);
        return body;
    }

    private MockHttpServletResponse decide(RequestPostProcessor who, String review, String decision) throws Exception {
        return send(who, REVIEW + review + "/approve", Map.of("decision", decision, "comment", "核对属实", "idempotency_key", key()));
    }

    private JsonNode candidates(RequestPostProcessor who, String query) throws Exception {
        return ok(read(who, BASE + "/counter-topup-corrections/candidates" + query)).path("items");
    }

    private static List<String> ids(JsonNode rows) {
        List<String> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.path("txn_id").asText()));
        return ids;
    }

    private String upload(RequestPostProcessor who, String businessType) throws Exception {
        return ok(mvc.perform(multipart("/api/v1/evidence/attachments/upload").file(new MockMultipartFile("file", "收款凭据.png", "image/png", PNG))
                .param("business_type", businessType).with(who)).andReturn().getResponse()).path("id").asText();
    }

    private static String file(String attachmentId) {
        return "/api/v1/evidence/attachments/" + attachmentId + "/file";
    }

    private List<String> audits(RequestPostProcessor who, String businessId) throws Exception {
        List<String> names = new ArrayList<>();
        ok(read(who, "/api/v1/audit/operation-events?size=200&business_id=" + businessId)).path("items").forEach(row -> names.add(row.path("event_name").asText()));
        return names;
    }

    private MockHttpServletResponse read(RequestPostProcessor who, String url) throws Exception {
        return mvc.perform(get(url).with(who)).andReturn().getResponse();
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String url, Map<String, Object> body) throws Exception {
        return mvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void refused(MockHttpServletResponse response, int status, String code) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = json.readTree(text);
        String actual = node.path("detail_code").asText(node.path("code").asText());
        assertThat(response.getStatus() + ":" + actual).as(text).isEqualTo(status + ":" + code);
    }

    private String key() {
        return "svfix-" + seq.incrementAndGet() + "-" + s;
    }

    // ---------- 查库 ----------

    private static String mask(String phone) {
        return phone.substring(0, 3) + "****" + phone.substring(7);
    }

    private String card(String accountId) {
        return jdbc.queryForObject("SELECT principal_cent || '/' || bonus_cent || '/' || status FROM customer_stored_value_accounts WHERE id = ?", String.class,
                accountId);
    }

    private String accountOf(String txn) {
        return jdbc.queryForObject("SELECT account_id FROM customer_stored_value_transactions WHERE id = ?", String.class, txn);
    }

    private List<String> flows(String accountId) {
        return jdbc.queryForList("SELECT concat_ws(':', txn_type, amount_cent, principal_cent, bonus_cent, balance_after_cent, reason)"
                + " FROM customer_stored_value_transactions WHERE account_id = ? ORDER BY created_at, id", String.class, accountId);
    }

    private String batch(String txn) {
        return jdbc.queryForObject("SELECT concat_ws(':', account_id, customer_id, principal_cent, remaining_principal_cent, payment_channel)"
                + " FROM stored_value_topup_batches WHERE id = ?", String.class, txn);
    }

    private String prepaid(String txn) {
        return jdbc.queryForObject("SELECT count(*) || ':' || COALESCE(sum(amount_cent), 0) || ':' || COALESCE(string_agg(status, ','), '')"
                + " FROM ar_ap_items WHERE source_type = 'stored_value_topup' AND source_id = ?", String.class, txn);
    }

    private int requests(String txn) {
        return jdbc.queryForObject("SELECT count(*) FROM stored_value_counter_topup_reversal_requests WHERE txn_id = ?", Integer.class, txn);
    }

    private String state(String requestId) {
        return jdbc.queryForObject("SELECT status FROM stored_value_counter_topup_reversal_requests WHERE id = ?", String.class, requestId);
    }

    private String reviewOf(String requestId) {
        return jdbc.queryForObject("SELECT review_id FROM stored_value_counter_topup_reversal_requests WHERE id = ?", String.class, requestId);
    }

    private List<String> nodes(String review) {
        return jdbc.queryForList("SELECT line_code || ':' || approver_id || ':' || status FROM supervisor_review_nodes WHERE review_id = ? ORDER BY line_code, seq",
                String.class, review);
    }

    private int events(String eventName, String requestId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND metadata->>'request_id' = ?", Integer.class, eventName, requestId);
    }
}
