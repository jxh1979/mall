package com.complex.platform.settlement;

// 文件版本：V0.02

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
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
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
     * 演出结算的开票规则停用后，固定演出费出账照样进开票清单、标「开票项目未配置」（来源键 media_performance_settlement）；定时作业同一入口补开不重复出行；
     * 结算调整后原行应开降为 0、列入已超开，新应付也出一条未配置行。修前没有规则即不出行，第一条断言即红。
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

        invoiceItems(invoiceFinance)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + fixedItem + "')].source_key", contains(SOURCE)))
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + fixedItem + "')].invoice_item_name", contains(nullValue())))
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + fixedItem + "')].amount_cent", contains(50000)));

        new TicketPointsBillingJob(Mockito.mock(TicketPointsBillingService.class), invoices, Mockito.mock(LedgerInvoiceService.class)).run();
        assertThat(showLineCount(fixedItem)).as("作业补开与出账一致、不重复").isEqualTo(1);

        mockMvc.perform(post(BASE + "/" + showId + "/settlements/" + fixed.get("id") + "/adjust").with(manager)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adj-unc-" + suffix + "\",\"amount_cent\":30000,\"adjust_reason\":\"按合同核实调整\"}"))
                .andExpect(status().isOk());
        String newItem = (String) settlements(showId).stream().filter(r -> !"adjusted".equals(r.get("status"))).findFirst().orElseThrow()
                .get("ar_ap_item_id");
        mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project).param("periodStart", "2014-03-01")
                        .with(invoiceFinance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.open_amount_cent == 50000)].due_amount_cent", contains(0)));
        invoiceItems(invoiceFinance)
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + newItem + "')].amount_cent", contains(30000)))
                .andExpect(jsonPath("$.data.items[?(@.ar_ap_item_id == '" + newItem + "')].invoice_item_name", contains(nullValue())));
    }

    /**
     * 第 862 条（BSM:1750「开票金额≤已收−已退−已开……退款后先红冲再重开」）：演出结算应付出票 50000 后锁账连补两次（49500、49000，第二次回指第一次的
     * 重述行），已超开汇总的应开额为 49000，红冲后作业重开 49000。只加直接回指原行的两行时停在 49500，断言即红。
     */
    @Test
    void repeatedlyRestatedPayableIsInvoicedAtItsCurrentAmount() throws Exception {
        String showId = lockedShow(fixedFeeOnly());
        recordAndConfirm(showId);
        settle(showId);
        String item = (String) settlements(showId).get(0).get("ar_ap_item_id");
        LockedBackfillFixture.restate(jdbc, LockedBackfillFixture.restate(jdbc, item, 49_500), 49_000);

        mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project).param("periodStart", "2014-03-01")
                        .with(web.staff("mps_unc_" + suffix, "staff", project, null, "settlement.invoice.view")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.open_amount_cent == 50000)].due_amount_cent", contains(49000)));

        jdbc.update("UPDATE settlement_invoice_items SET status = 'reversed' WHERE ar_ap_item_id = ?", item);
        new TicketPointsBillingJob(Mockito.mock(TicketPointsBillingService.class), invoices, Mockito.mock(LedgerInvoiceService.class)).run();
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM settlement_invoice_items WHERE ar_ap_item_id = ? AND status = 'pending'",
                Long.class, item)).isEqualTo(49_000L);
    }

    // ---------------------------------------------------------------- 夹具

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
