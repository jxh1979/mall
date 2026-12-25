package com.complex.platform.contract;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.complex.platform.common.LocalZone;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 退租只算一次账（BSM:1353「有争议进「有争议」状态挂起、由主管裁决后继续」「一次算清押金怎么处置」）：第 1289 条，办着的结算单没了结前不能再开一张，
 * 争议没裁决前终审不放行；第 1317 条，办结时没收到的押金一并作废，已收的照旧抵扣、退还。
 * 月租 1,000 元、押金三个月 3,000 元，2026-11-30 退租，欠 11 月租金 1,000 元。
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
class ContractExitOnceProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;
    @Autowired private ContractRepository contracts;
    /** 本类回滚，提交后才发的短信发不出去，只核交给通知器的内容。 */
    @MockitoSpyBean private MerchantAmountChangeNotifier notifier;
    private ContractProdFlowFixture flow;
    private RequestPostProcessor cashier;
    private String space;
    private String contract;

    @BeforeEach
    void setup() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        cashier = flow.staff("ar", "finance.payment.register");
        space = flow.shop("a", 65);
        contract = flow.draft(DAY.withDayOfMonth(1), DAY, space);
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        com.complex.platform.support.InternalPayDayFixtures.allWorking(jdbc, DAY, DAY.plusMonths(7));
        feePlans.issueDue(LocalDate.of(2026, 12, 3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
        assertThat(contracts.sumUnpaidArForContract(contract, java.time.YearMonth.of(2026, 11))).isEqualTo(100_000L);
    }

    // ---------- 1289-R1 ----------

    @Test
    void aDisputedSettlementRefusesAnotherAndHoldsTheExitUntilRuled() throws Exception {
        String disputed = settle("move_out", "押金扣多了").path("id").asText();

        assertRefused(trySettle("move_out"), disputed, "有争议");
        assertThat(settlements()).containsExactly(tuple(disputed, "disputed"));

        String review = moveOut();
        flow.post(flow.staff("rule", "contract.settlement.dispute.resolve"), "/api/v1/contracts/settlements/" + disputed + "/resolve-dispute",
                Map.of("idempotency_key", flow.key("rule"), "resolution_note", "按清单结算"));
        assertRefused(trySettle("move_out"), disputed, "待结算");
        checkDocuments(disputed);
        flow.approveAll(review);
        assertThat(settlements()).containsExactly(tuple(disputed, "arrears_collecting"));
        assertThat(contracts.listSpaceRentalRaw(flow.project, DAY)).filteredOn(row -> space.equals(row.spaceId()))
                .extracting(row -> row.rentalStatus()).containsExactly("vacant");
    }

    /** 改前只看最近那张：另一张的争议没裁决，终审照样落账。 */
    @Test
    void aDisputeOnAnotherOpenSettlementStillHoldsTheLastApproval() throws Exception {
        String review = moveOut();
        String raised = pending();
        checkDocuments(raised);
        String earlier = flow.key("earlier");
        jdbc.update("INSERT INTO contract_settlements (id, contract_id, trigger_type, status, settlement_items, dispute_reason, project_id, created_at,"
                + " updated_at) VALUES (?, ?, 'move_out', 'disputed', '[]'::jsonb, '押金扣多了', ?, now() - interval '1 day', now())",
                earlier, contract, flow.project);

        MockHttpServletResponse last = lastApproval(review);

        assertThat(last.getStatus()).as(text(last)).isEqualTo(409);
        assertThat(text(last)).contains("CONTRACT_SETTLEMENT_DISPUTED");
    }

    @Test
    void anOpenOrCollectingExpirySettlementRefusesAnother() throws Exception {
        JsonNode opened = settle("expiry", null);
        String id = opened.path("id").asText();
        assertRefused(trySettle("expiry"), id, "待结算");
        checkDocuments(id);
        flow.approveAll(opened.path("review_id").asText());

        assertThat(settlements()).containsExactly(tuple(id, "arrears_collecting"));
        assertRefused(trySettle("expiry"), id, "欠费追缴中");
        assertThat(settlements()).hasSize(1);
    }

    /** 开了退租账却没发起退租变更，合同就到期了：那张单再也走不到终审，改开到期结算时作废它，不然这份合同永远办不完。 */
    @Test
    void anExpiredLeaseReplacesAnExitThatWasNeverRaised() throws Exception {
        String stale = settle("move_out", null).path("id").asText();
        jdbc.update("UPDATE contracts SET lifecycle_status = 'expired' WHERE id = ?", contract);

        String opened = settle("expiry", null).path("id").asText();

        assertThat(settlements()).containsExactlyInAnyOrder(tuple(stale, "voided"), tuple(opened, "pending_settlement"));
    }

    // ---------- 1317-R1 ----------

    /** 押金一分没收：欠费只有租金 1,000 元，3,000 元押金作废。改前办结后还挂着 4,000 元待收。 */
    @Test
    void anUncollectedDepositIsDroppedWhenTheLeaseEnds() throws Exception {
        exit();
        assertExit(100_000L, 0L, 0L, "arrears_collecting");
        assertThat(openReceivables()).containsExactly(tuple("contract_rent", 100_000L));
        assertThat(voided()).containsExactly(tuple("contract_deposit", -300_000L, -300_000L, "reversed"));

        MockHttpServletResponse late = tryCollect(deposit(), 300_000L);
        assertThat(late.getStatus()).isEqualTo(409);
        assertThat(text(late)).contains("AR_AP_ITEM_REVERSED");
    }

    /** 收了一半 1,500 元：抵租金 1,000 元、退 500 元，没收的 1,500 元作废。改前这 1,500 元一直待收。 */
    @Test
    void theUnpaidHalfOfADepositIsDroppedAndThePaidHalfIsSettled() throws Exception {
        assertThat(tryCollect(deposit(), 150_000L).getStatus()).isEqualTo(200);
        exit();
        assertExit(100_000L, 100_000L, 50_000L, "deposit_offsetting");
        assertThat(openReceivables()).isEmpty();
        assertThat(voided()).containsExactly(tuple("contract_deposit", -150_000L, -150_000L, "reversed"));
        assertThat(jdbc.queryForList("SELECT count(*) FROM audit_events WHERE event_name = 'contract.unpaid_deposit_voided' AND business_id = ?",
                Long.class, contract)).containsExactly(1L);
        verifyDropNotice(150_000L);
    }

    /** 收齐 3,000 元：抵租金 1,000 元、退 2,000 元，没有可作废的。 */
    @Test
    void aFullyCollectedDepositLeavesNothingToDrop() throws Exception {
        assertThat(tryCollect(deposit(), 300_000L).getStatus()).isEqualTo(200);
        exit();
        assertExit(100_000L, 100_000L, 200_000L, "deposit_offsetting");
        assertThat(openReceivables()).isEmpty();
        assertThat(voided()).isEmpty();
        verify(notifier, never()).notifyAfterCommit(any(), eq("adjustment"), anyLong(), any(), any(), any(), any(), any());
    }

    /** 续租要补的押金 600 元也没收：同是没收到的押金，一并作废。 */
    @Test
    void anUnpaidDepositSupplementIsDroppedToo() throws Exception {
        assertThat(tryCollect(deposit(), 300_000L).getStatus()).isEqualTo(200);
        flow.approveAll(change("renewal", Map.of("base_rent_cent", 120_000L, "new_expiry_date", "2027-01-31", "deposit_deadline", "2026-12-15")));
        assertThat(openReceivables()).contains(tuple("deposit_adjustment", 60_000L));

        exit();

        assertThat(openReceivables()).isEmpty();
        assertThat(voided()).containsExactly(tuple("deposit_adjustment", -60_000L, -60_000L, "reversed"));
        verifyDropNotice(60_000L);
    }

    // ---------- helpers ----------

    private void exit() throws Exception {
        String review = moveOut();
        checkDocuments(pending());
        flow.approveAll(review);
    }

    /** 结算单列示的欠费、押金抵扣、应退押金与办结状态。 */
    private void assertExit(long unpaid, long offset, long refund, String status) throws Exception {
        var row = jdbc.queryForMap("SELECT status, settlement_items::text AS items FROM contract_settlements WHERE contract_id = ?", contract);
        assertThat(row.get("status")).isEqualTo(status);
        Map<String, JsonNode> items = new HashMap<>();
        json.readTree((String) row.get("items")).forEach(item -> items.put(item.path("item").asText(), item));
        assertThat(items.get("unpaid_receivable_summary").path("amountCent").asLong()).as("欠费合计不含没收到的押金").isEqualTo(unpaid);
        JsonNode disposal = items.get("deposit_disposal");
        assertThat(disposal == null ? 0L : disposal.path("offsetCent").asLong()).isEqualTo(offset);
        assertThat(jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM ar_ap_items WHERE counterparty_id = ? AND direction = 'payable'"
                + " AND source_type = 'deposit_refund'", Long.class, flow.merchant)).isEqualTo(refund);
    }

    /** BSM:1598「凡涉及商户应收应付金额发生变化的事项一律短信通知」。 */
    private void verifyDropNotice(long cent) {
        verify(notifier).notifyAfterCommit(eq(flow.merchant), eq("adjustment"), eq(cent), eq("退租结算办结，没收到的押金不用再交"), isNull(),
                any(LocalDate.class), eq(flow.project), eq("contract-exit-deposit:" + contract));
    }

    /** 还在待收的：有未收额、且没被冲正。 */
    private List<org.assertj.core.groups.Tuple> openReceivables() {
        return jdbc.query("SELECT source_type, unpaid_amount_cent FROM ar_ap_items a WHERE counterparty_id = ? AND direction = 'receivable'"
                + " AND unpaid_amount_cent > 0 AND NOT EXISTS (SELECT 1 FROM ar_ap_items c WHERE c.origin_item_id = a.id) ORDER BY source_type",
                (rs, n) -> tuple(rs.getString(1), rs.getLong(2)), flow.merchant);
    }

    private List<org.assertj.core.groups.Tuple> voided() {
        return jdbc.query("SELECT a.source_type, a.amount_cent, a.unpaid_amount_cent, a.status FROM ar_ap_items a JOIN ar_ap_items o"
                + " ON o.id = a.origin_item_id WHERE a.counterparty_id = ? AND o.source_type IN ('contract_deposit', 'deposit_adjustment')",
                (rs, n) -> tuple(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4)), flow.merchant);
    }

    private String deposit() {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'contract_deposit' AND source_id = ? AND amount_cent > 0",
                String.class, contract);
    }

    private MockHttpServletResponse tryCollect(String item, long cent) throws Exception {
        return send(cashier, "/api/v1/finance/ar-ap-items/" + item + "/payments", Map.of("idempotency_key", flow.key("pay"), "amount_cent", cent,
                "payment_method", "bank_transfer", "bank_flow_ref", flow.key("bank")));
    }

    private String moveOut() throws Exception {
        return change("move_out", Map.of("move_out_date", DAY.toString()));
    }

    private String change(String type, Map<String, Object> payload) throws Exception {
        return flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/changes", Map.of("idempotency_key", flow.key(type), "change_type", type,
                "payload", payload, "final_approver_id", flow.gm, "parallel_lines", flow.parallelLines(), "reason", "店家申请"))
                .path("review_id").asText();
    }

    private String pending() {
        return jdbc.queryForObject("SELECT id FROM contract_settlements WHERE contract_id = ? AND status = 'pending_settlement'", String.class, contract);
    }

    private void checkDocuments(String settlement) throws Exception {
        flow.post(flow.drafter, "/api/v1/contracts/settlements/" + settlement + "/documents-check", Map.of("idempotency_key", flow.key("docs")));
    }

    private JsonNode settle(String trigger, String dispute) throws Exception {
        return flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/settle", settleBody(trigger, dispute));
    }

    private MockHttpServletResponse trySettle(String trigger) throws Exception {
        return send(flow.drafter, "/api/v1/contracts/" + contract + "/settle", settleBody(trigger, null));
    }

    private Map<String, Object> settleBody(String trigger, String dispute) {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", flow.key("settle"), "trigger_type", trigger));
        if (dispute != null) {
            body.put("dispute_reason", dispute);
        }
        if ("expiry".equals(trigger)) {
            body.putAll(Map.of("final_approver_id", flow.gm, "parallel_lines", flow.parallelLines(), "reason", "到期退场"));
        }
        return body;
    }

    private void assertRefused(MockHttpServletResponse response, String openId, String status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(409);
        JsonNode body = json.readTree(text(response));
        assertThat(body.path("detail_code").asText()).isEqualTo("CONTRACT_SETTLEMENT_IN_PROGRESS");
        assertThat(body.path("message").asText()).contains(openId, status);
    }

    private List<org.assertj.core.groups.Tuple> settlements() {
        return jdbc.query("SELECT id, status FROM contract_settlements WHERE contract_id = ?", (rs, n) -> tuple(rs.getString(1), rs.getString(2)),
                contract);
    }

    /** 除最后一人外都批过，返回最后一人批准的结果。 */
    private MockHttpServletResponse lastApproval(String review) throws Exception {
        List<String> approvers = jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND status = 'pending'"
                + " ORDER BY line_code, seq", String.class, review);
        MockHttpServletResponse last = null;
        for (String user : approvers) {
            assertThat(last == null ? 200 : last.getStatus()).isEqualTo(200);
            last = send(flow.approver(user), "/api/v1/platform/supervisor-review/" + review + "/approve",
                    Map.of("idempotency_key", flow.key("decide"), "decision", "approved", "comment", "同意退租"));
        }
        return last;
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post(path).with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body))).andReturn().getResponse();
    }

    private static String text(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}
