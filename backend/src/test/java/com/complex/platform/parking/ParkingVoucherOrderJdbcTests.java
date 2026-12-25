package com.complex.platform.parking;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.finance.CustomerOnlinePaymentSettlementJob;
import com.complex.platform.finance.gateway.PaymentGatewayResult;
import com.complex.platform.voucher.VoucherService;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 886-R6（BSM:1437「花钱购买」「购买券的款项归城市项目公司」；规矩 100「花钱买的券没用过的，客人在 App 或小程序申请，券当场作废，钱原路退回……用过的不退」；
 * BSM:1063 退款成功才记已退）：客人在小程序下单、付款、退券，财务网页登录走付款确认、登记执行，另一人核实成功。
 */
class ParkingVoucherOrderJdbcTests extends ParkingVoucherProdHttpSupport {

    private static final String ORDERS = PARKING + "/voucher-orders";
    private static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    @Autowired private CustomerOnlinePaymentSettlementJob settlementJob;
    @Autowired private VoucherService vouchers;

    /** ①：下单付成→一张没有到期时刻的购买券，收款主体是城市项目公司，不记承担主体、内部价与结算额；重复确认还是这张。 */
    @Test
    void payingForAnOrderGivesOneVoucher() throws Exception {
        String order = id(order(token, key()).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(500))
                .andExpect(jsonPath("$.data.credit_minutes").value(120)).andExpect(jsonPath("$.data.status").value("pending"))
                .andExpect(jsonPath("$.data.payment_url").hasJsonPath()).andExpect(jsonPath("$.data.launch").hasJsonPath()));
        assertThat(jdbc.queryForMap("SELECT amount_cent, channel, currency FROM finance_payment_intents WHERE business_order_type='parking_voucher'"
                + " AND business_order_id=?", order)).containsEntry("amount_cent", 500L).containsEntry("channel", "wechat").containsEntry("currency", "CNY");
        assertThat(vouchersOf(customer)).isEmpty();

        String voucher = JsonPath.read(body(confirmed(order)), "$.data.voucher_instance_id");
        assertThat(vouchersOf(customer)).containsExactly(voucher);
        assertThat(voucher(voucher)).containsEntry("source_type", "purchase").containsEntry("source_ref", order).containsEntry("status", "issued")
                .containsEntry("expires_at", null).containsEntry("project_id", f.project).containsEntry("credit_minutes", 120)
                .containsEntry("bearer_entity_id", null).containsEntry("hour_price_cent", null).containsEntry("settlement_cent", null)
                .containsEntry("settlement_price_cent", null);
        assertThat(jdbc.queryForObject("SELECT receiver_entity_id FROM parking_voucher_orders WHERE id=?", String.class, order)).isEqualTo(company);
        confirm(token, order).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_instance_id").value(voucher));
        assertThat(vouchersOf(customer)).hasSize(1);
        assertThat(audits("parking.voucher_order.created", order)).isEqualTo(1);
        assertThat(audits("parking.voucher_order.paid", order)).isEqualTo(1);
    }

    /** ②：渠道没说付成→不发券，单子仍待付。 */
    @Test
    void anUnpaidOrderGivesNothing() throws Exception {
        String order = ordered();
        confirm(token, order).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PAYMENT_NOT_SUCCEEDED"));
        assertThat(vouchersOf(customer)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM parking_voucher_orders WHERE id=?", String.class, order)).isEqualTo("pending");
    }

    /** ④⑤：下单后改了售价和时长，按下单时的；客人付完没回前台，结算作业补发，之后客人再确认也还是那一张。 */
    @Test
    void theSettlementJobIssuesWhatWasOrdered() throws Exception {
        String order = ordered();
        jdbc.update("UPDATE parking_policies SET voucher_price_cent=900, credit_minutes=60 WHERE project_id=?", f.project);
        succeedAtGateway("parking_voucher", order);
        runSettlementJob(order);
        assertThat(vouchersOf(customer)).hasSize(1);
        assertThat(voucher(vouchersOf(customer).getFirst())).containsEntry("credit_minutes", 120).containsEntry("source_ref", order);
        confirm(token, order).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(500))
                .andExpect(jsonPath("$.data.status").value("paid")).andExpect(jsonPath("$.data.paid_at").isNotEmpty());
        assertThat(vouchersOf(customer)).hasSize(1);
    }

    /** ⑥：停车参数没配齐、没有唯一城市项目公司→不能买；综合体停了客人端→下单（含重放）、确认、退款都拒绝。 */
    @Test
    void buyingFollowsTheParkingSettingsAndTheProjectSwitch() throws Exception {
        String key = key();
        String order = id(order(token, key).andExpect(status().isOk()));
        jdbc.update("UPDATE business_entities SET status='inactive' WHERE id=?", company);
        order(token, key()).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("CITY_PROJECT_COMPANY_MISSING"));
        jdbc.update("DELETE FROM parking_policies WHERE project_id=?", f.project);
        order(token, key()).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_POLICY_NOT_CONFIGURED"));
        closeCustomerTerminal();
        for (ResultActions r : List.of(order(token, key), confirm(token, order), refund(token, order))) {
            r.andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("TERMINAL_DISABLED"));
        }
    }

    /** ⑦⑬：别人的购买单确认不了也退不了；没付成的单没有可退的。 */
    @Test
    void onlyTheBuyerCanConfirmOrRefundAPaidOrder() throws Exception {
        String order = ordered();
        String other = f.customer(customers, "other")[1];
        confirm(other, order).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("PARKING_VOUCHER_ORDER_NOT_FOUND"));
        refund(other, order).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("PARKING_VOUCHER_ORDER_NOT_FOUND"));
        notRefundable(order);
    }

    /** ⑧⑨：申请退款→券当场作废、按原渠道登记一笔待办退款，客人看到退款处理中；换请求编号再点还是那一笔。 */
    @Test
    void refundingVoidsTheVoucherAndRegistersOneRefund() throws Exception {
        String order = bought();
        purchase(order, "refundable");
        refund(token, order).andExpect(status().isOk()).andExpect(jsonPath("$.data.order_id").value(order))
                .andExpect(jsonPath("$.data.amount_cent").value(500)).andExpect(jsonPath("$.data.refund_status").value("refunding"));
        refund(token, order).andExpect(status().isOk()).andExpect(jsonPath("$.data.refund_status").value("refunding"));
        assertThat(voucher(voucherOf(order))).containsEntry("status", "revoked").containsEntry("revoke_reason", "客人申请退款");
        assertThat(jdbc.queryForList("SELECT source_type, refund_amount_cent, refund_channel, original_payment_ref, project_id, merchant_id, status"
                + " FROM finance_refunds WHERE target_id=?", order)).singleElement().satisfies(r -> assertThat(r)
                .containsEntry("source_type", "parking_refund").containsEntry("refund_amount_cent", 500L).containsEntry("refund_channel", "wechat")
                .containsEntry("original_payment_ref", jdbc.queryForObject("SELECT gateway_ref FROM finance_payment_intents WHERE business_order_id=?",
                        String.class, order))
                .containsEntry("project_id", f.project).containsEntry("merchant_id", null).containsEntry("status", "requested"));
        purchase(order, "refunding");
        assertThat(audits("parking.voucher_order.refund_requested", order)).isEqualTo(1);
    }

    /** ⑩：用过的不退，券和钱都不动；停久了一分没少收、券退回来没用上的，又能退。 */
    @Test
    void aUsedVoucherIsNotRefundableUntilItComesBackUnused() throws Exception {
        String order = bought();
        String session = park("粤S10001", 200);
        String payment = id(pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(1_000)));
        paid(payment);
        assertThat(voucher(voucherOf(order))).containsEntry("status", "redeemed");
        notRefundable(order);
        assertThat(voucher(voucherOf(order))).containsEntry("status", "redeemed");

        jdbc.update("UPDATE parking_sessions SET entered_at=now() - interval '710 minutes' WHERE id=?", session);
        jdbc.update("UPDATE parking_payments SET grace_until=now() - interval '1 minute' WHERE session_id=?", session);
        paid(id(pay(session).andExpect(status().isOk())));
        assertThat(voucher(voucherOf(order))).containsEntry("status", "issued");
        refund(token, order).andExpect(status().isOk());
        assertThat(voucher(voucherOf(order))).containsEntry("status", "revoked");
    }

    /** ⑪：券被没付的停车缴费占着，渠道说没收到→放开这一张退掉，缴费单仍待付、它占着的另一张不变；那笔以后又付成了，原路退回。 */
    @Test
    void aVoucherHeldByAnUnpaidParkingBillIsReleasedAndRefunded() throws Exception {
        String first = bought();
        String second = bought();
        String payment = id(pay(park("粤S10002", 380)).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(2)));
        refund(token, first).andExpect(status().isOk());
        assertThat(voucher(voucherOf(first))).containsEntry("status", "revoked").containsEntry("pending_payment_id", null);
        assertThat(voucher(voucherOf(second))).containsEntry("status", "issued").containsEntry("pending_payment_id", payment);
        assertThat(paymentStatus(payment)).isEqualTo("pending");

        paid(payment);
        assertThat(paymentStatus(payment)).isEqualTo("refunding");
        assertThat(voucher(voucherOf(second))).containsEntry("status", "issued").containsEntry("pending_payment_id", null);
    }

    /** ⑪：那笔停车费其实已付→不能退，结算作业入账后券算用掉。 */
    @Test
    void aVoucherWhoseParkingBillWasAlreadyPaidIsNotRefundable() throws Exception {
        String order = bought();
        String payment = id(pay(park("粤S10003", 200)).andExpect(status().isOk()));
        succeedAtGateway("parking_fee", payment);
        notRefundable(order);
        assertThat(voucher(voucherOf(order))).containsEntry("status", "issued").containsEntry("pending_payment_id", payment);
        runSettlementJob(payment);
        assertThat(paymentStatus(payment)).isEqualTo("paid");
        assertThat(voucher(voucherOf(order))).containsEntry("status", "redeemed");
    }

    /** ⑪：渠道查不了→409，券、缴费单都不变。 */
    @Test
    void whenTheGatewayCannotAnswerNothingChanges() throws Exception {
        String order = bought();
        String payment = id(pay(park("粤S10004", 200)).andExpect(status().isOk()));
        when(gateway.queryStatus(anyString())).thenReturn(new PaymentGatewayResult(PaymentGatewayResult.Status.NOT_CONFIGURED, GATEWAY, "x", "未配置"));
        refund(token, order).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PAYMENT_GATEWAY_UNAVAILABLE"));
        assertThat(voucher(voucherOf(order))).containsEntry("status", "issued").containsEntry("pending_payment_id", payment);
        assertThat(paymentStatus(payment)).isEqualTo("pending");
        assertThat(refunds(order)).isZero();
    }

    /** ⑫：后台作废过、但没用过的购买券照样能退，作废原因不改。 */
    @Test
    void aVoucherVoidedByStaffIsStillRefundable() throws Exception {
        String order = bought();
        vouchers.revokeParkingVoucher(voucherOf(order), "后台作废", Instant.now());
        refund(token, order).andExpect(status().isOk()).andExpect(jsonPath("$.data.refund_status").value("refunding"));
        assertThat(voucher(voucherOf(order))).containsEntry("status", "revoked").containsEntry("revoke_reason", "后台作废");
        assertThat(refunds(order)).isEqualTo(1);
    }

    /** ③：客人确认与结算作业同时到→只有一张券。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void confirmingTwiceAtTheSameMomentGivesOneVoucher() throws Exception {
        try {
            String order = ordered();
            succeedAtGateway("parking_voucher", order);
            assertThat(atOnce(() -> confirm(token, order), () -> confirm(token, order))).containsExactly(200, 200);
            assertThat(vouchersOf(customer)).hasSize(1);
        } finally {
            cleanUp();
        }
    }

    /** ⑭：同时点退款和拿这张券下停车单→券退掉了就不再被停车单占着，也只有一笔退款。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void refundingAndParkingAtTheSameMomentNeverUseTheSameVoucherTwice() throws Exception {
        try {
            String order = bought();
            String session = park("粤S1" + f.suffix.substring(0, 4).toUpperCase(java.util.Locale.ROOT), 200);
            assertThat(atOnce(() -> refund(token, order), () -> pay(session)).getFirst()).isEqualTo(200);
            assertThat(voucher(voucherOf(order))).containsEntry("status", "revoked").containsEntry("pending_payment_id", null)
                    .containsEntry("used_session_id", null);
            assertThat(refunds(order)).isEqualTo(1);
        } finally {
            cleanUp();
        }
    }

    /** 退款办理第一步：付款确认没通过就登记执行→409，客人看到的仍是退款处理中。 */
    @Test
    void executingTheRefundBeforePaymentConfirmationIsRejected() throws Exception {
        String order = bought();
        refund(token, order).andExpect(status().isOk());
        execute(financeOfficer("usr_pvo_f_" + f.suffix), refundId(order)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PAYMENT_CONFIRMATION_REQUIRED"));
        purchase(order, "refunding");
    }

    /** 走完：发起付款确认→三条线各自通过→登记执行→另一人核实成功→客人看到已退款，再点退款也是已退款。 */
    @Test
    void theCustomerSeesRefundedOnceTheMoneyIsVerified() throws Exception {
        String order = bought();
        refund(token, order).andExpect(status().isOk());
        String refund = refundId(order);
        String financeId = "usr_pvo_f_" + f.suffix;
        RequestPostProcessor finance = financeOfficer(financeId);
        RequestPostProcessor verifier = financeOfficer("usr_pvo_v_" + f.suffix);
        String[] lines = {"usr_pvo_s_" + f.suffix, "usr_pvo_fl_" + f.suffix, "usr_pvo_ll_" + f.suffix};
        RequestPostProcessor[] approvers = new RequestPostProcessor[lines.length];
        for (int i = 0; i < lines.length; i++) {
            approvers[i] = web.staff(lines[i], "staff", f.project, null, "governance.supervisor_review.view", "governance.supervisor_review.approve");
        }
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", financeId, lines[0]);
        String review = JsonPath.read(body(staff(finance, "/api/v1/finance/refunds/" + refund + "/payment-confirmations", Map.of("idempotency_key", key(),
                "reason", "原路退回客人", "final_approver_id", lines[0], "parallel_lines", List.of(
                        Map.of("line_code", "finance_review", "final_approver_id", lines[1]),
                        Map.of("line_code", "legal_review", "final_approver_id", lines[2])))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payment_type").value("finance_refund_parking_refund"))), "$.data.review_id");
        for (RequestPostProcessor approver : approvers) {
            staff(approver, "/api/v1/platform/supervisor-review/" + review + "/approve", Map.of("idempotency_key", key(), "decision", "approved",
                    "comment", "已核对付款明细")).andExpect(status().isOk());
        }
        execute(finance, refund).andExpect(status().isOk());
        purchase(order, "refunding");
        staff(verifier, "/api/v1/finance/refunds/" + refund + "/confirm", Map.of("idempotency_key", key(), "operator_note", "核对渠道结果",
                "evidence_attachment_ids", List.of(receipt(verifier, refund)), "status", "success", "amount_cent", 500,
                "payment_reference", "RF" + f.suffix, "payment_operator_id", financeId)).andExpect(status().isOk());
        purchase(order, "refunded");
        refund(token, order).andExpect(status().isOk()).andExpect(jsonPath("$.data.refund_status").value("refunded"));
        assertThat(voucher(voucherOf(order))).containsEntry("status", "revoked");
    }

    // ── 工具 ─────────────────────────────────────────────

    private interface Call {
        ResultActions run() throws Exception;
    }

    /** 两个请求同时发出，返回各自的状态码。 */
    private List<Integer> atOnce(Call a, Call b) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> results = List.of(a, b).stream().map(call -> pool.submit(() -> {
                start.await();
                return call.run().andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            return List.of(results.get(0).get(), results.get(1).get());
        } finally {
            pool.shutdownNow();
        }
    }

    private ResultActions order(String who, String key) throws Exception {
        return customerPost(who, ORDERS, Map.of("idempotency_key", key, "project_id", f.project));
    }

    private ResultActions confirm(String who, String order) throws Exception {
        return customerPost(who, ORDERS + "/" + order + "/confirm", Map.of());
    }

    private ResultActions refund(String who, String order) throws Exception {
        return customerPost(who, ORDERS + "/" + order + "/refund", Map.of("idempotency_key", key()));
    }

    private String ordered() throws Exception {
        return id(order(token, key()).andExpect(status().isOk()));
    }

    private ResultActions confirmed(String order) throws Exception {
        succeedAtGateway("parking_voucher", order);
        return confirm(token, order).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
    }

    /** 下单并付成的一张。 */
    private String bought() throws Exception {
        String order = ordered();
        confirmed(order);
        return order;
    }

    private void notRefundable(String order) throws Exception {
        refund(token, order).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_VOUCHER_NOT_REFUNDABLE"));
        assertThat(refunds(order)).isZero();
    }

    /** 客人在停车页看到的这张单的状态。 */
    private void purchase(String order, String status) throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(body(customerGet(token, PARKING + "/vouchers?project_id=" + f.project).andExpect(status().isOk())),
                "$.data.purchases");
        assertThat(rows).singleElement().satisfies(r -> assertThat(r).containsEntry("order_id", order).containsEntry("status", status));
    }

    private String voucherOf(String order) {
        return jdbc.queryForObject("SELECT voucher_instance_id FROM parking_voucher_orders WHERE id=?", String.class, order);
    }

    private int refunds(String order) {
        return jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE target_id=?", Integer.class, order);
    }

    private String refundId(String order) {
        return jdbc.queryForObject("SELECT id FROM finance_refunds WHERE target_id=?", String.class, order);
    }

    private String park(String plate, int minutesAgo) {
        return f.session("pvo_" + plate.substring(1) + "_" + f.suffix, plate, Instant.now().minusSeconds(minutesAgo * 60L).toString());
    }

    private ResultActions pay(String session) throws Exception {
        return customerPost(token, PARKING + "/payments", Map.of("idempotency_key", key(), "parking_session_id", session));
    }

    private void paid(String payment) throws Exception {
        succeedAtGateway("parking_fee", payment);
        customerPost(token, PARKING + "/payments/" + payment + "/confirm", Map.of()).andExpect(status().isOk());
    }

    private String paymentStatus(String payment) {
        return jdbc.queryForObject("SELECT status FROM parking_payments WHERE id=?", String.class, payment);
    }

    /** 结算作业只看创建满 30 秒的付款单。 */
    private void runSettlementJob(String businessId) {
        jdbc.update("UPDATE finance_payment_intents SET created_at=now() - interval '1 minute' WHERE business_order_id=?", businessId);
        settlementJob.settlePending();
    }

    private RequestPostProcessor financeOfficer(String userId) throws Exception {
        RequestPostProcessor officer = web.staff(userId, "staff", f.project, null, "finance.ar_ap.view", "finance.payment.register", "finance.refund.create",
                "evidence.attachment.create");
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent,project_id,status)"
                + " VALUES(?,'staff',?,'finance',1000000,NULL,'active')", "ral_" + userId, userId);
        return officer;
    }

    private ResultActions staff(RequestPostProcessor who, String path, Map<String, ?> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    /** 财务退款面板「登记原路执行」。 */
    private ResultActions execute(RequestPostProcessor who, String refund) throws Exception {
        return staff(who, "/api/v1/finance/refunds/" + refund + "/execution", Map.of("idempotency_key", key(), "operator_note", "已沿原路退回",
                "evidence_attachment_ids", List.of(receipt(who, refund)), "payment_reference", "RF" + f.suffix));
    }

    private String receipt(RequestPostProcessor who, String refund) throws Exception {
        return id(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "原路退款凭证.png", "image/png", PNG)).param("business_type", "finance_refund")
                .param("business_id", refund).param("attachment_role", "payment_receipt").with(who)).andExpect(status().isOk()));
    }
}
