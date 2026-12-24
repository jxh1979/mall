package com.complex.platform.settlement;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.TicketPointsBillingJob;
import com.complex.platform.customer.TicketPointsBillingService;
import com.complex.platform.finance.PaymentConfirmationService;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.PostedPayableFixture;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 617 条、第 533 条（BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」；改-6「内部往来各类改成与积分月账单同口径，可开额＝已收−已退−已开」；
 * rules-decided 第 9 条「收到多少进清单多少」）：台账来源月度组按已收进开票清单。R1 意见 7：原在 LedgerInvoiceItemsJdbcTests 的三条用例挪到本类，
 * 改走 prod 档真实网页登录（浏览器设备编号 Cookie）与真实授权链，断言与造数照旧；R1 意见 5：停车抵免成本组的账面取该月表所挂应收链（含锁账补录的冲正、重述行）合计。
 *
 * <p>夹具随测试事务回滚（退款用例另开事务、夹具留库，编号带随机后缀）：随机后缀的综合体、人员所属主体、酒吧，直接插台账行与来源月表；收付款、退款、锁账补录与
 * 审批、查看都走真实接口（蛇形键）；生成走定时作业同一入口 {@link LedgerInvoiceService#groupsToInvoice()}（只取本用例综合体的组）后逐组 generate。</p>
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
class LedgerInvoiceCollectedJdbcTests {

    private static final LocalDate JUNE = LocalDate.of(2026, 6, 1);
    private static final LocalDate PAY_DAY = LocalDate.of(2026, 7, 5);
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jCYQAAAAASUVORK5CYII=");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LedgerInvoiceService ledgerInvoices;
    @Autowired private SettlementInvoiceService invoices;
    @Autowired private BusinessDayResolver businessDays;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_lgi_" + s;
    private final String staffCo = "be_lgi_stf_" + s;
    private final String barCo = "be_lgi_bar_" + s;
    private final String bar = "m_lgi_bar_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "台账开票综合体" + s);
        entity(staffCo, "派驻人员所属公司" + s, "management_company");
        entity(barCo, "拨付酒吧经营公司" + s, "management_company");
        merchant(bar, "台账开票酒吧" + s, barCo);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff("usr_lgi_fin_" + s, "staff", project, null,
                "settlement.invoice.manage", "settlement.invoice.view", "finance.payment.register");
    }

    /**
     * 第十八批 DN 段第 617 条 617-R1（BSM:1750「开票金额≤已收−已退−已开」；改-6「内部往来各类改成与积分月账单同口径，可开额＝已收−已退−已开」；
     * rules-decided 第 9 条「收到多少进清单多少」）：派驻提成拨付、门店要货货款、通用卡消费结算三组账面已出、一分未付时都不出行；经真实登记收付款
     * 各付一部分后，各出已付的那部分（余款到账后下一轮另出差额行）。修前按账面出三行，第一处断言即红。
     */
    @Test
    void unpaidLedgerGroupsWaitUntilPaid() throws Exception {
        String supplier = "se_lgi_" + s;
        jdbc.update("INSERT INTO supply_entities (id, name, entity_type, level, status) VALUES (?, ?, 'liquor', 'platform', 'active')",
                supplier, "中央酒水供货" + s);
        String commission = item("payable", staffCo, "dispatch_commission_transfer", null, 50_000, PAY_DAY, "2026-06", bar, null, false);
        String goods = item("payable", supplier, "inventory_transfer", null, 5_000, LocalDate.of(2026, 6, 20), null, bar, null, false);
        String card = item("payable", "be_media", "general_card_consume", null, 6_000, PAY_DAY, "2026-06", null, null, false);

        assertThat(generate()).isZero();

        pay(commission, 20_000);
        pay(goods, 3_000);
        pay(card, 4_000);
        assertThat(generate()).isEqualTo(3);
        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'dispatch_commission_transfer')].amount_cent", contains(20_000)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'inventory_transfer')].amount_cent", contains(3_000)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'general_card_consume')].amount_cent", contains(4_000)));
    }

    /**
     * 第十八批 DN 段第 617 条 617-R2（改-6「内部往来各类改成与积分月账单同口径」；BSM:1750；BSM:755）：单店门票综合服务费月账单应收 300 未收时不出行；
     * 收 200 出 200，再收 100 另出差额 100。修前按账面出 300，第一处断言即红。
     */
    @Test
    void singleBarServiceFeeWaitsForCollection() throws Exception {
        String month = "sbfm_lgi_w_" + s;
        String receivable = serviceFeeMonth(month, 300);
        ticket(month, "w", 300, null);

        assertThat(generate()).isZero();

        pay(receivable, 200);
        assertThat(generate()).isEqualTo(1);
        pay(receivable, 100);
        assertThat(generate()).isEqualTo(1);
        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'single_bar_service_fee')].amount_cent", containsInAnyOrder(200, 100)));
    }

    /**
     * 第十八批 DN 段第 617 条 617-R1 ③ 与第 533 条 533-R1（BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」；BSM:1243「只有成功的退款才计入
     * 已退金额」；JDN-07、JDN-08、JDN-34；控制席判定第 6、7 点）：停车抵免成本应收经真实登记收款收 1200、开票并已开出后，经办人办退款 200——申请
     * （requested）、执行（processing）时照旧不列已超开；另一人核实成功（success）后该组应开降为 1000、列已超开 200，说明写退款所在营业月与对应原月、
     * 要先红冲。修前应开额取月表金额、不随退款变，最后一处断言即红。退款执行与核实另开事务（REQUIRES_NEW），本例不开测试事务
     * （同 PaymentConfirmationPayrollRefundJdbcTests），夹具留库、编号带随机后缀。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void parkingCreditCostInvoicesCollectedNetOfSuccessfulRefund() throws Exception {
        String clerkId = "usr_lgi_rfa_" + s;
        String checkerId = "usr_lgi_rfb_" + s;
        RequestPostProcessor clerk = web.staff(clerkId, "staff", project, null, "finance.refund.create", "finance.payment.register",
                "finance.ar_ap.view", "evidence.attachment.create");
        RequestPostProcessor checker = web.staff(checkerId, "staff", project, null, "finance.refund.create", "finance.payment.register",
                "finance.ar_ap.view", "evidence.attachment.create");
        for (String user : List.of(clerkId, checkerId)) {
            jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent,project_id,status)"
                    + " VALUES(?,'staff',?,'finance',1000000,NULL,'active')", "ral_" + user, user);
        }
        String receivable = parkingMonth(entity("be_lgi_city_" + s, "停车城市项目公司" + s, "project_company"),
                entity("be_lgi_bear_" + s, "停车承担商户主体" + s, "management_company"), 1_200);
        pay(receivable, 1_200);
        assertThat(generate()).isEqualTo(1);
        jdbc.update("UPDATE settlement_invoice_items SET status = 'issued' WHERE project_id = ?", project);
        String payment = jdbc.queryForObject("SELECT id FROM ar_ap_payments WHERE ar_ap_item_id = ?", String.class, receivable);

        String refund = JsonPath.read(mockMvc.perform(post("/api/v1/finance/refunds").with(clerk)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"lgi-rf-" + s + "\",\"target_id\":\"" + payment + "\",\"refund_amount_cent\":200,"
                                + "\"reason\":\"停车抵免多收退回\",\"refund_direction\":\"original\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("requested"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        summary().andExpect(status().isOk()).andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'parking')]").isEmpty());

        PaymentConfirmationFixture.approvedFinanceRefund(jdbc, refund);
        mockMvc.perform(post("/api/v1/finance/refunds/" + refund + "/execution").with(clerk).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"lgi-rfx-" + s + "\",\"operator_note\":\"已沿原路退回\",\"evidence_attachment_ids\":[\""
                                + upload(clerk, refund) + "\"],\"payment_reference\":\"RF-" + refund + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("processing"));
        summary().andExpect(status().isOk()).andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'parking')]").isEmpty());

        mockMvc.perform(post("/api/v1/finance/refunds/" + refund + "/confirm").with(checker).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"lgi-rfc-" + s + "\",\"status\":\"success\",\"amount_cent\":200,\"payment_reference\":\"RF-"
                                + refund + "\",\"payment_operator_id\":\"" + clerkId + "\",\"evidence_attachment_ids\":[\""
                                + upload(checker, refund) + "\"],\"operator_note\":\"核对银行回单\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("success"));
        String refundMonth = RetroText.month(YearMonth.from(businessDays.merchantBusinessDate(project, bar, Instant.now())));
        summary().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'parking')].due_amount_cent", contains(1_000)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'parking')].over_issued_cent", contains(200)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'parking')].retro_note",
                        contains(refundMonth + "退款 2.00 元，对应 2026 年 6 月")))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'parking')].red_reversal_required", contains(true)));
    }

    /**
     * R1 意见 5（BSM:1750「开票金额≤已收−已退−已开」；BSM:1760「跨月退款和调整在当期生成冲正」；617-R1；JDN-08）：停车抵免成本月表 1200 已挂应收并锁在日结上，
     * 财务经锁账补录把这笔应收调增 300、直接上级在主管复核页批准（原行冲正、追加重述行 1500），再经登记收款收 1500——该组账面取应收链合计 1500、应开 1500。
     * 修前账面取月表金额 1200、应开 1200：断言即红。
     */
    @Test
    void parkingCreditCostBookFollowsLockedBackfillRaise() throws Exception {
        String restated = backfill(lockedParkingMonth(1_200), 300);
        pay(restated, 1_500);

        assertThat(generate()).isEqualTo(1);
        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'parking_credit_cost')].amount_cent", contains(1_500)));
    }

    /** R1 意见 5：同上调减 300（重述 900），收 900——应开 900。 */
    @Test
    void parkingCreditCostBookFollowsLockedBackfillCut() throws Exception {
        String restated = backfill(lockedParkingMonth(1_200), -300);
        pay(restated, 900);

        assertThat(generate()).isEqualTo(1);
        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'parking_credit_cost')].amount_cent", contains(900)));
    }

    /**
     * 第十八批 EH 段第 705 条 705-R1（BSM:1751「开票金额≤已收−已退−已开」；BSM:1761「跨月退款和调整在当期生成冲正」）：酒吧 6 月分账 1000 已过账、付清并锁在日结上，
     * 经锁账补录调增 200（原行冲正、追加重述行 1200）再付清——结算单这一行账面取应付链合计 1200、已付 1200，应开 1200。修前按结算单明细 1000 开：断言即红。
     */
    @Test
    void settlementShareBookFollowsLockedBackfillRaise() throws Exception {
        String bill = "sb_lgi_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, 0, 'by_rank_tier', 'settled')", bill, project, JUNE, JUNE.withDayOfMonth(30));
        String share = "si_lgi_" + s;
        jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent, status)"
                + " VALUES (?, ?, ?, 'by_rank_tier', 1000, 1000, 'posted')", share, bill, bar);
        String payable = item("payable", bar, "ticket_distribution", share, 1_000, PAY_DAY, "2026-06", bar, null, false);
        pay(payable, 1_000);
        String restated = backfill(lockedOnDayClose(payable), 200);
        pay(restated, 200);

        mockMvc.perform(post("/api/v1/settlement/invoice-items/generate").param("billId", bill).with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(1));
        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.settlement_item_id == '" + share + "')].amount_cent", contains(1_200)));
    }

    /**
     * 第十八批 EH 段第 708 条 708-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」）：自营酒吧的收款主体就是娱乐平台公司，6 月通票送酒 30.00 元、单店门票综合服务费
     * 3.00 元、其追溯补收 5.00 元、分账明细 10.00 元都付清——付钱、收钱的是同一家公司，跑作业与人工生成都不出行；归娱乐平台公司的业态份额同样不出。合作酒吧四类与归
     * 城市项目公司的业态份额照常出行。修前自营那家也出行：断言即红。
     */
    @Test
    void sameEntityOnBothSidesStaysOutOfInvoiceList() throws Exception {
        String platform = "be_ent_platform";
        String selfBar = merchant("m_lgi_self_" + s, "娱乐平台公司自营酒吧" + s, platform);
        String city = entity("be_lgi_city_" + s, "台账开票城市项目公司" + s, "project_company");
        String bill = "sb_lgi_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, 0, 'by_rank_tier', 'settled')", bill, project, JUNE, JUNE.withDayOfMonth(30));
        String app = "scra_lgi_" + s;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'comprehensive_service_fee', 'csfc_lgi', DATE '2026-06-01', DATE '2026-06-30', '合同晚签', 'executed',"
                + " 'tester', 'late_contract', '门票综合服务费')", app);
        for (String who : List.of(bar, selfBar)) {
            String month = "sbfm_" + who;
            item("payable", who, "pass_drink_settlement", null, 3_000, PAY_DAY, "2026-06", who, null, true);
            String fee = item("receivable", who, "single_bar_service_fee", month, 800, PAY_DAY, "2026-06", who, null, true);
            jdbc.update("INSERT INTO single_bar_service_fee_months (id, project_id, bar_merchant_id, billing_month, ar_ap_item_id) VALUES (?, ?, ?, ?, ?)",
                    month, project, who, JUNE, fee);
            ticket(month, who, 300, null);
            jdbc.update("INSERT INTO single_bar_service_fee_ticket_retros (parent_ticket_id, application_id, month_id, config_id, fee_cent, prev_config_id,"
                    + " prev_fee_cent, executed_at) VALUES (?, ?, ?, 'csfc_lgi', 800, 'csfc_lgi', 300, now())", "tkt_lgi_" + who + "_" + s, app, month);
            jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent, status)"
                    + " VALUES (?, ?, ?, 'by_rank_tier', 1000, 1000, 'posted')", "si_" + who, bill, who);
        }
        jdbc.update("INSERT INTO settlement_bill_format_shares (bill_id, business_format, beneficiary_kind, beneficiary_entity_id, inter_entity_net_cent)"
                + " VALUES (?, 'amusement', 'entity', ?, 7000), (?, 'catering', 'entity', ?, 6000)", bill, platform, bill, city);
        PostedPayableFixture.paidBill(jdbc, bill);

        generate();
        new TicketPointsBillingJob(Mockito.mock(TicketPointsBillingService.class), invoices, Mockito.mock(LedgerInvoiceService.class)).run();
        mockMvc.perform(post("/api/v1/settlement/invoice-items/generate").param("billId", bill).with(finance)).andExpect(status().isOk());

        assertThat(jdbc.queryForList("SELECT concat_ws('|', source_key, subject_entity_id, COALESCE(buyer_entity_id, '-'), amount_cent)"
                + " FROM settlement_invoice_items WHERE project_id = ?", String.class, project)).containsExactlyInAnyOrder(
                "pass_drink_settlement|" + barCo + "|" + platform + "|3000",
                "single_bar_service_fee|" + platform + "|" + barCo + "|300",
                "single_bar_service_fee_retro|" + platform + "|" + barCo + "|500",
                "pass_pool_share|" + barCo + "|-|1000",
                "pass_format_share:catering|" + city + "|" + platform + "|6000");
    }

    // ------------------------------------------------------------------

    /** 同定时作业入口，只生成本用例综合体的组。 */
    private int generate() {
        int created = 0;
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (project.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    private ResultActions list(LocalDate periodStart) throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", project).param("periodStart", periodStart.toString())
                .param("size", "200").with(finance));
    }

    private ResultActions summary() throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project).param("periodStart", JUNE.toString())
                .with(finance));
    }

    /**
     * 真实登记收付款（POST /api/v1/finance/ar-ap-items/{id}/payments，蛇形键，统一回写点 settleArApItem）；应付与付款方是平台主体的应收先补已通过的
     * 付款确认（第十八批裁决 55、69）。
     */
    private void pay(String itemId, long cent) throws Exception {
        var row = jdbc.queryForMap("SELECT direction, source_type FROM ar_ap_items WHERE id = ?", itemId);
        if ("payable".equals(row.get("direction")) || PaymentConfirmationService.PLATFORM_PAYER_RECEIVABLE_SOURCES.contains(row.get("source_type"))) {
            PaymentConfirmationFixture.approvedArAp(jdbc, itemId);
        }
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + itemId + "/payments").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"lgi-pay-" + s + "-" + (++seq) + "\",\"amount_cent\":" + cent
                                + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"FLOW-LGI-" + s + "-" + seq + "\"}"))
                .andExpect(status().isOk());
    }

    /** 上传绑定本笔退款的凭证图片，返回附件编号。 */
    private String upload(RequestPostProcessor who, String refundId) throws Exception {
        return JsonPath.read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "proof.png", "image/png", PNG))
                        .param("business_type", "finance_refund").param("business_id", refundId).with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    /** 停车抵免成本月表与应收（同 {@link #parkingMonth}），应收锁在本综合体 3 天前已锁定的日结上；返回应收编号。 */
    private String lockedParkingMonth(long cent) {
        String receivable = parkingMonth(entity("be_lgi_city_" + s, "停车城市项目公司" + s, "project_company"),
                entity("be_lgi_bear_" + s, "停车承担商户主体" + s, "management_company"), cent);
        return lockedOnDayClose(receivable);
    }

    /** 把这笔台账锁在本综合体 3 天前已锁定的日结上，原样返回编号。 */
    private String lockedOnDayClose(String arApItem) {
        String close = "dc_lgi_" + s;
        jdbc.update("INSERT INTO finance_daily_closes (id, business_date, scope_type, scope_id, status, locked_at, created_at)"
                + " VALUES (?, current_date - 3, 'project', ?, 'locked', now(), now())", close, project);
        jdbc.update("UPDATE ar_ap_items SET locked_day_close_id = ? WHERE id = ?", close, arApItem);
        return arApItem;
    }

    /**
     * 日结区块「本日结锁定的台账」行提交金额补录的真实请求（先上传原始凭证，带责任人，不指定最终审批人＝直接上级），直接上级在主管复核页批准；返回重述行编号。
     */
    private String backfill(String item, long amountCent) throws Exception {
        String clerkId = "usr_lgi_bf_" + s;
        String bossId = "usr_lgi_boss_" + s;
        RequestPostProcessor clerk = web.staff(clerkId, "staff", project, null, "finance.locked_backfill.request", "finance.daily_close.manage",
                "evidence.attachment.create", "governance.supervisor_review.view");
        RequestPostProcessor boss = web.staff(bossId, "staff", project, null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", clerkId, bossId);
        String evidence = JsonPath.read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "bank-receipt.pdf", "application/pdf",
                                "%PDF-1.4 parking credit cost backfill".getBytes(StandardCharsets.UTF_8)))
                        .param("business_type", "finance_locked_backfill").with(clerk))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        String body = mockMvc.perform(post("/api/v1/finance/ar-ap-adjustments").with(clerk).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"lgi-adj-" + s + "\",\"kind\":\"amount\",\"ar_ap_item_id\":\"" + item
                                + "\",\"adjustment_amount_cent\":" + amountCent + ",\"reason\":\"停车抵免月表核对后更正\",\"responsible_staff_id\":\""
                                + "usr_lgi_fin_" + s + "\",\"evidence_attachment_ids\":[\"" + evidence + "\"]}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        mockMvc.perform(post("/api/v1/platform/supervisor-review/" + JsonPath.read(body, "$.data.review_id") + "/approve").with(boss)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"lgi-apv-" + s + "\",\"decision\":\"approved\",\"comment\":\"已核对停车抵免月表\"}"))
                .andExpect(status().isOk());
        return "arap_res_" + JsonPath.read(body, "$.data.id");
    }

    /** 单店服务费计费月与其月账单应收（照生产写法：source_id＝月行编号，月行 ar_ap_item_id 指回），应收未收；返回应收编号。 */
    private String serviceFeeMonth(String month, long cent) {
        String receivable = item("receivable", bar, "single_bar_service_fee", month, cent, PAY_DAY, "2026-06", bar, null, false);
        jdbc.update("INSERT INTO single_bar_service_fee_months (id, project_id, bar_merchant_id, billing_month, ar_ap_item_id) VALUES (?, ?, ?, ?, ?)",
                month, project, bar, JUNE, receivable);
        return receivable;
    }

    /** 停车抵免成本月表与其月度应收（照 ParkingVoucherSettlement 写法：source_id＝月表编号），应收未收；返回应收编号。 */
    private String parkingMonth(String receiver, String bearer, long cent) {
        String month = "pccm_lgi_" + s;
        String receivable = item("receivable", bar, "parking_credit_cost", month, cent, PAY_DAY, "2026-06", bar, null, false);
        jdbc.update("INSERT INTO parking_credit_cost_months (id, project_id, merchant_id, bearer_entity_id, receiver_entity_id, cost_month, amount_cent,"
                + " ar_ap_item_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", month, project, bar, bearer, receiver, JUNE, cent, receivable);
        return receivable;
    }

    private String entity(String id, String name, String role) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, name, role);
        return id;
    }

    private String merchant(String id, String name, String settlementEntity) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, settlement_entity_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', now(), now())", id, name, project, settlementEntity);
        return id;
    }

    private void ticket(String monthId, String key, long fee, String refundId) {
        jdbc.update("INSERT INTO single_bar_service_fee_tickets (parent_ticket_id, order_id, month_id, base_cent, config_id, fee_bps, fee_cent, refund_id)"
                + " VALUES (?, ?, ?, ?, 'csfc_lgi', 1000, ?, ?)", "tkt_lgi_" + key + "_" + s, "ord_lgi_" + s, monthId, fee * 10, fee, refundId);
    }

    /** 一行台账；sourceId 为空取自身编号；paid 为假即一分未付（先红用例造未付行，再走真实登记收付款）。 */
    private String item(String direction, String counterparty, String source, String sourceId, long amount, LocalDate due, String period,
            String merchant, String origin, boolean paid) {
        String id = "arap_lgi_" + s + "_" + (++seq);
        String state = amount < 0 ? "reversed" : paid ? "settled" : "payable".equals(direction) ? "pending_payment" : "pending_collection";
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id, origin_item_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CNY', ?, ?, ?, now(), now(), ?, ?, ?)",
                id, "ARAP-LGI-" + s + "-" + seq, direction, counterparty, source, sourceId == null ? id : sourceId, amount, paid ? amount : 0L,
                paid ? 0L : amount, due, period, state, merchant, project, origin);
        return id;
    }
}
