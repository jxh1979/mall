package com.complex.platform.contract;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.RoleRecord;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.LocalZone;
import com.complex.platform.complaint.ComplaintRecipients;
import com.complex.platform.contract.MerchantEvictionLine.Line;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.MerchantFeePostings;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.merchantportal.MerchantFeeStatementService;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 GS 段第 1119 条 1119-R2～R4（BSM:1348 两条清退线；PGM:538「逾期可账龄统计与提醒」）：测算、每日提醒、到线名单。
 * 合同走真实起草、审批、生效，租金与车位月租走真实出账（次月 3 日），押金与账单走真实收款；账单月份都已过去（已出账按数据库当前时刻判断）。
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
class MerchantEvictionLineProdHttpTests {

    private static final YearMonth JUL = YearMonth.of(2026, 7);
    private static final YearMonth AUG = YearMonth.of(2026, 8);
    private static final YearMonth SEP = YearMonth.of(2026, 9);
    private static final YearMonth OCT = YearMonth.of(2026, 10);
    private static final YearMonth NOV = YearMonth.of(2026, 11);
    private static final String CHANGE = "contract.change.manage";
    private static final String LIST = "/api/v1/contracts/eviction-line";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;
    @Autowired private MerchantFeePostings feePostings;
    @Autowired private ContractRepository contracts;
    @Autowired private ContractService contractService;
    @Autowired private ContractExpiryJob job;
    @Autowired private FinanceRepository finance;
    @Autowired private FinanceService financeService;
    @Autowired private AccessRepository access;
    @Autowired private JdbcStaffRepository staff;
    @Autowired private ComplaintRecipients recipients;
    @Autowired private AuditEventService audit;
    @Autowired private MerchantFeeStatementService feeStatements;
    @Autowired private MerchantEvictionLine eviction;

    // ---------- 1119-R2 两条清退线 ----------

    /** 甲店：月租 20,000、车位 5,000、能源 3,000，押金 60,000。正好等于一个月应缴、正好两个月都不算到线，多 1 分才算。 */
    @Test
    void fixedRentShopReachesTheDepositLineOnlyPastTheExactMonth() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = lease(flow, "jia", SEP, Map.of("base_rent_cent", 2_000_000L, "parking_monthly_cent", 500_000L));
        payDeposit(flow, contract, 6_000_000L);
        issue(SEP);
        energy(flow, contract, SEP, 300_000L);
        LocalDate september = due(flow, SEP);
        assertThat(line(flow, september.plusDays(1))).as("欠 28,000，余 32,000").isNull();
        issue(OCT);
        energy(flow, contract, OCT, 300_000L);
        LocalDate october = due(flow, OCT);
        assertThat(line(flow, october)).as("到期日当天不算欠").isNull();

        Line twoMonths = line(flow, october.plusDays(1));
        assertThat(twoMonths).as("欠 56,000，余 4,000").isNotNull();
        assertThat(twoMonths.projectName()).isEqualTo(jdbc.queryForObject("SELECT name FROM projects WHERE id = ?", String.class, flow.project));
        assertThat(twoMonths.merchantId()).isEqualTo(flow.merchant);
        assertThat(twoMonths.merchantName()).isEqualTo(merchantName(flow.merchant));
        assertThat(twoMonths.contractIds()).containsExactly(contract);
        assertThat(List.of(twoMonths.arrearsCent(), twoMonths.depositCent(), twoMonths.monthlyCent())).containsExactly(5_600_000L, 6_000_000L, 2_800_000L);
        assertThat(twoMonths.oldestDueDate()).isEqualTo(september);
        assertThat(twoMonths.reason()).as("折 2.00 个月，没超过两个月")
                .isEqualTo("押金 60,000.00 元减去逾期欠费 56,000.00 元后，不够一个月应缴的 28,000.00 元");

        item(flow.project, flow.merchant, "work_order_material", flow.key("wo"), SEP, september, 400_000L, null);
        assertThat(line(flow, september.plusDays(1))).as("欠 32,000，余 28,000 正好一个月").isNull();
        item(flow.project, flow.merchant, "work_order_material", flow.key("wo"), SEP, september, 1L, null);
        assertThat(line(flow, september.plusDays(1))).as("再多 1 分").isNotNull();
        assertThat(line(flow, september.plusDays(1)).reason())
                .isEqualTo("押金 60,000.00 元减去逾期欠费 32,000.01 元后，不够一个月应缴的 28,000.00 元");
    }

    /** 乙店：8 月 1 日开租、8 至 9 月免租，月租 30,000、车位 4,000、能源 1,000，押金 90,000。免租月按实际账单，出了租金账单一个月应缴当场变大。 */
    @Test
    void newShopInRentFreeMonthsIsMeasuredByItsActualBills() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = lease(flow, "yi", AUG, Map.of("base_rent_cent", 3_000_000L, "parking_monthly_cent", 400_000L,
                "rent_free_start", "2026-08-01", "rent_free_end", "2026-09-30"));
        payDeposit(flow, contract, 9_000_000L);
        issue(AUG);
        energy(flow, contract, AUG, 100_000L);
        assertThat(line(flow, due(flow, AUG))).as("首期账单没过期").isNull();
        issue(SEP);
        energy(flow, contract, SEP, 100_000L);
        assertThat(monthly(flow, contract)).isEqualTo(500_000L);
        assertThat(line(flow, due(flow, SEP).plusDays(1))).as("欠 10,000，折 2.00 个月").isNull();
        issue(OCT);
        energy(flow, contract, OCT, 100_000L);
        assertThat(monthly(flow, contract)).isEqualTo(3_500_000L);
        assertThat(line(flow, due(flow, OCT).plusDays(1))).as("欠 45,000，余 45,000、折 1.29 个月").isNull();
        issue(NOV);
        energy(flow, contract, NOV, 100_000L);

        Line both = line(flow, due(flow, NOV).plusDays(1));
        assertThat(both).as("欠 80,000").isNotNull();
        assertThat(both.arrearsCent()).isEqualTo(8_000_000L);
        assertThat(both.reason()).isEqualTo("押金 90,000.00 元减去逾期欠费 80,000.00 元后，不够一个月应缴的 35,000.00 元；"
                + "逾期欠费折合 2.29 个月应缴，超过约定的 2 个月");
    }

    /** 丙店：只收抽成，押金 60,000。9 月 27,000 逾期折 1.00 个月；10 月只有 12,000，同一笔欠费折成 2.25 个月。 */
    @Test
    void turnoverOnlyShopReachesTheMonthsLineWhenItsLatestBillShrinks() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = turnoverLease(flow, "bing", 6_000_000L, Map.of("rent_billing_mode", "turnover_only", "parking_monthly_cent", 300_000L));
        payDeposit(flow, contract, 6_000_000L);
        issue(SEP);
        LocalDate september = due(flow, SEP);
        rent(flow, contract, SEP, september, 2_400_000L);
        assertThat(line(flow, september.plusDays(1))).as("欠 27,000，折 1.00 个月").isNull();
        issue(OCT);
        rent(flow, contract, OCT, due(flow, OCT), 900_000L);

        Line months = line(flow, september.plusDays(1));
        assertThat(months).as("一个月应缴变成 12,000").isNotNull();
        assertThat(months.monthlyCent()).isEqualTo(1_200_000L);
        assertThat(months.reason()).as("余 33,000，押金那条没到").isEqualTo("逾期欠费折合 2.25 个月应缴，超过约定的 2 个月");
    }

    /** 只欠工单用料、存酒赔付不启动；按月账单逾期以后一并计入，存酒赔付那笔台账没写综合体也算。 */
    @Test
    void oneOffDebtsAloneDoNotStartButCountOnceMonthlyBillsAreOverdue() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = lease(flow, "oneoff", SEP, Map.of("base_rent_cent", 2_000_000L));
        payDeposit(flow, contract, 6_000_000L);
        LocalDate before = LocalDate.of(2026, 9, 10);
        item(flow.project, flow.merchant, "work_order_material", flow.key("wo"), AUG, before, 4_000_000L, null);
        item(null, flow.merchant, "saved_bottle_remedy_recovery", flow.key("bottle"), null, before, 500_000L, null);
        issue(SEP);
        LocalDate september = due(flow, SEP);
        assertThat(line(flow, september)).as("欠 45,000 但按月账单没逾期").isNull();

        Line started = line(flow, september.plusDays(1));
        assertThat(started).isNotNull();
        assertThat(started.arrearsCent()).as("房租 20,000、用料 40,000、存酒赔付 5,000").isEqualTo(6_500_000L);
        assertThat(started.oldestDueDate()).as("最早一张逾期的按月账单").isEqualTo(september);
    }

    /** 押金没收到按 0 算、收到多少按多少算；冲正的账单不算、重述的按新行算；到期日后移的不算逾期。 */
    @Test
    void depositCountsWhatWasCollectedAndReversedOrPostponedBillsDropOut() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = lease(flow, "deposit", SEP, Map.of("base_rent_cent", 2_000_000L, "parking_monthly_cent", 500_000L));
        issue(SEP);
        LocalDate september = due(flow, SEP);
        LocalDate asOf = september.plusDays(1);
        Line unpaid = line(flow, asOf);
        assertThat(unpaid).as("押金一分没收").isNotNull();
        assertThat(unpaid.reason()).isEqualTo("押金 0.00 元减去逾期欠费 25,000.00 元后，不够一个月应缴的 25,000.00 元");
        payDeposit(flow, contract, 3_000_000L);
        assertThat(line(flow, asOf).depositCent()).isEqualTo(3_000_000L);

        String original = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'contract_rent' AND counterparty_id = ?",
                String.class, flow.merchant);
        String source = jdbc.queryForObject("SELECT source_id FROM ar_ap_items WHERE id = ?", String.class, original);
        item(flow.project, flow.merchant, "contract_rent", source, SEP, september, -2_000_000L, original);
        assertThat(line(flow, asOf)).as("租金冲掉，只剩车位月租 5,000").isNull();
        String restated = item(flow.project, flow.merchant, "contract_rent", source, SEP, september, 1_800_000L, original);
        Line corrected = line(flow, asOf);
        assertThat(corrected).isNotNull();
        assertThat(List.of(corrected.arrearsCent(), corrected.monthlyCent())).containsExactly(2_300_000L, 2_300_000L);

        jdbc.update("UPDATE ar_ap_items SET due_date = ? WHERE id = ?", asOf.plusDays(10), restated);
        assertThat(line(flow, asOf)).as("只有车位月租逾期").isNull();
    }

    /** 同一商户在两个综合体各有合同：账单与清退月数各算各的，不合并。 */
    @Test
    void twoProjectsOfOneMerchantAreMeasuredSeparately() throws Exception {
        ContractProdFlowFixture first = flow();
        String here = lease(first, "here", SEP, Map.of("base_rent_cent", 2_000_000L));
        ContractProdFlowFixture second = flow();
        String there = second.draftFor(first.merchant, Map.of("base_rent_cent", 2_000_000L), SEP.atDay(1), LocalDate.of(2027, 8, 31),
                second.shop("there", 40));
        effective(second, there);
        payDeposit(first, here, 6_000_000L);
        contracts.saveDepositRefundWaitSetting(new DepositRefundWaitSettingRecord(second.project, 30, 1, 60, 1, 1, 6), "u_fixture");
        issue(SEP);
        issue(OCT);
        LocalDate asOf = due(first, OCT).plusDays(1);

        assertThat(line(first, asOf)).as("欠两个月，约定两个月").isNull();
        Line other = line(second, asOf);
        assertThat(other).as("同样欠两个月，约定一个月").isNotNull();
        assertThat(other.contractIds()).containsExactly(there);
        assertThat(List.of(other.arrearsCent(), other.depositCent(), other.monthlyCent())).containsExactly(4_000_000L, 6_000_000L, 2_000_000L);
        assertThat(other.reason()).isEqualTo("逾期欠费折合 2.00 个月应缴，超过约定的 1 个月");
    }

    /** 同一综合体两份合同：一份在审提前终止只少列那一份、金额不变；两份都在审整家不列；驳回后重新列出。 */
    @Test
    void contractsAlreadyUnderTerminationReviewAreLeftOut() throws Exception {
        ContractProdFlowFixture flow = flow();
        String one = lease(flow, "one", SEP, Map.of("base_rent_cent", 2_000_000L));
        String two = lease(flow, "two", SEP, Map.of("base_rent_cent", 1_000_000L));
        issue(SEP);
        LocalDate asOf = due(flow, SEP).plusDays(1);
        Line before = line(flow, asOf);
        assertThat(before).isNotNull();
        assertThat(before.contractIds()).containsExactlyInAnyOrder(one, two);

        terminate(flow, one);
        Line partly = line(flow, asOf);
        assertThat(partly.contractIds()).containsExactly(two);
        assertThat(partly.reason()).as("金额照全部合同算").isEqualTo(before.reason());
        String review = terminate(flow, two);
        assertThat(line(flow, asOf)).isNull();
        flow.reject(review);
        assertThat(line(flow, asOf).contractIds()).containsExactly(two);
    }

    /** 一份固定租金、一份只收抽成：固定那份下月租金先出账，抽成那份仍按自己最近一期算，不会只剩固定那份。 */
    @Test
    void eachContractKeepsItsOwnLatestBillWhenBillingDaysDiffer() throws Exception {
        ContractProdFlowFixture flow = flow();
        String fixed = lease(flow, "gd", SEP, Map.of("base_rent_cent", 2_000_000L));
        payDeposit(flow, fixed, 6_000_000L);
        String share = turnoverLease(flow, "cc", 9_000_000L, Map.of("rent_billing_mode", "turnover_only"));
        payDeposit(flow, share, 9_000_000L);
        issue(SEP);
        LocalDate september = due(flow, SEP);
        rent(flow, share, SEP, september, 3_000_000L);
        assertThat(line(flow, september.plusDays(1))).as("欠 50,000，折 1.00 个月").isNull();
        issue(OCT);
        assertThat(line(flow, september.plusDays(1))).as("只有固定那份出了 10 月").isNull();
        rent(flow, share, OCT, due(flow, OCT), 2_500_000L);

        Line both = line(flow, due(flow, OCT).plusDays(1));
        assertThat(both).as("欠 95,000").isNotNull();
        assertThat(List.of(both.arrearsCent(), both.depositCent(), both.monthlyCent())).containsExactly(9_500_000L, 15_000_000L, 4_500_000L);
    }

    /** 两份退掉一份：剩下那份按自己的账单算，退掉那份的房租、车位月租、独立物业费都不再算进来。 */
    @Test
    void movedOutContractNoLongerCountsInTheMonthlyDue() throws Exception {
        ContractProdFlowFixture flow = flow();
        String gone = lease(flow, "gone", OCT, Map.of("base_rent_cent", 2_000_000L, "parking_monthly_cent", 300_000L));
        payDeposit(flow, gone, 6_000_000L);
        String stays = lease(flow, "stays", OCT, Map.of("base_rent_cent", 1_000_000L));
        payDeposit(flow, stays, 3_000_000L);
        issue(OCT);
        flow.moveOut(gone, OCT.atEndOfMonth());
        Line none = line(flow, due(flow, OCT).plusDays(1));
        assertThat(none).as("只欠 10,000，余 20,000，剩下那份一个月 10,000").isNull();
        issue(NOV);
        assertThat(line(flow, due(flow, NOV).plusDays(1))).as("欠 20,000，余 10,000 正好一个月").isNull();
        assertThat(monthly(flow, stays)).isEqualTo(1_000_000L);

        String fee = item(flow.project, flow.merchant, "property_fee", flow.key("pf"), OCT, due(flow, NOV), 700_000L, null);
        jdbc.update("INSERT INTO property_fee_bills (id, project_id, period, merchant_id, area_square_meter, rate_per_square_meter_cent, amount_cent,"
                + " ar_ap_item_id, segments) VALUES (?, ?, '2026-10', ?, 70, 10000, 700000, ?, jsonb_build_array("
                + "jsonb_build_object('contractId', ?::text, 'amountCent', 500000), jsonb_build_object('contractId', ?::text, 'amountCent', 200000)))",
                flow.key("pfb"), flow.project, flow.merchant, fee, gone, stays);
        assertThat(monthly(flow, stays)).as("10 月独立物业费 7,000 里剩下那份 2,000").isEqualTo(1_200_000L);
    }

    /** 换过铺位的合同，原合同与子合同算一份：每项取两边最近一期，不算两遍，子合同先出了房租也不漏原合同的能源费。 */
    @Test
    void amendedContractAndItsSuccessorAreMeasuredAsOne() throws Exception {
        ContractProdFlowFixture flow = flow();
        String parent = lease(flow, "parent", SEP, Map.of("base_rent_cent", 2_000_000L));
        issue(SEP);
        energy(flow, parent, SEP, 300_000L);
        String child = lease(flow, "child", OCT, Map.of("base_rent_cent", 2_500_000L));
        jdbc.update("UPDATE contracts SET lifecycle_status = 'amended' WHERE id = ?", parent);
        contracts.voidUnpaidRentBills(List.of(parent), OCT.toString(), List.of("rent"), "换铺位重排");
        jdbc.update("UPDATE contracts SET rent_terms = rent_terms || jsonb_build_object('parentContractId', ?::text) WHERE id = ?", parent, child);
        LocalDate asOf = due(flow, SEP).plusDays(1);
        assertThat(line(flow, asOf)).as("子合同还没出账").extracting(Line::monthlyCent).isEqualTo(2_300_000L);
        issue(OCT);
        assertThat(line(flow, asOf)).as("子合同 10 月房租、原合同 9 月能源费").extracting(Line::monthlyCent).isEqualTo(2_800_000L);
    }

    /**
     * 一个月应缴只取各项最近一期：能源费晚一期照算，按票计的早一个月照算、停了三个月的不算；追溯调整行、退款冲正应付不算，追溯调整行逾期后计入欠费。
     */
    @Test
    void monthlyDueTakesTheLatestBillOfEachFeeOnly() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = lease(flow, "monthly", SEP, Map.of("base_rent_cent", 2_000_000L));
        issue(SEP);
        issue(OCT);
        LocalDate september = due(flow, SEP);
        energy(flow, contract, SEP, 300_000L);
        assertThat(monthly(flow, contract)).as("租金 10 月、能源费 9 月").isEqualTo(2_300_000L);
        item(flow.project, flow.merchant, "parking_credit_cost", flow.key("pc"), SEP, september, 100_000L, null);
        assertThat(monthly(flow, contract)).as("停车抵免早一个月").isEqualTo(2_400_000L);
        item(flow.project, flow.merchant, "single_bar_service_fee", flow.key("sbf"), JUL, september.plusMonths(2), 1_000_000L, null);
        String reversal = "arap_ev_" + System.nanoTime();
        finance.appendArApItem(new ArApItemRecord(reversal, reversal, "payable", flow.merchant, "turnover_rent_reversal", flow.key("trr"), 400_000L,
                0L, 400_000L, "CNY", september, NOV.toString(), "pending_payment", Instant.now(), Instant.now(), null, flow.project, null, null));
        String retro = item(flow.project, flow.merchant, "single_bar_service_fee", flow.key("retro"), OCT, september, 700_000L, null);
        String application = flow.key("scra");
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'channel_fee', ?, DATE '2026-05-01', DATE '2026-05-31', '合同晚签', 'executed', 'u_fixture',"
                + " 'late_contract', '支付通路费')", application, application);
        jdbc.update("INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, original_months)"
                + " VALUES (?, ?, 'adjust', 'collect', ARRAY['2026-05']::text[])", retro, application);
        assertThat(monthly(flow, contract)).as("停卖三个月的服务费、追溯调整、退款冲正都不算").isEqualTo(2_400_000L);
        String reopened = item(flow.project, flow.merchant, "single_bar_service_fee", flow.key("late"), OCT, september.plusMonths(1), 1_020_000L, null);
        String feeMonth = flow.key("sbfm");
        jdbc.update("INSERT INTO single_bar_service_fee_months (id, project_id, bar_merchant_id, billing_month) VALUES (?, ?, ?, DATE '2026-08-01')",
                feeMonth, flow.project, flow.merchant);
        jdbc.update("INSERT INTO single_bar_service_fee_adjustments (refund_id, month_id, accounting_period, before_cent, after_cent, supplement_item_id,"
                + " supplement_cent, reopened_cent) VALUES (?, ?, '2026-10', 1000000, 1020000, ?, 20000, 1000000)", flow.key("sbfl"), feeMonth, reopened);
        assertThat(monthly(flow, contract)).as("8 月服务费没付，渠道单晚到、10 月作废重开").isEqualTo(2_400_000L);
        item(flow.project, flow.merchant, "single_bar_service_fee", flow.key("late"), OCT, september.plusMonths(1), -1_020_000L, reopened);
        item(flow.project, flow.merchant, "single_bar_service_fee", flow.key("late"), OCT, september.plusMonths(1), 900_000L, reopened);
        assertThat(monthly(flow, contract)).as("重开那张又因退票冲小").isEqualTo(2_400_000L);

        Line line = line(flow, september.plusDays(1));
        assertThat(line).isNotNull();
        assertThat(line.arrearsCent()).as("9 月租金、能源、停车抵免与追溯调整").isEqualTo(3_100_000L);
        assertThat(line.monthlyCent()).isEqualTo(2_400_000L);
    }

    // ---------- 1119-R3 每日提醒 ----------

    /** 到线当天给管这个综合体、能发起合同变更的人各发一条；重跑、次日不重发；付掉让欠费越线的那张仍在线上，再发一条。 */
    @Test
    void dailyJobRemindsEachHolderOncePerBillCrossingTheLine() throws Exception {
        ContractProdFlowFixture flow = flow();
        lease(flow, "remind", SEP, Map.of("base_rent_cent", 2_000_000L, "parking_monthly_cent", 500_000L));
        RequestPostProcessor cashier = flow.staff("ca", "finance.payment.register");
        String manager = holder("在管", "staff", flow.project, null, "active");
        List<String> others = List.of(holder("别处", "staff", otherProject(), null, "active"),
                holder("商户", "staff", flow.project, flow.merchant, "active"), holder("外包", "outsourced_vendor", flow.project, null, "active"),
                holder("停用", "staff", flow.project, null, "disabled"));
        issue(SEP);
        LocalDate september = due(flow, SEP);
        job.runOnce(september);
        assertThat(notices(manager)).as("没到线").isEmpty();
        assertThat(audited(flow.merchant)).isZero();

        job.runOnce(september.plusDays(1));
        String name = merchantName(flow.merchant);
        assertThat(notices(manager)).singleElement().satisfies(notice -> {
            assertThat(notice.get("title")).isEqualTo("商户欠费到了清退线：" + name);
            assertThat(notice.get("body")).isEqualTo(jdbc.queryForObject("SELECT name FROM projects WHERE id = ?", String.class, flow.project) + "的" + name
                    + "：押金 0.00 元减去逾期欠费 25,000.00 元后，不够一个月应缴的 25,000.00 元。最早一张逾期账单 " + september
                    + " 到期。请到「合同生命周期工作台」的「变更与结算」办提前终止。");
            assertThat(notice.get("notice_type")).isEqualTo("system_notice");
        });
        assertThat(others).allSatisfy(profile -> assertThat(notices(profile)).isEmpty());
        assertThat(audited(flow.merchant)).isEqualTo(1);

        jdbc.update("UPDATE employee_notices SET consent_status = 'acknowledged' WHERE staff_profile_id = ?", manager);
        job.runOnce(september.plusDays(1));
        job.runOnce(september.plusDays(2));
        assertThat(notices(manager)).singleElement().satisfies(notice -> assertThat(notice.get("consent_status")).isEqualTo("acknowledged"));
        assertThat(audited(flow.merchant)).isEqualTo(1);

        payOff(flow, cashier, line(flow, september.plusDays(2)).crossingItemId());
        job.runOnce(september.plusDays(3));
        assertThat(notices(manager)).as("还有一张没付，仍在线上").hasSize(2);
        assertThat(audited(flow.merchant)).isEqualTo(2);
    }

    /** 提醒后补交到线下，只留最早那张有异议的能源费没付；以后又欠到线，要再提醒一次。 */
    @Test
    void shopReachingTheLineAgainIsRemindedEvenIfItsOldestBillIsStillUnpaid() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = lease(flow, "again", AUG, Map.of("base_rent_cent", 2_000_000L, "parking_monthly_cent", 500_000L));
        payDeposit(flow, contract, 6_000_000L);
        RequestPostProcessor cashier = flow.staff("ca", "finance.payment.register");
        String manager = holder("在管", "staff", flow.project, null, "active");
        issue(AUG);
        issue(SEP);
        String disputed = energy(flow, contract, AUG, 300_000L);
        jdbc.update("UPDATE ar_ap_items SET due_date = due_date - 1 WHERE id = ?", disputed);
        energy(flow, contract, SEP, 300_000L);
        LocalDate first = due(flow, SEP).plusDays(1);
        job.runOnce(first);
        assertThat(notices(manager)).as("欠 56,000，余 4,000").hasSize(1);

        for (String id : contracts.listUnpaidArIdsForContract(contract, null)) {
            if (!id.equals(disputed)) {
                payOff(flow, cashier, id);
            }
        }
        job.runOnce(first.plusDays(1));
        assertThat(line(flow, first.plusDays(1))).as("只欠 3,000").isNull();
        issue(OCT);
        issue(NOV);
        energy(flow, contract, OCT, 300_000L);
        energy(flow, contract, NOV, 300_000L);
        LocalDate again = due(flow, NOV).plusDays(1);
        assertThat(line(flow, again).arrearsCent()).as("最早那张还是 8 月能源费").isEqualTo(5_900_000L);
        job.runOnce(again);
        job.runOnce(again.plusDays(1));
        assertThat(notices(manager)).as("欠 59,000，余 1,000，又到线").hasSize(2);
        assertThat(audited(flow.merchant)).isEqualTo(2);
    }

    /** 一家发通知出错只跳过这一家，出账与别家照常。 */
    @Test
    void oneFailedReminderDoesNotStopTheRest() throws Exception {
        ContractProdFlowFixture flow = flow();
        String neighbour = flow.tenant("隔壁店" + System.nanoTime());
        lease(flow, "first", SEP, Map.of("base_rent_cent", 2_000_000L));
        effective(flow, flow.draftFor(neighbour, Map.of("base_rent_cent", 2_000_000L), SEP.atDay(1), LocalDate.of(2027, 8, 31), flow.shop("next", 40)));
        String manager = holder("在管", "staff", flow.project, null, "active");
        issue(SEP);
        LocalDate asOf = due(flow, SEP).plusMonths(1);
        for (String failing : List.of(flow.merchant, neighbour)) {
            jdbc.update("DELETE FROM employee_notices WHERE staff_profile_id = ?", manager);
            JdbcStaffRepository broken = mock(JdbcStaffRepository.class, delegatesTo(staff));
            doThrow(new QueryTimeoutException("连接中断")).when(broken)
                    .saveNotice(argThat(notice -> notice != null && notice.title().endsWith(merchantName(failing))));
            ContractExpiryJob daily = new ContractExpiryJob(contractService, false);
            ReflectionTestUtils.setField(daily, "feePlans", feePlans);
            ReflectionTestUtils.setField(daily, "feePostings", feePostings);
            ReflectionTestUtils.setField(daily, "evictionLine",
                    new MerchantEvictionLine(jdbc, contracts, feeStatements, financeService, recipients, broken, audit));

            assertThatCode(() -> daily.runOnce(asOf)).doesNotThrowAnyException();

            String served = failing.equals(neighbour) ? flow.merchant : neighbour;
            assertThat(notices(manager)).singleElement()
                    .satisfies(notice -> assertThat(notice.get("title")).isEqualTo("商户欠费到了清退线：" + merchantName(served)));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'contract_rent' AND project_id = ? AND accounting_period = ?",
                Integer.class, flow.project, OCT.toString())).as("当天该出的账照出").isEqualTo(2);
    }

    // ---------- 1119-R4 到线名单 ----------

    /** 名单只给持「发起合同变更」且管得到该综合体的平台员工；没人收通知也看得到；发起提前终止或付清后不再列。 */
    @Test
    void listShowsReachableShopsUntilTerminationIsRaisedOrDebtIsPaid() throws Exception {
        ContractProdFlowFixture flow = flow();
        String contract = lease(flow, "list", SEP, Map.of("base_rent_cent", 2_000_000L));
        issue(SEP);
        issue(OCT);
        LocalDate september = due(flow, SEP);
        job.runOnce(due(flow, OCT).plusDays(1));

        JsonNode row = only(flow.drafter, flow);
        assertThat(row.path("project_name").asText()).startsWith("合同流水综合体");
        assertThat(row.path("merchant_id").asText()).isEqualTo(flow.merchant);
        assertThat(row.path("merchant_name").asText()).isEqualTo(merchantName(flow.merchant));
        assertThat(row.path("contract_ids")).singleElement().satisfies(id -> assertThat(id.asText()).isEqualTo(contract));
        assertThat(row.path("arrears_cent").asLong()).isEqualTo(4_000_000L);
        assertThat(row.path("deposit_cent").asLong()).isZero();
        assertThat(row.path("monthly_cent").asLong()).isEqualTo(2_000_000L);
        assertThat(row.path("reason").asText()).isEqualTo("押金 0.00 元减去逾期欠费 40,000.00 元后，不够一个月应缴的 20,000.00 元");
        assertThat(row.path("oldest_due_date").asText()).isEqualTo(september.toString());
        assertThat(row.has("crossing_item_id")).as("派生通知编号用的账单编号不出接口").isFalse();

        String elsewhere = otherProject();
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        assertThat(rows(web.staff("u_ev_else_" + System.nanoTime(), "staff", elsewhere, null, CHANGE), flow)).as("只管别的综合体").isEmpty();
        String ticked = "role_ev_" + System.nanoTime();
        access.createRole(new RoleRecord(ticked, "清退名单跨综合体" + System.nanoTime(), null, "project", "active", Instant.now(), List.of(CHANGE), null,
                false, List.of(flow.project)));
        String roaming = "u_ev_roam_" + System.nanoTime();
        RequestPostProcessor visitor = web.staff(roaming, "staff", elsewhere, null);
        access.assignUserRole(roaming, ticked);
        assertThat(rows(visitor, flow)).as("可跨综合体角色勾了这个综合体").hasSize(1);
        assertThat(send(flow.staff("no", "contract.draft.manage")).getStatus()).isEqualTo(403);
        MockHttpServletResponse shop = send(web.staff("u_ev_shop_" + System.nanoTime(), "staff", flow.project, flow.merchant, CHANGE));
        assertThat(shop.getStatus()).isEqualTo(403);
        assertThat(shop.getContentAsString(StandardCharsets.UTF_8)).contains("PLATFORM_SCOPE_REQUIRED");

        String review = terminate(flow, contract);
        assertThat(rows(flow.drafter, flow)).as("已在审批").isEmpty();
        flow.reject(review);
        assertThat(rows(flow.drafter, flow)).as("驳回后重新列出").hasSize(1);
        RequestPostProcessor cashier = flow.staff("ca", "finance.payment.register");
        for (String id : contracts.listUnpaidArIdsForContract(contract, null)) {
            pay(flow, cashier, id, 2_000_000L);
        }
        assertThat(rows(flow.drafter, flow)).as("付清").isEmpty();
    }

    // ---------- 造数与取数 ----------

    private ContractProdFlowFixture flow() throws Exception {
        ContractProdFlowFixture flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 8, 1), LocalDate.of(2027, 3, 31));
        return flow;
    }

    private String otherProject() {
        String id = "prj_ev_" + System.nanoTime();
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                id, "别处综合体" + id.substring(7));
        return id;
    }

    /** 自 start 月 1 日起租的合同，走到生效。 */
    private String lease(ContractProdFlowFixture flow, String tag, YearMonth start, Map<String, Object> terms) throws Exception {
        return effective(flow, flow.draft(terms, start.atDay(1), LocalDate.of(2027, 8, 31), flow.shop(tag, 40)));
    }

    /** 自 9 月 1 日起租、只收抽成的合同，押金按约定金额。 */
    private String turnoverLease(ContractProdFlowFixture flow, String tag, long depositCent, Map<String, Object> terms) throws Exception {
        return effective(flow, flow.post(flow.drafter, "/api/v1/contracts", Map.ofEntries(Map.entry("idempotency_key", flow.key("draft")),
                Map.entry("merchant_id", flow.merchant), Map.entry("contract_subject_id", flow.subject), Map.entry("settlement_subject_id", flow.subject),
                Map.entry("effective_date", "2026-09-01"), Map.entry("expiry_date", "2027-08-31"), Map.entry("deposit_cent", depositCent),
                Map.entry("rent_terms", terms), Map.entry("project_id", flow.project), Map.entry("space_ids", List.of(flow.shop(tag, 40)))))
                .path("id").asText());
    }

    private String effective(ContractProdFlowFixture flow, String contract) throws Exception {
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        return contract;
    }

    private void payDeposit(ContractProdFlowFixture flow, String contract, long cent) throws Exception {
        pay(flow, flow.staff("dep", "finance.payment.register"), jdbc.queryForObject(
                "SELECT id FROM ar_ap_items WHERE source_type = 'contract_deposit' AND source_id = ?", String.class, contract), cent);
    }

    private void pay(ContractProdFlowFixture flow, RequestPostProcessor cashier, String item, long cent) throws Exception {
        flow.post(cashier, "/api/v1/finance/ar-ap-items/" + item + "/payments", Map.of("idempotency_key", flow.key("pay"), "amount_cent", cent,
                "payment_method", "bank_transfer", "bank_flow_ref", flow.key("bank")));
    }

    private void payOff(ContractProdFlowFixture flow, RequestPostProcessor cashier, String item) throws Exception {
        pay(flow, cashier, item, finance.findArApItemById(item).orElseThrow().unpaidAmountCent());
    }

    private String terminate(ContractProdFlowFixture flow, String contract) throws Exception {
        return flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/changes", Map.of("idempotency_key", flow.key("end"),
                "change_type", "early_termination", "payload", Map.of("move_out_date", "2026-12-31"), "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "欠费到清退线")).path("review_id").asText();
    }

    /** 某月合同费用在次月 3 日出账。 */
    private void issue(YearMonth month) {
        feePlans.issueDue(month.plusMonths(1).atDay(3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
    }

    private LocalDate due(ContractProdFlowFixture flow, YearMonth month) {
        return jdbc.queryForObject("SELECT max(due_date) FROM ar_ap_items WHERE project_id = ? AND accounting_period = ?"
                + " AND source_type IN ('contract_rent', 'contract_parking_monthly')", LocalDate.class, flow.project, month.toString());
    }

    /** 能源费：与 JdbcEnergyRepository.insertEnergyFeeAr 同形，由实际费用行挂到合同；到期日同当月租金。 */
    private String energy(ContractProdFlowFixture flow, String contract, YearMonth month, long cent) {
        String id = "em_ev_" + System.nanoTime();
        LocalDate due = due(flow, month);
        String item = item(flow.project, flow.merchant, "energy_fee", id, month, due, cent, null);
        jdbc.update("INSERT INTO energy_meters (id, name, meter_type, gather_object, merchant_id, project_id, read_mode)"
                + " VALUES (?, '商户电表', 'electricity', 'merchant', ?, ?, 'manual')", id, flow.merchant, flow.project);
        jdbc.update("INSERT INTO energy_actual_charges (id, contract_id, meter_id, merchant_id, project_id, period, amount_cent, due_date,"
                + " supplier_bill_reference, attachment_ids, reading_ids, consumption, recorded_by, created_at, ar_ap_item_id, settled_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'SUP', '[\"att\"]'::jsonb, '[\"rd\"]'::jsonb, 10,"
                + " (SELECT id FROM access_users WHERE organization_id = ? LIMIT 1), now(), ?, now())",
                id, contract, id, flow.merchant, flow.project, month.toString(), cent, due, flow.project, item);
        return item;
    }

    /** 抽成租金账单，来源写法同合同出账（合同编号打头）。 */
    private void rent(ContractProdFlowFixture flow, String contract, YearMonth month, LocalDate due, long cent) {
        item(flow.project, flow.merchant, "contract_rent", contract + "|" + month + "|rent", month, due, cent, null);
    }

    private String item(String project, String counterparty, String type, String source, YearMonth month, LocalDate due, long cent, String origin) {
        String id = "arap_ev_" + System.nanoTime();
        Instant now = Instant.now();
        finance.appendArApItem(new ArApItemRecord(id, id, "receivable", counterparty, type, source, cent, 0L, cent, "CNY", due,
                month == null ? null : month.toString(), cent < 0L ? "reversed" : "pending_collection", now, now, null, project, origin, null));
        return id;
    }

    private Line line(ContractProdFlowFixture flow, LocalDate asOf) {
        return eviction.lines(asOf).stream().filter(line -> flow.project.equals(line.projectId())).findFirst().orElse(null);
    }

    private long monthly(ContractProdFlowFixture flow, String contract) {
        return feeStatements.recentMonthlyDueCent(flow.merchant, flow.project, Map.of(contract, contract));
    }

    private String merchantName(String merchant) {
        return jdbc.queryForObject("SELECT merchant_name FROM merchants WHERE id = ?", String.class, merchant);
    }

    /** 持「发起合同变更」且有员工档案的账号，返回档案编号。 */
    private String holder(String name, String accountType, String project, String merchant, String status) {
        String id = "ev_" + System.nanoTime();
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) VALUES (?, ?, '清退提醒回归', 'project', 'active', now())",
                id, "清退提醒" + name + id.substring(3));
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", id, CHANGE);
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at) VALUES (?, ?, ?, ?, ?, ?, now())",
                id, id, accountType, project, merchant, status);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", id, id);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'approved', 'active', now(), now())", id, project, merchant, id, name);
        return id;
    }

    private List<Map<String, Object>> notices(String profile) {
        return jdbc.queryForList("SELECT title, body, notice_type, consent_status FROM employee_notices WHERE staff_profile_id = ?", profile);
    }

    private int audited(String merchant) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'contract.eviction_line_reached' AND business_id = ?",
                Integer.class, merchant);
    }

    private MockHttpServletResponse send(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(LIST).with(who)).andReturn().getResponse();
    }

    private List<JsonNode> rows(RequestPostProcessor who, ContractProdFlowFixture flow) throws Exception {
        MockHttpServletResponse response = send(who);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return StreamSupport.stream(json.readTree(body).path("data").spliterator(), false).filter(row -> flow.project.equals(row.path("project_id").asText())).toList();
    }

    private JsonNode only(RequestPostProcessor who, ContractProdFlowFixture flow) throws Exception {
        List<JsonNode> rows = rows(who, flow);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }
}
