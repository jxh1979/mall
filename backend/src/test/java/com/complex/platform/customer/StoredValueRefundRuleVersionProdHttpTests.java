package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * 第十八批 EC 段第 467 条（ENUM:86「每笔充值固化当时的收款主体、发行主体、各通路的通道费率和退款规则版本。」、退场公告须「同时给出该卡在剩余期间的使用条件与
 * 退款条件（可用到哪天、能否退、退多少比例、怎么退、找谁退）」；BSM:833「系统自动生成应退本金事项……实际退款成功才结清」「本金未退清的须拒绝销卡并明确报错」；
 * 裁决 87「规则管新账，旧账逐笔改」）：商户卡按各笔充值当时的规则退，公示中的退场公告更有利时按公告，有待退事项的按登记金额一次退清；查卡显示与柜台实退一致。
 * 发卡商户店员真实网页登录，规则、充值、查卡、退卡都走真实接口。修复前一律按商户现在的规则退。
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
class StoredValueRefundRuleVersionProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String BASE = "/api/v1/loyalty/stored-value/";
    private static final long THOUSAND = 100_000L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService storedValueService;
    private CustomerTicketPaymentFixture f;
    private RequestPostProcessor clerk;
    private int seq;

    @BeforeEach
    void setUp() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        clerk = new WebLoginFixture(mockMvc, jdbc).staff("usr_b153q_" + f.suffix, "staff", f.projectId, f.merchantId,
                "customer.stored_value.topup", "customer.stored_value.refund");
        send("merchant-card-config", Map.of("merchant_id", f.merchantId, "card_issuance_enabled", true)).andExpect(status().isOk());
    }

    /** 80% 充 1000 元，改 50% 再充 1000 元：查卡列出两笔、全退实退 1300 元；全退并销卡实退 1300 元，两批都退清。修复前实退 1000 元。 */
    @Test
    void aFullRefundPaysEachTopupByTheRuleOfItsOwnTime() throws Exception {
        rule(true, 8000);
        topup(THOUSAND);
        rule(true, 5000);
        topup(THOUSAND);
        lookup().andExpect(jsonPath("$.data[0].refund_allowed").value(true))
                .andExpect(jsonPath("$.data[0].refund_ratio_bps").doesNotExist())
                .andExpect(jsonPath("$.data[0].refundable_principal_cent").value(200_000))
                .andExpect(jsonPath("$.data[0].full_refund_payout_cent").value(130_000))
                .andExpect(jsonPath("$.data[0].refund_batches.length()").value(2))
                .andExpect(jsonPath("$.data[0].refund_batches[0].remaining_principal_cent").value(100_000))
                .andExpect(jsonPath("$.data[0].refund_batches[0].refund_allowed").value(true))
                .andExpect(jsonPath("$.data[0].refund_batches[0].refund_ratio_bps").value(8000))
                .andExpect(jsonPath("$.data[0].refund_batches[0].paid_at").isNotEmpty())
                .andExpect(jsonPath("$.data[0].refund_batches[0].id").doesNotExist())
                .andExpect(jsonPath("$.data[0].refund_batches[1].refund_ratio_bps").value(5000));
    }

    @Test
    void theCounterPaysTheSameAmountTheLookupShows() throws Exception {
        rule(true, 8000);
        topup(THOUSAND);
        rule(true, 5000);
        topup(THOUSAND);
        refund(2 * THOUSAND, true).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("130000");
        assertThat(card()).isEqualTo("0 closed");
        assertThat(lefts()).containsExactly(0L, 0L);
    }

    /** 部分退 1000 元：按各笔可退剩余比例退，实退 650 元，两批各剩 500 元。修复前实退 500 元、没有批次。 */
    @Test
    void aPartialRefundTakesEachTopupInProportion() throws Exception {
        rule(true, 8000);
        topup(THOUSAND);
        rule(true, 5000);
        topup(THOUSAND);
        refund(THOUSAND, false).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("65000");
        assertThat(card()).isEqualTo("100000 active");
        assertThat(lefts()).containsExactly(50_000L, 50_000L);
    }

    /** 第一笔可退、第二笔不可退：只能退第一笔的 1000 元，多退、勾同时销卡都不行；退完后剩下的本金还在卡上、不可再退。修复前整张卡都不能退。 */
    @Test
    void onlyTheRefundableTopupsCanBeRefunded() throws Exception {
        rule(true, 10_000);
        topup(THOUSAND);
        rule(false, 10_000);
        topup(THOUSAND);
        lookup().andExpect(jsonPath("$.data[0].refund_allowed").value(true))
                .andExpect(jsonPath("$.data[0].refundable_principal_cent").value(100_000))
                .andExpect(jsonPath("$.data[0].full_refund_payout_cent").value(100_000))
                .andExpect(jsonPath("$.data[0].refund_batches[1].refund_allowed").value(false));
        refund(THOUSAND, false).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("100000");
        assertThat(card()).isEqualTo("100000 active");
        assertThat(lefts()).containsExactly(0L, THOUSAND);
        lookup().andExpect(jsonPath("$.data[0].refund_allowed").value(false))
                .andExpect(jsonPath("$.data[0].refundable_principal_cent").value(0));
        refund(1L, false).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STORED_VALUE_REFUND_NOT_ALLOWED"));
    }

    @Test
    void refundingMoreThanTheRefundablePartOrClosingWithTheRestIsRejected() throws Exception {
        rule(true, 10_000);
        topup(THOUSAND);
        rule(false, 10_000);
        topup(THOUSAND);
        refund(2 * THOUSAND, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_REFUND_EXCEEDS_REFUNDABLE"))
                .andExpect(jsonPath("$.message").value(containsString("1000.00 元")));
        refund(THOUSAND, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_CLOSE_PRINCIPAL_REMAINING"));
        assertThat(card()).isEqualTo("200000 active");
        assertThat(lefts()).containsExactly(THOUSAND, THOUSAND);
    }

    /** 充值时就不可退：之后商户改成可退，也不能退这一笔。修复前改完就能退。 */
    @Test
    void aTopupMadeWhileRefundsWereOffStaysNonRefundable() throws Exception {
        rule(false, 10_000);
        topup(THOUSAND);
        rule(true, 10_000);
        refund(THOUSAND, true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STORED_VALUE_REFUND_NOT_ALLOWED"));
        assertThat(card()).isEqualTo("100000 active");
    }

    /** 账户关闭按 80% 登记待退 800 元，之后商户改成 50%：柜台仍可一次退清，实退等于登记额，事项结清。修复前 409，这笔再也结不了。 */
    @Test
    void aPendingItemIsSettledAtTheRegisteredAmountAfterTheRuleChanges() throws Exception {
        rule(true, 8000);
        topup(THOUSAND);
        closeAccount();
        assertThat(card()).isEqualTo("100000 frozen");
        rule(true, 5000);
        lookup().andExpect(jsonPath("$.data[0].refund_allowed").value(true))
                .andExpect(jsonPath("$.data[0].pending_refund_cent").value(80_000))
                .andExpect(jsonPath("$.data[0].refundable_principal_cent").value(100_000))
                .andExpect(jsonPath("$.data[0].full_refund_payout_cent").value(80_000));
        refund(THOUSAND, true).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("80000");
        assertThat(card()).isEqualTo("0 closed");
        assertThat(lefts()).containsExactly(0L);
        assertThat(pendingItem()).isEqualTo("80000 success");
    }

    /** 可退、不可退两笔都有的卡，账户关闭只登记可退那笔的应退额；柜台退卡一次结清全部本金、实退登记额。修复前按现在的规则整张卡不登记。 */
    @Test
    void accountClosureRegistersOnlyTheRefundableTopups() throws Exception {
        rule(true, 8000);
        topup(THOUSAND);
        rule(false, 8000);
        topup(THOUSAND);
        closeAccount();
        assertThat(pendingItem()).isEqualTo("80000 requested");
        assertThat(jdbc.queryForMap("SELECT metadata->>'refund_allowed' AS allowed, metadata->>'refundable_principal_cent' AS refundable,"
                + " metadata->>'principal_retained_by_merchant_cent' AS retained FROM audit_events"
                + " WHERE event_name = 'stored_value.closed_on_account_closure' AND business_id = ?", cardId()))
                .containsEntry("allowed", "true").containsEntry("refundable", "100000").containsEntry("retained", "100000");
        refund(2 * THOUSAND, true).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("80000");
        assertThat(lefts()).containsExactly(0L, 0L);
    }

    /** 只有一笔、规则没改过：实退额与改前逐分相同（一次四舍五入到分）。守护。 */
    @Test
    void aSingleTopupUnderAnUnchangedRulePaysTheSameAsBefore() throws Exception {
        rule(true, 3333);
        topup(1005L);
        refund(334L, false).andExpect(status().isOk());
        refund(671L, true).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("111", "224");
    }

    /** 充值时不可退，公示中的退场公告写可退 100%：柜台按公告全退，查卡显示同一金额。修复前公告不影响退款。 */
    @Test
    void aBetterExitNoticeAppliesWhileItIsPublished() throws Exception {
        rule(false, 10_000);
        topup(THOUSAND);
        notice(true, 10_000, "2099-12-31");
        lookup().andExpect(jsonPath("$.data[0].full_refund_payout_cent").value(100_000))
                .andExpect(jsonPath("$.data[0].refund_batches[0].refund_allowed").value(true))
                .andExpect(jsonPath("$.data[0].refund_batches[0].refund_ratio_bps").value(10_000));
        refund(THOUSAND, true).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("100000");
    }

    /** 充值时 80%，之后商户改 50%、公告也写 50%：仍按 80% 退。修复前按 50%。 */
    @Test
    void aWorseExitNoticeDoesNotReduceEarlierTopups() throws Exception {
        rule(true, 8000);
        topup(THOUSAND);
        rule(true, 5000);
        notice(true, 5000, "2099-12-31");
        refund(THOUSAND, true).andExpect(status().isOk());
        assertThat(payouts()).containsExactly("80000");
    }

    /** 过了公示截止日的公告不再算；公示中有几份时取最新一份。 */
    @Test
    void anExpiredExitNoticeNoLongerAppliesAndTheLatestOneWins() throws Exception {
        rule(true, 5000);
        topup(THOUSAND);
        notice(true, 10_000, "2020-01-01");
        lookup().andExpect(jsonPath("$.data[0].full_refund_payout_cent").value(50_000));
        notice(true, 9000, "2099-12-31");
        notice(true, 7000, "2099-12-31");
        lookup().andExpect(jsonPath("$.data[0].full_refund_payout_cent").value(70_000));
    }

    /** 467-R1：保存规则的留痕写明当时的可否退与比例。修复前内容是空的。 */
    @Test
    void savingARuleLeavesItsContentInTheAuditTrail() throws Exception {
        rule(true, 8000);
        rule(false, 5000);
        assertThat(jdbc.queryForList("SELECT (metadata->>'refund_allowed') || ' ' || (metadata->>'refund_ratio_bps') FROM audit_events"
                + " WHERE event_name = 'stored_value.merchant_refund_rule_configured' AND business_id = ?", String.class, f.merchantId))
                .containsExactlyInAnyOrder("true 8000", "false 5000");
    }

    // ---------- 夹具与请求 ----------

    private void rule(boolean allowed, int bps) throws Exception {
        send("merchant-refund-rules", Map.of("merchant_id", f.merchantId, "refund_allowed", allowed, "refund_ratio_bps", bps))
                .andExpect(status().isOk());
    }

    private void topup(long amountCent) throws Exception {
        send("counter-topup", Map.of("idempotency_key", "b153q-t" + ++seq + "-" + f.suffix, "phone", f.phone, "amount_cent", amountCent,
                "payment_method", "cash")).andExpect(status().isOk());
    }

    private void closeAccount() {
        TestSecurityActors.asMasterAuthority();
        storedValueService.closeCardsOnAccountClosure(f.customerId, "拉黑关闭账户");
        TestSecurityActors.clear();
    }

    private ResultActions refund(long amountCent, boolean close) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "b153q-r" + ++seq + "-" + f.suffix);
        body.put("merchant_id", f.merchantId);
        body.put("amount_cent", amountCent);
        body.put("reason", "客人到店退卡");
        body.put("close_account", close);
        body.put("redemption_voucher_no", "凭证" + seq);
        body.put("verification_code", refundCode());
        return send(f.customerId + "/counter-refund", body);
    }

    /** 第 637 条：本档短信码拿不到明文，客人用小程序取动态退卡码。 */
    private String refundCode() throws Exception {
        return CustomerTicketPaymentFixture.read(mockMvc.perform(get("/api/v1/customer/stored-value/accounts/" + cardId() + "/refund-code")
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", f.token)).andExpect(status().isOk()), "$.data.code");
    }

    private ResultActions lookup() throws Exception {
        return send("refund-cards/lookup", Map.of("phone", f.phone)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    private ResultActions send(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(BASE + path).with(clerk).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    /** 商户自己发的退场公告（发布入口另要平台先配公示天数，与本条无关，直接落表）；先后按调用次序。 */
    private void notice(boolean refundable, int bps, String until) {
        jdbc.update("INSERT INTO merchant_card_exit_notices (id, merchant_id, project_id, use_until, refundable, refund_ratio_bps, refund_method,"
                        + " refund_contact, publish_from, publish_until, created_by)"
                        + " VALUES (?, ?, ?, ?, ?, ?, '到店退', '前台', now() - interval '1 day' + ? * interval '1 minute', ?, 'test')",
                "mcen_b153q_" + ++seq + "_" + f.suffix, f.merchantId, f.projectId, Date.valueOf(LocalDate.parse(until)), refundable, bps, seq,
                Date.valueOf(LocalDate.parse(until)));
    }

    private String cardId() {
        return jdbc.queryForObject("SELECT id FROM customer_stored_value_accounts WHERE customer_id = ? AND merchant_id = ?", String.class,
                f.customerId, f.merchantId);
    }

    private String card() {
        return jdbc.queryForObject("SELECT principal_cent || ' ' || status FROM customer_stored_value_accounts WHERE id = ?", String.class, cardId());
    }

    private List<Long> lefts() {
        return jdbc.queryForList("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE account_id = ? ORDER BY paid_at, id",
                Long.class, cardId());
    }

    private List<String> payouts() {
        return jdbc.queryForList("SELECT metadata->>'payout_cent' FROM audit_events WHERE event_name = 'stored_value.counter_refund'"
                + " AND business_id = ? ORDER BY occurred_at", String.class, cardId());
    }

    private String pendingItem() {
        return jdbc.queryForObject("SELECT COALESCE((SELECT refund_amount_cent || ' ' || status FROM finance_refunds WHERE target_id = ?), '无')",
                String.class, cardId());
    }
}
