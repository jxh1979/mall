package com.complex.platform.customer;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CT 段第 424 条（客人与商户都没有开新储值卡的入口）。
 * <ul>
 *   <li>424-R3（第十八批裁决 79，BSM:833「商户级卡的发行、充值、余额与退款完全由发卡商户自行办理，不经平台」「商户卡仍由发卡商户直接收款和退款」
 *       「充值必须支付成功才入账、不凭空加余额」；BSM:1066、ENUM:107「现金（记收款人）、POS（记流水号+收款人）」；ENUM:86「须在客人充值之前告知」
 *       「每笔充值一样拆为本金与赠送金两段分别记账」；BSM:1630、BSM:1876、第十八批裁决 31；PGM:303）：发卡商户柜台开卡充值与充值前规则读取。</li>
 *   <li>第十八批裁决 105 A1（J424-08「付成功才开卡」）：名下没有卡的客人发起充值只建支付意向、不开卡，支付成功入账时才开卡。</li>
 *   <li>第十八批裁决 105 A3（J424-129「服务台可办」）：不挂商户的账号办综合体通用卡，须带所选综合体（通用卡各项见 StoredValueCounterTopupGeneralCardJdbcIntegrationTests）；
 *       推出项 D3（规矩 19、规矩 40）储值台账逐笔显示收款人与 POS 流水号；D5（规矩 37）权限码中文名与实际一致。</li>
 * </ul>
 * 真库、真实接口、真实授权链、蛇形键；本类开测试事务、结束回滚，被拒的请求放在各用例最后（被拒的请求把测试事务标成只能回滚）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class StoredValueCounterTopupJdbcIntegrationTests {

    private static final String TOPUP = "/api/v1/loyalty/stored-value/counter-topup";
    private static final String RULES = "/api/v1/loyalty/stored-value/counter-topup-rules";
    private static final String COMPLETED = "该操作已完成（重复提交，返回首次结果）";
    /** 圆心附近（约 70 米）。 */
    private static final String[] IN_RANGE = {"31.2310", "121.4740"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private PiiCipher piiCipher;

    private CustomerTicketPaymentFixture f;
    private StaffRequestFixture staffs;
    private String s;
    private String merchantX;
    private RequestPostProcessor cashier;
    private String cashierId;

    @BeforeEach
    void seed() {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        staffs = new StaffRequestFixture(jdbc);
        s = f.suffix;
        merchantX = f.merchantId;
        jdbc.update("INSERT INTO stored_value_merchant_refund_rules (merchant_id, card_issuance_enabled, consume_order, refund_allowed,"
                + " refund_ratio_bps) VALUES (?, TRUE, 'bonus_first', TRUE, 8000)", merchantX);
        cashierId = "usr_ct_cash_" + s;
        cashier = staffs.staff(cashierId, "staff", f.projectId, merchantX, "customer.stored_value.topup", "customer.stored_value.refund");
    }

    /** ① 现金开卡充值：建本商户卡（项目为空）、本金与赠送金两段、记收款人；成功留痕；客人逐笔记录显示支付通路「现金」与「柜台充值」；
     * 本商户储值台账（queryStoredValueLedger）该笔支付通路同为现金。 */
    @Test
    void cashTopupIssuesMerchantCardSplitsBonusAndShowsChannelToCustomer() throws Exception {
        merchantBonus(merchantX, 2000);
        String txnId = CustomerTicketPaymentFixture.read(topup(cashier, body("ct-cash-" + s, f.phone, 10000, "cash", null), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.txn_type").value("topup"))
                .andExpect(jsonPath("$.data.principal_cent").value(10000))
                .andExpect(jsonPath("$.data.bonus_cent").value(2000))
                .andExpect(jsonPath("$.data.balance_after_cent").value(12000))
                .andExpect(jsonPath("$.data.paid_at").isNotEmpty()), "$.data.id");

        List<Map<String, Object>> cards = jdbc.queryForList("SELECT id, status, principal_cent, bonus_cent FROM customer_stored_value_accounts"
                + " WHERE customer_id = ? AND project_id IS NULL AND merchant_id = ?", f.customerId, merchantX);
        assertThat(cards).hasSize(1);
        String accountId = (String) cards.get(0).get("id");
        Map<String, Object> counter = jdbc.queryForMap("SELECT c.payment_method, c.pos_transaction_no, c.cashier_staff_id, c.merchant_id"
                + " FROM stored_value_counter_topups c JOIN customer_stored_value_transactions t ON t.id = c.txn_id WHERE t.account_id = ?", accountId);
        assertThat(counter).containsEntry("payment_method", "cash").containsEntry("cashier_staff_id", cashierId)
                .containsEntry("merchant_id", merchantX);
        assertThat(counter.get("pos_transaction_no")).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'stored_value.counter_topup' AND business_id = ?",
                Integer.class, accountId)).isEqualTo(1);

        mockMvc.perform(get("/api/v1/customer/stored-value/accounts/" + accountId + "/transactions")
                        .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", f.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].payment_channel").value("cash"))
                .andExpect(jsonPath("$.data[0].reason").value("柜台充值"));
        ledgerChannelIs(txnId, "cash");
    }

    /** ② POS 收款记流水号，本商户储值台账该笔支付通路为 POS；POS 不带流水号 400、银行转账 400，都不入账并落失败留痕。 */
    @Test
    void posTopupRecordsTransactionNoAndOnlyCashOrPosAccepted() throws Exception {
        String txnId = CustomerTicketPaymentFixture.read(topup(cashier, body("ct-pos-" + s, f.phone, 3000, "pos", "POS-001"), null)
                .andExpect(status().isOk()), "$.data.id");
        assertThat(jdbc.queryForObject("SELECT c.pos_transaction_no FROM stored_value_counter_topups c"
                + " JOIN customer_stored_value_transactions t ON t.id = c.txn_id WHERE t.customer_id = ?", String.class, f.customerId))
                .isEqualTo("POS-001");
        String accountId = merchantCardId();
        mockMvc.perform(get("/api/v1/customer/stored-value/accounts/" + accountId + "/transactions")
                        .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", f.token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].payment_channel").value("pos"));
        ledgerChannelIs(txnId, "pos");

        topup(cashier, body("ct-pos-missing-" + s, f.phone, 3000, "pos", "  "), null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        topup(cashier, body("ct-bank-" + s, f.phone, 3000, "bank_transfer", null), null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_transactions WHERE customer_id = ?", Integer.class,
                f.customerId)).isEqualTo(1);
        assertThat(failures(cashierId, "VALIDATION_FAILED")).isEqualTo(2);
    }

    /** ③ PGM:303：同键同正文重提返回第一次的结果并提示已完成，不重复入账；同键改金额 409。 */
    @Test
    void sameKeyReplayReturnsFirstResultAndChangedBodyConflicts() throws Exception {
        merchantBonus(merchantX, 2000);
        Map<String, Object> first = body("ct-replay-" + s, f.phone, 10000, "cash", null);
        String firstId = CustomerTicketPaymentFixture.read(topup(cashier, first, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").doesNotExist()), "$.data.id");
        topup(cashier, first, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.message").value(COMPLETED))
                .andExpect(jsonPath("$.data.id").value(firstId));
        String accountId = merchantCardId();
        assertThat(jdbc.queryForObject("SELECT principal_cent + bonus_cent FROM customer_stored_value_accounts WHERE id = ?", Long.class,
                accountId)).isEqualTo(12000L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_transactions WHERE account_id = ?", Integer.class,
                accountId)).isEqualTo(1);

        topup(cashier, body("ct-replay-" + s, f.phone, 20000, "cash", null), null).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_transactions WHERE account_id = ?", Integer.class,
                accountId)).isEqualTo(1);
    }

    /** ④ 裁决 79「不经平台」、裁决 105 A3：不挂商户的账号（平台管理员、最高权限）只办综合体通用卡，不带所选综合体 400 VALIDATION_FAILED，
     * 不建商户卡、不入账，落失败留痕。修复前 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void platformSideNeedsProjectAndNeverIssuesMerchantCard() throws Exception {
        String adminId = "usr_ct_pf_" + s;
        RequestPostProcessor platformAdmin = staffs.staff(adminId, "platform_admin", null, null, "customer.stored_value.topup");
        for (RequestPostProcessor platformSide : List.of(platformAdmin, master())) {
            topup(platformSide, body("ct-pf-" + UUID.randomUUID(), f.phone, 10000, "cash", null), null)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        }
        assertThat(merchantCards()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_transactions WHERE customer_id = ?", Integer.class,
                f.customerId)).isZero();
        assertThat(failures(adminId, "VALIDATION_FAILED")).isEqualTo(1);
    }

    /** ⑤ 发卡闸与客人充值同一闸：没开发卡 409 STORED_VALUE_CARD_ISSUANCE_DISABLED；平台方持股过半 409 MERCHANT_CARD_PLATFORM_MAJORITY；都不建卡。 */
    @Test
    void issuanceGatesApplyToCounterTopup() throws Exception {
        String merchantY = merchant("y");
        String merchantZ = merchant("z");
        jdbc.update("INSERT INTO stored_value_merchant_refund_rules (merchant_id, card_issuance_enabled) VALUES (?, TRUE)", merchantZ);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, principal_name, platform_share_bps, status, payout_pay_slot,"
                + " effective_from) VALUES (?, ?, ?, '主理人', 8000, 'active', 1, ?)", "dp_ct_" + merchantZ, merchantZ, "usr_ct_pr_" + s,
                LocalDate.now(LocalZone.ID).minusDays(1));

        topup(merchantStaff("y", merchantY), body("ct-y-" + s, f.phone, 10000, "cash", null), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_CARD_ISSUANCE_DISABLED"));
        topup(merchantStaff("z", merchantZ), body("ct-z-" + s, f.phone, 10000, "cash", null), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("MERCHANT_CARD_PLATFORM_MAJORITY"));
        assertThat(merchantCards()).isZero();
    }

    /** ⑥ BSM:902 后台不建会员：未注册的手机号、已拉黑的客人 404 CUSTOMER_NOT_FOUND。 */
    @Test
    void unregisteredOrBlacklistedCustomerRejected() throws Exception {
        String unregistered = "136" + String.format("%08d", Math.floorMod(("ct" + s).hashCode(), 100_000_000));
        topup(cashier, body("ct-unknown-" + s, unregistered, 10000, "cash", null), null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("CUSTOMER_NOT_FOUND"));
        jdbc.update("UPDATE customers SET status = 'blacklisted' WHERE id = ?", f.customerId);
        topup(cashier, body("ct-black-" + s, f.phone, 10000, "cash", null), null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("CUSTOMER_NOT_FOUND"));
        assertThat(merchantCards()).isZero();
    }

    /** ⑦ BSM:1630、BSM:1876、裁决 31：商户所属项目配了授权范围，范围内照常办理；不带位置 403 SENSITIVE_OPERATION_LOCATION_REQUIRED、不入账。 */
    @Test
    void locationGateAppliesToCounterTopup() throws Exception {
        RequestPostProcessor configurer = staffs.staff("usr_ct_cfg_" + s, "staff", f.projectId, null, "platform.sensitive_operation_range.manage");
        mockMvc.perform(put("/api/v1/platform/projects/" + f.projectId + "/sensitive-operation-range").with(configurer)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "idempotency_key", "ct-range-" + s, "center_latitude", 31.2304, "center_longitude", 121.4737,
                                "radius_meters", 500, "min_radius_meters", 100, "max_radius_meters", 2000))))
                .andExpect(status().isOk());

        topup(cashier, body("ct-geo-in-" + s, f.phone, 3000, "cash", null), IN_RANGE).andExpect(status().isOk());
        topup(cashier, body("ct-geo-none-" + s, f.phone, 3000, "cash", null), null).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SENSITIVE_OPERATION_LOCATION_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_transactions WHERE customer_id = ?", Integer.class,
                f.customerId)).isEqualTo(1);
    }

    /** ⑧ ENUM:86 充值前告知：发卡商户本商户账号读本商户卡的扣款顺序与退款规则；平台管理员只读综合体通用卡规则，不带所选综合体 400 VALIDATION_FAILED
     * （裁决 105 A3）。修复前平台管理员 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void counterTopupRulesForIssuingMerchantAndPlatformSideNeedsProject() throws Exception {
        mockMvc.perform(get(RULES).with(cashier)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.card_scope").value("merchant"))
                .andExpect(jsonPath("$.data.merchant_id").value(merchantX))
                .andExpect(jsonPath("$.data.consume_order_text").value("先扣赠送金、后扣本金"))
                .andExpect(jsonPath("$.data.refund_allowed").value(true))
                .andExpect(jsonPath("$.data.refund_ratio_bps").value(8000));
        RequestPostProcessor platformAdmin = staffs.staff("usr_ct_pfr_" + s, "platform_admin", null, null, "customer.stored_value.topup");
        mockMvc.perform(get(RULES).with(platformAdmin)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** ⑨ 裁决 79「平台各岗位（含最高权限）一律看不到商户级卡的……充值、退款流水」：操作日志里平台管理员看不到柜台开卡充值的成功与失败留痕，发卡商户看得到。 */
    @Test
    void counterTopupAuditTrailHiddenFromPlatformSide() throws Exception {
        topup(cashier, body("ct-audit-" + s, f.phone, 3000, "cash", null), null).andExpect(status().isOk());
        topup(cashier, body("ct-audit-bad-" + s, f.phone, 3000, "bank_transfer", null), null).andExpect(status().isBadRequest());
        RequestPostProcessor shopAuditor = staffs.staff("usr_ct_aud_" + s, "staff", f.projectId, merchantX, "audit.operation_log.view");
        RequestPostProcessor platformAuditor = staffs.staff("usr_ct_paud_" + s, "platform_admin", null, null, "audit.operation_log.view");
        for (String event : List.of("stored_value.counter_topup", "stored_value.counter_topup_failed")) {
            assertThat(auditActors(shopAuditor, event)).as(event).contains(cashierId);
            assertThat(auditActors(platformAuditor, event)).as(event).doesNotContain(cashierId);
        }
    }

    /** ⑩ 本店退卡并销卡的老客人再来买卡：同一张卡（卡范围唯一）恢复正常后入账。 */
    @Test
    void closedCardIsReissuedOnTheSameRow() throws Exception {
        topup(cashier, body("ct-old-" + s, f.phone, 3000, "cash", null), null).andExpect(status().isOk());
        String accountId = merchantCardId();
        Map<String, Object> refund = new LinkedHashMap<>();
        refund.put("idempotency_key", "ct-refund-" + s);
        refund.put("merchant_id", merchantX);
        refund.put("amount_cent", 3000);
        refund.put("reason", "客人到店退卡");
        refund.put("close_account", true);
        refund.put("redemption_voucher_no", "VOUCHER-CT-" + s);
        refund.put("verification_code", "000000");
        mockMvc.perform(post("/api/v1/loyalty/stored-value/" + f.customerId + "/counter-refund").with(cashier)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(refund)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM customer_stored_value_accounts WHERE id = ?", String.class, accountId))
                .isEqualTo("closed");

        topup(cashier, body("ct-again-" + s, f.phone, 5000, "cash", null), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.account_id").value(accountId));
        assertThat(jdbc.queryForMap("SELECT status, principal_cent FROM customer_stored_value_accounts WHERE id = ?", accountId))
                .containsEntry("status", "active").containsEntry("principal_cent", 5000L);
        assertThat(merchantCards()).isEqualTo(1);
    }

    /** ⑪ 第十八批裁决 105 A1（J424-08「付成功才开卡」）：名下没有卡的客人发起充值只建支付意向、不开卡，没付成功仍是未开卡；
     * 支付成功入账时才开卡（见 CustomerWalletProjectSwitchJdbcIntegrationTests）。修复前发起充值即建卡。 */
    @Test
    void customerTopupWithoutPaymentOpensNoCard() throws Exception {
        jdbc.update("DELETE FROM customer_stored_value_accounts WHERE id = ?", f.accountId);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("idempotency_key", "ct-first-" + s);
        request.put("project_id", f.projectId);
        request.put("amount_cent", 1000);
        request.put("channel", "wechat");
        f.customerPost("/api/v1/customer/stored-value/topup", request).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/customer/stored-value/accounts").header("X-Terminal-Type", "miniapp").header("X-Customer-Token", f.token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));
    }

    /** ⑫ 权限码闸（契约 counterTopupStoredValue、getStoredValueCounterTopupRules 的 x-permission customer.stored_value.topup）：
     * 本商户只持退卡码的员工开卡充值与读充值前规则都 403 PERMISSION_DENIED，不建卡；开卡充值落失败留痕。 */
    @Test
    void staffWithoutTopupPermissionRejected() throws Exception {
        String refundOnlyId = "usr_ct_np_" + s;
        RequestPostProcessor refundOnly = staffs.staff(refundOnlyId, "staff", f.projectId, merchantX, "customer.stored_value.refund");
        topup(refundOnly, body("ct-np-" + s, f.phone, 10000, "cash", null), null).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        mockMvc.perform(get(RULES).with(refundOnly)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        assertThat(merchantCards()).isZero();
        assertThat(failures(refundOnlyId, "PERMISSION_DENIED")).isEqualTo(1);
    }

    /** ⑬ D3（规矩 19、规矩 40）：本商户储值台账柜台充值那一笔逐笔显示收款人「姓名（账号）」与 POS 流水号。修复前响应没有这两个字段。 */
    @Test
    void ledgerShowsCounterCashierAndPosTransactionNo() throws Exception {
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'approved', 'active', now(), now())", "stf_ct_cash_" + s, f.projectId, merchantX, cashierId,
                piiCipher.encrypt("收款员甲"));
        String txnId = CustomerTicketPaymentFixture.read(topup(cashier, body("ct-ledger-" + s, f.phone, 3000, "pos", "POS-LEDGER-1"), null)
                .andExpect(status().isOk()), "$.data.id");
        RequestPostProcessor viewer = staffs.staff("usr_ct_view_" + s, "staff", f.projectId, merchantX, "customer.stored_value.view");
        String today = LocalDate.now(LocalZone.ID).toString();
        mockMvc.perform(post("/api/v1/loyalty/stored-value/ledger/query").with(viewer).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("merchant_id", merchantX, "date_from", today, "date_to", today))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.txn_id == '" + txnId + "')].counter_cashier").value("收款员甲（" + cashierId + "）"))
                .andExpect(jsonPath("$.data.items[?(@.txn_id == '" + txnId + "')].pos_transaction_no").value("POS-LEDGER-1"));
    }

    /** ⑭ D5（规矩 37）：权限码 customer.stored_value.topup 的中文名与实际一致（客人端充值与柜台开卡充值都用它，不只绑定支付意图）。修复前「充值储值账户(绑定支付意图)」。 */
    @Test
    void topupPermissionNameMatchesWhatItCovers() {
        assertThat(jdbc.queryForObject("SELECT permission_name FROM permissions WHERE permission_code = 'customer.stored_value.topup'",
                String.class)).isEqualTo("充值储值账户");
    }

    // ---------- 夹具与请求 ----------

    private Map<String, Object> body(String key, String phone, long amountCent, String method, String posNo) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key);
        body.put("phone", phone);
        body.put("amount_cent", amountCent);
        body.put("payment_method", method);
        if (posNo != null) {
            body.put("pos_transaction_no", posNo);
        }
        return body;
    }

    private ResultActions topup(RequestPostProcessor who, Map<String, Object> body, String[] location) throws Exception {
        MockHttpServletRequestBuilder request = post(TOPUP).with(who);
        if (location != null) {
            request.header("X-Geo-Latitude", location[0]).header("X-Geo-Longitude", location[1]);
        }
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String merchantCardId() {
        return jdbc.queryForObject("SELECT id FROM customer_stored_value_accounts WHERE customer_id = ? AND merchant_id IS NOT NULL",
                String.class, f.customerId);
    }

    private int merchantCards() {
        return jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_accounts WHERE customer_id = ? AND merchant_id IS NOT NULL",
                Integer.class, f.customerId);
    }

    private int failures(String actorId, String errorCode) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'stored_value.counter_topup_failed'"
                + " AND actor_id = ? AND metadata->>'error_code' = ?", Integer.class, actorId, errorCode);
    }

    private List<String> auditActors(RequestPostProcessor who, String eventName) throws Exception {
        String body = mockMvc.perform(get("/api/v1/audit/operation-events").param("event_name", eventName).param("size", "200").with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.data.items[*].actor_id");
    }

    /** 本商户持 customer.stored_value.view 的账号按本商户、当日查储值台账（queryStoredValueLedger），断言该笔流水的支付通路。 */
    private void ledgerChannelIs(String txnId, String channel) throws Exception {
        RequestPostProcessor viewer = staffs.staff("usr_ct_view_" + s, "staff", f.projectId, merchantX, "customer.stored_value.view");
        String today = LocalDate.now(LocalZone.ID).toString();
        mockMvc.perform(post("/api/v1/loyalty/stored-value/ledger/query").with(viewer).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("merchant_id", merchantX, "date_from", today, "date_to", today))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.txn_id == '" + txnId + "')].payment_channel").value(channel));
    }

    /** 商户卡赠送比例（merchant_card_bonus，已审批、已生效）。 */
    private void merchantBonus(String merchantId, int bps) {
        Instant effective = Instant.now().minusSeconds(600);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id, kind, project_id, merchant_id, version, payload, effective_at, status,"
                        + " created_by, created_at, approved_at) VALUES (?, 'merchant_card_bonus', NULL, ?, 'V0.01', ?::jsonb, ?, 'approved', 'test', now(), ?)",
                "trcv_ct_" + merchantId, merchantId, "{\"fixedValue\":" + bps + ",\"minimumValue\":0,\"maximumValue\":10000}",
                java.sql.Timestamp.from(effective), java.sql.Timestamp.from(effective.minusSeconds(60)));
    }

    /** 与 X 同项目的另一家游乐商户（酒吧不发行商户级卡，判-7，见 StoredValueCounterTopupGeneralCardJdbcIntegrationTests）。 */
    private String merchant(String tag) {
        String id = "merchant_ct_" + tag + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, ?, 'amusement', 'active', now(), now(), ?)", id, "柜台开卡测试游乐商户" + tag, f.projectId);
        return id;
    }

    private RequestPostProcessor merchantStaff(String tag, String merchantId) {
        return staffs.staff("usr_ct_" + tag + "_" + s, "staff", f.projectId, merchantId, "customer.stored_value.topup");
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
