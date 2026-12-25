package com.complex.platform.bar;

// 文件版本：V0.08

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 DZ 段第 724 条，计提及改派同用下单时各岗位档已生效的费率。 */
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
class BarCommissionSnapshotProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BarRepository bars;
    private final String seq = Long.toString(System.nanoTime());
    private final String project = "prj_lock_" + seq;
    private final String merchant = "mer_lock_" + seq;
    private final String table = "tab_lock_" + seq;
    private final String product = "prod_lock_" + seq;
    private final String sales = "sales_lock_" + seq;
    private final String clerk = "clerk_lock_" + seq;
    private int step;
    private RequestPostProcessor actor;
    private RequestPostProcessor supervisor;
    private com.complex.platform.support.AdmissionReviewFixture admission;

    @org.springframework.test.context.transaction.AfterTransaction
    void cleanReviewAccounts() {
        if (admission != null) admission.clean();
    }

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "提成费率综合体" + seq);
        jdbc.update("INSERT INTO business_entities (id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,'工资主体','management_company','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id,project_id) VALUES(?,?)", project, project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,"
                + "created_at,updated_at) VALUES(?,'计提回归酒吧','bar',?,?,?,?,'active',now(),now())",merchant,project,project,project,project);
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,status,created_at,updated_at) "
                + "VALUES(?,?,?,'计提回归区','unit','active',now(),now())", table, project, merchant);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'计提台','loose_table',6,0,0,'CNY','active',now(),now(),?)",
                table,merchant,merchant,table,table);
        WebLoginFixture web = new WebLoginFixture(mockMvc,jdbc);
        admission = new com.complex.platform.support.AdmissionReviewFixture(jdbc);
        String head = "head_lock_" + seq;
        actor = admission.webApplicant(web, clerk, head, project, merchant, "bar.table_session.create","bar.table_session.view","bar.order.create",
                "bar.table_commission.calculate","bar.table_session.attribution_reassign","bar.bill.split_merge","bar.payroll.view",
                "finance.payment.register","bar.bill.reopen","bar.bill.adjust","bar.bill.refund","bar.bill.tip","bar.order_item.void");
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent) "
                + "VALUES(?,'staff',?,'bar',100000000)", "limit_lock_" + seq, clerk);
        supervisor = web.staff(head,"staff",project,merchant,"governance.supervisor_review.view",
                "governance.supervisor_review.manage","governance.supervisor_review.approve");
        web.staff(sales,"staff",project,merchant,"bar.order.create");
        for (String id : List.of(clerk,sales)) {
            jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                    + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,'在岗员工',?,'approved','active','employed',?,now(),now())",
                    "prof_" + id,project,merchant,id,project,id.equals(sales));
        }
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        Instant now = Instant.now();
        bars.saveProduct(new BarProductRecord(product,merchant,merchant,"测试饮料","beer",3800L,"CNY",null,null,false,"active",
                now,now,null,null,null,false,null,null,null));
        configure("sales", 1730);
        configure("non_sales", 0);
    }

    private String configure(String role,int rate) {
        jdbc.update("UPDATE bar_commission_rate_configs SET status='inactive' WHERE project_id=? AND merchant_id=? AND role_type=? AND status='active'",project,merchant,role);
        String key = "cfg_" + seq + "_" + (++step);
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,effective_from,status,is_draft)"
                + " VALUES(?,?,?,?,?,DATE '2020-01-01','active',false)",key,project,merchant,role,rate);
        return key;
    }

    private JsonNode send(String path, Map<String, Object> request) throws Exception {
        var payload = new java.util.LinkedHashMap<>(request);
        payload.put("idempotency_key", "lock_" + seq + "_" + (++step));
        var response = mockMvc.perform(post("/api/v1/bar/" + path).with(actor)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private String open() throws Exception {
        return send("table-sessions",Map.of("bar_id",merchant,"table_id",table,"guest_count",2,"sales_staff_id",sales,"customer_phone","13600000000")).path("id").asText();
    }

    private String order() throws Exception {
        return send("orders",Map.of("bar_id",merchant,"table_id",table,"items",List.of(Map.of("product_id",product,"quantity",2))))
                .path("id").asText();
    }

    @Test
    void orderLocksRatesBeforeBillingAndSplitKeepsTheOriginalVersion() throws Exception {
        open();
        String order = order();
        String changed = configure("sales", 2123);
        String bill = send("orders/" + order + "/bill",Map.of()).path("id").asText();
        String split = send("bills/" + bill + "/split",Map.of("split_amount_cent",1000,"reason","分开付款")).path("generated_bill_id").asText();
        // 第 1169 条：两张各点两次，6600 分得 1142 分、1000 分得 173 分，合计仍是整单的 1315 分。
        for (String id : List.of(bill,split,bill,split)) {
            assertThat(send("bills/" + id + "/commissions/calculate", Map.of()).path("commission_rate_bp").asInt()).isEqualTo(1730);
        }
        assertThat(jdbc.queryForList("SELECT commission_amount_cent FROM bar_commission_calculations WHERE bill_id IN (?,?) ORDER BY 1",
                Long.class,bill,split)).containsExactly(173L,1142L);
        String next = order();
        String newBill = send("orders/" + next + "/bill",Map.of()).path("id").asText();
        assertThat(send("bills/" + newBill + "/commissions/calculate",Map.of()).path("commission_rate_bp").asInt()).isEqualTo(2123);
        assertThat(jdbc.queryForObject("SELECT commission_rate_snapshot->'sales'->>'id' FROM bar_orders WHERE id=?", String.class,next)).isEqualTo(changed);
    }

    @Test
    void approvedReopenAppendsOneAdjustmentAndRecoversThePaidDispatchDifference() throws Exception {
        open();
        String bill = send("orders/" + order() + "/bill",Map.of()).path("id").asText();
        send("bills/" + bill + "/settle", Map.of("payment_id", "first_" + seq, "payment_channel", "cash", "settlement_amount_cent", 7600));
        String calculation = send("bills/" + bill + "/commissions/calculate", Map.of()).path("id").asText();
        assertThat(bars.listCommissionsByBillIds(List.of(bill)).getFirst().commissionAmountCent()).isEqualTo(1315);
        // 月结拨付已成单，重结只能补差，不得改原单。
        jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date) "
                + "VALUES(?,?,?,?,?,DATE '2020-01-01')","dispatch_"+seq,sales,"company_"+seq,merchant,project);
        String month = java.time.YearMonth.from(days.barBillBusinessDate(bill)).toString();
        jdbc.update("INSERT INTO bar_commission_settlements(id,month,merchant_id,company_id,project_id,amount_cent,calculation_count,"
                + "staff_count,due_date,created_at) VALUES(?,?,?,?,?,1315,1,1,CURRENT_DATE,clock_timestamp())",
                "paid_"+seq,month,merchant,"company_"+seq,project);
        configure("sales",2500);
        approved(bill,"reopen","bar.bill_reopen",Map.of("reason","账单重开改正"));
        settledWithTheRestWaived(bill);
        assertThat(jdbc.queryForObject("SELECT commission_amount_cent FROM bar_commission_calculations WHERE id=?",Long.class,calculation))
                .isEqualTo(1315L);
        assertThat(jdbc.queryForList("SELECT before_amount_cent - after_amount_cent FROM bar_bill_commission_adjustments WHERE commission_id=?",
                Long.class,calculation)).containsExactly(173L);
        assertThat(send("bills/" + bill + "/commissions/calculate",Map.of()).path("commission_amount_cent").asLong()).isEqualTo(1142L);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE source_type='dispatch_commission_transfer' "
                + "AND direction='receivable' AND merchant_id=? AND counterparty_id=?", Long.class,merchant,"company_"+seq)).containsExactly(173L);
        // 第 803 条。追收同样按本次挂账重新排期，财务能查执行状态，但不能当应付改期。
        String item = scheduledDifference("receivable", month);
        var finance = new WebLoginFixture(mockMvc, jdbc).staff("fin_lock_"+seq,"staff",project,null,"finance.ar_ap.view","finance.payment.register");
        mockMvc.perform(get("/api/v1/finance/internal-payables/"+item).with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.execution_status").value("pending"))
                .andExpect(jsonPath("$.data.configured_pay_days").doesNotExist());
        changePayDay(finance, item, java.time.LocalDate.now(com.complex.platform.common.LocalZone.ID).plusMonths(2).withDayOfMonth(15))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("INTERNAL_PAYABLE_REQUIRED"));
    }

    /** 第 803 条。月结拨付后反结并入漏结的账单，多出的提成按本次挂账排付款日，不沿用原月结已过的日期，财务可改期。 */
    @Test
    void reopenedBillWithMoreCommissionSchedulesThePayableDifferenceFromItsOwnPosting() throws Exception {
        open();
        String bill = send("orders/" + order() + "/bill",Map.of()).path("id").asText();
        send("bills/" + bill + "/settle", Map.of("payment_id", "first_" + seq, "payment_channel", "cash", "settlement_amount_cent", 7600));
        send("bills/" + bill + "/commissions/calculate", Map.of());
        jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date) "
                + "VALUES(?,?,?,?,?,DATE '2020-01-01')","dispatch_"+seq,sales,"company_"+seq,merchant,project);
        String month = java.time.YearMonth.from(days.barBillBusinessDate(bill)).toString();
        jdbc.update("INSERT INTO bar_commission_settlements(id,month,merchant_id,company_id,project_id,amount_cent,calculation_count,"
                + "staff_count,due_date,created_at) VALUES(?,?,?,?,?,1315,1,1,DATE '2020-01-05',clock_timestamp())",
                "paid_"+seq,month,merchant,"company_"+seq,project);
        approved(bill,"reopen","bar.bill_reopen",Map.of("reason","漏结一张账单"));
        String missed = send("orders/" + order() + "/bill",Map.of()).path("id").asText();
        send("bills/" + bill + "/merge", Map.of("merged_bill_id", missed, "reason", "一并付款"));
        send("bills/" + bill + "/settle",Map.of("payment_id","second_"+seq,"payment_channel","cash","settlement_amount_cent",15200));

        String item = scheduledDifference("payable", month);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE id=?", Long.class, item)).isEqualTo(2630 - 1315);
        var finance = new WebLoginFixture(mockMvc, jdbc).staff("fin_lock_"+seq,"staff",project,null,"finance.ar_ap.view","finance.payment.register");
        java.time.LocalDate chosen = java.time.LocalDate.now(com.complex.platform.common.LocalZone.ID).plusMonths(2).withDayOfMonth(15);
        changePayDay(finance, item, chosen).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.designated_pay_day").value(chosen.toString()));
    }

    /** 差额行按原账期、本综合体、人员所属主体排了付款日，且到期日就是排期算出的日期。 */
    private String scheduledDifference(String direction, String month) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT i.id, i.due_date = s.scheduled_due_date AND i.due_date > CURRENT_DATE AS rescheduled
                  FROM ar_ap_items i JOIN internal_payable_schedules s ON s.ar_ap_item_id=i.id
                 WHERE i.source_type='dispatch_commission_transfer' AND i.direction=? AND i.merchant_id=? AND s.route=i.source_type
                   AND s.project_id=? AND s.counterparty_id=? AND s.billing_period_start=?
                """, direction, merchant, project, "company_"+seq, java.sql.Date.valueOf(month + "-01"));
        assertThat(rows).extracting(row -> row.get("rescheduled")).containsExactly(true);
        return (String) rows.getFirst().get("id");
    }

    private org.springframework.test.web.servlet.ResultActions changePayDay(RequestPostProcessor finance, String item,
            java.time.LocalDate day) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/internal-payables/"+item+"/pay-day").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key","pay_day_"+seq,"designated_pay_day",day.toString()))));
    }

    @Autowired private com.complex.platform.common.BusinessDayResolver days;

    /** 第 819 条。计提之后每退一次就减一次提成，已月结拨付的同时向人员所属主体追回差额。 */
    @Test
    void eachRefundAfterCalculationReducesTheCommissionAndRecoversThePaidDispatchDifference() throws Exception {
        open();
        String bill = settledBill(order());
        dispatched();
        String month = java.time.YearMonth.from(days.barBillBusinessDate(bill)).toString();
        jdbc.update("INSERT INTO bar_commission_settlements(id,month,merchant_id,company_id,project_id,amount_cent,calculation_count,"
                + "staff_count,due_date,created_at) VALUES(?,?,?,?,?,1315,1,1,CURRENT_DATE,clock_timestamp())",
                "paid_"+seq,month,merchant,"company_"+seq,project);
        refund(bill, "goods", 1000);
        assertThat(commission(bill)).isEqualTo(1142L);
        refund(bill, "goods", 600);
        assertThat(commission(bill)).isEqualTo(1038L);
        assertThat(transfers("receivable", month)).containsExactly(104L, 173L);
        refund(bill, "goods", 6000);
        assertThat(commission(bill)).isZero();
        assertThat(jdbc.queryForObject("SELECT commission_amount_cent FROM bar_commission_calculations WHERE bill_id=?",
                Long.class, bill)).isEqualTo(1315L);
    }

    /**
     * 第 1166 条。原月只拨过服务点单份额 400 元、提成还没拨的，提成 13.15 元重结成 11.42 元不挂差额，月结照 11.42 元出（改前误挂 1.73 元应收）；
     * 提成拨过以后再重结，只挂一笔差额。
     */
    @Test
    void aSettledServiceShareDoesNotCountAsATransferredCommission() throws Exception {
        open();
        String bill = settledBill(order());
        dispatched();
        String month = java.time.YearMonth.from(days.barBillBusinessDate(bill)).toString();
        settlement("service_share", month, 40_000);
        refund(bill, "goods", 1000);
        assertThat(transfers("receivable", month)).isEmpty();
        assertThat(staffRows.aggregateDispatchedCommissions(month)).filteredOn(row -> merchant.equals(row.get("merchant_id")))
                .extracting(row -> ((Number) row.get("amount_cent")).longValue()).containsExactly(1142L);
        settlement("bar_commission", month, 1142);
        refund(bill, "goods", 600);
        assertThat(transfers("receivable", month)).containsExactly(104L);
    }

    private void settlement(String component, String month, long cent) {
        jdbc.update("INSERT INTO bar_commission_settlements(id,month,merchant_id,company_id,project_id,component,amount_cent,calculation_count,"
                + "staff_count,due_date,created_at) VALUES(?,?,?,?,?,?,?,1,1,CURRENT_DATE,clock_timestamp())",
                component+"_"+seq,month,merchant,"company_"+seq,project,component,cent);
    }

    /** 第 819 条。退品驳回把退款冲销后，提成按恢复的收入补回。 */
    @Test
    void rejectedItemReturnRestoresTheCommission() throws Exception {
        open();
        String order = order();
        String bill = settledBill(order);
        String item = jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id=?", String.class, order);
        String request = admitted("orders/" + order + "/void-item", order, "bar.order_item_void", Map.of("order_item_id", item,
                "reason", "客人退掉未上的酒", "return_to_stock", false, "bill_id", bill)).path("id").asText();
        assertThat(commission(bill)).isZero();
        var reviewer = new WebLoginFixture(mockMvc, jdbc).staff("rev_lock_"+seq,"staff",project,merchant,"bar.order_item.void_decide");
        mockMvc.perform(post("/api/v1/bar/order-item-voids/" + request + "/decision").with(reviewer).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key","reject_"+seq,"decision","rejected","reason","已出品，不予退品"))))
                .andExpect(status().isOk());
        assertThat(commission(bill)).isEqualTo(1315L);
    }

    /** 第 819 条。小费不在提成基数里，退小费不减提成。 */
    @Test
    void refundedTipLeavesTheCommissionUnchanged() throws Exception {
        open();
        String bill = settledBill(order());
        jdbc.update("UPDATE bar_bills SET tip_amount_cent=500, paid_amount_cent=paid_amount_cent+500 WHERE id=?", bill);
        jdbc.update("INSERT INTO bar_payroll_bill_components(id,source_bill_id,session_id,source_table_id,project_id,merchant_id,business_date,"
                + "component_type,amount_cent,original_base_cent,source_event_id,source_snapshot,collection_bill_id) "
                + "SELECT ?,b.id,s.session_id,s.table_id,?,?,CURRENT_DATE,'tip',500,500,?,'{}'::jsonb,b.id FROM bar_bills b "
                + "JOIN bar_order_service_sources s ON s.order_id=b.order_id WHERE b.id=?", "tip_"+seq, project, merchant, "tip_"+seq, bill);
        refund(bill, "tip", 500);
        assertThat(commission(bill)).isEqualTo(1315L);
    }

    /** 第 819 条。账单那天已锁日结的，原月拨付不变，差额记在退款当月。 */
    @Test
    void refundOfALockedDayIsBookedInTheRefundMonth() throws Exception {
        open();
        String order = order();
        String bill = settledBill(order);
        dispatched();
        java.time.LocalDate sold = java.time.LocalDate.of(2025, 6, 15);
        jdbc.update("UPDATE bar_order_service_sources SET business_date=? WHERE order_id=?", sold, order);
        jdbc.update("INSERT INTO finance_daily_closes(id,business_date,scope_type,scope_id,status,created_at) VALUES(?,?,'bar',?,'locked',now())",
                "close_lock_"+seq, sold, merchant);
        refund(bill, "goods", 1000);
        assertThat(commission(bill)).isEqualTo(1142L);
        assertThat(staffRows.aggregateDispatchedCommissions("2025-06")).extracting(row -> ((Number) row.get("amount_cent")).longValue())
                .containsExactly(1315L);
        String current = java.time.YearMonth.from(days.merchantBusinessDate(null, merchant, Instant.now())).toString();
        assertThat(transfers("receivable", current)).containsExactly(173L);
    }

    /** 第 823 条。第二次反结只改派销售，基数没变也按新岗位费率重算。 */
    @Test
    void secondReopenThatOnlyReassignsTheSalesRecalculatesTheAmount() throws Exception {
        configure("non_sales", 1065);
        String session = open();
        String bill = settledBill(order());
        approved(bill,"reopen","bar.bill_reopen",Map.of("reason","账单重开改正"));
        settledWithTheRestWaived(bill);
        assertThat(commission(bill)).isEqualTo(1142L);
        approved(bill,"reopen","bar.bill_reopen",Map.of("reason","销售记错了人"));
        send("table-sessions/" + session + "/attribution-reassign", Map.of("guest_source","marketing","sales_staff_id",clerk));
        send("bills/" + bill + "/settle",Map.of("payment_id","third_"+seq,"payment_channel","cash","settlement_amount_cent",6600));
        assertThat(commission(bill)).isEqualTo(703L);
    }

    /** 第 822 条。已按 20% 追溯过的提成，退款后只按 20% 对减少的收入再收回一笔，派驻拨付同步。 */
    @Test
    void refundOfARetroactivelyRatedBillAddsOneMoreRetroAdjustment() throws Exception {
        open();
        String bill = settledBill(order());
        dispatched();
        String config = configure("sales", 2000);
        String application = "retro_lock_" + seq, ledger = "scr_lock_" + seq;
        jdbc.update("INSERT INTO settlement_config_retro_applications(id,config_type,config_id,retro_from,retro_to,reason,reason_category,status,"
                + "submitted_by,executed_at) VALUES(?,'commission_rate',?,DATE '2020-01-01',DATE '2020-01-02','合同晚签','late_contract',"
                + "'executed',?,now())", application, config, clerk);
        jdbc.update("INSERT INTO settlement_config_retro_items(application_id,phase,document_type,document_id,business_date,original_amount_cent,"
                + "retro_amount_cent,impact_cent,adjustment_ref) SELECT ?,'executed','bar_commission_calculation',id,DATE '2020-01-01',1315,1520,205,? "
                + "FROM bar_commission_calculations WHERE bill_id=?", application, ledger, bill);
        jdbc.update("INSERT INTO staff_commission_ledger(id,user_id,month,source_type,source_id,amount_cent,created_at,project_id) "
                + "VALUES(?,?,'2020-01','settlement_retro',?,205,now(),?)", ledger, sales, application, project);
        refund(bill, "goods", 1000);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM staff_commission_ledger WHERE source_id=? AND user_id=? ORDER BY amount_cent DESC",
                Long.class, application, sales)).containsExactly(205L, -27L);
        String current = java.time.YearMonth.from(days.merchantBusinessDate(null, merchant, Instant.now())).toString();
        assertThat(transfers("receivable", current)).containsExactly(27L);

        send("bills/" + bill + "/anomaly", Map.of("reason","客人称整单不是本桌消费"));
        var supervisor = new WebLoginFixture(mockMvc, jdbc).staff("sup_lock_"+seq,"staff",project,merchant,"bar.bill.anomaly.resolve");
        mockMvc.perform(post("/api/v1/bar/bills/" + bill + "/anomaly/resolve").with(supervisor).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("idempotency_key","void_"+seq,"resolution","voided_reversed","reason","核实整单记错"))))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM staff_commission_ledger WHERE source_id=? AND user_id=?",
                Long.class, application, sales)).isZero();
    }

    @Autowired private com.complex.platform.access.staff.JdbcStaffRepository staffRows;

    /** 7600 分的账单现金结清并按 17.3% 计提 1315 分。 */
    private String settledBill(String order) throws Exception {
        String bill = send("orders/" + order + "/bill",Map.of()).path("id").asText();
        send("bills/" + bill + "/settle", Map.of("payment_id","first_"+seq,"payment_channel","cash","settlement_amount_cent",7600));
        assertThat(commission(bill)).isEqualTo(1315L);
        return bill;
    }

    /** 重开后付 66 元，剩下的 10 元由最高权限按事故免掉，再点结账关单。 */
    private void settledWithTheRestWaived(String bill) throws Exception {
        send("bills/" + bill + "/settle",Map.of("payment_id","second_"+seq,"payment_channel","cash","settlement_amount_cent",6600));
        var cashier = actor;
        actor = new WebLoginFixture(mockMvc,jdbc).master();
        send("bills/" + bill + "/adjustments",Map.of("adjustment_type","waiver","circumstance","major_accident","amount_cent",1000,"reason","包厢吊顶脱落"));
        actor = cashier;
        send("bills/" + bill + "/settle",Map.of("payment_id","close_"+seq,"payment_channel","cash","settlement_amount_cent",0));
    }

    private long commission(String bill) throws Exception {
        return send("bills/" + bill + "/commissions/calculate",Map.of()).path("commission_amount_cent").asLong();
    }

    private void dispatched() {
        jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date) "
                + "VALUES(?,?,?,?,?,DATE '2020-01-01')","dispatch_"+seq,sales,"company_"+seq,merchant,project);
    }

    private List<Long> transfers(String direction, String month) {
        return jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE source_type='dispatch_commission_transfer' AND direction=? "
                + "AND merchant_id=? AND counterparty_id=? AND accounting_period=? ORDER BY amount_cent", Long.class, direction, merchant, "company_"+seq, month);
    }

    private void refund(String bill, String component, long cents) throws Exception {
        approved(bill,"adjustments","bar.bill_waiver", Map.of("adjustment_type","refund","amount_cent",cents,"reason","客人退款",
                "evidence_attachment_ids",List.of("att_"+seq),
                "refund_lines",List.of(Map.of("source_bill_id",bill,"component_type",component,"amount_cent",cents))));
    }

    private void approved(String bill, String operation, String action, Map<String,Object> request) throws Exception {
        admitted("bills/"+bill+"/"+operation, bill, action, request);
    }

    private JsonNode admitted(String endpoint, String object, String action, Map<String,Object> request) throws Exception {
        String path="/api/v1/bar/"+endpoint;
        var data = new java.util.LinkedHashMap<>(request);
        data.put("idempotency_key","approval_"+seq+(++step));
        var body = json.writeValueAsBytes(data);
        var pending = mockMvc.perform(post(path).with(actor).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        assertThat(pending.getStatus()).as(pending.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(409);
        assertThat(json.readTree(pending.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("detail_code").asText())
                .isEqualTo("ADMISSION_BLOCKED");
        String id=jdbc.queryForObject("SELECT review_id FROM supervisor_review_decisions WHERE object_id=? AND action_type=? "
                + "AND review_status='pending_review'",String.class,object,action);
        String url="/api/v1/platform/supervisor-review/"+id;
        mockMvc.perform(post(url+"/chain/regenerate").with(supervisor))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        mockMvc.perform(post(url+"/approve").with(supervisor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                "idempotency_key","approved_"+seq+(++step),"decision","approved","comment","已核对账单"))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        var done = mockMvc.perform(post(path).with(actor).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        assertThat(done.getStatus()).as(done.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(200);
        return json.readTree(done.getContentAsByteArray()).path("data");
    }

    @Test
    void mergeKeepsEachSourceOrderAndItsOwnVersion() throws Exception {
        open();
        String first = order();
        String primary = send("orders/" + first + "/bill",Map.of()).path("id").asText();
        configure("sales", 1911);
        String second = order();
        String related = send("orders/" + second + "/bill",Map.of()).path("id").asText();
        send("bills/" + primary + "/merge", Map.of("merged_bill_id", related, "reason", "一并付款"));
        assertThat(jdbc.queryForList("""
                SELECT (o.commission_rate_snapshot->'sales'->>'rate_bp')::int
                  FROM bar_payroll_collection_links l JOIN bar_bills b ON b.id=l.source_bill_id
                  JOIN bar_orders o ON o.id=b.order_id
                 WHERE l.collection_bill_id=? AND l.active AND o.sales_staff_id=?
                """,Integer.class,primary,sales)).containsExactlyInAnyOrder(1730,1911);
    }

    @Test
    void reassignmentUsesTheOriginalZeroRateOfTheNewRole() throws Exception {
        String session = open();
        String bill = send("orders/" + order() + "/bill", Map.of()).path("id").asText();
        send("bills/" + bill + "/commissions/calculate", Map.of());
        configure("non_sales", 1065);
        send("table-sessions/" + session + "/attribution-reassign", Map.of("guest_source","marketing","sales_staff_id",clerk));
        assertThat(jdbc.queryForObject("SELECT commission_rate_bp FROM bar_commission_calculations WHERE bill_id=?",
                Integer.class,bill)).isZero();
    }
}
