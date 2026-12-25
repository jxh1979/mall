package com.complex.platform.finance;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.LocalZone;
import com.complex.platform.parking.ParkingCreditCostMonthlyJob;
import com.complex.platform.support.InternalPayDayFixtures;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 886 条 R10（规矩 100「城市项目公司的停车收入按退款冲减」；BSM:1437「购买券的款项归城市项目公司」；BSM:1063「只有实际退款成功才记为已退」；BSM:1761
 * 「跨月退款和调整在当期生成冲正」；JDQ2-02「自己付给自己两边都不计」）：停车抵免券的购买、退款与内部结算在「主体收入成本利润」里的落法。月份固定 2026-06、07，
 * 内部结算经真实月结作业挂账，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class ParkingVoucherEntityResultJdbcTests {

    private static final YearMonth JUNE = YearMonth.of(2026, 6);
    private static final YearMonth JULY = YearMonth.of(2026, 7);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityIncomeService incomes;
    @Autowired private EntityProfitService profits;
    @Autowired private ParkingCreditCostMonthlyJob job;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_pver_" + s;
    private final String customer = "cus_pver_" + s;
    private final String bar = "m_pver_" + s;
    private String city;
    private String barCo;
    private int seq;

    @BeforeEach
    void seed() {
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '停车券主体收入综合体', 'active', now(), now())",
                project);
        city = entity("city", "城市项目公司", "project_company");
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", city, project);
        barCo = entity("bar", "酒吧经营公司", "management_company");
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, contract_entity_id, created_at, updated_at)"
                + " VALUES (?, '停车券酒吧', 'bar', 'active', ?, ?, now(), now())", bar, project, barCo);
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())",
                customer, "enc:v1:" + customer);
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, status, transferable, created_at, updated_at)"
                + " VALUES (?, '停车抵免券', 'parking', 'parking_payment', 'none', 'active', FALSE, now(), now())", "vdef_pver_" + s);
        for (YearMonth month : new YearMonth[] {JUNE, JULY}) {
            jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                    "sb_pver_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
        }
    }

    /**
     * ①②⑥⑦：城市项目公司停车费＝缴费 20＋买券两张 10（六月退成一张减 5）＋月租 600＋赠券应收 20＋兑换券应付 20（元）；申请中的退款、没用于本次停车
     * 退回的缴费都不减；六月买、七月退成的减在七月。结算中心多一笔停车兑换券成本，别的公司没有。
     */
    @Test
    void parkingIncomeAndPointsCostFollowTheVoucherMoney() {
        String center = entity("center", "全国积分结算中心", "management_company");
        parkingPaid("paid", 2_000, JUNE);
        String unused = parkingPaid("refunding", 800, JUNE);
        refund(unused, 800, "success", at(JUNE, 21));
        order(JUNE);
        refund(order(JUNE), 500, "success", at(JUNE, 22));
        monthlyRent(60_000);
        used("parking_open_gift", null, 2_000);
        used("points_redemption", center, 2_000);
        job.run(Instant.now());

        assertThat(parking(city, JUNE)).isEqualTo(2_000L + 1_000L - 500L + 60_000L + 2_000L + 2_000L);
        assertThat(incomes.income(city, JUNE)).filteredOn(i -> "parking".equals(i.incomeType())).extracting(EntityIncomeService.IncomeItem::source)
                .containsExactly("停车费（停车缴费、停车系统自收、停车抵免券购买减退款、车位月租收款减退款、停车抵免券内部结算）");
        assertThat(pointsCost(center, JUNE)).isEqualTo(2_000L);
        assertThat(pointsCost(center, JULY)).isZero();
        assertThat(pointsCost(city, JUNE)).isZero();

        String late = order(JUNE);
        assertThat(parking(city, JUNE)).isEqualTo(67_000L);
        refund(late, 500, "processing", null);
        assertThat(parking(city, JUNE)).as("只申请没退成").isEqualTo(67_000L);
        jdbc.update("UPDATE finance_refunds SET status='success', succeeded_at=? WHERE target_id=?", at(JULY, 3), late);
        assertThat(parking(city, JUNE)).as("上月不改").isEqualTo(67_000L);
        assertThat(parking(city, JULY)).as("减在退成当月").isEqualTo(-500L);
    }

    /** ③：结算中心就是城市项目公司，用掉一张兑换券：停车费与积分兑换券成本都不增加。 */
    @Test
    void sameCompanyOnBothSidesCountsNothing() {
        parkingPaid("paid", 2_000, JUNE);
        used("points_redemption", city, 2_000);
        job.run(Instant.now());
        assertThat(jdbc.queryForObject("SELECT settled_at IS NOT NULL FROM parking_vouchers WHERE project_id=?", Boolean.class, project)).isTrue();
        assertThat(parking(city, JUNE)).isEqualTo(2_000L);
        assertThat(pointsCost(city, JUNE)).isZero();
    }

    private long parking(String entity, YearMonth month) {
        return incomes.income(entity, month).stream().filter(i -> "parking".equals(i.incomeType())).mapToLong(EntityIncomeService.IncomeItem::amountCent).sum();
    }

    private long pointsCost(String entity, YearMonth month) {
        return profits.profit(entity, month, month).costItems().stream().filter(c -> "points_voucher_settlement".equals(c.costType()))
                .mapToLong(EntityProfitService.CostItem::amountCent).sum();
    }

    private static Timestamp at(YearMonth month, int day) {
        return Timestamp.from(month.atDay(day).atTime(15, 0).atZone(LocalZone.ID).toInstant());
    }

    private String entity(String tag, String name, String role) {
        String id = "be_pver_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, name, role);
        return id;
    }

    private String session() {
        String id = "ps_pver_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO parking_sessions (id, project_id, vendor_session_ref, plate_no, entered_at, exited_at, status) VALUES (?, ?, ?, '粤A00001', ?, ?, 'exited')",
                id, project, id, at(JUNE, 20), at(JUNE, 20));
        return id;
    }

    /** 一笔停车缴费；refunding＝付成了但没用于本次停车。 */
    private String parkingPaid(String status, long cent, YearMonth month) {
        String id = "pp_pver_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO parking_payments (id, project_id, session_id, customer_id, amount_cent, payment_intent_id, status, paid_at, grace_until,"
                + " receiver_entity_id, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id, project, session(), customer, cent, "pi_" + id, status,
                "paid".equals(status) ? at(month, 20) : null, "paid".equals(status) ? at(month, 20) : null, city, id);
        return id;
    }

    /** 该月 10 日买成的一张停车抵免券（5 元），返回购买单编号。 */
    private String order(YearMonth month) {
        String id = "pvo_pver_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO parking_voucher_orders (id, project_id, customer_id, amount_cent, credit_minutes, payment_intent_id, receiver_entity_id, status,"
                + " paid_at, voucher_instance_id, idempotency_key) VALUES (?, ?, ?, 500, 120, ?, ?, 'paid', ?, ?, ?)", id, project, customer, "pi_" + id, city,
                at(month, 10), voucher("purchase", null, null), id);
        return id;
    }

    private void refund(String target, long cent, String status, Timestamp succeededAt) {
        String id = "rf_pver_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id, source_type,"
                + " requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, ?, 'wechat', 'original', '原路退回', ?, ?, 'parking_refund', 'usr_pver',"
                + " now(), now(), ?)", id, target, cent, status, project, succeededAt);
    }

    private void monthlyRent(long cent) {
        String id = "arap_pver_" + s;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent, unpaid_amount_cent,"
                + " currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id) VALUES (?, ?, 'receivable', ?,"
                + " 'contract_parking_monthly', ?, ?, ?, 0, 'CNY', DATE '2026-06-30', '2026-06', 'settled', now(), now(), ?, ?)", id, id, bar, id, cent, cent, bar, project);
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) VALUES (?, ?, ?, 'pos', ?, now())",
                "pay_" + id, id, cent, at(JUNE, 12));
    }

    private String voucher(String source, String payer, Long cent) {
        String id = "vi_pver_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, source_ref, status, issued_at, created_at, updated_at,"
                + " settlement_payer_entity_id, settlement_price_cent, settlement_catalog_entry_id, settlement_issue_date) VALUES (?, ?, ?, ?, ?, 'pver',"
                + " 'issued', now(), now(), now(), ?, ?, ?, ?)", id, "vdef_pver_" + s, customer, id, source, payer, cent, cent == null ? null : "ipc_pver",
                cent == null ? null : JUNE.atDay(1));
        jdbc.update("INSERT INTO parking_vouchers (voucher_instance_id, project_id, customer_id, credit_minutes) VALUES (?, ?, ?, 120)", id, project, customer);
        return id;
    }

    /** 六月用掉的一张券，车已出场：赠券抵 2 小时、内部结算额 cent；兑换券按整张锁定额 cent、出钱公司 payer。 */
    private void used(String source, String payer, long cent) {
        boolean gift = "parking_open_gift".equals(source);
        String id = voucher(source, payer, gift ? null : cent);
        jdbc.update("UPDATE voucher_instances SET status='redeemed', redeemed_at=? WHERE id=?", at(JUNE, 20), id);
        jdbc.update("UPDATE parking_vouchers SET used_session_id=?, used_at=?, offset_hours=2, receiver_entity_id=? WHERE voucher_instance_id=?", session(),
                at(JUNE, 20), city, id);
        if (gift) {
            jdbc.update("UPDATE parking_vouchers SET credit_minutes=NULL, bar_id=?, reservation_id=?, business_date=DATE '2026-06-20', entered_from=?, entered_until=?, bearer_entity_id=?,"
                    + " hour_price_cent=1000, price_entry_id='ipc_pver', settlement_cent=?, cost_month=DATE '2026-06-01' WHERE voucher_instance_id=?", bar, id,
                    at(JUNE, 20), at(JUNE, 21), barCo, cent, id);
        }
    }
}
