package com.complex.platform.contract;

// 文件版本：V0.05

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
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
    @Autowired private com.complex.platform.finance.FinanceService financeService;
    @Autowired private com.complex.platform.facility.WorkOrderMaterialService materials;
    @Autowired private com.complex.platform.parking.ParkingVoucherSettlement parkingVouchers;
    @Autowired private com.complex.platform.customer.TicketPointsBillingService pointsBilling;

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

    // ---------- 第十八批 GM 段第 1220 条：工单用料、停车抵免、积分发行费等欠款进退租 ----------

    private static final LocalDate EXIT = LocalDate.of(2026, 11, 30);
    private static final YearMonth NOV = YearMonth.of(2026, 11);
    private static final String ORDER = "merchant_service_work_order";

    /** 11-01 起租的酒吧，11 月租金已收清，押金实收 depositCent，待 11-30 退租。 */
    private record Lease(ContractProdFlowFixture flow, String contract, RequestPostProcessor cashier) {
    }

    /**
     * 1220-R1（BSM:1348「押金……只有清退和退租结算时押金才能抵扣欠费」；ENUM:252「押金先抵欠费和违约金」；ENUM:256 列有积分发行费、工单用料费）：
     * 押金 30,000，另欠 11 月工单用料 800、停车抵免 200、积分发行费 100。改前一笔不抵、退 30,000。用料 11-28 领、退租次月以后才结案，仍算 11 月。
     */
    @Test
    void depositOffsetsWorkOrderMaterialParkingAndPointsDebts() throws Exception {
        Lease lease = lease(3_000_000L);
        List<String> debts = merchantDebts(lease.flow());
        lease.flow().moveOut(lease.contract(), EXIT);

        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE source_type = 'deposit_refund' AND counterparty_id = ?",
                Long.class, lease.flow().merchant)).isEqualTo(2_890_000L);
        assertThat(debts).allSatisfy(id -> assertThat(unpaid(id)).isZero());
        assertThat(contracts.listSettlementsByContract(lease.contract()).getFirst().status()).isEqualTo("deposit_offsetting");
    }

    /** 同上但押金只有 500：抵完还欠 600，收到最后 1 元才转已结清（ENUM:252「欠费和违约金都收齐才转「已结清」」）。改前退 500、直接已结清。 */
    @Test
    void settlementClearsOnlyAfterTheLastMerchantDebtIsCollected() throws Exception {
        Lease lease = lease(50_000L);
        String material = merchantDebts(lease.flow()).getFirst();
        lease.flow().moveOut(lease.contract(), EXIT);

        String settlement = contracts.listSettlementsByContract(lease.contract()).getFirst().id();
        assertThat(contracts.findSettlementById(settlement).orElseThrow().status()).isEqualTo("arrears_collecting");
        assertThat(contracts.sumUnpaidSettlementArForMerchant(lease.flow().merchant, NOV)).isEqualTo(60_000L);
        assertThat(unpaid(material)).as("没有到期日的排在最后抵").isEqualTo(60_000L);
        collect(lease.flow(), lease.cashier(), material, 59_900L);
        assertThat(contracts.findSettlementById(settlement).orElseThrow().status()).isEqualTo("arrears_collecting");
        collect(lease.flow(), lease.cashier(), material, 100L);
        assertThat(contracts.findSettlementById(settlement).orElseThrow().status()).isEqualTo("settled");
    }

    /** 1220-R1：五类欠款按到期日进退租清单，没有账期的按到期日所在月；截止月以后的、别店的积分、归属别店的对账差异与押金应收不进。 */
    @Test
    void fiveMerchantDebtSourcesJoinTheSettlementButOthersDoNot() {
        String merchant = "merchant_" + System.nanoTime();
        YearMonth june = YearMonth.of(2026, 6);
        String material = item(merchant, null, "work_order_material", "receivable", june.minusMonths(4), 100L, 0L, null);
        String parking = item(merchant, null, "parking_credit_cost", "receivable", june.minusMonths(3), 200L, 0L, null);
        String points = item("be_seller", merchant, "ticket_points_issuance", june.minusMonths(2), true, 300L, null);
        String bottle = item(merchant, merchant, "saved_bottle_remedy_recovery", june.minusMonths(1), false, 400L, null);
        String difference = item(merchant, null, "reconciliation_difference", june, false, 500L, null);
        item(merchant, null, "parking_credit_cost", "receivable", june.plusMonths(1), 700L, 0L, null);
        item(merchant, merchant, "saved_bottle_remedy_recovery", june.plusMonths(1), false, 700L, null);
        item("be_seller", merchant + "_other", "ticket_points_issuance", june, true, 700L, null);
        item(merchant, merchant + "_other", "reconciliation_difference", june, false, 700L, null);
        item(merchant, null, "contract_deposit", "receivable", june, 700L, 0L, null);

        assertThat(contracts.unpaidSettlementArForMerchant(merchant, june).keySet()).containsExactly(material, parking, points, bottle, difference);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(merchant, june)).isEqualTo(1500L);

        item("be_seller", merchant, "ticket_points_issuance", june.plusMonths(1), true, -300L, points);
        String restated = item("be_seller", merchant, "ticket_points_issuance", june.plusMonths(1), true, 60L, points);
        assertThat(contracts.unpaidSettlementArForMerchant(merchant, june)).doesNotContainKey(points).containsEntry(restated, 60L);
    }

    /**
     * 1220-R2（ENUM:252「押金先抵欠费和违约金」；追-23「算欠费，押金可抵」）：可付日管的是商户付款，押金抵积分账单不看；没结的异议照旧拦。
     */
    @Test
    void depositOffsetsPointsBillBeforePayDayWhileOrdinaryPaymentStillWaits() throws Exception {
        Lease lease = lease(3_000_000L);
        ContractProdFlowFixture flow = lease.flow();
        String bill = pointsBill(flow, 10_000L, LocalDate.of(2099, 12, 10));
        var early = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/finance/ar-ap-items/" + bill + "/payments").with(lease.cashier())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("idempotency_key", flow.key("early"),
                        "amount_cent", 10_000L, "payment_method", "bank_transfer", "bank_flow_ref", flow.key("bank"))))).andReturn().getResponse();
        assertThat(early.getStatus()).isEqualTo(409);
        assertThat(early.getContentAsString(StandardCharsets.UTF_8)).contains("POINTS_BILL_NOT_DUE");

        String billId = bill.substring("arap_".length());
        jdbc.update("INSERT INTO ticket_points_bill_objections (id, bill_id, reason, submitted_by, submitted_at, status)"
                + " VALUES (?, ?, '金额不对', 'u_fixture', now(), 'open')", billId, billId);
        assertThatThrownBy(() -> financeService.offsetReceivablesWithDeposit(flow.merchant, flow.key("cst"), Map.of(bill, 10_000L), 10_000L))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("POINTS_BILL_REVIEW_PENDING"));
        jdbc.update("UPDATE ticket_points_bill_objections SET status = 'resolved', resolved_at = now() WHERE id = ?", billId);

        flow.moveOut(lease.contract(), EXIT);
        assertThat(unpaid(bill)).isZero();
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE source_type = 'deposit_refund' AND counterparty_id = ?",
                Long.class, flow.merchant)).isEqualTo(2_990_000L);
    }

    /** 1220-R2：积分账单的往来方是发行公司、本店只在归属商户上，最后收的是它时结算单也要转已结清。 */
    @Test
    void collectingTheLastPointsBillClearsTheSettlement() throws Exception {
        Lease lease = lease(0L);
        String bill = pointsBill(lease.flow(), 10_000L, LocalDate.of(2026, 12, 15));
        lease.flow().moveOut(lease.contract(), EXIT);
        String settlement = contracts.listSettlementsByContract(lease.contract()).getFirst().id();
        assertThat(contracts.findSettlementById(settlement).orElseThrow().status()).isEqualTo("arrears_collecting");
        collect(lease.flow(), lease.cashier(), bill, 10_000L);
        assertThat(contracts.findSettlementById(settlement).orElseThrow().status()).isEqualTo("settled");
    }

    /**
     * 1220-R3（BSM:1353「全部相关单据收齐并核对完成后，才允许退租结算最后审批通过；缺单时保持待处理」）：用掉没结算的停车抵免 200、没入账的积分
     * 发行费 100（门票 40、商户 60）、领了没结案的用料 800 都是缺单，入一样少一样，全部入完欠费正好 1,100；核对后又领料 100 的，终审照拦。改前直接齐单。
     */
    @Test
    void unpostedParkingPointsAndWorkOrderMaterialAreMissingDocumentsUntilPosted() throws Exception {
        Lease lease = lease(0L);
        ContractProdFlowFixture flow = lease.flow();
        String gift = gift(flow, NOV, null);
        String ticketFee = pointsFee(flow, "ticket", flow.merchant, 4_000L);
        String merchantFee = pointsFee(flow, "merchant", flow.merchant, 6_000L);
        String order = workOrder(flow, flow.merchant, "processing", 80_000L, "2026-11-28T04:00:00Z");
        // 不该拦的：12 月用掉的券、结算价为 0 的券、别家店的积分、已取消的工单、物业承担的工单、北京时间 12-01 零点半才领料的工单。
        gift(flow, NOV.plusMonths(1), 70_000L);
        gift(flow, NOV, 0L);
        pointsFee(flow, "merchant", flow.tenant("别家店" + flow.key("t")), 70_000L);
        workOrder(flow, flow.merchant, "cancelled", 70_000L, "2026-11-28T04:00:00Z");
        workOrder(flow, null, "processing", 70_000L, "2026-11-28T04:00:00Z");
        workOrder(flow, flow.merchant, "processing", 70_000L, "2026-11-30T16:30:00Z");

        String review = flow.post(flow.drafter, "/api/v1/contracts/" + lease.contract() + "/changes", Map.of("idempotency_key", flow.key("exit"),
                "change_type", "move_out", "payload", Map.of("move_out_date", EXIT.toString()), "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "到期前退租")).path("review_id").asText();
        String check = "/api/v1/contracts/settlements/" + contracts.listSettlementsByContract(lease.contract()).getFirst().id() + "/documents-check";
        assertThat(missing(flow, check)).containsExactlyInAnyOrder("2026-11 停车抵免成本", "2026-11 积分发行费", "2026-11 工单用料费");

        jdbc.update("UPDATE parking_vouchers SET bearer_entity_id = ?, hour_price_cent = 10000, settlement_cent = 20000 WHERE voucher_instance_id = ?",
                flow.subject, gift);
        parkingVouchers.postMonth(new com.complex.platform.parking.ParkingVoucherSettlement.MonthGroup(flow.project, flow.merchant, flow.subject,
                flow.subject, NOV.atDay(1)), Instant.now());
        assertThat(missing(flow, check)).containsExactlyInAnyOrder("2026-11 积分发行费", "2026-11 工单用料费");
        postPoints(flow, "merchant", merchantFee, 6_000L);
        assertThat(missing(flow, check)).as("门票那一笔还没入账").containsExactlyInAnyOrder("2026-11 积分发行费", "2026-11 工单用料费");
        postPoints(flow, "ticket", ticketFee, 4_000L);
        assertThat(missing(flow, check)).containsExactly("2026-11 工单用料费");
        materials.postReceivableOnClose(ORDER, order, "工单用料费", flow.project);
        assertThat(missing(flow, check)).isEmpty();
        assertThat(contracts.sumUnpaidSettlementArForMerchant(flow.merchant, NOV)).isEqualTo(110_000L);

        workOrder(flow, flow.merchant, "processing", 10_000L, "2026-11-29T04:00:00Z");
        List<String> approvers = jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND status = 'pending'"
                + " ORDER BY line_code, seq", String.class, review);
        String approve = "/api/v1/platform/supervisor-review/" + review + "/approve";
        for (String approver : approvers.subList(0, approvers.size() - 1)) {
            flow.post(flow.approver(approver), approve, Map.of("idempotency_key", flow.key("decide"), "decision", "approved", "comment", "同意"));
        }
        var last = mockMvc.perform(MockMvcRequestBuilders.post(approve).with(flow.approver(approvers.getLast())).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", flow.key("decide"), "decision", "approved", "comment", "同意"))))
                .andReturn().getResponse();
        assertThat(last.getStatus()).isEqualTo(409);
        assertThat(last.getContentAsString(StandardCharsets.UTF_8)).contains("CONTRACT_SETTLEMENT_DOCUMENTS_INCOMPLETE", "2026-11 工单用料费");
    }

    private Lease lease(long depositCent) throws Exception {
        ContractProdFlowFixture flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        jdbc.update("UPDATE merchants SET merchant_type = 'bar' WHERE id = ?", flow.merchant);
        String contract = flow.draft(Map.of("base_rent_cent", 3_000_000L), NOV.atDay(1), LocalDate.of(2027, 6, 30), flow.shop("ls", 40));
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        com.complex.platform.support.InternalPayDayFixtures.allWorking(jdbc, EXIT, EXIT.plusMonths(4));
        feePlans.issueDue(LocalDate.of(2026, 12, 3).atTime(18, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant());
        RequestPostProcessor cashier = flow.staff("ca", "finance.payment.register");
        for (String id : contracts.listUnpaidArIdsForContract(contract, NOV)) {
            collect(flow, cashier, id, unpaid(id));
        }
        if (depositCent > 0) {
            collect(flow, cashier, jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'contract_deposit' AND source_id = ?",
                    String.class, contract), depositCent);
        }
        com.complex.platform.support.TestSecurityActors.asPlatformAdmin();
        return new Lease(flow, contract, cashier);
    }

    /** 11 月工单用料 800、停车抵免 200、积分发行费 100，均已入账；用料那笔在首位。 */
    private List<String> merchantDebts(ContractProdFlowFixture flow) {
        String material = materials.postReceivableOnClose(ORDER, workOrder(flow, flow.merchant, "closed", 80_000L, "2026-11-28T04:00:00Z"),
                "工单用料费", flow.project);
        return List.of(material, item(flow.merchant, flow.project, "parking_credit_cost", "receivable", NOV, 20_000L, 0L, null),
                pointsBill(flow, 10_000L, LocalDate.of(2026, 12, 15)));
    }

    private long unpaid(String id) {
        return finance.findArApItemById(id).orElseThrow().unpaidAmountCent();
    }

    /** 齐单核对报出的缺项，通过即为空。 */
    private List<String> missing(ContractProdFlowFixture flow, String check) throws Exception {
        var response = mockMvc.perform(MockMvcRequestBuilders.post(check).with(flow.drafter).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", flow.key("check"))))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        com.complex.platform.support.TestSecurityActors.asPlatformAdmin();
        if (response.getStatus() == 200) {
            return List.of();
        }
        assertThat(body).contains("CONTRACT_SETTLEMENT_DOCUMENTS_INCOMPLETE");
        return List.of(json.readTree(body).path("message").asText().split("：")[1].split("、"));
    }

    /** 本店赠出、month 用掉、还没结算的停车抵免券；cent 为空即内部价还没定。 */
    private String gift(ContractProdFlowFixture flow, YearMonth month, Long cent) {
        String id = flow.key("pv");
        Timestamp used = Timestamp.from(month.atDay(20).atTime(15, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant());
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())", id, "enc:v1:" + id);
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, status, transferable, created_at, updated_at)"
                + " VALUES (?, '停车抵免券', 'parking', 'parking_payment', 'none', 'active', FALSE, now(), now())", id);
        jdbc.update("INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, source_ref, status, issued_at, redeemed_at, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, 'parking_open_gift', 'fixture', 'redeemed', ?, ?, now(), now())", id, id, id, id, used, used);
        jdbc.update("INSERT INTO parking_sessions (id, project_id, vendor_session_ref, plate_no, entered_at, exited_at, status) VALUES (?, ?, ?, '粤A00001', ?, ?, 'exited')",
                id, flow.project, id, used, used);
        jdbc.update("INSERT INTO parking_vouchers (voucher_instance_id, project_id, customer_id, credit_minutes, bar_id, reservation_id, business_date, entered_from,"
                + " entered_until, receiver_entity_id, settlement_cent, cost_month, used_session_id, used_at, offset_hours) VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 2)",
                id, flow.project, id, flow.merchant, id, month.atDay(20), used, used, flow.subject, cent, month.atDay(1), id, used);
        return id;
    }

    /** 11-20 转可用、还没进账单的积分发行费；kind 为 ticket（门票）或 merchant（商户消费）。 */
    private String pointsFee(ContractProdFlowFixture flow, String kind, String merchant, long cent) {
        String id = flow.key("mcr");
        Timestamp at = Timestamp.from(Instant.parse("2026-11-20T04:00:00Z"));
        jdbc.update("INSERT INTO ticket_reward_config_versions (id, kind, business_format, version, payload, effective_at, status, created_by, created_at)"
                + " VALUES (?, 'merchant_points', 'bar', ?, '{}', ?, 'approved', 'u_fixture', now())", id, "V" + System.nanoTime() + ".01",
                Timestamp.from(Instant.parse("2001-01-01T00:00:00Z").plusSeconds(System.nanoTime() / 1000 % 500_000_000L)));
        if ("ticket".equals(kind)) {
            // 门票奖励前面还有订单、票与核销一串单据，本用例只看发行费事实，随测试事务回滚。
            jdbc.execute("ALTER TABLE ticket_points_issuance_fees DROP CONSTRAINT ticket_points_issuance_fees_reward_id_fkey");
        } else {
            jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())", id, "enc:v1:" + id);
            jdbc.update("INSERT INTO merchant_consumption_rewards (id, source_type, source_id, customer_id, merchant_id, project_id, business_format,"
                    + " effective_amount_cent, points_rule_id, wait_rule_id, level_multiplier_bp, birthday_multiplier_bp, paid_at, base_points, points, growth, waiting_hours,"
                    + " completed_at, available_at, status, created_at) VALUES (?, 'bar_bill', ?, ?, ?, ?, 'bar', 100000, ?, ?, 10000, 10000, ?, 100, 100, 0, 24, ?, ?, 'confirmed', ?)",
                    id, id, id, merchant, flow.project, id, id, at, at, at, at);
        }
        jdbc.update("INSERT INTO " + kind + "_points_issuance_fees (reward_id, price_version_id, seller_entity_id, seller_merchant_id, receiver_entity_id, project_id,"
                + " points, unit_price_cent, amount_cent, confirmed_at) VALUES (?, ?, ?, ?, ?, ?, 100, 1, ?, ?)", id, id, flow.subject, merchant, flow.subject,
                flow.project, cent, at);
        return id;
    }

    /** 该笔发行费进 11 月账单，异议期满入账。 */
    private void postPoints(ContractProdFlowFixture flow, String kind, String fee, long cent) {
        String bill = monthlyBill(flow, kind, cent, LocalDate.of(2026, 12, 15));
        jdbc.update("INSERT INTO " + kind + "_points_monthly_bill_items (reward_id, bill_id) VALUES (?, ?)", fee, bill);
        assertThat(pointsBilling.finalizeDue(bill, Instant.now())).isTrue();
    }

    /** 已入账的 11 月积分账单，返回台账项编号。 */
    private String pointsBill(ContractProdFlowFixture flow, long cent, LocalDate due) {
        String arap = financeService.recordTicketPointsIssuanceBill(monthlyBill(flow, "merchant", cent, due));
        jdbc.update("UPDATE ticket_points_monthly_bills SET ar_ap_item_id = ? WHERE id = ?", arap, arap.substring("arap_".length()));
        return arap;
    }

    private String monthlyBill(ContractProdFlowFixture flow, String kind, long cent, LocalDate due) {
        String id = flow.key("tpmb");
        jdbc.update("INSERT INTO ticket_points_billing_rules (id, version, effective_month, statement_day, objection_working_days, minimum_days, maximum_days, pay_days,"
                + " status, created_by, created_at, approved_at) VALUES (?, ?, DATE '2026-11-01', 1, 10, 1, 30, '{5,15,25}', 'approved', 'u_fixture', now(), now())"
                + " ON CONFLICT DO NOTHING", id, id);
        jdbc.update("INSERT INTO ticket_points_monthly_bills (id, billing_month, billing_rule_id, seller_entity_id, seller_merchant_id, receiver_entity_id, project_id,"
                + " amount_cent, created_at, visible_at, objection_deadline, due_date, fee_kind) SELECT ?, DATE '2026-11-01', id, ?, ?, ?, ?, ?, now(),"
                + " TIMESTAMPTZ '2026-12-01 10:00:00+08', DATE '2026-12-11', ?, ? FROM ticket_points_billing_rules WHERE effective_month = DATE '2026-11-01'",
                id, flow.subject, flow.merchant, flow.subject, flow.project, cent, due, kind);
        return id;
    }

    /** 领过一次料、成本 cent 的商户服务工单；bearer 为空即物业承担。编号短是因为台账编号只留前 40 位。 */
    private String workOrder(ContractProdFlowFixture flow, String bearer, String status, long cent, String issuedAt) {
        String id = "wo" + System.nanoTime();
        jdbc.update("INSERT INTO merchant_service_work_orders (id, merchant_id, work_order_type, priority, status, title, description, reported_by_user_id,"
                + " reported_channel, created_at, updated_at) VALUES (?, ?, 'repair', 'low', ?, '修水管', '换接头', 'u_fixture', 'web', now(), now())", id, flow.merchant, status);
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, created_at, updated_at) VALUES (?, ?, 'material', '个', 'active', now(), now())",
                id, "水管接头" + id);
        jdbc.update("INSERT INTO inventory_stock_movements (id, movement_type, item_id, source_location_id, quantity, business_type, business_id, unit_cost_cent,"
                + " total_cost_cent, status, created_at) VALUES (?, 'outbound', ?, 'loc_fixture', 1, ?, ?, ?, ?, 'completed', ?)", id, id, ORDER, id, cent, cent,
                Timestamp.from(Instant.parse(issuedAt)));
        jdbc.update("INSERT INTO work_order_cost_bearers (business_type, work_order_id, cost_bearer, merchant_id, marked_by) VALUES (?, ?, ?, ?, 'u_fixture')",
                ORDER, id, bearer == null ? "property" : "merchant", bearer);
        return id;
    }

    /** 应收一笔，往来方与归属商户分开给；period 为 false 时没有账期，只有月末到期日。 */
    private String item(String counterparty, String merchant, String type, YearMonth month, boolean period, long amount, String origin) {
        String id = "arap_termination_debt_" + System.nanoTime();
        Instant now = Instant.now();
        finance.appendArApItem(new ArApItemRecord(id, id, "receivable", counterparty, type, id, amount, 0L, amount, "CNY", month.atEndOfMonth(),
                period ? month.toString() : null, amount < 0L ? "reversed" : "pending_collection", now, now, merchant, null, origin, null));
        return id;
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
