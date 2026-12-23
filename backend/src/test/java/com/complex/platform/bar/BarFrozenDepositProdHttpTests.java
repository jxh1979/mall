package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EI 段第 741 条 741-R4（操作员 2026-12-22 规矩：账单转坏账的，定金先冻结，由财务决定退还还是没收）：财务看本综合体冻结的定金，
 * 批准原路退回或没收；转坏账的人、手机号与订台客人相同的人不能处置，最高权限本人除外；欠款账单不动。
 */
class BarFrozenDepositProdHttpTests extends BarDepositProdHttpSupport {

    private static final String LIST = "/api/v1/bar/frozen-deposits";
    private static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    @Autowired private CustomerRepository customers;
    @Autowired private PiiCipher pii;
    @Autowired private FinanceRepository financeRows;
    @Autowired private BusinessDayResolver days;

    private RequestPostProcessor finance;

    /** 手机号是用正式环境测试密钥加的密，留在共用测试库里会让别的用例解不开。 */
    @AfterEach
    void clearEncryptedPhone() {
        jdbc.update("UPDATE staff_profiles SET phone = NULL WHERE user_id = ?", "usr_dep_fin_" + s);
    }

    @BeforeEach
    void seedFinance() throws Exception {
        finance = web.staff("usr_dep_fin_" + s, "staff", project, null, "finance.ar_ap.manage");
    }

    /** 741-R4①②：转坏账后出现在本综合体财务的列表里；另一名财务批准退回 → 生成原路待退，欠款不变，定金仍是已支付；核实退款成功后才记已退还。 */
    @Test
    void anotherFinanceOfficerApprovesTheRefund() throws Exception {
        Seat seat = seat(MIN, 7);
        String bill = bill(seat.order());
        settle(bill, 10_000L);
        suspend(seat.order());
        assertThat(listed(finance, seat.reservation())).as("没转坏账").isNull();
        staffName(clerkId, "王店长", null);
        badDebt(clerk, seat.order());

        JsonNode row = listed(finance, seat.reservation());
        assertThat(row).as("冻结定金列表").isNotNull();
        assertThat(row.path("table_name").asText()).isEqualTo("包厢");
        assertThat(row.path("bar_name").asText()).isEqualTo("定金酒吧" + s);
        assertThat(row.path("deposit_amount_cent").asLong()).isEqualTo(DEPOSIT);
        assertThat(row.path("deposit_channel").asText()).isEqualTo("wechat");
        assertThat(row.path("unpaid_amount_cent").asLong()).isEqualTo(60_000L);
        assertThat(row.path("bad_debt_confirmed_by").asText()).isEqualTo("王店长（" + clerkId + "）");

        assertThat(ok(decide(finance, seat.reservation(), "refund", "老客户，同意退回")).path("decision").asText()).isEqualTo("refund");
        Map<String, Object> refund = jdbc.queryForMap("SELECT id, status, refund_amount_cent, refund_channel, project_id, merchant_id, reason"
                + " FROM finance_refunds WHERE source_type = 'bar_deposit_rejection' AND target_id = ?", seat.reservation());
        assertThat(refund).containsEntry("status", "requested").containsEntry("refund_amount_cent", DEPOSIT)
                .containsEntry("refund_channel", "wechat").containsEntry("project_id", project).containsEntry("merchant_id", bar)
                .containsEntry("reason", "账单转坏账，财务批准原路退回定金");
        depositStillPaid(seat.reservation());
        assertThat(jdbc.queryForMap("SELECT payable_amount_cent, paid_amount_cent, settlement_status FROM bar_bills WHERE id = ?", bill))
                .containsEntry("payable_amount_cent", 70_000L).containsEntry("paid_amount_cent", 10_000L)
                .containsEntry("settlement_status", "partial_settled");
        assertThat(jdbc.queryForMap("SELECT actor_id, metadata->>'decision' AS decision, metadata->>'reason' AS reason,"
                + " metadata->>'unpaid_amount_cent' AS unpaid FROM audit_events WHERE event_name = 'bar.frozen_deposit.decided' AND business_id = ?",
                seat.reservation()))
                .containsEntry("actor_id", "usr_dep_fin_" + s).containsEntry("decision", "refund")
                .containsEntry("reason", "老客户，同意退回").containsEntry("unpaid", "60000");

        refundSucceeds((String) refund.get("id"));
        assertThat(deposit(seat.reservation())).containsEntry("deposit_status", "settled").containsEntry("deposit_settlement", "refunded");
    }

    /** 741-R4③：批准退回后不再冻结：列表里没有了，再处置 409，关台也不没收、不再退一笔。 */
    @Test
    void aDecidedDepositIsNotDisposedOfAgain() throws Exception {
        Seat seat = frozen(clerk);
        ok(decide(finance, seat.reservation(), "refund", "同意退回"));
        assertThat(listed(finance, seat.reservation())).isNull();
        rejected(decide(finance, seat.reservation(), "forfeit", "改成没收"), 409, "BAR_DEPOSIT_NOT_FROZEN");
        ok(close(seat.session()));
        depositStillPaid(seat.reservation());
        assertThat(refundPayables(seat.reservation())).isZero();
        assertThat(audits("bar.reservation_deposit_forfeited", seat.reservation())).isZero();
        assertThat(refunds(seat.reservation())).isEqualTo(1);
    }

    /** 741-R4、第 641 条：冻结的现金定金，财务批准退回后由收银台退一次；财务处置与收银台都不能再退一遍。 */
    @Test
    void aFrozenCashDepositIsRefundedOnceAtTheCounter() throws Exception {
        Seat seat = frozen(clerk);
        paidInCash(seat.reservation());
        ok(decide(finance, seat.reservation(), "refund", "同意退回"));
        refundAtTheCounter(seat.reservation());
        assertThat(jdbc.queryForObject("SELECT status FROM finance_refunds WHERE source_type = 'bar_deposit_rejection' AND target_id = ?",
                String.class, seat.reservation())).isEqualTo("success");
        assertThat(deposit(seat.reservation())).containsEntry("deposit_status", "settled").containsEntry("deposit_settlement", "refunded");
        assertThat(refundPayables(seat.reservation())).isZero();
        rejected(decide(finance, seat.reservation(), "refund", "再退一次"), 409, "BAR_DEPOSIT_NOT_FROZEN");
    }

    /** 741-R4④：决定没收 → 当场记没收，按决定当日的营业日进没收定金收入，留一条没收记录。 */
    @Test
    void forfeitingCountsAsIncomeOnTheDecisionDay() throws Exception {
        Seat seat = frozen(clerk);
        ok(close(seat.session()));
        ok(decide(finance, seat.reservation(), "forfeit", "客人恶意跑单"));
        assertThat(deposit(seat.reservation())).containsEntry("deposit_status", "settled").containsEntry("deposit_settlement", "forfeited");
        assertThat(audits("bar.reservation_deposit_forfeited", seat.reservation())).isEqualTo(1);
        assertThat(refunds(seat.reservation())).isZero();
        LocalDate today = days.businessDate(null, bar, Instant.now());
        assertThat(financeRows.listForfeitedBarDepositRows(bar, days.start(null, bar, today), days.end(null, bar, today)))
                .hasSize(1);
        assertThat(listed(finance, seat.reservation())).isNull();
    }

    /** 741-R4⑤⑥：转坏账的人不能处置自己确认的那笔；手机号与订台客人（会员手机号，没有会员取订台留的手机号）相同的人也不能。 */
    @Test
    void whoeverConfirmedTheBadDebtOrBookedTheTableCannotDecide() throws Exception {
        String bothId = "usr_dep_both_" + s;
        RequestPostProcessor both = web.staff(bothId, "staff", project, bar, "bar.bill.hang_cancel", "finance.ar_ap.manage");
        Seat own = frozen(both);
        rejected(decide(both, own.reservation(), "refund", "同意退回"), 409, "BAR_FROZEN_DEPOSIT_SELF_APPROVAL");

        String phone = "1360000" + s.substring(s.length() - 4);
        staffName("usr_dep_fin_" + s, "李财务", phone);
        Seat member = frozen(clerk);
        String customer = "cus_dep_" + s;
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(customer, phone, "136****" + phone.substring(7), "active", null, null, now, now));
        jdbc.update("UPDATE bar_reservations SET customer_id = ? WHERE id = ?", customer, member.reservation());
        rejected(decide(finance, member.reservation(), "refund", "同意退回"), 409, "BAR_FROZEN_DEPOSIT_SELF_APPROVAL");

        Seat walkIn = frozen(clerk);
        jdbc.update("UPDATE bar_reservations SET customer_phone = ? WHERE id = ?", pii.encrypt(phone), walkIn.reservation());
        rejected(decide(finance, walkIn.reservation(), "forfeit", "没收"), 409, "BAR_FROZEN_DEPOSIT_SELF_APPROVAL");
        depositStillPaid(walkIn.reservation());
        assertThat(refunds(own.reservation()) + refunds(member.reservation())).isZero();
    }

    /** 741-R4⑦（规矩 3：最高权限可做所有操作、不需任何人批准）：最高权限本人转的坏账，本人也能处置。回滚：最高权限登录落下的账号会撞别的登录用例。 */
    @Test
    @Transactional
    void theMasterAccountMayDecideItsOwnBadDebt() throws Exception {
        RequestPostProcessor master = web.master();
        Seat seat = frozen(clerk);
        // 转坏账入口现要求账号挂商户，最高权限不挂；这里直接写成本人确认的落库形状。
        jdbc.update("UPDATE bar_order_suspensions SET bad_debt_confirmed_by = 'usr_master_authority' WHERE order_id = ?", seat.order());
        ok(decide(master, seat.reservation(), "refund", "本人决定退回"));
        assertThat(refunds(seat.reservation())).isEqualTo(1);
    }

    /** 741-R4⑧⑩：别的综合体、别家酒吧的财务看不到也不能处置；没有应收应付管理权限的 403。 */
    @Test
    void onlyFinanceOfThisComplexSeesAndDecides() throws Exception {
        String otherProject = "dep_prj2_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                otherProject, "另一综合体" + s);
        String otherBar = "dep_bar2_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", otherBar, "隔壁酒吧" + s, company, company, company, project);
        RequestPostProcessor otherComplex = web.staff("usr_dep_fin2_" + s, "staff", otherProject, null, "finance.ar_ap.manage");
        RequestPostProcessor nextDoor = web.staff("usr_dep_fin3_" + s, "staff", project, otherBar, "finance.ar_ap.manage");
        Seat seat = frozen(clerk);
        assertThat(listed(finance, seat.reservation())).isNotNull();
        assertThat(listed(otherComplex, seat.reservation())).isNull();
        assertThat(listed(nextDoor, seat.reservation())).isNull();
        rejected(decide(otherComplex, seat.reservation(), "refund", "同意退回"), 403, "CROSS_PROJECT_FORBIDDEN");
        rejected(decide(nextDoor, seat.reservation(), "refund", "同意退回"), 403, "CROSS_MERCHANT_FORBIDDEN");
        assertThat(mockMvc.perform(get(LIST).with(clerk)).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(decide(clerk, seat.reservation(), "refund", "同意退回").getStatus()).isEqualTo(403);
        assertThat(refunds(seat.reservation())).isZero();
    }

    /** 741-R4⑨：理由必填，处理决定只能是退回或没收。 */
    @Test
    void theReasonAndAValidDecisionAreRequired() throws Exception {
        Seat seat = frozen(clerk);
        rejected(decide(finance, seat.reservation(), "refund", " "), 400, "VALIDATION_FAILED");
        rejected(decide(finance, seat.reservation(), "keep", "先放着"), 400, "VALIDATION_FAILED");
        depositStillPaid(seat.reservation());
    }

    // ---------- 夹具 ----------

    /** 达标、一分没付、挂单后由 who 转坏账的一台。 */
    private Seat frozen(RequestPostProcessor who) throws Exception {
        Seat seat = seat(MIN, 7);
        bill(seat.order());
        suspend(seat.order());
        badDebt(who, seat.order());
        return seat;
    }

    /** 员工档案（姓名、可空手机号）。 */
    private void staffName(String userId, String name, String phone) {
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,phone,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',false,now(),now())",
                "pro_" + userId, project, userId, name, phone == null ? null : pii.encrypt(phone), company);
    }

    /** 后台冻结定金列表里的这一行，没有为 null。 */
    private JsonNode listed(RequestPostProcessor who, String reservation) throws Exception {
        for (JsonNode row : ok(mockMvc.perform(get(LIST).with(who)).andReturn().getResponse()).path("items")) {
            if (reservation.equals(row.path("reservation_id").asText())) {
                return row;
            }
        }
        return null;
    }

    private MockHttpServletResponse decide(RequestPostProcessor who, String reservation, String decision, String reason) throws Exception {
        return send(who, LIST + "/" + reservation + "/decision",
                Map.of("idempotency_key", key("decide"), "decision", decision, "reason", reason));
    }

    private int refunds(String reservation) {
        return jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE source_type = 'bar_deposit_rejection' AND target_id = ?",
                Integer.class, reservation);
    }

    /** 本酒吧财务办这笔原路待退：付款确认已通过（夹具），甲登记执行凭证，乙独立核实成功。 */
    private void refundSucceeds(String refund) throws Exception {
        PaymentConfirmationFixture.approvedFinanceRefund(jdbc, refund);
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,lifecycle_status,"
                + "allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,'effective','[\"finance\"]'::jsonb,now(),now())",
                "dep_ct_" + s, bar, bar, bar);
        String executorId = "usr_dep_exec_" + s;
        RequestPostProcessor executor = refundOfficer(executorId);
        RequestPostProcessor verifier = refundOfficer("usr_dep_verify_" + s);
        String reference = "RF" + s;
        Map<String, Object> execution = new LinkedHashMap<>();
        execution.put("idempotency_key", key("execute"));
        execution.put("operator_note", "沿原收款路径执行");
        execution.put("evidence_attachment_ids", List.of(receipt(executor, refund)));
        execution.put("payment_reference", reference);
        ok(send(executor, "/api/v1/finance/refunds/" + refund + "/execution", execution));
        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("idempotency_key", key("confirm"));
        confirm.put("operator_note", "独立核对渠道结果");
        confirm.put("evidence_attachment_ids", List.of(receipt(verifier, refund)));
        confirm.put("status", "success");
        confirm.put("amount_cent", DEPOSIT);
        confirm.put("payment_reference", reference);
        confirm.put("payment_operator_id", executorId);
        ok(send(verifier, "/api/v1/finance/refunds/" + refund + "/confirm", confirm));
    }

    private RequestPostProcessor refundOfficer(String userId) throws Exception {
        RequestPostProcessor officer = web.staff(userId, "staff", project, bar, "finance.ar_ap.view", "finance.payment.register",
                "finance.refund.create", "evidence.attachment.create");
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent,project_id,status)"
                + " VALUES(?,'staff',?,'finance',1000000,NULL,'active')", "ral_" + userId, userId);
        return officer;
    }

    private String receipt(RequestPostProcessor who, String refund) throws Exception {
        return ok(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "原路退款凭证.png", "image/png", PNG))
                .param("business_type", "finance_refund").param("business_id", refund).param("attachment_role", "payment_receipt")
                .with(who)).andReturn().getResponse()).path("id").asText();
    }
}
