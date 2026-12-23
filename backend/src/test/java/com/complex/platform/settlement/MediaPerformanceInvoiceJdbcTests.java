package com.complex.platform.settlement;

// 文件版本：V0.04

import static com.complex.platform.settlement.MediaPerformanceTestFixtures.BASE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.TicketPointsBillingJob;
import com.complex.platform.customer.TicketPointsBillingService;
import com.complex.platform.support.LockedBackfillFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 694 条（BSM:1803「平台内部各主体之间的往来需要开具发票」；BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置」）：演出结算的
 * 开票规则停用后照样出行、标未配置。R1 意见 7：原在 MediaPerformanceSettlementJdbcIntegrationTests 的一条挪到本类，结算经办、传媒录入、酒吧现场确认与开票清单
 * 查看人都走 prod 档真实网页登录（浏览器设备编号 Cookie）与真实授权链，断言与造数照旧。夹具随测试事务回滚（同 MediaPerformanceTestFixtures 的综合体、酒吧、
 * 传媒、票种），演出日 2014-03-17。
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
class MediaPerformanceInvoiceJdbcTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SHOW_DATE = "2014-03-17";
    private static final String SOURCE = "media_performance_settlement";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SettlementInvoiceService invoices;

    private final String suffix = MediaPerformanceTestFixtures.suffix();
    private final String project = "mps_prj_" + suffix;
    private final String bar = "mps_bar_" + suffix;
    private final String media = "mps_media_" + suffix;
    private final String ticketType = "mps_tt_" + suffix;
    private int seq;
    private WebLoginFixture web;
    private RequestPostProcessor manager;
    private RequestPostProcessor mediaClerk;
    private RequestPostProcessor barOnSite;

    @BeforeEach
    void seed() throws Exception {
        MediaPerformanceTestFixtures.seedProject(jdbc, project);
        MediaPerformanceTestFixtures.seedMerchant(jdbc, bar, "bar", project);
        MediaPerformanceTestFixtures.seedMerchant(jdbc, media, "media", project);
        MediaPerformanceTestFixtures.seedTicketType(jdbc, ticketType, bar);
        web = new WebLoginFixture(mockMvc, jdbc);
        manager = web.staff("mps_mgr_" + suffix, "staff", project, null,
                "media.performance.contract.manage", "media.performance.settle", "media.performance.view", "media.performance.dispute.resolve");
        mediaClerk = web.staff("mps_clerk_" + suffix, "staff", project, media, "media.performance.fulfillment.record");
        barOnSite = web.staff("mps_site_" + suffix, "staff", project, bar, "media.performance.fulfillment.confirm");
    }

    /**
     * 第十八批 DN 段第 694 条 694-R1（BSM:1803「平台内部各主体之间的往来需要开具发票」；BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置」）：
     * 演出结算的开票规则停用后，固定演出费付清后照样进开票清单、标「开票项目未配置」（来源键 media_performance_settlement）；定时作业再跑不重复出行；
     * 结算调整后同场同费用应开降为新额、列入已超开，红冲前不另出行。修前没有规则即不出行，第一条断言即红。第十八批 EH 段 705-R3 起出账不再即开，
     * 付款到账后由作业出行。
     */
    @Test
    void mediaUnconfiguredListsRowAtPostingAndAdjustmentWithoutDuplicate() throws Exception {
        jdbc.update("UPDATE invoice_subject_rules SET status = 'inactive' WHERE income_type = 'show'");
        String showId = lockedShow(fixedFeeOnly());
        recordAndConfirm(showId);
        settle(showId);
        Map<String, Object> fixed = settlements(showId).get(0);
        String fixedItem = (String) fixed.get("ar_ap_item_id");
        RequestPostProcessor invoiceFinance = web.staff("mps_unc_" + suffix, "staff", project, null, "settlement.invoice.view");
        pay(fixedItem, 50_000);
        runJob();

        invoiceItems(invoiceFinance)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + fixedItem + "')].source_key", contains(SOURCE)))
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + fixedItem + "')].invoice_item_name", contains(nullValue())))
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + fixedItem + "')].amount_cent", contains(50000)));

        runJob();
        assertThat(showLineCount(fixedItem)).as("作业再跑不重复").isEqualTo(1);

        adjust(showId, fixed, 30_000);
        runJob();
        String newItem = (String) settlements(showId).stream().filter(r -> !"adjusted".equals(r.get("status"))).findFirst().orElseThrow()
                .get("ar_ap_item_id");
        mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project).param("periodStart", "2014-03-01")
                        .with(invoiceFinance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.open_amount_cent == 50000)].due_amount_cent", contains(30_000)));
        assertThat(showLineCount(newItem)).as("已超开，红冲前不另出行").isZero();
    }

    /**
     * 第十八批 EH 段第 705 条 705-R3（BSM:1751「开票金额≤已收−已退−已开」；追-63「待红冲」；规矩 9「收到多少进清单多少」；BSM:1146 ②）：固定演出费 500.00 元
     * 出账没付不出行；经真实登记付 200.00 元，作业出 200.00 元，付清后补 300.00 元，再跑不重复。开票后结算调整到 300.00 元：同场同费用新旧应付按一条链合算，
     * 应开 300.00 元、已开 500.00 元、已超开 200.00 元；两张票红冲后作业只重出一行 300.00 元，再跑不重复。修前出账即出 500.00 元：第一处断言即红。
     */
    @Test
    void feeInvoicesFollowPaymentsAlongTheSettlementChain() throws Exception {
        String showId = lockedShow(fixedFeeOnly());
        recordAndConfirm(showId);
        settle(showId);
        Map<String, Object> fixed = settlements(showId).get(0);
        String item = (String) fixed.get("ar_ap_item_id");
        assertThat(openAmounts()).as("出账没付不出行").isEmpty();

        pay(item, 20_000);
        runJob();
        assertThat(openAmounts()).containsExactly(20_000L);
        pay(item, 30_000);
        runJob();
        runJob();
        assertThat(openAmounts()).containsExactly(20_000L, 30_000L);

        List<Map<String, Object>> lines = jdbc.queryForList("SELECT id, amount_cent FROM settlement_invoice_items WHERE project_id = ?", project);
        for (Map<String, Object> line : lines) {
            invoices.changeStatus((String) line.get("id"), new SettlementInvoiceService.StatusChangeRequest("issued", "FP-MPS-" + (++seq) + suffix,
                    null, ((Number) line.get("amount_cent")).longValue(), 0L, null, null, null), "tester");
        }
        adjust(showId, fixed, 30_000);
        runJob();
        assertThat(openAmounts()).as("已超开不再出行").containsExactly(20_000L, 30_000L);
        RequestPostProcessor viewer = web.staff("mps_fin_" + suffix, "staff", project, null, "settlement.invoice.view", "finance.payment.register");
        mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project).param("periodStart", "2014-03-01").with(viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[*].due_amount_cent", contains(30_000)))
                .andExpect(jsonPath("$.data.over_issued[*].open_amount_cent", contains(50_000)))
                .andExpect(jsonPath("$.data.over_issued[*].over_issued_cent", contains(20_000)))
                .andExpect(jsonPath("$.data.over_issued[*].red_reversal_required", contains(true)));

        for (Map<String, Object> line : lines) {
            invoices.changeStatus((String) line.get("id"), new SettlementInvoiceService.StatusChangeRequest("reversed", null, "结算调整后先红冲再重开",
                    null, null, "HZ-MPS-" + (++seq) + suffix, -((Number) line.get("amount_cent")).longValue(), 0L), "tester");
        }
        runJob();
        runJob();
        assertThat(openAmounts()).containsExactly(30_000L);
    }

    /**
     * 第 926 条（BSM:1146「已形成结算需要调整时，关联原记录并按既有历史调整规则办理，不覆盖原结果」；BSM:755「一律按总额收付、收支两条线，不得轧差」）：
     * 付清 500.00 后改成 800.00，新应付承接已付、只剩 300.00 待付（修前整额 800.00 待付）；补付清再改低到 300.00，新应付已结清，
     * 多付的 500.00 另挂一笔向传媒公司收回的应收。
     */
    @Test
    void adjustingAPaidSettlementOnlyLeavesTheDifference() throws Exception {
        String showId = lockedShow(fixedFeeOnly());
        recordAndConfirm(showId);
        settle(showId);
        Map<String, Object> first = settlements(showId).get(0);
        pay((String) first.get("ar_ap_item_id"), 50_000);

        adjust(showId, first, 80_000);
        Map<String, Object> raised = liveSettlement(showId);
        assertThat(item(raised.get("ar_ap_item_id"))).containsEntry("amount_cent", 80_000L).containsEntry("paid_amount_cent", 50_000L)
                .containsEntry("unpaid_amount_cent", 30_000L).containsEntry("status", "pending_payment");
        pay((String) raised.get("ar_ap_item_id"), 30_000);

        adjust(showId, raised, 30_000);
        assertThat(item(liveSettlement(showId).get("ar_ap_item_id"))).containsEntry("amount_cent", 30_000L)
                .containsEntry("paid_amount_cent", 30_000L).containsEntry("unpaid_amount_cent", 0L).containsEntry("status", "settled");
        assertThat(jdbc.queryForList("SELECT direction, counterparty_id, merchant_id, amount_cent, unpaid_amount_cent, status FROM ar_ap_items"
                + " WHERE project_id = ? AND source_type = 'media_performance_settlement' AND direction = 'receivable'", project)).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("counterparty_id", first.get("payee_entity_id")).containsEntry("merchant_id", bar)
                        .containsEntry("amount_cent", 50_000L).containsEntry("unpaid_amount_cent", 50_000L).containsEntry("status", "pending_collection"));
        assertThat(jdbc.queryForObject("SELECT sum(unpaid_amount_cent) FROM ar_ap_items WHERE project_id = ? AND direction = 'payable'"
                + " AND source_type = 'media_performance_settlement'", Long.class, project)).as("应付没有剩下的待付").isZero();
    }

    private Map<String, Object> liveSettlement(String showId) {
        return settlements(showId).stream().filter(r -> !"adjusted".equals(r.get("status"))).findFirst().orElseThrow();
    }

    private Map<String, Object> item(Object id) {
        return jdbc.queryForMap("SELECT amount_cent, paid_amount_cent, unpaid_amount_cent, status FROM ar_ap_items WHERE id = ?", id);
    }

    /**
     * 第十八批 EH 段第 708 条 708-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」）：酒吧的收款主体就是收固定演出费的传媒公司，付清后收方与付方是同一主体，
     * 作业不出行。修前出一行 500.00 元：断言即红。
     */
    @Test
    void feeOwedToTheBarsOwnEntityIsNotInvoiced() throws Exception {
        String showId = lockedShow(fixedFeeOnly());
        recordAndConfirm(showId);
        settle(showId);
        Map<String, Object> fixed = settlements(showId).get(0);
        jdbc.update("UPDATE merchants SET settlement_entity_id = ? WHERE id = ?", fixed.get("payee_entity_id"), bar);
        pay((String) fixed.get("ar_ap_item_id"), 50_000);
        runJob();

        assertThat(openAmounts()).isEmpty();
    }

    /**
     * 第十八批 EH 段第 705 条 705-R3：每分钟作业取待开的演出结算时，应开额与已开额整批合计后再联接，不逐行回查——应付台账没有可用的来源编号索引，逐行查会把整张
     * 台账反复扫。修前执行计划里有逐行子计划：断言即红。
     */
    @Test
    void listingSettlementsToInvoiceDoesNotScanTheLedgerPerRow() {
        List<String> sql = new ArrayList<>();
        new JdbcSettlementInvoiceRepository(new NamedParameterJdbcTemplate(jdbc) {
            @Override
            public <T> List<T> query(String statement, SqlParameterSource params, RowMapper<T> mapper) {
                sql.add(statement);
                return List.of();
            }
        }).listMediaSettlementsToInvoice();

        assertThat(jdbc.queryForList("EXPLAIN " + sql.get(0), String.class)).noneMatch(line -> line.contains("SubPlan"));
    }

    /**
     * 第 862 条（BSM:1750「开票金额≤已收−已退−已开……退款后先红冲再重开」）：演出结算应付付清、出票 50000 后锁账连补两次（49500、49000，第二次回指第一次的
     * 重述行），已超开汇总的应开额为 49000，红冲后作业重开 49000。只加直接回指原行的两行时停在 49500，断言即红。
     */
    @Test
    void repeatedlyRestatedPayableIsInvoicedAtItsCurrentAmount() throws Exception {
        String showId = lockedShow(fixedFeeOnly());
        recordAndConfirm(showId);
        settle(showId);
        String item = (String) settlements(showId).get(0).get("ar_ap_item_id");
        pay(item, 50_000);
        runJob();
        LockedBackfillFixture.restate(jdbc, LockedBackfillFixture.restate(jdbc, item, 49_500), 49_000);

        mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project).param("periodStart", "2014-03-01")
                        .with(web.staff("mps_unc_" + suffix, "staff", project, null, "settlement.invoice.view")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.open_amount_cent == 50000)].due_amount_cent", contains(49000)));

        jdbc.update("UPDATE settlement_invoice_items SET status = 'reversed' WHERE ar_ap_item_id = ?", item);
        runJob();
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM settlement_invoice_items WHERE ar_ap_item_id = ? AND status = 'pending'",
                Long.class, item)).isEqualTo(49_000L);
    }

    // ---------------------------------------------------------------- 夹具

    /** 本综合体占额三态（待开票、开票中、已开票）各行金额，从小到大。 */
    private List<Long> openAmounts() {
        return jdbc.queryForList("SELECT amount_cent FROM settlement_invoice_items WHERE project_id = ? AND status IN ('pending', 'issuing', 'issued')"
                + " ORDER BY amount_cent", Long.class, project);
    }

    /** 每分钟的定时作业同一入口（积分账单与台账组两支不在本用例范围）。 */
    private void runJob() {
        new TicketPointsBillingJob(Mockito.mock(TicketPointsBillingService.class), invoices, Mockito.mock(LedgerInvoiceService.class)).run();
    }

    /** 真实登记付款（出款前置已通过的付款确认，第十八批裁决 55）。 */
    private void pay(String arApItem, long amountCent) throws Exception {
        PaymentConfirmationFixture.approvedArAp(jdbc, arApItem);
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + arApItem + "/payments")
                        .with(web.staff("mps_fin_" + suffix, "staff", project, null, "settlement.invoice.view", "finance.payment.register"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"mps-pay-" + (++seq) + suffix + "\",\"amount_cent\":" + amountCent
                                + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"FLOW-MPS-" + seq + suffix + "\"}"))
                .andExpect(status().isOk());
    }

    /** 演出结算「调整」的真实请求。 */
    private void adjust(String showId, Map<String, Object> settlement, long amountCent) throws Exception {
        mockMvc.perform(post(BASE + "/" + showId + "/settlements/" + settlement.get("id") + "/adjust").with(manager)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adj-" + (++seq) + suffix + "\",\"amount_cent\":" + amountCent
                                + ",\"adjust_reason\":\"按合同核实调整\"}"))
                .andExpect(status().isOk());
    }

    private Map<String, Object> fixedFeeOnly() {
        Map<String, Object> body = MediaPerformanceTestFixtures.barShowBody(project, bar, media, ticketType, SHOW_DATE);
        body.put("ticket_share_mode", "none");
        body.remove("ticket_share_bps");
        body.remove("ticket_surcharge_per_ticket_cent");
        body.remove("ticket_type_id");
        body.remove("drink_commission_bps");
        body.remove("drink_base_template");
        return body;
    }

    private String lockedShow(Map<String, Object> body) throws Exception {
        String response = mockMvc.perform(post(BASE).with(manager).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String showId = JSON.readTree(response).path("data").path("id").asText();
        mockMvc.perform(post(BASE + "/" + showId + "/lock").with(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"lock-" + showId + "\"}"))
                .andExpect(status().isOk());
        return showId;
    }

    private void recordAndConfirm(String showId) throws Exception {
        mockMvc.perform(post(BASE + "/" + showId + "/fulfillment").with(mediaClerk).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(MediaPerformanceTestFixtures.fulfillmentBody(SHOW_DATE, null))))
                .andExpect(status().isOk());
        mockMvc.perform(post(BASE + "/" + showId + "/fulfillment/confirm").with(barOnSite).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"cf-" + showId + "\"}"))
                .andExpect(status().isOk());
    }

    private void settle(String showId) throws Exception {
        mockMvc.perform(post(BASE + "/" + showId + "/settle").with(manager).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"st-" + showId + "-" + (++seq) + "\"}"))
                .andExpect(status().isOk());
    }

    private List<Map<String, Object>> settlements(String showId) {
        return jdbc.queryForList("SELECT * FROM media_performance_settlements WHERE show_id = ? ORDER BY created_at, id", showId);
    }

    private int showLineCount(String arApItemId) {
        return jdbc.queryForObject("SELECT count(*) FROM settlement_invoice_items WHERE ar_ap_item_id = ?", Integer.class, arApItemId);
    }

    private ResultActions invoiceItems(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", project).param("periodStart", "2014-03-01")
                .with(who));
    }
}
