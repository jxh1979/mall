package com.complex.platform.bar;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 ED 段第 641 条（2026-12-01 看-21 操作员原话「允许当班收银当场退现金，并进班结」；BSM:1750「现金现场退（双人或上级复核）」；BSM:1063「只有实际退款成功
 * 才记为已退」）：当班收银登记、另一人确认后现金定金即为已退，并从登记的那一班的现金应收里扣减。一体机订台、登记定金、开台点单、取消、开班交班都按真实请求形状走真实授权链。
 * 失败的写请求会让测试事务只能回滚、随后的班结被准入求值拦下，所以要班结的用例里班结之前不发失败请求。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class BarDepositCashRefundJdbcTests {

    private static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    private static final String[] CASHIER = {"bar.reservation.create", "bar.reservation.manage", "bar.reservation.view", "bar.shift.manage",
            "bar.shift.close", "bar.table_session.create", "bar.order.create"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private BarRepository bars;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private PlatformTransactionManager transactionManager;

    private StaffRequestFixture staffs;
    private String project;
    private String s;
    private String bar;
    private String device;
    private String wine;
    private String cashierId;
    private String mateId;
    private String managerId;
    private RequestPostProcessor cashier;
    private RequestPostProcessor mate;
    private RequestPostProcessor manager;
    private RequestPostProcessor payer;
    private RequestPostProcessor admin;
    private RequestPostProcessor finance;

    @BeforeEach
    void seed() throws Exception {
        CustomerTicketPaymentFixture f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        s = f.suffix;
        project = f.projectId;
        bar = "bar_dcr_" + s;
        device = "dcr-kiosk-" + s;
        wine = "product_dcr_" + s;
        cashierId = "usr_dcr_a_" + s;
        mateId = "usr_dcr_b_" + s;
        managerId = "usr_dcr_m_" + s;
        String space = "space_dcr_" + s;
        merchant(bar, "现金退定金酒吧");
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '酒吧前台一体机', 'shop', 'active', now(), now())", space, project);
        jdbc.update("INSERT INTO bar_deposit_rules (id, bar_id, scope_type, scope_id, mode, fixed_amount_cent, cancel_free_before_minutes,"
                + " enabled, created_at, updated_at) VALUES (?, ?, 'bar', ?, 'fixed', 20000, 0, TRUE, now(), now())",
                "bar_dep_dcr_" + s, bar, bar);
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,"
                + "lifecycle_status,allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,"
                + "'effective','[\"bar\"]'::jsonb,now(),now())", "dcr_ct_" + s, bar, bar, bar);
        Instant now = Instant.now();
        bars.saveProduct(new BarProductRecord(wine, bar, bar, "干红", "wine", 10_000L, "CNY", null, null, false, "active",
                now, now, null, null, null, false, null, null, null));
        staffs = new StaffRequestFixture(jdbc);
        admin = staffs.staff("usr_dcr_admin_" + s, "platform_admin", project, null, "terminal.device.bind", "bar.shift.manage",
                "bar.table_session.create", "bar.order.create", "finance.payment.register", "finance.daily_close.manage", "finance.daily_close.lock");
        cashier = staffs.staff(cashierId, "staff", project, bar, CASHIER);
        mate = staffs.staff(mateId, "staff", project, bar, CASHIER);
        manager = staffs.staff(managerId, "staff", project, bar, "bar.reservation.cancel", "bar.shift.manage");
        payer = staffs.staff("usr_dcr_p_" + s, "staff", project, bar, "bar.order.create", "finance.payment.register");
        finance = staffs.staff("usr_dcr_f_" + s, "staff", project, null, "finance.refund.create", "finance.payment.register",
                "finance.ar_ap.view", "evidence.attachment.create");
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'收银甲','approved','active',now(),now())", "prof_dcr_" + s, project, bar, cashierId);
        mockMvc.perform(post("/api/v1/terminals/devices/bind").with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dcr-bind-" + s, "device_id", device,
                                "terminal_type", "kiosk", "binding_scope", "space", "bound_space_id", space, "kiosk_mode", "service"))))
                .andExpect(status().isOk());
    }

    /**
     * 达标退回：登记不付钱、不改定金状态；同事确认后应付结清、定金达标已原路退回；本班现金应收减 200 元、退款栏加 200 元，钱箱实点相符不进复核。
     * 同一幂等键重放返回首次结果、只付一次；换键再确认 409。
     */
    @Test
    void thresholdRefundIsPaidOnConfirmationAndLeavesTheRegisteringShift() throws Exception {
        String shift = openShift(cashier, cashierId, 0);
        String booking = reached("a", cashier);
        list(cashier).andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].reservation_id").value(booking))
                .andExpect(jsonPath("$.data.items[0].table_name").value("散台"))
                .andExpect(jsonPath("$.data.items[0].amount_cent").value(20_000))
                .andExpect(jsonPath("$.data.items[0].refund_reason").value("达到最低消费，定金退回"))
                .andExpect(jsonPath("$.data.items[0].registered_by").value(nullValue()))
                .andExpect(jsonPath("$.data.items[0].unavailable_reason").value(nullValue()));

        register(cashier, booking, "a").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shift_id").value(shift))
                .andExpect(jsonPath("$.data.registered_by").value(cashierId));
        assertThat(deposit(booking)).containsEntry("deposit_status", "paid").containsEntry("deposit_settlement", null);
        assertThat(payableStatus(booking)).isEqualTo("pending_payment");
        list(mate).andExpect(jsonPath("$.data.items[0].registered_by_name").value("收银甲"))
                .andExpect(jsonPath("$.data.items[0].shift_id").value(shift));

        confirm(mate, booking, "a").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.confirmed_by").value(mateId))
                .andExpect(jsonPath("$.data.amount_cent").value(20_000));
        confirm(mate, booking, "a").andExpect(status().isOk()).andExpect(jsonPath("$.data.confirmed_by").value(mateId));
        assertThat(payableStatus(booking)).isEqualTo("settled");
        assertThat(jdbc.queryForList("SELECT p.amount_cent || ':' || p.payment_method FROM ar_ap_payments p JOIN ar_ap_items i ON i.id = p.ar_ap_item_id"
                + " WHERE i.source_type = 'bar_deposit_refund' AND i.source_id = ?", String.class, booking)).containsExactly("20000:cash");
        assertThat(deposit(booking)).containsEntry("deposit_status", "settled").containsEntry("deposit_settlement", "refunded_on_threshold");
        list(cashier).andExpect(jsonPath("$.data.items", hasSize(0)));
        assertThat(jdbc.queryForObject("SELECT metadata->>'registered_by' FROM audit_events WHERE event_name = 'bar.deposit_cash_refund_confirmed'"
                + " AND business_id = ?", String.class, booking)).isEqualTo(cashierId);

        closeShift(cashier, shift, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_cash_cent").value(0))
                .andExpect(jsonPath("$.data.system_refund_cent").value(20_000))
                .andExpect(jsonPath("$.data.cash_diff_cent").value(0))
                .andExpect(jsonPath("$.data.needs_review").value(false));

        conflict(confirm(mate, booking, "again"), "BAR_DEPOSIT_CASH_REFUND_UNAVAILABLE");
    }

    /** 上一班收的定金本班退：算付出现金的这一班，本班现金应收为负仍能平账；当日日结订台定金来源的退款额为 200 元。 */
    @Test
    void depositFromPreviousShiftIsChargedToThisShiftAndTheDailyClose() throws Exception {
        String first = openShift(cashier, cashierId, 0);
        String booking = reached("prev", cashier);
        closeShift(cashier, first, 20_000).andExpect(status().isOk()).andExpect(jsonPath("$.data.system_cash_cent").value(20_000));

        String second = openShift(mate, mateId, 20_000);
        register(mate, booking, "prev").andExpect(status().isOk()).andExpect(jsonPath("$.data.shift_id").value(second));
        confirm(cashier, booking, "prev").andExpect(status().isOk());
        closeShift(mate, second, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_cash_cent").value(-20_000))
                .andExpect(jsonPath("$.data.cash_diff_cent").value(0));

        Instant settledAt = jdbc.queryForObject("SELECT deposit_settled_at FROM bar_reservations WHERE id = ?", java.sql.Timestamp.class, booking)
                .toInstant();
        String close = CustomerTicketPaymentFixture.read(mockMvc.perform(post("/api/v1/finance/daily-closes").with(admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("idempotency_key", "dcr-daily-" + s,
                        "operator_note", "日结", "business_date", businessDays.businessDate(null, bar, settledAt).toString(),
                        "scope_type", "merchant", "scope_id", bar)))).andExpect(status().isOk()), "$.data.id");
        mockMvc.perform(get("/api/v1/finance/daily-closes/" + close + "/summaries").with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.source_stream == 'bar_deposit')].refund_cent").value(20_000));
    }

    /** 免费时限内取消：店长取消、收银登记、同一店长确认也行（上级复核）；两人都没有退款额度照样办成，退款单成功并记经办与核实两人。 */
    @Test
    void cancelledBookingIsRefundedWithoutRefundLimitsAndManagerMayConfirm() throws Exception {
        String shift = openShift(cashier, cashierId, 0);
        String booking = cancelled("c");
        list(cashier).andExpect(jsonPath("$.data.items[0].refund_reason").value("免费时限内取消订台，定金原路退回"));
        register(cashier, booking, "c").andExpect(status().isOk());
        confirm(manager, booking, "c").andExpect(status().isOk());

        assertThat(jdbc.queryForMap("SELECT r.status, a.operation, a.status AS attempt, a.payment_operator_id, a.verified_by, a.payment_reference"
                + " FROM finance_refunds r JOIN finance_refund_attempts a ON a.refund_id = r.id"
                + " WHERE r.source_type = 'bar_deposit_rejection' AND r.target_id = ?", booking))
                .containsEntry("status", "success").containsEntry("operation", "confirm").containsEntry("attempt", "success")
                .containsEntry("payment_operator_id", cashierId).containsEntry("verified_by", managerId)
                .containsEntry("payment_reference", shift);
        assertThat(deposit(booking)).containsEntry("deposit_status", "settled").containsEntry("deposit_settlement", "refunded");
        closeShift(cashier, shift, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_refund_cent").value(20_000))
                .andExpect(jsonPath("$.data.cash_diff_cent").value(0));
    }

    /** 抢台失败的现金定金同样当场退：钱箱里只剩抢到的那一笔。 */
    @Test
    void lostTableRaceDepositIsRefundedAtTheCounter() throws Exception {
        String shift = openShift(cashier, cashierId, 0);
        String table = table("race");
        String won = kioskReservation(table, 1);
        String lost = kioskReservation(table, 2);
        payDeposit(won, "cash").andExpect(status().isOk());
        payDeposit(lost, "cash").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("cancelled"));
        register(cashier, lost, "lost").andExpect(status().isOk());
        confirm(mate, lost, "lost").andExpect(status().isOk());
        assertThat(deposit(lost)).containsEntry("deposit_settlement", "refunded");
        closeShift(cashier, shift, 20_000).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_cash_cent").value(20_000))
                .andExpect(jsonPath("$.data.cash_diff_cent").value(0));
    }

    /**
     * 第 893 条（PGM:303「不会因为重试就重复扣款、重复入账」）：一体机先后建的两个订台都达标，两笔待退定金各有各的应付、金额各是自己的，
     * 待退列表两行都在；退掉第一笔不动第二笔；收款重放不多出应付。
     */
    @Test
    void twoBookingsKeepTheirOwnRefunds() throws Exception {
        openShift(cashier, cashierId, 0);
        String first = reached("two1", cashier);
        jdbc.update("UPDATE bar_deposit_rules SET fixed_amount_cent = 30000 WHERE bar_id = ?", bar);
        String second = reached("two2", cashier);
        assertThat(refundLines()).containsExactlyInAnyOrder(first + ":20000:pending_payment", second + ":30000:pending_payment");
        list(cashier).andExpect(jsonPath("$.data.items[*].reservation_id", containsInAnyOrder(first, second)));

        register(cashier, first, "two1").andExpect(status().isOk());
        confirm(mate, first, "two1").andExpect(status().isOk());
        settle("table_dcr_two2_" + s, payer);
        assertThat(refundLines()).containsExactlyInAnyOrder(first + ":20000:settled", second + ":30000:pending_payment");
    }

    /** 财务原路的付款确认不减（第 1137 条 1137-R2 起不再看退款额度）：取消退款、达标应付没有付款确认都是 PAYMENT_CONFIRMATION_REQUIRED。 */
    @Test
    void financeRouteKeepsItsOwnGates() throws Exception {
        openShift(cashier, cashierId, 0);
        String cancelled = cancelled("fin");
        String refund = jdbc.queryForObject("SELECT id FROM finance_refunds WHERE source_type = 'bar_deposit_rejection' AND target_id = ?",
                String.class, cancelled);
        String reached = reached("finp", cashier);
        register(cashier, reached, "finp").andExpect(status().isOk());

        String receipt = JsonPath.read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "现金退款签收单.png", "image/png", PNG))
                        .param("business_type", "finance_refund").param("business_id", refund).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
        body(finance, "/api/v1/finance/refunds/" + refund + "/execution", Map.of("idempotency_key", "dcr-exec-" + s, "operator_note", "现金退回",
                "evidence_attachment_ids", List.of(receipt), "payment_reference", "RF1", "device_id", device))
                .andExpect(jsonPath("$.detail_code").value("PAYMENT_CONFIRMATION_REQUIRED"));
        conflict(financePays(reached, "gate"), "PAYMENT_CONFIRMATION_REQUIRED");
        assertThat(payableStatus(reached)).isEqualTo("pending_payment");
    }

    /** 登记人本人不能确认；没开班不能登记；别的酒吧看不到也办不了。 */
    @Test
    void anotherPersonOfThisBarMustConfirmAndOnlyOnShiftCashiersRegister() throws Exception {
        String booking = reached("who", cashier);
        conflict(register(cashier, booking, "early"), "BAR_SHIFT_NOT_OPEN");
        openShift(cashier, cashierId, 0);
        register(cashier, booking, "who").andExpect(status().isOk());
        conflict(confirm(cashier, booking, "self"), "SINGLE_HAND_CLOSE_FORBIDDEN");
        assertThat(payableStatus(booking)).isEqualTo("pending_payment");

        String otherBar = "bar_dcr_o_" + s;
        merchant(otherBar, "现金退定金另一酒吧");
        RequestPostProcessor outsider = staffs.staff("usr_dcr_o_" + s, "staff", project, otherBar, CASHIER);
        list(outsider).andExpect(jsonPath("$.data.items", hasSize(0)));
        register(outsider, booking, "out").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        confirm(outsider, booking, "out").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
    }

    /** POS、线上付的定金不在列表里，登记 409，仍由财务原路退。 */
    @Test
    void posAndOnlineDepositsStayWithFinance() throws Exception {
        openShift(cashier, cashierId, 0);
        String table = table("pos");
        String pos = kioskReservation(table, 3);
        payDeposit(pos, "pos").andExpect(status().isOk());
        consume(pos, table, cashier);
        String online = cancelled("online");
        jdbc.update("UPDATE bar_reservations SET deposit_channel = 'wechat' WHERE id = ?", online);
        jdbc.update("UPDATE finance_refunds SET refund_channel = 'wechat' WHERE target_id = ?", online);

        list(cashier).andExpect(jsonPath("$.data.items", hasSize(0)));
        conflict(register(cashier, pos, "pos"), "BAR_DEPOSIT_CASH_REFUND_UNAVAILABLE");
        conflict(register(cashier, online, "online"), "BAR_DEPOSIT_CASH_REFUND_UNAVAILABLE");
    }

    /** 登记的班次仍开着时，另一钱箱的人不能改写登记，防止钱记错班。 */
    @Test
    void openRegistrationCannotBeOverwrittenByAnotherDrawer() throws Exception {
        String shift = openShift(cashier, cashierId, 0);
        openShift(mate, mateId, 0);
        String booking = reached("dup", cashier);
        register(cashier, booking, "first").andExpect(status().isOk());
        conflict(register(mate, booking, "second"), "BAR_DEPOSIT_CASH_REFUND_PENDING");
        assertThat(jdbc.queryForMap("SELECT shift_id, registered_by FROM bar_deposit_cash_refunds WHERE reservation_id = ?", booking))
                .containsEntry("shift_id", shift).containsEntry("registered_by", cashierId);
    }

    /** 登记后没确认就交班：登记不再算数，下一班重新登记办成，钱只算进下一班。 */
    @Test
    void registrationLapsesWhenItsShiftClosesAndTheNextShiftTakesOver() throws Exception {
        String first = openShift(cashier, cashierId, 0);
        String booking = reached("lapse", cashier);
        register(cashier, booking, "old").andExpect(status().isOk());
        closeShift(cashier, first, 20_000).andExpect(status().isOk()).andExpect(jsonPath("$.data.system_refund_cent").value(0));
        list(mate).andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].shift_id").value(nullValue()))
                .andExpect(jsonPath("$.data.items[0].registered_by").value(nullValue()))
                .andExpect(jsonPath("$.data.items[0].registered_at").value(nullValue()));

        String second = openShift(mate, mateId, 20_000);
        register(mate, booking, "new").andExpect(status().isOk()).andExpect(jsonPath("$.data.registered_by").value(mateId));
        confirm(cashier, booking, "new").andExpect(status().isOk());
        closeShift(mate, second, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_refund_cent").value(20_000))
                .andExpect(jsonPath("$.data.cash_diff_cent").value(0));
    }

    /** 登记的班次已交班，直接确认 409，不付钱。 */
    @Test
    void confirmingAfterTheShiftClosedIsRejected() throws Exception {
        String shift = openShift(cashier, cashierId, 0);
        String booking = reached("late", cashier);
        register(cashier, booking, "late").andExpect(status().isOk());
        closeShift(cashier, shift, 20_000).andExpect(status().isOk());
        conflict(confirm(mate, booking, "late"), "BAR_SHIFT_NOT_OPEN");
        assertThat(payableStatus(booking)).isEqualTo("pending_payment");
        assertThat(deposit(booking)).containsEntry("deposit_status", "paid");
    }

    /** 账号不挂本酒吧、当日派驻到本酒吧的员工可以当确认人；平台侧账号开台的，达标应付照样落在这家酒吧（第十八批 EI 段 741-R2）。 */
    @Test
    void dispatchedStaffMayConfirmARefundBookedToTheBar() throws Exception {
        openShift(cashier, cashierId, 0);
        String booking = reached("disp", admin);
        assertThat(jdbc.queryForMap("SELECT merchant_id FROM ar_ap_items WHERE source_type = 'bar_deposit_refund' AND source_id = ?", booking))
                .containsEntry("merchant_id", bar);
        String dispatchedId = "usr_dcr_d_" + s;
        RequestPostProcessor dispatched = staffs.staff(dispatchedId, "staff", project, null, "bar.shift.manage");
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'active')", "sdr_dcr_" + s, dispatchedId, project, bar, project,
                java.sql.Date.valueOf(businessDays.merchantBusinessDate(null, bar, Instant.now())));

        register(cashier, booking, "disp").andExpect(status().isOk());
        confirm(dispatched, booking, "disp").andExpect(status().isOk()).andExpect(jsonPath("$.data.confirmed_by").value(dispatchedId));
        assertThat(payableStatus(booking)).isEqualTo("settled");
    }

    /** 财务已发起付款确认的，收银不能再退（防付两次）；反过来当场退完，财务再登记付款被拒。 */
    @Test
    void counterAndFinanceCannotBothPay() throws Exception {
        openShift(cashier, cashierId, 0);
        String paid = reached("paid", cashier);
        register(cashier, paid, "paid").andExpect(status().isOk());
        confirm(mate, paid, "paid").andExpect(status().isOk());
        String reached = reached("both", cashier);
        register(cashier, reached, "both").andExpect(status().isOk());
        String cancelled = cancelled("both2");
        PaymentConfirmationFixture.approvedArAp(jdbc, payable(reached));
        PaymentConfirmationFixture.approvedFinanceRefund(jdbc, jdbc.queryForObject("SELECT id FROM finance_refunds WHERE target_id = ?",
                String.class, cancelled));

        list(cashier).andExpect(jsonPath("$.data.items", hasSize(2)))
                .andExpect(jsonPath("$.data.items[0].unavailable_reason").value("财务已在办理付款确认"))
                .andExpect(jsonPath("$.data.items[1].unavailable_reason").value("财务已在办理付款确认"));
        conflict(confirm(mate, reached, "both"), "PAYMENT_CONFIRMATION_EXISTS");
        conflict(register(cashier, cancelled, "both2"), "PAYMENT_CONFIRMATION_EXISTS");
        assertThat(payableStatus(reached)).isEqualTo("pending_payment");

        PaymentConfirmationFixture.approvedArAp(jdbc, payable(paid));
        financePays(paid, "twice").andExpect(status().is4xxClientError());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_payments WHERE ar_ap_item_id = ?", Integer.class, payable(paid))).isEqualTo(1);
    }

    /** 达标应付所属营业日已日结锁定：不能在收银台退，列表写明走补录。 */
    @Test
    void lockedDayCannotBeRefundedAtTheCounter() throws Exception {
        openShift(cashier, cashierId, 0);
        String booking = reached("lock", cashier);
        String close = "dcr_dc_" + s;
        jdbc.update("INSERT INTO finance_daily_closes(id,business_date,scope_type,scope_id,status,locked_at,created_at)"
                + " VALUES(?,current_date,'merchant',?,'locked',now(),now())", close, bar);
        jdbc.update("UPDATE ar_ap_items SET locked_day_close_id = ? WHERE id = ?", close, payable(booking));
        list(cashier).andExpect(jsonPath("$.data.items[0].unavailable_reason").value("所属营业日已日结锁定，请由财务走补录"));
        conflict(register(cashier, booking, "lock"), "DAY_CLOSE_LOCKED");
    }

    /** 最高权限除外：平台管理员代开的班次，最高权限本人登记后本人确认。 */
    @Test
    void masterAuthorityMayConfirmHisOwnRegistration() throws Exception {
        RequestPostProcessor master = master();
        openShift(admin, SessionIssuer.MASTER_USER_ID, 0);
        String booking = reached("master", cashier);
        list(master).andExpect(jsonPath("$.data.items[?(@.reservation_id == '" + booking + "')]", hasSize(1)));
        register(master, booking, "master").andExpect(status().isOk());
        confirm(master, booking, "master").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.confirmed_by").value(SessionIssuer.MASTER_USER_ID));
        assertThat(payableStatus(booking)).isEqualTo("settled");
    }

    /** 项目配了授权范围：登记不查位置，确认付钱那一步没有定位 403。 */
    @Test
    void confirmationIsBoundByTheSensitiveOperationRange() throws Exception {
        openShift(cashier, cashierId, 0);
        String booking = reached("geo", cashier);
        jdbc.update("INSERT INTO project_sensitive_operation_ranges (project_id, center_latitude, center_longitude, radius_meters,"
                + " min_radius_meters, max_radius_meters) VALUES (?, 31.2304, 121.4737, 500, 100, 2000)", project);
        register(cashier, booking, "geo").andExpect(status().isOk());
        confirm(mate, booking, "geo").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SENSITIVE_OPERATION_LOCATION_REQUIRED"));
        assertThat(payableStatus(booking)).isEqualTo("pending_payment");
    }

    /** 双线程（不开测试事务，夹具留库）：确认先锁住班次、尚未提交时发起班结，班结等它提交后把这笔算进去；提交后客人收到定金退回通知。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void shiftCloseWaitsForAnUncommittedConfirmation() throws Exception {
        String shift = openShift(cashier, cashierId, 0);
        String booking = reached("race1", cashier);
        register(cashier, booking, "race1").andExpect(status().isOk());
        CompletableFuture<Void> confirming = heldOpen(() -> confirm(mate, booking, "race1").andExpect(status().isOk()));
        closeShift(cashier, shift, 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_cash_cent").value(0))
                .andExpect(jsonPath("$.data.system_refund_cent").value(20_000))
                .andExpect(jsonPath("$.data.needs_review").value(false));
        confirming.get(30, TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_send_log WHERE request_id = ?", Integer.class,
                "barres:deposit_refunded:" + booking)).isEqualTo(1);
    }

    /** 双线程：班结先锁住班次、尚未提交时确认，确认等它提交后 409，不付钱。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void confirmationWaitsForAnUncommittedShiftClose() throws Exception {
        String shift = openShift(cashier, cashierId, 0);
        String booking = reached("race2", cashier);
        register(cashier, booking, "race2").andExpect(status().isOk());
        CompletableFuture<Void> closing = heldOpen(() -> closeShift(cashier, shift, 20_000).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.system_refund_cent").value(0)));
        conflict(confirm(mate, booking, "race2"), "BAR_SHIFT_NOT_OPEN");
        closing.get(30, TimeUnit.SECONDS);
        assertThat(payableStatus(booking)).isEqualTo("pending_payment");
        assertThat(deposit(booking)).containsEntry("deposit_status", "paid");
    }

    // ---------- helpers ----------

    /** 另一线程在自己的事务里做完 action，拖 1.5 秒才提交；action 做完即返回。 */
    private CompletableFuture<Void> heldOpen(java.util.concurrent.Callable<?> action) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        CompletableFuture<Void> thread = CompletableFuture.runAsync(() -> {
            try {
                new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                    try {
                        action.call();
                        done.countDown();
                        Thread.sleep(1500);
                    } catch (Exception error) {
                        throw new IllegalStateException(error);
                    }
                });
            } finally {
                done.countDown();
            }
        });
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        return thread;
    }

    private ResultActions list(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get("/api/v1/bar/deposit-cash-refunds").with(who)).andExpect(status().isOk());
    }

    private ResultActions register(RequestPostProcessor who, String reservationId, String tag) throws Exception {
        return body(who, "/api/v1/bar/reservations/" + reservationId + "/deposit-cash-refund", Map.of("idempotency_key", "dcr-reg-" + tag + "-" + s));
    }

    private ResultActions confirm(RequestPostProcessor who, String reservationId, String tag) throws Exception {
        return body(who, "/api/v1/bar/reservations/" + reservationId + "/deposit-cash-refund/confirm",
                Map.of("idempotency_key", "dcr-ok-" + tag + "-" + s));
    }

    private static void conflict(ResultActions result, String code) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value(code));
    }

    private ResultActions financePays(String reservationId, String tag) throws Exception {
        return body(finance, "/api/v1/finance/ar-ap-items/" + payable(reservationId) + "/payments", Map.of("idempotency_key", "dcr-pay-" + tag + "-" + s,
                "operator_note", "原路退回", "amount_cent", 20_000, "payment_method", "bank_transfer", "bank_flow_ref", "flow1"));
    }

    private ResultActions body(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    /** 一笔已付现金定金、开台首单达到最低消费（100 元）并已付清的订台；who 开台点单，账单由没开班的同事收 POS，不进钱箱（平台侧账号开的台由它自己收）。 */
    private String reached(String tag, RequestPostProcessor who) throws Exception {
        String table = table(tag);
        String booking = kioskReservation(table, tag.hashCode());
        payDeposit(booking, "cash").andExpect(status().isOk());
        consume(booking, table, who);
        return booking;
    }

    private void consume(String booking, String table, RequestPostProcessor who) throws Exception {
        body(who, "/api/v1/bar/table-sessions", Map.of("idempotency_key", "dcr-session-" + table, "bar_id", bar, "table_id", table,
                "reservation_id", booking, "guest_count", 2, "items", List.of(Map.of("product_id", wine, "quantity", 1))))
                .andExpect(status().isOk());
        RequestPostProcessor till = who == admin ? admin : payer;
        body(till, "/api/v1/bar/orders/" + jdbc.queryForObject("SELECT id FROM bar_orders WHERE table_id = ?", String.class, table) + "/bill",
                Map.of("idempotency_key", "dcr-bill-" + table)).andExpect(status().isOk());
        settle(table, till);
        assertThat(payableStatus(booking)).isEqualTo("pending_payment");
    }

    /** 付清这张桌的账单；同一张桌只有一个收款编号，再调即重放。 */
    private void settle(String table, RequestPostProcessor till) throws Exception {
        String bill = jdbc.queryForObject("SELECT b.id FROM bar_bills b JOIN bar_orders o ON o.id = b.order_id WHERE o.table_id = ?", String.class, table);
        body(till, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", "dcr-settle-" + table, "payment_id", "dcr-settle-" + table,
                "settlement_amount_cent", 10_000, "payment_channel", "pos", "pos_transaction_no", "POS-" + table)).andExpect(status().isOk());
    }

    /** 本酒吧全部达标退回应付：订台号:金额:状态。 */
    private List<String> refundLines() {
        return jdbc.queryForList("SELECT i.source_id || ':' || i.amount_cent || ':' || i.status FROM ar_ap_items i JOIN bar_reservations r"
                + " ON r.id = i.source_id WHERE i.source_type = 'bar_deposit_refund' AND r.bar_id = ?", String.class, bar);
    }

    /** 一笔已付现金定金、免费时限内由店长取消的订台。 */
    private String cancelled(String tag) throws Exception {
        String booking = kioskReservation(table(tag), tag.hashCode());
        payDeposit(booking, "cash").andExpect(status().isOk());
        body(manager, "/api/v1/bar/reservations/" + booking + "/cancel", Map.of("idempotency_key", "dcr-cancel-" + tag + "-" + s,
                "reason", "客人来电取消")).andExpect(status().isOk());
        return booking;
    }

    private String openShift(RequestPostProcessor who, String userId, long openingCashCent) throws Exception {
        return CustomerTicketPaymentFixture.read(body(who, "/api/v1/bar/shifts/open", Map.of("idempotency_key", "dcr-shift-" + userId + s,
                "bar_id", bar, "cashier_user_id", userId, "opening_cash_cent", openingCashCent)).andExpect(status().isOk()), "$.data.id");
    }

    private ResultActions closeShift(RequestPostProcessor who, String shiftId, long declaredCashCent) throws Exception {
        return body(who, "/api/v1/bar/shifts/" + shiftId + "/close", Map.of("idempotency_key", "dcr-close-" + shiftId,
                "declared_cash_cent", declaredCashCent));
    }

    /** 请求编号照一体机真实格式 byod_resv_＋毫秒：前段都相同，编号一截断就撞（第 893 条）。员工在后台网页代订免收定金，走不到这里。 */
    private String kioskReservation(String table, int phone) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "byod_resv_" + System.currentTimeMillis());
        body.put("bar_id", bar);
        body.put("table_id", table);
        body.put("reservation_time", Instant.now().plusSeconds(3600).toString());
        body.put("latest_arrival_at", Instant.now().plusSeconds(7200).toString());
        body.put("guest_count", 2);
        body.put("customer_phone", "137" + String.format("%08d", Math.floorMod(s.hashCode() + phone, 100_000_000)));
        return CustomerTicketPaymentFixture.read(body(kiosk(cashier), "/api/v1/bar/reservations", body).andExpect(status().isOk()), "$.data.id");
    }

    private ResultActions payDeposit(String reservationId, String channel) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", "dcr-dep-" + reservationId, "channel", channel));
        if ("pos".equals(channel)) {
            body.put("pos_transaction_no", "POS-d1");
        }
        return body(kiosk(cashier), "/api/v1/bar/reservations/" + reservationId + "/pay-deposit", body);
    }

    private RequestPostProcessor kiosk(RequestPostProcessor who) {
        return request -> {
            MockHttpServletRequest r = who.postProcessRequest(request);
            r.removeHeader("X-Terminal-Type");
            r.addHeader("X-Terminal-Type", "kiosk");
            r.addHeader("X-Device-Id", device);
            return r;
        };
    }

    private String payable(String reservationId) {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'bar_deposit_refund' AND source_id = ?", String.class, reservationId);
    }

    private String payableStatus(String reservationId) {
        return jdbc.queryForObject("SELECT status FROM ar_ap_items WHERE id = ?", String.class, payable(reservationId));
    }

    private Map<String, Object> deposit(String reservationId) {
        return jdbc.queryForMap("SELECT deposit_status, deposit_settlement FROM bar_reservations WHERE id = ?", reservationId);
    }

    private void merchant(String id, String name) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, ?, 'bar', 'active', now(), now(), ?)", id, name, project);
    }

    private String table(String tag) {
        String id = "table_dcr_" + tag + "_" + s;
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, space_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, '散台', 'loose_table', 6, 0, 10000, 'CNY', 'active', ?, now(), now())",
                id, bar, bar, "R-" + tag + "-" + s, "space_dcr_" + s);
        return id;
    }

    /** 最高权限本人（保留超管账号，无商户），经后台 Web 终端。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
