package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.crypto.BlindIndex;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerStoredValueAccountRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 第 956 条（BSM:1060「同一张账单允许多笔、多种支付方式分笔收款」；BSM:1080「可按金额拆出子账单供客人分别付款」；BSM:833「综合体内各商户通用」「消费时按客人指定的某一张卡扣减」）：
 * 甲订的台，同桌的乙用自己的手机号和验证码刷自己的通用卡付自己那部分。300 元一单、不收服务费，两人卡里各 500 元。
 */
class BarStoredValuePayerProdHttpTests extends BarDepositProdHttpSupport {

    private static final long CARD = 50_000L;

    @Autowired private CustomerRepository customers;
    @Autowired private BlindIndex blindIndex;

    private final String jia = "dep_cus_jia_" + s;
    private final String yi = "dep_cus_yi_" + s;
    private final String jiaPhone = phone(1);
    private final String yiPhone = phone(2);
    private Seat seat;
    private String bill;

    @BeforeEach
    void seedMembers() throws Exception {
        member(jia, jiaPhone);
        member(yi, yiPhone);
        seat = seat(0, 2, 1);
        jdbc.update("UPDATE bar_orders SET customer_id = ? WHERE id = ?", jia, seat.order());
        bill = bill(seat.order());
    }

    /** 加密的手机号不留库：别的用例用别的密钥解不开。 */
    @AfterEach
    void clearPhones() {
        jdbc.update("UPDATE customers SET phone = NULL, phone_hash = NULL, masked_phone = NULL WHERE id IN (?, ?)", jia, yi);
    }

    /** 乙付 100、甲付 200，各扣各的卡；再退 100：后收的先退，回到甲的卡，乙的不动。 */
    @Test
    void eachGuestPaysWithTheirOwnCard() throws Exception {
        allowRefunds();
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/stored-value/sms", Map.of("phone", yiPhone)));

        assertThat(ok(pay(bill, yiPhone, 10_000L)).path("payment_status").asText()).isEqualTo("partial_paid");
        assertThat(balances()).as("乙付 100").containsExactly(CARD, CARD - 10_000L);
        assertThat(ok(pay(bill, jiaPhone, 20_000L)).path("payment_status").asText()).isEqualTo("paid");
        assertThat(balances()).as("甲付 200").containsExactly(CARD - 20_000L, CARD - 10_000L);

        voidLine(seat.order(), bill, 1);
        assertThat(balances()).as("退 100").containsExactly(CARD - 10_000L, CARD - 10_000L);
    }

    /** 第 609 条：乙付 300 结清后反结，300 退回乙那张通用卡。 */
    @Test
    void reopeningPutsTheMoneyBackOnTheSameCard() throws Exception {
        ok(pay(bill, yiPhone, 30_000L));
        assertThat(balances()).containsExactly(CARD, CARD - 30_000L);

        grant("bar.bill.reopen");
        reviewed("/api/v1/bar/bills/" + bill + "/reopen", "bar.bill_reopen", Map.of("idempotency_key", key("reopen"), "reason", "客人要加菜，重开再结"));
        assertThat(balances()).containsExactly(CARD, CARD);
    }

    /** 拆出 100 元由乙付：扣乙的卡。 */
    @Test
    void anotherGuestPaysTheSplitBill() throws Exception {
        String part = split(bill, 10_000L);

        assertThat(ok(pay(part, yiPhone, 10_000L)).path("payment_status").asText()).isEqualTo("paid");
        assertThat(balances()).containsExactly(CARD, CARD - 10_000L);
    }

    /** 报甲的手机号、拿乙收到的验证码：409，两张卡都不动。 */
    @Test
    void theCodeSentToOneGuestDoesNotOpenAnothersCard() throws Exception {
        code(yiPhone, "222222");
        code(jiaPhone, "111111");

        rejected(settleByCard(bill, jiaPhone, "222222", 10_000L), 409, "CUSTOMER_OTP_INVALID");
        assertThat(balances()).containsExactly(CARD, CARD);
    }

    /** 不是会员的手机号 409，已封禁的会员 403，都不扣款。 */
    @Test
    void neitherAStrangerNorABannedMemberCanPay() throws Exception {
        rejected(pay(bill, phone(3), 10_000L), 409, "CUSTOMER_OTP_INVALID");
        jdbc.update("UPDATE customers SET status = 'blacklisted' WHERE id = ?", yi);

        rejected(pay(bill, yiPhone, 10_000L), 403, "CUSTOMER_BLACKLISTED");
        assertThat(balances()).containsExactly(CARD, CARD);
    }

    // ---------- 造数 ----------

    private String phone(int n) {
        return "199000" + n + String.format("%04d", Math.floorMod(s.hashCode(), 10_000));
    }

    /** 会员和他在本综合体的通用卡，只有本金。 */
    private void member(String id, String phone) {
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(id, phone, "199****" + phone.substring(7), "active", null, null, now, now));
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord("card_" + id, id, project, null, CARD, "active", now, now, null, CARD, 0L));
        jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,"
                + " reason, idempotency_key, created_at, principal_cent, bonus_cent) VALUES (?, ?, ?, 'topup', ?, ?, '通用卡充值', ?, now(), ?, 0)",
                "txn_" + id, "card_" + id, id, CARD, CARD, "topup-" + id, CARD);
        jdbc.update("INSERT INTO stored_value_topup_batches (id, account_id, customer_id, project_id, payment_channel, fee_bps, principal_cent,"
                + " remaining_principal_cent, paid_at) VALUES (?, ?, ?, ?, 'wechat', 100, ?, ?, now())", "txn_" + id, "card_" + id, id, project, CARD, CARD);
    }

    /** 这个手机号刚收到的储值付款验证码（库里只存盲索引）。 */
    private void code(String phone, String code) {
        String id = "otp_" + key("code");
        jdbc.update("INSERT INTO customer_otp_codes (id, phone_index, scene, code_hash, expires_at, send_status, created_at)"
                + " VALUES (?, ?, 'customer.stored_value.consume', ?, now() + interval '5 minutes', 'sent', clock_timestamp())",
                id, blindIndex.hash(phone), blindIndex.hash(id + ":" + code));
    }

    // ---------- 动作与取数 ----------

    private MockHttpServletResponse pay(String bill, String phone, long amountCent) throws Exception {
        code(phone, "123456");
        return settleByCard(bill, phone, "123456", amountCent);
    }

    private MockHttpServletResponse settleByCard(String bill, String phone, String code, long amountCent) throws Exception {
        String key = key("settle");
        return send(clerk, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", key, "payment_id", key, "settlement_amount_cent", amountCent,
                "payment_channel", "stored_value", "phone", phone, "sms_code", code));
    }

    /** 甲、乙两张卡的余额。 */
    private List<Long> balances() {
        return List.of(balance(jia), balance(yi));
    }

    private long balance(String customer) {
        return jdbc.queryForObject("SELECT principal_cent + bonus_cent FROM customer_stored_value_accounts WHERE customer_id = ?", Long.class, customer);
    }
}
