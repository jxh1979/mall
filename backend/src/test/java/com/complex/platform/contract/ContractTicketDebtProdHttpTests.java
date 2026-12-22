package com.complex.platform.contract;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 DW 段第 500 条（追-23）：商户票务未清应收进入退租清单、逐笔抵扣与后续结清。 */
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
class ContractTicketDebtProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;

    @Autowired private ContractRepository contracts;
    @Autowired private FinanceRepository finance;
    @Autowired private com.complex.platform.settlement.SettlementPostingService posting;

    /**
     * 第 814 条（BSM:1353「全部相关单据收齐并核对完成后，才允许退租结算最后审批通过」；追-23）：11-30 退租，11 月单店门票服务费月结还没过账就是缺单；
     * 过账后重新核对即齐。全退款的 10 月不会挂应收、12 月在截止月之后，都不算缺。改前不核服务费、直接齐单：状态断言红。
     */
    @Test
    void unpostedTicketServiceFeeMonthIsAMissingDocumentUntilPosted() throws Exception {
        ContractProdFlowFixture flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        LocalDate exit = LocalDate.of(2026, 11, 30);
        String contract = flow.draft(LocalDate.of(2026, 11, 1), LocalDate.of(2027, 6, 30), flow.shop("sf", 40));
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        com.complex.platform.support.InternalPayDayFixtures.allWorking(jdbc, exit, exit.plusMonths(4));
        feePlans.issueDue(LocalDate.of(2026, 12, 3).atTime(18, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant());
        serviceFee(flow, YearMonth.of(2026, 10), true);
        serviceFee(flow, YearMonth.of(2026, 11), false);
        serviceFee(flow, YearMonth.of(2026, 12), false);
        flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/changes", Map.of("idempotency_key", flow.key("exit"),
                "change_type", "move_out", "payload", Map.of("move_out_date", exit.toString()), "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "到期前退租"));
        String check = "/api/v1/contracts/settlements/" + contracts.listSettlementsByContract(contract).getFirst().id() + "/documents-check";

        var early = mockMvc.perform(MockMvcRequestBuilders.post(check).with(flow.drafter).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", flow.key("early"))))).andReturn().getResponse();
        String body = early.getContentAsString(StandardCharsets.UTF_8);
        assertThat(early.getStatus()).as(body).isEqualTo(409);
        assertThat(json.readTree(body).path("message").asText())
                .isEqualTo("退租对应期间相关单据未收齐，保持待处理：2026-11 门票服务费");

        String bill = flow.key("bill");
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, DATE '2026-11-01', ?, 'confirmed')",
                bill, flow.project, exit);
        com.complex.platform.support.TestSecurityActors.asPlatformAdmin();
        posting.postBill(bill);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(flow.merchant, YearMonth.from(exit))).as("过账后进退租清单").isEqualTo(5000L);
        flow.post(flow.drafter, check, Map.of("idempotency_key", flow.key("again")));
    }

    /** 某计费月卖过一张单店门票，应计服务费 50 元；refunded＝这张已整张退款。 */
    private void serviceFee(ContractProdFlowFixture flow, YearMonth month, boolean refunded) {
        String id = flow.key("sbf");
        jdbc.update("INSERT INTO single_bar_service_fee_months (id, project_id, bar_merchant_id, billing_month) VALUES (?, ?, ?, ?)",
                id, flow.project, flow.merchant, month.atDay(1));
        jdbc.update("INSERT INTO single_bar_service_fee_tickets (parent_ticket_id, order_id, month_id, base_cent, config_id, fee_bps, fee_cent,"
                + " refund_id) VALUES (?, ?, ?, 50000, 'cfg', 1000, 5000, ?)", id, id, id, refunded ? id : null);
    }

    @Test
    void depositOffsetsTicketRecoveryAndOnlyFinalCollectionClearsSettlement() throws Exception {
        ContractProdFlowFixture flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        LocalDate today = ContractProdFlowFixture.businessDate();
        String contract = flow.draft(today.withDayOfMonth(1), today.plusMonths(2), flow.shop("ar", 40));
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        YearMonth through = YearMonth.from(today);
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        feePlans.issueDue(through.plusMonths(1).atDay(3).atTime(18, 0)
                .atZone(com.complex.platform.common.LocalZone.ID).toInstant());
        assertThat(contracts.listUnpaidArIdsForContract(contract, through)).as("退租月租金已正式出账").hasSize(1);
        RequestPostProcessor cashier = flow.staff("ar", "finance.payment.register");
        String invoice = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'contract_deposit' AND source_id = ?",
                String.class, contract);
        long deposit = finance.findArApItemById(invoice).orElseThrow().unpaidAmountCent();
        assertThat(deposit).isPositive();
        collect(flow, cashier, invoice, deposit);
        for (String id : contracts.listUnpaidArIdsForContract(contract, through)) {
            collect(flow, cashier, id, finance.findArApItemById(id).orElseThrow().unpaidAmountCent());
        }
        String debt = item(flow.merchant, flow.project, "ticket_distribution_recovery", "receivable", through, deposit + 500L, 0L, null);
        String later = item(flow.merchant, flow.project, "ticket_distribution_recovery", "receivable", through.plusMonths(1), 900L, 0L, null);

        flow.moveOut(contract, today);
        ContractSettlementRecord settlement = contracts.listSettlementsByContract(contract).getFirst();
        assertThat(settlement.status()).isEqualTo("arrears_collecting");
        assertThat(settlement.settlementItems()).anySatisfy(row -> {
            assertThat(row.get("item")).isEqualTo("unpaid_receivable_summary");
            assertThat(((Number) row.get("amountCent")).longValue()).isEqualTo(deposit + 500L);
        });
        assertThat(finance.currentDepositBalance(flow.merchant)).isZero();
        assertThat(finance.findArApItemById(debt).orElseThrow().unpaidAmountCent()).isEqualTo(500L);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_payments WHERE ar_ap_item_id = ? AND payment_method = 'deposit_offset'",
                Long.class, debt)).isEqualTo(deposit);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'deposit_refund' AND counterparty_id = ?",
                Integer.class, flow.merchant)).isZero();

        PaymentConfirmationFixture.approvedArAp(jdbc, debt);
        collect(flow, cashier, debt, 499L);
        assertThat(contracts.findSettlementById(settlement.id()).orElseThrow().status()).isEqualTo("arrears_collecting");
        collect(flow, cashier, debt, 1L);
        assertThat(contracts.findSettlementById(settlement.id()).orElseThrow().status()).isEqualTo("settled");
        assertThat(finance.findArApItemById(later).orElseThrow().unpaidAmountCent()).isEqualTo(900L);
    }

    @Test
    void onlyTicketReceivablesOfThisMerchantJoinTheSettlementInDueDateOrder() {
        String merchant = "merchant_" + System.nanoTime();
        YearMonth june = YearMonth.of(2026, 6);
        String share = item(merchant, null, "ticket_distribution_recovery", "receivable", june, 500L, 100L, null);
        String service = item(merchant, null, "single_bar_service_fee", "receivable", june.minusMonths(1), 300L, 0L, null);
        String drink = item(merchant, null, "pass_drink_settlement", "receivable", june.minusMonths(2), 200L, 0L, null);
        String park = item(merchant, null, "amusement_domain_settlement", "receivable", june.minusMonths(3), 100L, 0L, null);
        String recovery = item(merchant, null, "compensation_fulfillment_recovery", "receivable", june.minusMonths(4), 50L, 0L, null);
        String future = item(merchant, null, "single_bar_service_fee", "receivable", june.plusMonths(1), 700L, 0L, null);
        item(merchant, null, "single_bar_service_fee", "receivable", june, 200L, 200L, null);
        item(merchant, null, "pass_drink_settlement", "payable", june, 700L, 0L, null);
        item(merchant, null, "deposit_adjustment", "receivable", june, 700L, 0L, null);
        item(merchant + "_other", null, "single_bar_service_fee", "receivable", june, 700L, 0L, null);

        assertThat(contracts.sumUnpaidSettlementArForMerchant(merchant, june)).isEqualTo(1050L);
        assertThat(contracts.unpaidSettlementArForMerchant(merchant, june).keySet()).containsExactly(recovery, park, drink, service, share);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(merchant, null)).isEqualTo(1750L);
        assertThat(contracts.unpaidSettlementArForMerchant(merchant, null).keySet()).containsExactly(recovery, park, drink, service, share, future);
    }

    @Test
    void laterCorrectionsKeepOriginalCutoffButOnlyCurrentUnpaidRemainderCanBeOffset() {
        String merchant = "merchant_" + System.nanoTime();
        YearMonth june = YearMonth.of(2026, 6);
        YearMonth july = june.plusMonths(1);
        String root = item(merchant, null, "single_bar_service_fee", "receivable", june, 1000L, 200L, null);
        item(merchant, null, "single_bar_service_fee", "receivable", july, -1000L, -200L, root);
        String restated = item(merchant, null, "single_bar_service_fee", "receivable", july, 600L, 200L, root);
        item(merchant, null, "single_bar_service_fee", "receivable", july, 300L, 0L, null);

        assertThat(contracts.sumUnpaidSettlementArForMerchant(merchant, june)).isEqualTo(400L);
        assertThat(contracts.unpaidSettlementArForMerchant(merchant, june).keySet()).containsExactly(restated);
        item(merchant, null, "single_bar_service_fee", "receivable", july, -600L, -200L, restated);
        item(merchant, null, "single_bar_service_fee", "receivable", july, 200L, 200L, restated);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(merchant, june)).isZero();
        assertThat(contracts.unpaidSettlementArForMerchant(merchant, june).keySet()).isEmpty();
    }

    private void collect(ContractProdFlowFixture flow, RequestPostProcessor who, String id, long amount) throws Exception {
        flow.post(who, "/api/v1/finance/ar-ap-items/" + id + "/payments",
                Map.of("idempotency_key", flow.key("pay"), "amount_cent", amount, "payment_method", "bank_transfer",
                        "bank_flow_ref", flow.key("bank")));
    }

    private String item(String merchant, String project, String type, String direction, YearMonth month, long amount, long paid, String origin) {
        String id = "arap_termination_ticket_" + System.nanoTime();
        String status = amount < 0L ? "reversed" : amount == paid ? "settled" : paid > 0L ? "partial_paid"
                : "receivable".equals(direction) ? "pending_collection" : "pending_payment";
        Instant now = Instant.now();
        finance.appendArApItem(new ArApItemRecord(id, id, direction, merchant, type, id, amount, paid, amount - paid, "CNY",
                month.atEndOfMonth(), month.toString(), status, now, now, null, project, origin, null));
        return id;
    }
}
