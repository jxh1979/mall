package com.complex.platform.customer;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.support.TestSecurityActors;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CT 段第 424 条，第十八批裁决 105 A4（J424-111＋J424-133 操作员选「主管批准撤销该笔」：「办理人填理由、本店主管（直接上级）批准后撤销该笔：
 * 本金与赠送金一并扣回，钱当面退还，留痕；这笔钱已经用掉的不能撤，只能走退卡。与你定的「登记错了主管可以修改」「重要动作填理由、直接上级批准」同类。
 * 办理时不要客人验证码。」；规矩 48；第十八批裁决 71、79；PGM:529）：柜台开卡充值录错撤销。真库、真实接口、真实授权链、蛇形键。
 *
 * <p>夹具随测试事务回滚：综合体通用卡由服务台员工「desk」办理（直接上级「boss」），商户卡由本商户收银「shop」办理（直接上级店长「mgr」）。
 * 撤销短信在提交后才发，放在不开测试事务的 StoredValueCounterTopupNotificationIntegrationTests。修复前没有撤销接口：状态断言红（R11 为清单断言红）。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class StoredValueCounterTopupReversalJdbcIntegrationTests {

    private static final String TOPUP = "customer.stored_value.topup";
    private static final String APPROVE = "governance.supervisor_review.approve";
    private static final String VIEW = "governance.supervisor_review.view";
    private static final String OBJECT = "stored_value_counter_topup_reversal_request";
    private static final String USED = "这笔钱已经用掉，只能走退卡";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private AnalyticsRepository analytics;
    @Autowired private CustomerService customerService;

    private CustomerTicketPaymentFixture f;
    private StaffRequestFixture staffs;
    private String s;
    private RequestPostProcessor desk;
    private RequestPostProcessor deskBoss;
    private RequestPostProcessor shop;
    private RequestPostProcessor shopManager;

    @BeforeEach
    void seed() {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        staffs = new StaffRequestFixture(jdbc);
        s = f.suffix;
        desk = account("desk", f.projectId, null, TOPUP);
        deskBoss = account("boss", f.projectId, null, APPROVE, VIEW);
        superior("desk", "boss");
        shop = account("shop", f.projectId, f.merchantId, TOPUP);
        shopManager = account("mgr", f.projectId, f.merchantId, APPROVE, VIEW);
        superior("shop", "mgr");
        jdbc.update("INSERT INTO stored_value_merchant_refund_rules (merchant_id, card_issuance_enabled) VALUES (?, TRUE)", f.merchantId);
    }

    /**
     * R1 通用卡：收款人申请进直接上级复核，批准前卡不动；上级带意见批准后本金、赠送金各扣回该笔，记 adjust 冲正流水（原因「柜台充值撤销」），本笔批次余量减本金，
     * 该笔预收记一条回指原预收行的冲正行（金额为负、状态 reversed、不挂补录工单）；申请记审批人，申请与执行各留痕一条。
     */
    @Test
    void generalCardReversalApprovedBySuperiorTakesBackMoneyAndPrepayment() throws Exception {
        generalBonus(f.projectId, 1000);
        String txn = topup(desk, "r1", f.projectId, 10000, "cash", null);
        String prepaid = jdbc.queryForObject("SELECT prepaid_item_id FROM stored_value_counter_topups WHERE txn_id = ?", String.class, txn);
        String id = read(reversal(desk, txn, "r1", "金额录错").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.txn_id").value(txn))
                .andExpect(jsonPath("$.data.account_id").value(f.accountId))
                .andExpect(jsonPath("$.data.project_id").value(f.projectId))
                .andExpect(jsonPath("$.data.merchant_id").value(nullValue()))
                .andExpect(jsonPath("$.data.principal_cent").value(10000))
                .andExpect(jsonPath("$.data.bonus_cent").value(1000))
                .andExpect(jsonPath("$.data.reason").value("金额录错"))
                .andExpect(jsonPath("$.data.requested_by").value(user("desk")))
                .andExpect(jsonPath("$.data.review_id").isNotEmpty()), "$.data.id");
        assertThat(card(f.accountId)).isEqualTo("10000/1000");

        approve(deskBoss, review(id), "approved", "核对属实").andExpect(status().isOk());

        assertThat(card(f.accountId)).isEqualTo("0/0");
        assertThat(jdbc.queryForMap("SELECT amount_cent, principal_cent, bonus_cent, balance_after_cent, reason FROM customer_stored_value_transactions"
                + " WHERE account_id = ? AND txn_type = 'adjust'", f.accountId))
                .containsEntry("amount_cent", -11000L).containsEntry("principal_cent", -10000L).containsEntry("bonus_cent", -1000L)
                .containsEntry("balance_after_cent", 0L).containsEntry("reason", "柜台充值撤销");
        assertThat(jdbc.queryForObject("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE id = ?", Long.class, txn)).isZero();
        Map<String, Object> reversed = jdbc.queryForMap("SELECT source_type, source_id, project_id, amount_cent, paid_amount_cent, unpaid_amount_cent,"
                + " status, adjustment_id FROM ar_ap_items WHERE origin_item_id = ?", prepaid);
        assertThat(reversed).containsEntry("source_type", "stored_value_topup").containsEntry("source_id", txn).containsEntry("project_id", f.projectId)
                .containsEntry("amount_cent", -10000L).containsEntry("paid_amount_cent", -10000L).containsEntry("unpaid_amount_cent", 0L)
                .containsEntry("status", "reversed");
        assertThat(reversed.get("adjustment_id")).isNull();
        assertThat(column("status", id)).isEqualTo("approved");
        assertThat(column("decided_by", id)).isEqualTo(user("boss"));
        assertThat(events("stored_value.counter_topup_reversal_requested", f.accountId, id)).isEqualTo(1);
        assertThat(events("stored_value.counter_topup_reversed", f.accountId, id)).isEqualTo(1);
    }

    /** R2 商户卡：同一流程，本店店长批准后余额回退；不碰平台台账（无预收、无冲正行）。第 467 条 467-R2：商户卡也有批次，只扣回本笔批次、另一笔不动。 */
    @Test
    void merchantCardReversalRestoresBalanceWithoutPlatformLedger() throws Exception {
        String txn = topup(shop, "r2", null, 5000, "pos", "POS-R2");
        String other = topup(shop, "r2b", null, 3000, "cash", null);
        String account = accountOf(txn);
        String id = read(reversal(shop, txn, "r2", "收款方式录错").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.merchant_id").value(f.merchantId))
                .andExpect(jsonPath("$.data.project_id").value(nullValue())), "$.data.id");

        approve(shopManager, review(id), "approved", "同意撤销").andExpect(status().isOk());

        assertThat(card(account)).isEqualTo("3000/0");
        assertThat(column("status", id)).isEqualTo("approved");
        assertThat(column("decided_by", id)).isEqualTo(user("mgr"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_id = ?", Integer.class, txn)).isZero();
        assertThat(jdbc.queryForMap("SELECT id, remaining_principal_cent FROM stored_value_topup_batches WHERE account_id = ?"
                + " AND remaining_principal_cent > 0", account)).containsEntry("id", other).containsEntry("remaining_principal_cent", 3000L);
    }

    /**
     * R3「这笔钱已经用掉的不能撤，只能走退卡」：消费后卡上本金少于该笔本金——本人清单该笔不可撤；已在审的申请批准时再核一次，409 STORED_VALUE_COUNTER_TOPUP_USED、
     * 余额与批次不变、申请仍待审，留执行失败痕；新申请 409 同句。
     */
    @Test
    void usedMoneyCannotBeReversed() throws Exception {
        String first = topup(desk, "r3a", f.projectId, 4000, "cash", null);
        String second = topup(desk, "r3b", f.projectId, 4000, "cash", null);
        String id = read(reversal(desk, first, "r3a", "录重了").andExpect(status().isOk()), "$.data.id");
        f.payWithStoredValue(f.createOrderId(1), null).andExpect(status().isOk());
        assertThat(card(f.accountId)).isEqualTo("3000/0");

        String mine = mine(desk);
        assertThat(JsonPath.<List<Object>>read(mine, "$.data.items[?(@.txn_id == '" + first + "')].reversible")).containsExactly(false);
        assertThat(JsonPath.<List<Object>>read(mine, "$.data.items[?(@.txn_id == '" + second + "')].reversible")).containsExactly(false);
        assertThat(JsonPath.<List<Object>>read(mine, "$.data.items[?(@.txn_id == '" + first + "')].reversal_request_status"))
                .containsExactly("pending_approval");
        long batch = remaining(first);

        approve(deskBoss, review(id), "approved", "同意").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_USED"))
                .andExpect(jsonPath("$.message").value(USED));
        assertThat(card(f.accountId)).isEqualTo("3000/0");
        assertThat(remaining(first)).isEqualTo(batch);
        assertThat(column("status", id)).isEqualTo("pending_approval");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'stored_value.counter_topup_reversal_failed'"
                + " AND business_id = ? AND event_result = 'failure'", Integer.class, f.accountId)).isEqualTo(1);

        reversal(desk, second, "r3b", "录重了").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_USED"))
                .andExpect(jsonPath("$.message").value(USED));
    }

    /** R4 只认本人办理的；同一笔同时只能有一个待审申请；已撤销的不能再撤。 */
    @Test
    void onlyCashierMayRequestOncePendingAndOnceReversed() throws Exception {
        String txn = topup(desk, "r4", f.projectId, 3000, "cash", null);
        String id = read(reversal(desk, txn, "r4a", "录错").andExpect(status().isOk()), "$.data.id");
        reversal(desk, txn, "r4b", "录错").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_REVERSAL_PENDING"));
        approve(deskBoss, review(id), "approved", "同意").andExpect(status().isOk());
        reversal(desk, txn, "r4c", "录错").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_REVERSED"));
        reversal(account("other", f.projectId, null, TOPUP), txn, "r4d", "录错").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("没有你办理的这笔柜台充值"));
    }

    /** R5 规矩 48：申请人本人撤回待审申请，复核单一并撤掉、不再在上级待审清单里；他人撤回 404；撤回后不能再撤回。 */
    @Test
    void requesterWithdrawsPendingAndReviewIsCancelled() throws Exception {
        String txn = topup(desk, "r5", f.projectId, 3000, "cash", null);
        String id = read(reversal(desk, txn, "r5", "录错").andExpect(status().isOk()), "$.data.id");
        String review = review(id);
        assertThat(pendingReviews(deskBoss)).contains(review);

        withdraw(account("other", f.projectId, null, TOPUP), id, "w1").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_REVERSAL_NOT_FOUND"));
        withdraw(desk, id, "w2").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"));

        assertThat(pendingReviews(deskBoss)).doesNotContain(review);
        // 第十八批 DJ 段控制席判定改动 2（ENUM:282 已驳回与提交人自行撤回分开）：撤回的复核单记已撤回，不记已驳回。
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .isEqualTo("withdrawn");
        assertThat(card(f.accountId)).isEqualTo("3000/0");
        assertThat(events("stored_value.counter_topup_reversal_withdrawn", f.accountId, id)).isEqualTo(1);
        withdraw(desk, id, "w3").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_REVERSAL_NOT_PENDING"));
    }

    /** R6 主管驳回须填意见；驳回后卡不动，本人清单显示已驳回与驳回意见，可以重新申请。 */
    @Test
    void supervisorRejectsWithCommentAndRequesterMayResubmit() throws Exception {
        String txn = topup(desk, "r6", f.projectId, 3000, "cash", null);
        String id = read(reversal(desk, txn, "r6a", "录错").andExpect(status().isOk()), "$.data.id");
        approve(deskBoss, review(id), "rejected", null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("该策略要求填写审批意见"));
        approve(deskBoss, review(id), "rejected", "金额没录错，不撤").andExpect(status().isOk());

        assertThat(column("status", id)).isEqualTo("rejected");
        assertThat(card(f.accountId)).isEqualTo("3000/0");
        assertThat(events("stored_value.counter_topup_reversal_rejected", f.accountId, id)).isEqualTo(1);
        String mine = mine(desk);
        assertThat(JsonPath.<List<Object>>read(mine, "$.data.items[?(@.txn_id == '" + txn + "')].reversal_request_id")).containsExactly(id);
        assertThat(JsonPath.<List<Object>>read(mine, "$.data.items[?(@.txn_id == '" + txn + "')].reversal_request_status")).containsExactly("rejected");
        assertThat(JsonPath.<List<Object>>read(mine, "$.data.items[?(@.txn_id == '" + txn + "')].reject_comment"))
                .containsExactly("金额没录错，不撤");
        assertThat(JsonPath.<List<Object>>read(mine, "$.data.items[?(@.txn_id == '" + txn + "')].reversible")).containsExactly(true);

        reversal(desk, txn, "r6b", "确实录错").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_approval"));
    }

    /** R7 第十八批裁决 71：最高权限本人办的通用卡，本人申请即撤销，不建复核单，留痕标明本人发起。 */
    @Test
    void masterSelfRequestTakesEffectImmediately() throws Exception {
        String txn = topup(master(), "r7", f.projectId, 2000, "cash", null);
        String id = read(reversal(master(), txn, "r7", "录错").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved"))
                .andExpect(jsonPath("$.data.review_id").value(nullValue()))
                .andExpect(jsonPath("$.data.decided_by").value(SessionIssuer.MASTER_USER_ID)), "$.data.id");
        assertThat(card(f.accountId)).isEqualTo("0/0");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = ? AND object_id = ?", Integer.class,
                OBJECT, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'stored_value.counter_topup_reversed' AND business_id = ?"
                + " AND metadata->>'request_id' = ? AND metadata->>'master_self_initiated' = 'true'", Integer.class, f.accountId, id)).isEqualTo(1);
    }

    /**
     * R8 第十八批裁决 79、105 A2「也看不到」：商户卡的撤销复核单对平台管理员与最高权限——待审清单不列、按编号读 403、操作日志查不到该单与撤销留痕、
     * 平台看板待复核明细与计数都不含；本店店长、本商户审计员照常看得到。修复前平台管理员待审清单列全部：断言红。
     */
    @Test
    void merchantCardReversalHiddenFromPlatform() throws Exception {
        RequestPostProcessor platformAdmin = staffs.staff(user("pf"), "platform_admin", null, null, VIEW, APPROVE, "audit.operation_log.view",
                "analytics.dashboard.view");
        String txn = topup(shop, "r8", null, 3000, "cash", null);
        String account = accountOf(txn);
        String summaryBefore = pendingSummary(platformAdmin);
        java.math.BigDecimal etlBefore = analytics.countPendingReview();
        String id = read(reversal(shop, txn, "r8", "录错").andExpect(status().isOk()), "$.data.id");
        String review = review(id);

        assertThat(pendingReviews(shopManager)).contains(review);
        assertThat(pendingReviews(platformAdmin)).doesNotContain(review);
        assertThat(pendingReviews(master())).doesNotContain(review);
        RequestPostProcessor shopAuditor = account("saud", f.projectId, f.merchantId, "audit.operation_log.view");
        assertThat(auditEvents(shopAuditor, review)).contains("governance.supervisor_review.evaluated");
        assertThat(auditEvents(shopAuditor, account)).contains("stored_value.counter_topup_reversal_requested");
        for (RequestPostProcessor platform : List.of(platformAdmin, master())) {
            assertThat(auditEvents(platform, review)).isEmpty();
            assertThat(auditEvents(platform, account)).isEmpty();
        }
        String detail = mockMvc.perform(get("/api/v1/analytics/metric-detail").param("metric", "risk.pending_review").param("size", "100")
                .with(platformAdmin)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<List<String>>read(detail, "$.data.rows[*].id")).doesNotContain(review);
        assertThat(JsonPath.<Object>read(detail, "$.data.summary_value").toString()).isEqualTo(summaryBefore);
        assertThat(analytics.countPendingReview()).isEqualByComparingTo(etlBefore);
        for (RequestPostProcessor platform : List.of(platformAdmin, master())) {
            mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(platform)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_SCOPE_FORBIDDEN"));
        }
    }

    /** R9 通用卡的撤销复核单照项目范围：本综合体持查看码的员工看得到，别的综合体的看不到。 */
    @Test
    void generalCardReversalVisibleByProject() throws Exception {
        String txn = topup(desk, "r9", f.projectId, 3000, "cash", null);
        String review = review(read(reversal(desk, txn, "r9", "录错").andExpect(status().isOk()), "$.data.id"));
        String far = "project_svctr_far_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '撤销外综合体', 'active', now(), now())",
                far);
        RequestPostProcessor near = account("near", f.projectId, null, VIEW);
        RequestPostProcessor farViewer = account("far", far, null, VIEW);
        assertThat(pendingReviews(near)).contains(review);
        assertThat(pendingReviews(farViewer)).doesNotContain(review);
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(near)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(farViewer)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_SCOPE_FORBIDDEN"));
    }

    /** R10 没有直接上级的商户账号（老板）本人办的错笔：409，不建申请、不建无人可批的复核单。 */
    @Test
    void requesterWithoutSuperiorIsRejectedWithoutReview() throws Exception {
        RequestPostProcessor owner = account("owner", f.projectId, f.merchantId, TOPUP);
        String txn = topup(owner, "r10", null, 3000, "cash", null);
        reversal(owner, txn, "r10", "录错").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_REVERSAL_NO_APPROVER"))
                .andExpect(jsonPath("$.message").value("你没有直接上级，撤销申请无人审批"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_value_counter_topup_reversal_requests WHERE txn_id = ?", Integer.class, txn))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = ? AND initiated_by = ?", Integer.class,
                OBJECT, user("owner"))).isZero();
    }

    /** R11 PGM:529：柜台充值撤销进审批时限清单，按涉钱出厂 1 个工作日。修复前清单无此类型：断言红。 */
    @Test
    void reversalIsMoneyApprovalTypeInDeadlineList() throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/platform/approval-deadlines").with(deskBoss))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data[?(@.action_type == 'customer.stored_value.counter_topup_reversal')]");
        assertThat(rows).singleElement().satisfies(row ->
                assertThat(row).containsEntry("money", true).containsEntry("factory_working_days", 1));
    }

    /**
     * R12 第十八批 EC 段第 467 条 467-R3：账户关闭把商户卡未退本金登记成待退事项，柜台退卡按登记额一次付清，这时再撤其中一笔就会多付——关闭前提交的撤销申请
     * 批准时 409、新申请 409，本人清单该卡各笔都不可撤，卡上本金与登记额不变。修复前撤销成功（批准 200）：断言红。
     */
    @Test
    void topupsOnAClosedAccountWaitingForRefundCannotBeReversed() throws Exception {
        String first = topup(shop, "r12a", null, 5000, "cash", null);
        String second = topup(shop, "r12b", null, 5000, "cash", null);
        String account = accountOf(second);
        String id = read(reversal(shop, second, "r12b", "录重了").andExpect(status().isOk()), "$.data.id");
        TestSecurityActors.asMasterAuthority();
        customerService.blacklistCustomer(f.customerId, "查实将票借给他人使用");
        TestSecurityActors.clear();
        assertThat(card(account)).isEqualTo("10000/0");

        assertThat(JsonPath.<List<Object>>read(mine(shop), "$.data.items[?(@.account_id == '" + account + "')].reversible"))
                .containsExactly(false, false);
        approve(shopManager, review(id), "approved", "同意").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_USED"));
        reversal(shop, first, "r12a", "录重了").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_COUNTER_TOPUP_USED"));

        assertThat(column("status", id)).isEqualTo("pending_approval");
        assertThat(card(account)).isEqualTo("10000/0");
        assertThat(jdbc.queryForMap("SELECT refund_amount_cent, status FROM finance_refunds WHERE target_id = ?", account))
                .containsEntry("refund_amount_cent", 10000L).containsEntry("status", "requested");
    }

    // ---------- 夹具与请求 ----------

    private String topup(RequestPostProcessor who, String tag, String projectId, long amountCent, String method, String posNo) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "svctr-topup-" + tag + "-" + s);
        body.put("phone", f.phone);
        body.put("amount_cent", amountCent);
        body.put("payment_method", method);
        if (posNo != null) {
            body.put("pos_transaction_no", posNo);
        }
        if (projectId != null) {
            body.put("project_id", projectId);
        }
        return read(send(who, "/api/v1/loyalty/stored-value/counter-topup", body).andExpect(status().isOk()), "$.data.id");
    }

    private ResultActions reversal(RequestPostProcessor who, String txn, String tag, String reason) throws Exception {
        return send(who, "/api/v1/loyalty/stored-value/counter-topups/" + txn + "/reversal-requests",
                Map.of("idempotency_key", "svctr-req-" + tag + "-" + s, "reason", reason));
    }

    private ResultActions withdraw(RequestPostProcessor who, String requestId, String tag) throws Exception {
        return send(who, "/api/v1/loyalty/stored-value/counter-topup-reversal-requests/" + requestId + "/withdraw",
                Map.of("idempotency_key", "svctr-wd-" + tag + "-" + s));
    }

    private ResultActions approve(RequestPostProcessor who, String review, String decision, String comment) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("idempotency_key", "svctr-ap-" + UUID.randomUUID());
        if (comment != null) {
            body.put("comment", comment);
        }
        return send(who, "/api/v1/platform/supervisor-review/" + review + "/approve", body);
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String mine(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get("/api/v1/loyalty/stored-value/counter-topups/mine").with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private List<String> pendingReviews(RequestPostProcessor who) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*].decision.review_id");
    }

    private List<String> auditEvents(RequestPostProcessor who, String businessId) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/audit/operation-events").param("business_id", businessId).param("size", "200")
                .with(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*].event_name");
    }

    private String pendingSummary(RequestPostProcessor who) throws Exception {
        String detail = mockMvc.perform(get("/api/v1/analytics/metric-detail").param("metric", "risk.pending_review").param("size", "1")
                .with(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.<Object>read(detail, "$.data.summary_value").toString();
    }

    private static String read(ResultActions result, String path) throws Exception {
        return CustomerTicketPaymentFixture.read(result, path);
    }

    private String review(String requestId) {
        return column("review_id", requestId);
    }

    private String column(String name, String requestId) {
        return jdbc.queryForObject("SELECT " + name + " FROM stored_value_counter_topup_reversal_requests WHERE id = ?", String.class, requestId);
    }

    private int events(String eventName, String accountId, String requestId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND business_id = ? AND metadata->>'request_id' = ?",
                Integer.class, eventName, accountId, requestId);
    }

    private String card(String accountId) {
        return jdbc.queryForObject("SELECT principal_cent || '/' || bonus_cent FROM customer_stored_value_accounts WHERE id = ?", String.class, accountId);
    }

    private String accountOf(String txn) {
        return jdbc.queryForObject("SELECT account_id FROM customer_stored_value_transactions WHERE id = ?", String.class, txn);
    }

    private long remaining(String batchId) {
        return jdbc.queryForObject("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE id = ?", Long.class, batchId);
    }

    private RequestPostProcessor account(String tag, String projectId, String merchantId, String... permissions) {
        return staffs.staff(user(tag), "staff", projectId, merchantId, permissions);
    }

    private void superior(String tag, String superiorTag) {
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", user(tag), user(superiorTag));
    }

    private String user(String tag) {
        return "usr_svctr_" + tag + "_" + s;
    }

    /** 综合体通用卡赠送比例（stored_value_bonus，已审批、已生效），同 StoredValueCounterTopupGeneralCardJdbcIntegrationTests。 */
    private void generalBonus(String projectId, int bps) {
        Instant effective = Instant.now().minusSeconds(600);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id, kind, project_id, merchant_id, version, payload, effective_at, status,"
                        + " created_by, created_at, approved_at) VALUES (?, 'stored_value_bonus', ?, NULL, 'V0.01', ?::jsonb, ?, 'approved', 'test', now(), ?)",
                "trcv_svctr_" + s, projectId, "{\"fixedValue\":" + bps + ",\"minimumValue\":0,\"maximumValue\":10000}",
                java.sql.Timestamp.from(effective), java.sql.Timestamp.from(effective.minusSeconds(60)));
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
