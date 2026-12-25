package com.complex.platform.parking;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.PaymentConfirmationService;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 886 条 R1、R3 真库结构：停车抵免券附表、购买单、缴费单合计张数与「退款中」、退款来源（BSM:1437「抵免券有三种来源……同一张券只能用一次」；
 * 规矩 87、90、100）。每条写入放在保存点里，被拒的不影响后面几条。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class ParkingVoucherSchemaJdbcTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private PlatformTransactionManager transactions;

    private ParkingFixture f;
    private String customer;
    private String definition;

    @BeforeEach
    void seed() {
        f = new ParkingFixture(jdbc, "pvs");
        customer = f.customer(customers, "a")[0];
        definition = "vdef_pvs_" + f.suffix;
    }

    /** R1①：来源只有积分兑换、营销赠发、开台赠、购买四种，不在里面的写不进去。 */
    @Test
    void voucherSourceIsAClosedList() {
        accepted("停车抵免券定义", this::definition);
        accepted("开台赠券", () -> instance("gift", "parking_open_gift"));
        accepted("购买券", () -> instance("buy", "purchase"));
        rejected("chk_vi_source", () -> instance("bad", "bar_consumption"));
    }

    /** R1②③：同客人同酒吧同营业日一张赠券；同一订台一张赠券（换个客人也不行）。 */
    @Test
    void openGiftIsOnePerCustomerBarDayAndOnePerReservation() {
        accepted("停车抵免券定义", this::definition);
        accepted("第一张赠券", () -> gift("g1", customer, "rsv_1_" + f.suffix));
        rejected("uq_parking_vouchers_gift_day", () -> gift("g2", customer, "rsv_2_" + f.suffix));
        String other = f.customer(customers, "b")[0];
        rejected("uq_parking_vouchers_reservation", () -> gift("g3", other, "rsv_1_" + f.suffix));
    }

    /** 1186-R1：赠券按次抵、不记分钟；购买、兑换的券必须有分钟。 */
    @Test
    void onlyTimedVouchersCarryMinutes() {
        accepted("停车抵免券定义", this::definition);
        accepted("赠券", () -> gift("m1", customer, "rsv_m_" + f.suffix));
        accepted("购买券", () -> plain("m2"));
        rejected("chk_pv_minutes", () -> jdbc.update("UPDATE parking_vouchers SET credit_minutes=120 WHERE voucher_instance_id=?", "m1" + f.suffix));
        rejected("chk_pv_minutes", () -> jdbc.update("UPDATE parking_vouchers SET credit_minutes=NULL WHERE voucher_instance_id=?", "m2" + f.suffix));
    }

    /** R1④：同一次停车能记两张已用券，两张券能指向同一张待付缴费单。 */
    @Test
    void oneStayTakesSeveralVouchers() {
        accepted("停车抵免券定义", this::definition);
        String session = f.session("pvs_" + f.suffix, "粤S10001", "2026-11-05T02:00:00Z");
        for (String tag : List.of("u1", "u2")) {
            accepted("已用券 " + tag, () -> {
                plain(tag);
                jdbc.update("UPDATE parking_vouchers SET used_session_id=?, used_at='2026-11-05T05:00:00Z', offset_hours=1, pending_payment_id='ppay_x'"
                        + " WHERE voucher_instance_id=?", session, tag + f.suffix);
            });
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking_vouchers WHERE used_session_id=? AND pending_payment_id='ppay_x'",
                Integer.class, session)).isEqualTo(2);
        rejected("chk_pv_used", () -> jdbc.update("UPDATE parking_vouchers SET offset_hours=NULL WHERE voucher_instance_id=?", "u1" + f.suffix));
        rejected("chk_pv_gift", () -> jdbc.update("UPDATE parking_vouchers SET bar_id='bar_x' WHERE voucher_instance_id=?", "u1" + f.suffix));
    }

    /** R1⑤：虚拟券的兑换目录项没有货品；只填数量、数量填 0 都写不进去。 */
    @Test
    void catalogItemHoldsAllGoodsColumnsOrNone() {
        accepted("没有货品的兑换目录项", () -> catalogItem("none", null, null, null));
        accepted("实物兑换目录项", () -> catalogItem("goods", "item_1", "loc_1", 1));
        rejected("chk_crci_goods", () -> catalogItem("qty", null, null, 1));
        rejected("customer_redemption_catalog_items_stock_quantity_check", () -> catalogItem("zero", "item_1", "loc_1", 0));
    }

    /** R1⑥：应用账号能读写两张新表。 */
    @Test
    void applicationAccountReadsAndWritesTheNewTables() {
        jdbc.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='complex_app') THEN CREATE ROLE complex_app; END IF; END $$");
        String grants = "SELECT count(*) FROM information_schema.role_table_grants WHERE grantee='complex_app' AND table_name=?"
                + " AND privilege_type IN ('SELECT','INSERT','UPDATE','DELETE')";
        for (String table : List.of("parking_vouchers", "parking_voucher_orders")) {
            assertThat(jdbc.queryForObject(grants, Integer.class, table)).as(table).isEqualTo(4);
        }
    }

    /** R1⑦：退款来源、支付类型各加一项，原有的一个不少，数据库取值与付款确认名单逐个相同；服务点单取消的退款不走付款确认（第 1105 条），只在来源里。 */
    @Test
    void parkingRefundSourceMatchesThePaymentConfirmationList() {
        accepted("停车费退款", () -> jdbc.update("""
                INSERT INTO finance_refunds(id,target_id,refund_amount_cent,reason,refund_channel,status,created_at,source_type,project_id)
                VALUES(?,?,500,'停车回归','wechat','requested',now(),'parking_refund',?)""", "rf_" + f.suffix, "ppay_" + f.suffix, f.project));
        Set<String> sources = closedList("finance_refunds", "chk_finance_refund_source");
        assertThat(sources).contains("ar_ap_payment", "stored_value_account", "ticket_payment_rejection", "channel_ticket_rejection",
                "dealer_order_refund", "bar_deposit_rejection", "bar_scan_order_rejection", "parking_refund", "service_order").hasSize(9);
        Set<String> types = new TreeSet<>(PaymentConfirmationService.PAYMENT_TYPES.keySet());
        assertThat(types).contains("finance_refund_parking_refund");
        sources.remove("service_order");
        assertThat(types.stream().filter(t -> t.startsWith("finance_refund_")).map(t -> t.substring(15)).collect(Collectors.toSet()))
                .isEqualTo(sources);
        assertThat(closedList("payment_confirmations", "chk_payment_confirmations_payment_type")).isEqualTo(types);
        assertThat(closedList("payment_confirmation_flows", "chk_payment_confirmation_flows_payment_type")).isEqualTo(types);
        assertThat(PaymentConfirmationService.PAYMENT_TYPES.get("finance_refund_parking_refund")).isEqualTo("财务退款（停车费退款）");
    }

    /** R3③：旧的消费抵免三张表已拆。 */
    @Test
    void consumptionCreditTablesAreGone() {
        for (String table : List.of("parking_credits", "parking_credit_components", "parking_credit_cost_allocations")) {
            assertThat(jdbc.queryForObject("SELECT to_regclass(?)::text", String.class, table)).as(table).isNull();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name='parking_policies'"
                + " AND column_name LIKE 'credit_threshold%'", Integer.class)).isZero();
    }

    /** R3④⑤、1186-R1：0 元缴费单须用了至少一张券；没用券不能记抵掉小时；用了券的要么有时长券分钟、要么有赠券免费截止；「退款中」没有付款时刻。 */
    @Test
    void paymentRowCarriesVoucherTotalsAndRefunding() {
        String session = f.session("pvp_" + f.suffix, "粤S10002", "2026-11-05T02:00:00Z");
        accepted("用两张券抵到 0 元", () -> payment(session, "z2", 0, "paid", 2, 240, 3));
        accepted("只用赠券抵到 0 元", () -> payment(session, "gift", 0, "paid", 1, 0, 3, "2026-11-06T02:00:00Z", 3));
        accepted("钱没用于本次停车", () -> payment(session, "rf", 500, "refunding", 0, 0, null));
        assertThat(jdbc.queryForMap("SELECT paid_at, grace_until FROM parking_payments WHERE id=?", "ppay_rf_" + f.suffix).values())
                .containsOnlyNulls();
        rejected("chk_ppay_amount", () -> payment(session, "z0", 0, "paid", 0, 0, null));
        rejected("chk_ppay_credit", () -> payment(session, "off", 500, "pending", 0, 0, 2));
        rejected("chk_ppay_credit", () -> payment(session, "nom", 500, "pending", 1, 0, 0));
        rejected("chk_ppay_credit", () -> payment(session, "half", 500, "pending", 1, 0, 3, "2026-11-06T02:00:00Z", null));
        rejected("chk_ppay_credit", () -> payment(session, "over", 500, "pending", 1, 0, 3, "2026-11-06T02:00:00Z", 4));
    }

    /** R3⑥（规矩 90）：同店当月换公司拆两行，同一主体后补的也能再入一行。 */
    @Test
    void sameBarAndMonthMayHaveSeveralCostRows() {
        String bar = f.merchant("bar", "bar")[0];
        for (String bearer : List.of("be_1", "be_2", "be_2")) {
            accepted("月表 " + bearer, () -> jdbc.update("""
                    INSERT INTO parking_credit_cost_months(id,project_id,merchant_id,bearer_entity_id,receiver_entity_id,cost_month,amount_cent,ar_ap_item_id)
                    VALUES(?,?,?,?,'be_r','2026-10-01',500,'arap_x')""", "pccm_" + UUID.randomUUID(), f.project, bar, bearer));
        }
    }

    // ── 造数 ─────────────────────────────────────────────

    private void definition() {
        jdbc.update("""
                INSERT INTO voucher_definitions(id,name,voucher_kind,redeem_method,settlement_mode,status,transferable,created_at,updated_at)
                VALUES(?,'停车抵免券（停车回归项目，抵 120 分钟）','parking','parking_payment','none','active',FALSE,now(),now())""", definition);
    }

    private void instance(String tag, String source) {
        instance(tag, source, customer);
    }

    private void instance(String tag, String source, String holder) {
        jdbc.update("""
                INSERT INTO voucher_instances(id,definition_id,customer_id,code,source_type,source_ref,status,issued_at,created_at,updated_at)
                VALUES(?,?,?,?,?,'pvs','issued',now(),now(),now())""", tag + f.suffix, definition, holder, "VC" + tag + f.suffix, source);
    }

    private void plain(String tag) {
        instance(tag, "purchase");
        jdbc.update("INSERT INTO parking_vouchers(voucher_instance_id,project_id,customer_id,credit_minutes) VALUES(?,?,?,120)", tag + f.suffix,
                f.project, customer);
    }

    private void gift(String tag, String holder, String reservation) {
        instance(tag, "parking_open_gift", holder);
        jdbc.update("""
                INSERT INTO parking_vouchers(voucher_instance_id,project_id,customer_id,credit_minutes,bar_id,reservation_id,business_date,entered_from,entered_until)
                VALUES(?,?,?,NULL,'bar_pvs',?,'2026-11-05','2026-11-05T02:00:00Z','2026-11-06T02:00:00Z')""", tag + f.suffix, f.project, holder,
                reservation);
    }

    private void catalogItem(String tag, String item, String location, Integer quantity) {
        jdbc.update("""
                INSERT INTO customer_redemption_catalog_items(id,item_name,item_type,points_cost,inventory_item_id,stock_location_id,stock_quantity,status,created_at,updated_at)
                VALUES(?,'停车抵免券','parking_voucher',100,?,?,?,'active',now(),now())""", tag + f.suffix, item, location, quantity);
    }

    private void payment(String session, String tag, long amount, String status, int vouchers, int minutes, Integer offsetHours) {
        payment(session, tag, amount, status, vouchers, minutes, offsetHours, null, null);
    }

    private void payment(String session, String tag, long amount, String status, int vouchers, int minutes, Integer offsetHours, String freeUntil,
            Integer giftHours) {
        boolean paid = "paid".equals(status);
        jdbc.update("""
                INSERT INTO parking_payments(id,project_id,session_id,customer_id,amount_cent,payment_intent_id,status,paid_at,grace_until,
                    receiver_entity_id,idempotency_key,voucher_count,credit_minutes,credit_offset_hours,free_until,gift_offset_hours)
                VALUES(?,?,?,?,?,?,?,CASE WHEN ? THEN now() END,CASE WHEN ? THEN now() END,'be_r',?,?,?,?,?::timestamptz,?)""", "ppay_" + tag + "_" + f.suffix, f.project,
                session, customer, amount, amount == 0 ? null : "pi_" + tag + f.suffix, status, paid, paid, tag + f.suffix, vouchers, minutes, offsetHours, freeUntil, giftHours);
    }

    private Set<String> closedList(String table, String constraint) {
        Matcher m = Pattern.compile("'([a-z_]+)'").matcher(jdbc.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname=? AND conrelid=?::regclass", String.class, constraint, table));
        Set<String> values = new TreeSet<>();
        while (m.find()) {
            values.add(m.group(1));
        }
        return values;
    }

    private void accepted(String what, Runnable write) {
        assertThatCode(() -> savepoint(write)).as(what).doesNotThrowAnyException();
    }

    private void rejected(String constraint, Runnable write) {
        assertThatThrownBy(() -> savepoint(write)).hasMessageContaining(constraint);
    }

    private void savepoint(Runnable write) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.executeWithoutResult(status -> write.run());
    }
}
