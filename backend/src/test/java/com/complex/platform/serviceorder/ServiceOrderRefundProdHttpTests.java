package com.complex.platform.serviceorder;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1105 条（BSM:1141「已收款后取消：由点单员点击取消服务，系统自动按原收款路径退款、全程自动留痕；服务完成后不可退。」；BSM:2019「不另增人工退款审批或线下退款步骤」）：
 * 点舞 500.00 元、管理费 20%。收款后取消，同时登记原路退款、冲掉应收；财务一人原路退出后登记、另一人核实，不走付款确认；页面读得到退到哪一步。
 *
 * <p>prod 档真实网页登录、蛇形键真实请求；点单员在现场用工作手机操作。随测试事务回滚；并发和两人办结两条要各请求自己提交，收尾时停用造的数据。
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
class ServiceOrderRefundProdHttpTests {

    private static final String ORDERS = "/api/v1/services/orders";
    private static final String REFUNDS = "/api/v1/finance/refunds";
    private static final String REASON = "客人临时离场";
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BusinessDayResolver businessDays;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "svr_prj_a_" + s;
    private final String otherProject = "svr_prj_b_" + s;
    private final String company = "svr_be_" + s;
    private final String performer = "usr_svr_p_" + s;
    private final String item = "svc_svr_" + s;
    private final String freeItem = "svc_svr_free_" + s;
    private final String device = "svr_phone_" + s;
    private final String jia = "svr_jia_" + s;
    private final String yi = "svr_yi_" + s;
    private final String outside = "svr_out_" + s;
    private final AtomicInteger seq = new AtomicInteger();
    private WebLoginFixture web;
    private RequestPostProcessor clerk;

    @BeforeEach
    void seed() throws Exception {
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    id, "点单退款综合体" + seq.incrementAndGet() + s);
        }
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                company, "点单退款主体" + s);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        for (Map.Entry<String, String> bar : Map.of(jia, project, yi, project, outside, otherProject).entrySet()) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,settlement_entity_id,status,created_at,updated_at)"
                    + " VALUES(?,?,'bar',?,?,'active',now(),now())", bar.getKey(), "点单退款酒吧" + seq.incrementAndGet() + s, bar.getValue(), company);
        }
        jdbc.update("INSERT INTO service_catalog_items(id,name,price_cent,duration_minutes,active,mgmt_fee_mode,mgmt_fee_value) VALUES(?,'点舞',50000,15,TRUE,'percent',2000)", item);
        jdbc.update("INSERT INTO service_catalog_items(id,name,price_cent,duration_minutes,active,mgmt_fee_mode,mgmt_fee_value) VALUES(?,'赠舞',0,15,TRUE,'none',0)", freeItem);
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,'active',now())",
                performer, performer, project);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,company_id,registration_status,status,employment_status,created_at,updated_at)"
                + " VALUES(?,?,?,'服务提供人',?,'approved','active','employed',now(),now())", "pro_svr_" + s, project, performer, company);
        jdbc.update("INSERT INTO terminal_devices(id,device_id,device_code,terminal_type,binding_scope,status,bound_at,created_at,updated_at)"
                + " VALUES(?,?,?,'staff_work_phone','venue','bound',now(),now(),now())", "td_svr_" + s, device, device);
        web = new WebLoginFixture(mvc, jdbc);
        clerk = clerk("jia", project, jia);
    }

    // ---------- 1105-R1：取消时登记原路退款、冲应收 ----------

    /** A：500.00 元收款后取消。应收两行合计 0，原行不改；退款单一张、整价、待退、原渠道，挂本店和本综合体，申请人是点单员。 */
    @Test
    void cancellingAPaidOrderRegistersItsRefundAndReversesTheReceivable() throws Exception {
        String order = paidOrder();
        assertThat(receivable(order)).isEqualTo(50_000L);

        JsonNode cancelled = ok(cancel(clerk, order, key()));

        assertThat(receivable(order) + "|" + refunds(order)).as("改前应收净额 50000、退款单 0 张")
                .isEqualTo("0|requested:50000:aggregate_pay:original:" + jia + ":" + project + ":usr_svr_jia_" + s + ":" + REASON);
        assertThat(cancelled.path("status").asText() + ":" + cancelled.path("refund_status").asText()).isEqualTo("cancelled:requested");
        assertThat(jdbc.queryForList("SELECT concat_ws(':', status, amount_cent, paid_amount_cent, unpaid_amount_cent, merchant_id, project_id, origin_item_id)"
                + " FROM ar_ap_items WHERE source_type='service_order' AND source_id=? ORDER BY amount_cent DESC", String.class, order))
                .containsExactly("paid:50000:50000:0:" + jia + ":" + project,
                        "reversed:-50000:-50000:0:" + jia + ":" + project + ":arap_svo_" + order);
    }

    /** B：同一编号重发取消返回第一次的结果，换编号再点仍是已取消；退款单、冲正行都只有一份。 */
    @Test
    void cancellingAgainNeverRefundsTwice() throws Exception {
        String order = paidOrder();
        String key = key();
        JsonNode first = ok(cancel(clerk, order, key));
        assertThat(ok(cancel(clerk, order, key))).isEqualTo(first);
        assertThat(ok(cancel(clerk, order, key())).path("status").asText()).isEqualTo("cancelled");

        assertThat(refundCount(order) + ":" + reversalCount(order)).isEqualTo("1:1");
    }

    /** C：没收款的、售价 0 元的，取消时没有钱可退。 */
    @Test
    void nothingIsRefundedWhenNothingWasCollected() throws Exception {
        String unpaid = order(clerk, item);
        String free = order(clerk, freeItem);
        ok(act(clerk, free, "mark-paid"));
        for (String order : List.of(unpaid, free)) {
            JsonNode cancelled = ok(cancel(clerk, order, key()));
            assertThat(cancelled.path("status").asText()).isEqualTo("cancelled");
            assertThat(cancelled.has("refund_status")).as("没有退款单，退款状态给空值").isTrue();
            assertThat(cancelled.path("refund_status").isNull()).isTrue();
            assertThat(refundCount(order) + ":" + reversalCount(order)).isEqualTo("0:0");
        }
    }

    /** D：完成后不能取消、不能退款，应收和服务人员的份额都在。 */
    @Test
    void aCompletedOrderCannotBeCancelled() throws Exception {
        String order = paidOrder();
        ok(act(clerk, order, "complete"));

        MockHttpServletResponse refused = cancel(clerk, order, key());
        rejected(refused, 400, "ALREADY_COMPLETED");
        assertThat(refused.getContentAsString(StandardCharsets.UTF_8)).contains("服务已完成，不能取消、不能退款");
        assertThat(receivable(order) + ":" + refundCount(order) + ":" + share(order)).isEqualTo("50000:0:40000");
    }

    /** E：完成和取消同时点 20 轮，每轮只有一个成功：取消赢就退款、没有份额，完成赢就有份额、不退款。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void completingAndCancellingAtOnceLetsOnlyOneWin() throws Exception {
        try {
            for (int round = 1; round <= 20; round++) {
                String order = paidOrder();
                CyclicBarrier start = new CyclicBarrier(2);
                CompletableFuture<Integer> complete = CompletableFuture.supplyAsync(() -> atOnce(start, order, false));
                CompletableFuture<Integer> cancel = CompletableFuture.supplyAsync(() -> atOnce(start, order, true));
                String outcome = complete.join() + ":" + cancel.join() + ":" + jdbc.queryForObject("SELECT status FROM service_orders WHERE id=?", String.class, order)
                        + ":" + share(order) + ":" + refundCount(order) + ":" + reversalCount(order);
                assertThat(outcome).as("第 " + round + " 轮，完成:取消:单子:份额:退款单:冲正行")
                        .isIn("200:400:completed:40000:0:0", "400:200:cancelled:0:1:1");
            }
        } finally {
            retire();
        }
    }

    /** F（BSM:1761「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）：2026 年 10 月 31 日收的款现在取消，10 月应收不动，冲正记取消那天和它所在的月。 */
    @Test
    void crossMonthCancellationIsReversedInTheCurrentMonth() throws Exception {
        String order = "svo_svr_" + s;
        LocalDate paidDay = LocalDate.of(2026, 10, 31);
        Timestamp paidAt = Timestamp.from(OffsetDateTime.parse("2026-10-31T21:00:00+08:00").toInstant());
        jdbc.update("INSERT INTO service_orders(id,catalog_item_id,item_name,price_cent,bar_id,performer_user_id,ordered_by,status,paid_at,paid_by,pay_method,project_id,created_at,updated_at)"
                + " VALUES(?,?,'点舞',50000,?,?,?,'paid',?,?,'company_qr',?,?,?)", order, item, jia, performer, "usr_svr_jia_" + s, paidAt, "usr_svr_jia_" + s,
                project, paidAt, paidAt);
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,unpaid_amount_cent,currency,due_date,"
                + "accounting_period,status,created_at,updated_at,merchant_id,project_id) VALUES(?,?,'receivable','company','service_order',?,50000,50000,0,'CNY',?,'2026-10','paid',?,?,?,?)",
                "arap_svo_" + order, "SVO-" + order, order, java.sql.Date.valueOf(paidDay), paidAt, paidAt, jia, project);

        ok(cancel(clerk, order, key()));

        LocalDate day = businessDays.businessDate(null, jia, jdbc.queryForObject("SELECT updated_at FROM service_orders WHERE id=?", Timestamp.class, order).toInstant());
        assertThat(jdbc.queryForList("SELECT concat_ws(':', accounting_period, due_date, amount_cent) FROM ar_ap_items WHERE source_type='service_order' AND source_id=?"
                + " ORDER BY amount_cent DESC", String.class, order))
                .containsExactly("2026-10:2026-10-31:50000", YearMonth.from(day) + ":" + day + ":-50000");
    }

    /** G：派驻到本店的点单员、不挂店的综合体运营都能取消；同一综合体别家酒吧、别的综合体酒吧的点单员都拒绝，不登记退款。 */
    @Test
    void onlyTheBarsOwnPeopleCanCancel() throws Exception {
        String order = paidOrder();
        rejected(cancel(clerk("yi", project, yi), order, key()), 403, "CROSS_MERCHANT_FORBIDDEN");
        rejected(cancel(clerk("out", otherProject, outside), order, key()), 403, "CROSS_PROJECT_FORBIDDEN");
        assertThat(receivable(order) + ":" + refundCount(order)).isEqualTo("50000:0");

        jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date,status,note,created_by,created_at)"
                + " VALUES(?,?,?,?,?,?,'active','派驻甲店','fixture',now())", "dsp_svr_" + s, "usr_svr_yi_" + s, company, jia, project,
                java.sql.Date.valueOf(LocalDate.now().minusDays(5)));
        ok(cancel(clerk("yi", project, yi), order, key()));
        assertThat(refunds(order)).startsWith("requested:50000:").contains(":" + jia + ":" + project + ":usr_svr_yi_" + s);

        // 派驻期内在甲店下的单，派驻结束后照样能取消（第十八批裁决 46 按下单时点判）
        String placed = paidOrder();
        jdbc.update("UPDATE staff_dispatch_records SET status='ended', end_date=? WHERE id=?", java.sql.Date.valueOf(LocalDate.now().minusDays(3)), "dsp_svr_" + s);
        jdbc.update("UPDATE service_orders SET created_at=? WHERE id=?", Timestamp.from(Instant.now().minusSeconds(4 * 86_400L)), placed);
        ok(cancel(clerk("yi", project, yi), placed, key()));
        assertThat(refundCount(placed)).isEqualTo(1);

        String byOperator = paidOrder();
        ok(cancel(operator(), byOperator, key()));
        assertThat(refundCount(byOperator)).isEqualTo(1);
    }

    // ---------- 1105-R2、R4：两人办结、不走付款确认，页面读得到退到哪一步 ----------

    /** ①②：财务甲登记执行不要付款确认；甲不能核实自己的，乙核实金额必须对得上，核实成功才算已退。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void twoFinancePeopleSettleTheRefundWithoutPaymentConfirmation() throws Exception {
        try {
            RequestPostProcessor first = financeStaff("cw1", project);
            RequestPostProcessor second = financeStaff("cw2", project);
            String order = paidOrder();
            ok(cancel(clerk, order, key()));
            String refund = refundId(order);
            assertThat(listedRefundStatus(order)).isEqualTo("requested");

            assertThat(ok(execute(first, refund, receipt(first, refund))).path("status").asText()).isEqualTo("processing");
            assertThat(listedRefundStatus(order)).isEqualTo("processing");

            rejected(verify(first, refund, "cw1", "success", 50_000L), 403, "REFUND_SELF_CONFIRM_FORBIDDEN");
            rejected(verify(second, refund, "cw1", "success", 49_999L), 409, "REFUND_RESULT_AMOUNT_MISMATCH");
            assertThat(ok(verify(second, refund, "cw1", "success", 50_000L)).path("status").asText()).isEqualTo("success");
            assertThat(listedRefundStatus(order)).isEqualTo("success");
            assertThat(refundCount(order) + ":" + reversalCount(order) + ":" + receivable(order)).isEqualTo("1:1:0");
        } finally {
            retire();
        }
    }

    /** 不要付款确认只限服务点单取消，别的来源（停车退款）照旧要。 */
    @Test
    void otherRefundSourcesStillNeedPaymentConfirmation() throws Exception {
        RequestPostProcessor first = financeStaff("cw1", project);
        String parking = "svr_park_" + s;
        jdbc.update("INSERT INTO finance_refunds(id,target_id,refund_amount_cent,reason,refund_channel,status,created_at,source_type,project_id)"
                + " VALUES(?,?,500,'停车退款对照','wechat','requested',now(),'parking_refund',?)", parking, "svr_pp_" + s, project);
        rejected(execute(first, parking, receipt(first, parking)), 409, "PAYMENT_CONFIRMATION_REQUIRED");
    }

    /** ③：核实为失败，单上如实显示退款失败；原单再登记、再核实成功，始终只有一张退款单。 */
    @Test
    void aFailedRefundIsRetriedOnTheSameRefund() throws Exception {
        RequestPostProcessor first = financeStaff("cw1", project);
        RequestPostProcessor second = financeStaff("cw2", project);
        String order = paidOrder();
        ok(cancel(clerk, order, key()));
        String refund = refundId(order);
        ok(execute(first, refund, receipt(first, refund)));
        ok(verify(second, refund, "cw1", "failed", 50_000L));
        assertThat(listedRefundStatus(order)).isEqualTo("failed");

        ok(execute(first, refund, receipt(first, refund)));
        ok(verify(second, refund, "cw1", "success", 50_000L));
        assertThat(listedRefundStatus(order)).isEqualTo("success");
        assertThat(refundCount(order)).isEqualTo(1);
    }

    /** ④：只管别的综合体的财务办不了这张退款。 */
    @Test
    void financeOfAnotherComplexCannotSettleIt() throws Exception {
        String order = paidOrder();
        ok(cancel(clerk, order, key()));
        String refund = refundId(order);
        String receipt = receipt(financeStaff("cw1", project), refund);
        rejected(execute(financeStaff("cw3", otherProject), refund, receipt), 403, "CROSS_PROJECT_FORBIDDEN");
        assertThat(listedRefundStatus(order)).isEqualTo("requested");
    }

    // ---------- 账面 ----------

    private long receivable(String order) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent),0) FROM ar_ap_items WHERE source_type='service_order' AND source_id=?", Long.class, order);
    }

    private int reversalCount(String order) {
        return jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type='service_order' AND source_id=? AND origin_item_id IS NOT NULL", Integer.class, order);
    }

    private String refunds(String order) {
        return String.join(",", jdbc.queryForList("SELECT concat_ws(':', status, refund_amount_cent, refund_channel, refund_direction, merchant_id, project_id, requested_by, reason)"
                + " FROM finance_refunds WHERE source_type='service_order' AND target_id=?", String.class, order));
    }

    private int refundCount(String order) {
        return jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE target_id=?", Integer.class, order);
    }

    private String refundId(String order) {
        List<String> ids = jdbc.queryForList("SELECT id FROM finance_refunds WHERE source_type='service_order' AND target_id=?", String.class, order);
        assertThat(ids).as("取消后登记的退款单").hasSize(1);
        return ids.get(0);
    }

    private long share(String order) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent),0) FROM staff_commission_ledger WHERE source_type='service_order' AND source_id=?", Long.class, order);
    }

    // ---------- 人和请求 ----------

    private RequestPostProcessor clerk(String tag, String org, String merchant) throws Exception {
        RequestPostProcessor login = web.staff("usr_svr_" + tag + "_" + s, "staff", org, merchant, "service.order.create");
        return request -> {
            MockHttpServletRequest phone = login.postProcessRequest(request);
            phone.removeHeader("X-Terminal-Type");
            phone.addHeader("X-Terminal-Type", "staff_work_phone");
            phone.addHeader("X-Device-Id", device);
            return phone;
        };
    }

    private RequestPostProcessor operator() throws Exception {
        return web.staff("usr_svr_op_" + s, "staff", project, null, "service.catalog.manage", "service.order.create");
    }

    /** 财务，没配任何退款额度。 */
    private RequestPostProcessor financeStaff(String tag, String org) throws Exception {
        return web.staff("usr_svr_" + tag + "_" + s, "staff", org, null, "finance.refund.create", "finance.payment.register", "finance.ar_ap.view",
                "evidence.attachment.create");
    }

    private String paidOrder() throws Exception {
        String order = order(clerk, item);
        ok(act(clerk, order, "mark-paid"));
        return order;
    }

    private String order(RequestPostProcessor who, String catalogItem) throws Exception {
        return ok(send(who, ORDERS, Map.of("idempotency_key", key(), "catalog_item_id", catalogItem, "performer_user_id", performer))).path("id").asText();
    }

    private MockHttpServletResponse act(RequestPostProcessor who, String order, String action) throws Exception {
        return send(who, ORDERS + "/" + order + "/" + action, Map.of("idempotency_key", key()));
    }

    private MockHttpServletResponse cancel(RequestPostProcessor who, String order, String key) throws Exception {
        return send(who, ORDERS + "/" + order + "/cancel", Map.of("idempotency_key", key, "reason", REASON));
    }

    private int atOnce(CyclicBarrier start, String order, boolean cancel) {
        try {
            start.await();
            return (cancel ? cancel(clerk, order, key()) : act(clerk, order, "complete")).getStatus();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String listedRefundStatus(String order) throws Exception {
        for (JsonNode row : ok(mvc.perform(get(ORDERS).with(operator())).andReturn().getResponse()).path("items")) {
            if (order.equals(row.path("id").asText())) {
                return row.path("refund_status").asText();
            }
        }
        throw new AssertionError("服务单列表里没有 " + order);
    }

    private MockHttpServletResponse execute(RequestPostProcessor who, String refund, String receipt) throws Exception {
        return send(who, REFUNDS + "/" + refund + "/execution", Map.of("idempotency_key", key(), "operator_note", "沿原收款码账户原路退回",
                "evidence_attachment_ids", List.of(receipt), "payment_reference", "SVR-" + refund));
    }

    private MockHttpServletResponse verify(RequestPostProcessor who, String refund, String operatorTag, String result, long cent) throws Exception {
        return send(who, REFUNDS + "/" + refund + "/confirm", Map.of("idempotency_key", key(), "operator_note", "核对收款码退款记录",
                "evidence_attachment_ids", List.of(receipt(who, refund)), "status", result, "amount_cent", cent,
                "payment_reference", "SVR-" + refund, "payment_operator_id", "usr_svr_" + operatorTag + "_" + s));
    }

    private String receipt(RequestPostProcessor who, String refund) throws Exception {
        return ok(mvc.perform(multipart("/api/v1/evidence/attachments/upload").file(new MockMultipartFile("file", "原路退款凭证.png", "image/png", PNG))
                .param("business_type", "finance_refund").param("business_id", refund).with(who)).andReturn().getResponse()).path("id").asText();
    }

    private void retire() {
        jdbc.update("UPDATE projects SET status='inactive' WHERE id IN (?,?)", project, otherProject);
        jdbc.update("UPDATE merchants SET status='inactive' WHERE id IN (?,?,?)", jia, yi, outside);
        jdbc.update("UPDATE service_catalog_items SET active=FALSE WHERE id IN (?,?)", item, freeItem);
    }

    private String key() {
        return "svr-" + seq.incrementAndGet() + "-" + s;
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String url, Map<String, Object> body) throws Exception {
        return mvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response, int status, String detailCode) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus() + ":" + json.readTree(text).path("detail_code").asText()).as(text).isEqualTo(status + ":" + detailCode);
    }
}
