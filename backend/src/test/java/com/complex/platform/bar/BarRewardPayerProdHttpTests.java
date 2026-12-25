package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.common.crypto.BlindIndex;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerStoredValueAccountRecord;
import com.complex.platform.support.AppendOnlyTestBypass;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 885 条（BSM:822「卡座消费的积分和成长值只归实际付款人」「POS、现金等其他付款方式，由收银在收款时现场录入会员号累计」；BSM:823「已取消或已退款部分按原规则从有效消费中排除」；
 * BSM:1065「留款实际抵用商品并完成履约的部分，按既有商户消费规则计算积分和成长值，不因留款或抵用重复发放」）：
 * 积分和成长值按每一笔是谁付的分，退款、反结、合单、留款都跟着人走。干红 100 元一瓶，每 10 元 1 积分、每 1 元 1 成长值。
 */
@TestPropertySource(properties = "bar.scan_order.enabled=true")
class BarRewardPayerProdHttpTests extends BarDepositProdHttpSupport {

    private static final long CARD = 500_000L;

    @Autowired private CustomerRepository customers;
    @Autowired private BlindIndex blindIndex;
    @Autowired private BarOrderService barOrders;
    @Autowired private PlatformTransactionManager transactions;

    private final String jia = "dep_cus_jia_" + s;
    private final String yi = "dep_cus_yi_" + s;
    private final String bing = "dep_cus_bing_" + s;
    private final Map<String, String> phones = Map.of(jia, phone(1), yi, phone(2), bing, phone(3));

    @BeforeEach
    void seedRulesAndMembers() {
        rule("merchant_points", "bar", "{\"fixedValue\":1000}");
        rule("merchant_growth", "bar", "{\"fixedValue\":100}");
        rule("national", null, "{\"merchantWaitingHours\":720,\"issuancePriceCent\":1,\"receiverEntityId\":\"" + company + "\"}");
        phones.forEach(this::member);
        grant("bar.order.view", "bar.bill.reopen");
        allowRefunds();
    }

    /** 加密的手机号、全国生效的规则、会员等级都不留库：别的用例解不开、会误用，停用的等级也占六级名额。 */
    @AfterEach
    void clear() {
        phones.keySet().forEach(id -> jdbc.update("UPDATE customers SET phone = NULL, phone_hash = NULL, masked_phone = NULL WHERE id = ?", id));
        jdbc.update("UPDATE merchant_consumption_rewards SET level_id = NULL WHERE level_id = ?", "dep_lvl_" + s);
        jdbc.update("UPDATE customer_points_accounts SET level = 'base' WHERE level = ?", "dep_lvl_" + s);
        jdbc.update("DELETE FROM customer_member_levels WHERE id = ?", "dep_lvl_" + s);
        AppendOnlyTestBypass.updateOnTable(jdbc, "ticket_reward_config_versions", "ticket_reward_config_immutable",
                "UPDATE ticket_reward_config_versions SET status = 'rejected' WHERE id LIKE ?", "trc_%_" + s);
    }

    // ── 885-R1：每一笔收款各记各的付款会员 ──

    /** 甲下单、乙付现金没报手机号：谁也不给，不算到下单的甲头上。 */
    @Test
    void nobodyEarnsWhenThePayerGivesNoNumber() throws Exception {
        String bill = jiasBill();
        cash(bill, null, 30_000L);
        assertThat(won(bill)).isEmpty();
    }

    /** 同上，乙报了自己的号：全归乙；乙刷自己的通用卡、收银又录了甲的号，也归乙。 */
    @Test
    void thePayerEarnsWhoeverOrdered() throws Exception {
        String typed = jiasBill();
        cash(typed, yi, 30_000L);
        assertThat(won(typed)).isEqualTo(Map.of(yi, 30_000L));

        String carded = jiasBill();
        card(carded, yi, 30_000L, Map.of("member_phone", phones.get(jia)));
        assertThat(won(carded)).as("按持卡人").isEqualTo(Map.of(yi, 30_000L));
    }

    /** 散台客人扫码点单、自己在线付：归他本人。 */
    @Test
    void aGuestWhoPaysOnlineEarns() throws Exception {
        Seat seat = seat(0, 1);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id = ?", seat.table());
        String order = barOrders.placePaidCustomerScanOrder(seat.session(), new BarOrderRequest(key("scan"), null, List.of(), bar, seat.table(), null,
                items(2), List.of(), null), yi, "app").id();
        deliver(order);
        assertThat(won(jdbc.queryForObject("SELECT id FROM bar_bills WHERE order_id = ?", String.class, order))).isEqualTo(Map.of(yi, 20_000L));
    }

    /** 包厢先上后付：收银正在收这张账单头一笔时服务员上最后一件，两边都办成，奖励只有甲一条。 */
    @Test
    void theLastItemIsDeliveredWhileTheBillIsBeingPaid() throws Exception {
        Seat seat = seat(0, 3);
        String bill = bill(seat.order());
        CountDownLatch locked = new CountDownLatch(1);
        try (ExecutorService cashier = Executors.newSingleThreadExecutor()) {
            Future<?> paid = cashier.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
                try {
                    jdbc.queryForList("SELECT id FROM bar_bills WHERE id = ? FOR UPDATE", bill);
                    locked.countDown();
                    waitUntilBlocking();
                    cash(bill, jia, 30_000L);
                    return null;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();
            deliver(seat.order());
            paid.get(30, TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForMap("SELECT status, paid_at IS NOT NULL AS paid FROM bar_orders WHERE id = ?", seat.order()))
                .isEqualTo(Map.of("status", "delivered", "paid", true));
        assertThat(won(bill)).isEqualTo(Map.of(jia, 30_000L));
    }

    /** 第 1122 条：300 元打八折，成长值按付的 240 元算。 */
    @Test
    void aDiscountedBillEarnsByWhatWasPaid() throws Exception {
        String bill = jiasBill();
        ok(discount(manager(), bill, 8000));
        cash(bill, jia, 24_000L);
        assertThat(won(bill)).isEqualTo(Map.of(jia, 24_000L));
    }

    // ── 885-R2：一张账单按各人实付分，退谁的钱冲谁的 ──

    /** 甲刷卡 700、乙刷卡 300：各得各的，乙的等级是 2 倍积分；两人各有一行待确认积分，账单页列两行。 */
    @Test
    void twoPayersEarnInProportion() throws Exception {
        jdbc.update("INSERT INTO customer_member_levels(id, level_code, level_name, level_rank, point_multiplier_basis_points, status)"
                + " VALUES (?, ?, '测试等级', 900, 20000, 'active')", "dep_lvl_" + s, "dep_lvl_" + s);
        jdbc.update("INSERT INTO customer_points_accounts(id, customer_id, level, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                "points_" + yi, yi, "dep_lvl_" + s);
        String bill = paidByTwo();

        assertThat(won(bill)).isEqualTo(Map.of(jia, 70_000L, yi, 30_000L));
        assertThat(jdbc.queryForList("SELECT points_delta FROM customer_points_ledger WHERE customer_id IN (?, ?) AND status = 'pending' ORDER BY points_delta",
                Long.class, jia, yi)).as("乙 30 分乘 2，甲 70 分").containsExactly(60L, 70L);
        assertThat(ok(mockMvc.perform(get("/api/v1/bar/bills/" + bill + "/rewards").with(clerk)).andReturn().getResponse()).path("items")).hasSize(2);
    }

    /** 甲 700、乙 300 后付：先退的 300 是乙的，再退 100 才轮到甲。 */
    @Test
    void refundsComeOffTheLastPayerFirst() throws Exception {
        String bill = paidByTwo();
        refund(bill, Map.of(bill, 30_000L));
        assertThat(won(bill)).as("退 300").isEqualTo(Map.of(jia, 70_000L));
        refund(bill, Map.of(bill, 10_000L));
        assertThat(won(bill)).as("再退 100").isEqualTo(Map.of(jia, 60_000L));
    }

    /** 甲付清、有一笔 100 元现金退款还没付出去，就反结改由乙付：甲全冲、乙全得。 */
    @Test
    void reopeningMovesTheRewardToTheNewPayer() throws Exception {
        String bill = jiasBill();
        cash(bill, jia, 30_000L);
        assertThat(won(bill)).isEqualTo(Map.of(jia, 30_000L));
        refund(bill, Map.of(bill, 10_000L));

        reopen(bill);
        assertThat(won(bill)).as("反结").isEmpty();
        cash(bill, yi, 20_000L);
        assertThat(won(bill)).as("乙重付").isEqualTo(Map.of(yi, 20_000L));
    }

    /** 甲的 30 积分已经用掉，反结后挂待追回；重收还是甲付，另得一条，旧的那条仍是冲回。 */
    @Test
    void pointsAlreadySpentAreOwedAndTheSamePayerEarnsAgain() throws Exception {
        String bill = jiasBill();
        cash(bill, jia, 30_000L);
        jdbc.update("UPDATE merchant_consumption_rewards SET status = 'confirmed', confirmed_at = now(), confirmed_points = points WHERE source_id = ?", bill);

        reopen(bill);
        assertThat(jdbc.queryForList("SELECT remaining_points FROM customer_points_recoveries WHERE customer_id = ?", Long.class, jia)).containsExactly(30L);
        cash(bill, jia, 30_000L);
        assertThat(won(bill)).isEqualTo(Map.of(jia, 30_000L));
        assertThat(jdbc.queryForList("SELECT status FROM merchant_consumption_rewards WHERE source_id = ? ORDER BY created_at", String.class, bill))
                .containsExactly("reversed", "pending");
    }

    /** 拆成两张各付各的，各归各；作废哪张冲哪张。 */
    @Test
    void splitBillsBelongToTheirOwnPayers() throws Exception {
        String bill = jiasBill();
        String part = split(bill, 10_000L);
        cash(bill, jia, 20_000L);
        cash(part, yi, 10_000L);
        assertThat(won(bill)).isEqualTo(Map.of(jia, 20_000L));
        assertThat(won(part)).isEqualTo(Map.of(yi, 10_000L));

        voidAndReverse(part);
        assertThat(won(part)).as("作废").isEmpty();
        assertThat(won(bill)).isEqualTo(Map.of(jia, 20_000L));
    }

    // ── 885-R3：合单看所有桌送达；留款抵用的归当初付钱的人 ──

    /** 两桌合着付，丙一人付 500：B 桌没上齐不给；上齐了全归丙，等待期从最后一件起算。 */
    @Test
    void theMergedBillWaitsForEveryTable() throws Exception {
        Seat a = seat(0, 3);
        Seat b = seat(0, 2);
        String primary = paidByBingTogether(a, b);
        deliver(a.order());
        assertThat(won(primary)).as("B 桌还没上").isEmpty();

        deliver(b.order());
        assertThat(won(primary)).isEqualTo(Map.of(bing, 50_000L));
        assertThat(jdbc.queryForObject("SELECT r.completed_at = (SELECT max(delivered_at) FROM bar_order_items WHERE order_id = ?)"
                + " FROM merchant_consumption_rewards r WHERE r.source_id = ?", Boolean.class, b.order(), primary)).isTrue();
    }

    /** 同上，B 桌没上的整单退掉：剩下的都上齐了，也要给。 */
    @Test
    void theMergedBillEarnsWhenTheOtherTableIsReturned() throws Exception {
        Seat a = seat(0, 3);
        Seat b = seat(0, 2);
        String primary = paidByBingTogether(a, b);
        deliver(a.order());

        voidLine(b.order(), primary, 2);
        assertThat(won(primary)).isEqualTo(Map.of(bing, 30_000L));
    }

    /** 低消 1000 元，甲付清后退 200 全留款，甲按 800；再点 2 瓶全用留款抵：抵用的 200 还是甲的，合计 1000。 */
    @Test
    void theRetainedAmountBelongsToWhoeverPaidIt() throws Exception {
        Seat seat = retainedByJia();
        String second = nextBill(seat, 2);
        assertThat(payable(second)).as("前置：全抵").isZero();
        cash(second, null, 0L);
        assertThat(won(second)).isEqualTo(Map.of(jia, 20_000L));
    }

    /** 同上，再点 3 瓶：抵 200、乙付 100，甲得 200、乙得 100。 */
    @Test
    void theRestBelongsToWhoeverPaidTheRest() throws Exception {
        String second = nextBill(retainedByJia(), 3);
        cash(second, yi, 10_000L);
        assertThat(won(second)).isEqualTo(Map.of(jia, 20_000L, yi, 10_000L));
    }

    /** 第 1122 条：1000 八折付 800，退 500 的酒全留下、没再点：甲按付掉的 400 算；乙再点 800 抵 500 付 300，甲另得 400：合计就是付的 1100。 */
    @Test
    void whatWasRetainedFromADiscountedBillCountsAsPaid() throws Exception {
        Seat seat = seat(100_000L, 5, 3, 2);
        String first = bill(seat.order());
        ok(discount(manager(), first, 8000));
        cash(first, jia, 80_000L);
        deliverLine(seat.order(), 3);
        deliverLine(seat.order(), 2);
        voidLine(seat.order(), first, 5);
        assertThat(retained()).as("前置").isEqualTo(Map.of(first, 50_000L));
        assertThat(won(first)).isEqualTo(Map.of(jia, 40_000L));

        String second = nextBill(seat, 8);
        cash(second, yi, 30_000L);
        assertThat(won(second)).isEqualTo(Map.of(jia, 40_000L, yi, 30_000L));
    }

    /** 同上退掉 900、全留下：剩的 100 按付掉的 80 算，不是一分没有。 */
    @Test
    void aLargeRetainedAmountDoesNotEatUpTheReward() throws Exception {
        Seat seat = seat(100_000L, 9, 1);
        String bill = bill(seat.order());
        ok(discount(manager(), bill, 8000));
        cash(bill, jia, 80_000L);
        deliverLine(seat.order(), 1);
        voidLine(seat.order(), bill, 9);
        assertThat(retained()).as("前置").isEqualTo(Map.of(bill, 90_000L));
        assertThat(won(bill)).isEqualTo(Map.of(jia, 8_000L));
    }

    /** 三人付 1000 元、留款 200：各人份额除不尽，加起来正好 800。 */
    @Test
    void indivisibleSharesAddUp() throws Exception {
        Seat seat = seat(100_000L, 8, 2);
        String bill = bill(seat.order());
        cash(bill, jia, 33_333L);
        cash(bill, yi, 33_333L);
        cash(bill, bing, 33_334L);
        deliverLine(seat.order(), 8);
        voidLine(seat.order(), bill, 2);

        assertThat(won(bill)).hasSize(3).containsEntry(bing, 26_667L);
        assertThat(won(bill).values().stream().mapToLong(Long::longValue).sum()).isEqualTo(80_000L);
    }

    /** 留款那张还没付，抵用它的那张先关了：等它付清才知道归谁。甲付清归甲；反结改由乙付，跟着归乙。 */
    @Test
    void theRetainedAmountFollowsThePayerOfItsOwnBill() throws Exception {
        Seat seat = seat(10_000L, 1);
        String first = bill(seat.order());
        voidLine(seat.order(), first, 1);
        String second = nextBill(seat, 1);
        cash(second, null, 0L);
        assertThat(won(second)).as("留款还没人付").isEmpty();

        cash(first, jia, 10_000L);
        assertThat(won(second)).isEqualTo(Map.of(jia, 10_000L));

        reopen(first);
        cash(first, yi, 10_000L);
        assertThat(won(second)).as("改由乙付").isEqualTo(Map.of(yi, 10_000L));
    }

    // ---------- 造数 ----------

    /** 等到有别的事务在等本事务手里的锁。 */
    private void waitUntilBlocking() throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            if (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))", Integer.class) > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("送达没有等到账单锁上");
    }

    /** 甲下的单，3 瓶 300 元，已上齐。 */
    private String jiasBill() throws Exception {
        Seat seat = seat(0, 3);
        jdbc.update("UPDATE bar_orders SET customer_id = ? WHERE id = ?", jia, seat.order());
        deliver(seat.order());
        return bill(seat.order());
    }

    /** 1000 元一单已上齐，甲先刷卡付 700，乙后刷卡付 300。 */
    private String paidByTwo() throws Exception {
        Seat seat = seat(0, 10);
        deliver(seat.order());
        String bill = bill(seat.order());
        card(bill, jia, 70_000L, Map.of());
        card(bill, yi, 30_000L, Map.of());
        return bill;
    }

    private String paidByBingTogether(Seat a, Seat b) throws Exception {
        String primary = bill(a.order());
        mergeBills(primary, bill(b.order()));
        cash(primary, bing, 50_000L);
        return primary;
    }

    /** 低消 1000 元的台，甲付清 1000 元后退掉 200 元没上的，全留在本台。 */
    private Seat retainedByJia() throws Exception {
        Seat seat = seat(100_000L, 8, 2);
        String bill = bill(seat.order());
        cash(bill, jia, 100_000L);
        deliverLine(seat.order(), 8);
        voidLine(seat.order(), bill, 2);
        assertThat(retained()).as("前置：退的 200 元全留款").isEqualTo(Map.of(bill, 20_000L));
        assertThat(won(bill)).isEqualTo(Map.of(jia, 80_000L));
        return seat;
    }

    private String nextBill(Seat seat, int bottles) throws Exception {
        String order = order(seat.table(), bottles);
        deliver(order);
        return bill(order);
    }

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

    /** 刚生效的一版规则，比别的用例留在库里的都新。 */
    private void rule(String kind, String format, String payload) {
        Instant at = Instant.now().minusSeconds(1);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id, kind, business_format, version, payload, effective_at, published_at, status, created_by,"
                + " created_at, approved_at) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, 'approved', 'test-reviewer', ?, ?)", "trc_" + kind + "_" + s, kind, format,
                "V" + s.substring(4) + ".01", payload, Timestamp.from(at), Timestamp.from(at.minusSeconds(60)), Timestamp.from(at.minusSeconds(120)),
                Timestamp.from(at.minusSeconds(60)));
    }

    // ---------- 动作与取数 ----------

    /** 收现金；payer 为空＝没报会员号。 */
    private void cash(String bill, String payer, long amountCent) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("payment_channel", "cash"));
        if (payer != null) {
            body.put("member_phone", phones.get(payer));
        }
        settle(bill, amountCent, body);
    }

    /** 刷 payer 自己的通用卡。 */
    private void card(String bill, String payer, long amountCent, Map<String, Object> more) throws Exception {
        String phone = phones.get(payer);
        String id = "otp_" + key("code");
        jdbc.update("INSERT INTO customer_otp_codes (id, phone_index, scene, code_hash, expires_at, send_status, created_at)"
                + " VALUES (?, ?, 'customer.stored_value.consume', ?, now() + interval '5 minutes', 'sent', clock_timestamp())",
                id, blindIndex.hash(phone), blindIndex.hash(id + ":123456"));
        Map<String, Object> body = new LinkedHashMap<>(more);
        body.putAll(Map.of("payment_channel", "stored_value", "phone", phone, "sms_code", "123456"));
        settle(bill, amountCent, body);
    }

    private void settle(String bill, long amountCent, Map<String, Object> body) throws Exception {
        String key = key("settle");
        body.putAll(Map.of("idempotency_key", key, "payment_id", key, "settlement_amount_cent", amountCent));
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/settle", body));
    }

    private void reopen(String bill) throws Exception {
        reviewed("/api/v1/bar/bills/" + bill + "/reopen", "bar.bill_reopen", Map.of("idempotency_key", key("reopen"), "reason", "付款人记错了，重开再结"));
    }

    private void deliver(String order) throws Exception {
        ok(requestDeliver(order, "NOT voided"));
    }

    /** 只上 bottles 瓶的那一行。 */
    private void deliverLine(String order, int bottles) throws Exception {
        ok(requestDeliver(order, "quantity = " + bottles));
    }

    private MockHttpServletResponse requestDeliver(String order, String which) throws Exception {
        return send(clerk, "/api/v1/bar/orders/" + order + "/deliver", Map.of("idempotency_key", key("deliver"), "operator_note", "已送达",
                "delivery_photo_attachment_ids", List.of(), "delivered_items", jdbc.query(
                        "SELECT id, quantity FROM bar_order_items WHERE order_id = ? AND " + which,
                        (rs, n) -> Map.<String, Object>of("order_item_id", rs.getString("id"), "quantity", rs.getInt("quantity")), order)));
    }

    /** 这张账单现在给了谁、各按多少有效消费。 */
    private Map<String, Long> won(String bill) {
        Map<String, Long> won = new TreeMap<>();
        jdbc.query("SELECT customer_id, effective_amount_cent - refunded_amount_cent AS cent FROM merchant_consumption_rewards WHERE source_type = 'bar_bill'"
                + " AND source_id = ? AND refunded_amount_cent < effective_amount_cent", rs -> { won.put(rs.getString("customer_id"), rs.getLong("cent")); }, bill);
        return won;
    }
}
