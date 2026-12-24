package com.complex.platform.analytics;

// 文件版本：V0.05

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.BusinessDayResolver;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * HP-P01 R10 真库：BSM「停车场」章「连接经营看板，车位使用率、日周转次数、停车收入、抵免占比、平均停留时长与车位出租率并列为地产指标」；
 * BSM「出租」条「车位出租率单独列（月租和员工车位占用计入）」。第十二批操作员裁决补充第 5 条（月租按合同已租车位个数；员工按已登记且在职的员工车辆数，
 * 一辆算一个车位）、第 6 条（抵免占比＝当日用了停车抵免券的临停离场车次 ÷ 当日临停离场车次）、第 7 条（停车收入＝临停停车费实收＋当期车位月租账单金额）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class ParkingDashboardJdbcIntegrationTests {

    @Autowired private JdbcAnalyticsRepository repository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private ParkingMetricDetails details;

    private static final LocalDate DUE = LocalDate.of(2026, 10, 15);

    private final String s = UUID.randomUUID().toString().substring(0, 8);
    private final String project = "pkd_prj_" + s;
    private LocalDate day;
    private Instant start;

    @BeforeEach
    void seed() {
        day = LocalDate.of(2026, 9, 1);
        start = businessDays.start(null, null, day);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','停车看板回归','active',now(),now())",
                project);
    }

    @Test
    void parkingDayFactsFromSessionsSnapshotsPaymentsAndMonthlyBills() {
        // 车位占用：两次回传 40/100、60/100 → 使用率 100/200；最近一次回传车位 100。
        snapshot(1, 100, 40);
        snapshot(2, 100, 60);
        // 当日入场 3 车次；当日离场 4 车次（临停 3、员工 1），其中临停 1 车次用了停车抵免券（用两张也只算一车次，退回未用的不算）；停留 60＋120＋30＋180 分钟。
        String credited = session("a", "temporary", start.plus(Duration.ofHours(1)), 60);
        String other = session("b", "temporary", start.plus(Duration.ofHours(2)), 120);
        String staff = session("c", "staff", start.plus(Duration.ofHours(3)), 30);
        session("d", "temporary", start.minus(Duration.ofHours(1)), 180);
        usedCredit(credited);
        // 临停停车费实收：平台收 500 分、停车系统自收 300 分（平台收款的回报不重复计）；
        // 员工车辆折扣缴费（平台收 200 分、停车系统自收 100 分）不是临停，不计入（第 7 条「临停停车费实收」）。
        platformPayment("ppay_pkd_" + s, credited, 500);
        platformPayment("ppay_pkd_staff_" + s, staff, 200);
        vendorPayment("v1", 300, other, null);
        vendorPayment("v2", 500, credited, "ppay_pkd_" + s);
        vendorPayment("v3", 100, staff, null);
        // 停车系统自收但回报没带停车记录号（session_ref 选填）的 70 分：实收停车费，按临停计入。
        vendorPayment("v4", 70, null, null);
        // 9 月账期车位月租 200 元，10 月 15 日付账（第 817 条：账期首日计入，付账日不再计）。
        monthlyBill(20_000);

        AnalyticsRecords.ParkingDayFacts facts = repository.parkingDayFacts(day).get(project);
        assertThat(facts).isNotNull();
        assertThat(facts.snapshotOccupied()).isEqualTo(100);
        assertThat(facts.snapshotSpaces()).isEqualTo(200);
        assertThat(facts.latestSpaces()).isEqualTo(100);
        assertThat(facts.entries()).isEqualTo(3);
        assertThat(facts.exits()).isEqualTo(4);
        assertThat(facts.temporaryExits()).isEqualTo(3);
        assertThat(facts.creditExits()).isEqualTo(1);
        assertThat(facts.stayMinutes()).isEqualTo(390);
        assertThat(facts.revenueCent()).isEqualTo(800 + 70 + 20_000);
        assertThat(repository.parkingDayFacts(DUE)).doesNotContainKey(project);
    }

    /**
     * 第十八批 EO 段第 584 条 584-R1（BSM:1840「总控上每一张汇总卡片都能点开看明细——卡片上的数字就是它下面明细的合计」）：五项明细的分子、分母与看板事实同数、
     * 行数对得上；停留逐辆取整后相加；停车收入的区间合计＝逐日之和，以后账期的车位月租不提前算、作废的账期不列；当日没有停车数据的综合体不进周转次数的分母。
     */
    @Test
    void parkingMetricDetailsAddUpToTheCards() {
        snapshot(1, 100, 40);
        snapshot(2, 100, 60);
        String credited = session("a", "temporary", start.plus(Duration.ofHours(1)), 60);
        String other = session("b", "temporary", start.plus(Duration.ofHours(2)), 120);
        String staff = session("c", "staff", start.plus(Duration.ofHours(3)), 30);
        for (String tag : java.util.List.of("e", "f")) {
            jdbc.update("UPDATE parking_sessions SET exited_at = entered_at + interval '1824 seconds' WHERE id = ?",
                    session(tag, "temporary", start.plus(Duration.ofHours(5)), 30));
        }
        usedCredit(credited);
        platformPayment("ppay_pkd_" + s, credited, 500);
        platformPayment("ppay_pkd_staff_" + s, staff, 200);
        vendorPayment("v1", 300, other, null);
        vendorPayment("v2", 500, credited, "ppay_pkd_" + s);
        vendorPayment("v3", 100, staff, null);
        vendorPayment("v4", 70, null, null);
        monthlyBill(20_000);
        LocalDate today = businessDays.businessDate(project, null, Instant.now());
        monthlyPlan("2026-10", 6_600, true);
        monthlyPlan(today.plusMonths(1).toString().substring(0, 7), 9_900, false);
        String quiet = "pkd_quiet_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','停车看板当日无数据','active',now(),now())", quiet);
        jdbc.update("INSERT INTO parking_occupancy_snapshots(project_id,reported_at,total_spaces,occupied_total) VALUES(?,?,500,1)", quiet,
                ts(start.minus(Duration.ofHours(30))));

        AnalyticsRecords.ParkingDayFacts facts = repository.parkingDayFacts(day).get(project);
        assertThat(facts.stayMinutes()).as("两辆各停 30.4 分钟，逐辆取整").isEqualTo(60 + 120 + 30 + 30 + 30);
        ratio("parking.utilization_rate", facts.snapshotOccupied(), 2, facts.snapshotSpaces(), 2, "0.5");
        ratio("parking.daily_turnover", facts.entries(), 5, facts.latestSpaces(), 1, "0.05");
        ratio("parking.credit_share", facts.creditExits(), 1, facts.temporaryExits(), 4, "0.25");
        ratio("parking.avg_stay_minutes", facts.stayMinutes(), 5, facts.exits(), 5, "54");
        assertThat(details.detail("parking.avg_stay_minutes", false, day, day, Instant.now(), project, java.util.List.of(project), 50, 0).rows().rows()
                .stream().mapToLong(row -> ((Number) row.get("stayMinutes")).longValue()).sum()).isEqualTo(facts.stayMinutes());

        ParkingMetricDetails.Detail revenue = detail("parking.revenue", false, day, day);
        assertThat(revenue.summary()).isEqualByComparingTo(String.valueOf(facts.revenueCent())).isEqualByComparingTo("20870");
        assertThat(revenue.rows().rows()).extracting(row -> row.get("source") + "|" + row.get("subject") + "|" + row.get("amountCent"))
                .containsExactlyInAnyOrder("平台收的临停费|粤PA|500", "停车系统自收的临停费|粤PB|300", "停车系统自收的临停费|null|70", "车位月租|null|20000");
        ParkingMetricDetails.Detail month = detail("parking.revenue", false, day.minusDays(1), today.plusDays(40));
        assertThat(month.rows().rows()).hasSize(4);
        assertThat(month.summary()).isEqualByComparingTo(String.valueOf(java.util.stream.Stream.of(day.minusDays(1), day, day.plusDays(1), LocalDate.of(2026, 10, 1))
                .map(date -> repository.parkingDayFacts(date).get(project)).filter(java.util.Objects::nonNull)
                .mapToLong(AnalyticsRecords.ParkingDayFacts::revenueCent).sum())).isEqualByComparingTo("20870");
        assertThat(month.note()).isEqualTo("停车收入统计到 " + today);

        ParkingMetricDetails.Detail none = detail("parking.credit_share", false, day.minusDays(9), day.minusDays(9));
        assertThat(none.summary()).isNull();
        assertThat(none.note()).isEqualTo("所选日期没有临停离场车次，算不出这个数");
    }

    private ParkingMetricDetails.Detail detail(String metric, boolean denominator, LocalDate from, LocalDate to) {
        return details.detail(metric, denominator, from, to, Instant.now(), project, java.util.List.of(project, "pkd_quiet_" + s), 50, 0);
    }

    private void ratio(String metric, long numerator, int numeratorRows, long denominator, int denominatorRows, String value) {
        ParkingMetricDetails.Detail top = detail(metric, false, day, day);
        assertThat(top.numerator()).as(metric).isEqualByComparingTo(String.valueOf(numerator));
        assertThat(top.denominator()).as(metric).isEqualByComparingTo(String.valueOf(denominator));
        assertThat(top.summary()).as(metric).isEqualByComparingTo(value);
        assertThat(top.rows().rows()).as(metric).hasSize(numeratorRows);
        assertThat(detail(metric, true, day, day).rows().rows()).as(metric).hasSize(denominatorRows);
    }

    /** 裁决补充第 7 条括注「车位月租照旧是合同账单，不改其收入归集」；ENUM L256 车位月租与固定租金、物业费、能源费并列：车位月租按账期首日计入合同租金。 */
    @Test
    void parkingMonthlyBillCountsAsContractRent() {
        java.math.BigDecimal before = repository.sumContractRentReceivableByMerchant(day, "platform")
                .getOrDefault("mch_pkd", java.math.BigDecimal.ZERO);
        monthlyBill(20_000);
        java.math.BigDecimal after = repository.sumContractRentReceivableByMerchant(day, "platform")
                .getOrDefault("mch_pkd", java.math.BigDecimal.ZERO);
        assertThat(after.subtract(before)).isEqualByComparingTo("20000");
        assertThat(repository.sumContractRentReceivableByMerchant(DUE, "platform")).doesNotContainKey("mch_pkd");
    }

    /**
     * 车位出租率：分子＝合同已租车位个数＋已登记且在职的员工车辆数，分母＝车位个数（不可租除外）；按个数计、不按面积。
     * 第十八批 EO 段第 589 条 589-R1（BSM:1438「月租和员工车位占用计入车位出租率」；PGM:581「停岗、离职在人事流程批准并到生效时点后，立即撤销其
     * 员工业务权限」；ENUM:240 员工状态）：账号还启用、已停岗或已离职的员工的车不计；试岗的计；没有人员档案的启用账号照旧计。
     */
    @Test
    void parkingRentalCountsLetSpacesAndActiveStaffVehicles() {
        LocalDate asOf = LocalDate.now(com.complex.platform.common.LocalZone.ID);
        AnalyticsRecords.OccupancyAreas baseline = repository.occupancyAreas(asOf);
        space("pk_let", "35");
        space("pk_free", "12");
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date, lifecycle_status, created_at, updated_at)
                VALUES (?, 'mch_pkd', 'subj_pkd', 'subj_pkd', ?, ?, 'effective', now(), now())""", "ct_pkd_" + s, asOf.minusDays(5), asOf.plusDays(30));
        jdbc.update("INSERT INTO contract_spaces (contract_id, space_id) VALUES (?, ?)", "ct_pkd_" + s, "sp_pkd_pk_let_" + s);
        staffVehicle("on", "active", "active");
        staffVehicle("left", "active", "inactive");
        staffVehicle("revoked", "revoked", "active");
        for (String employment : java.util.List.of("trial", "suspended", "departed")) {
            staffVehicle(employment, "active", "active");
            jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,employment_status,created_at,updated_at)"
                    + " VALUES(?,?,?,'车位员工','approved','active',?,now(),now())", "sf_pkd_" + employment + "_" + s, project,
                    "pkd_u_" + employment + "_" + s, employment);
        }

        AnalyticsRecords.OccupancyAreas areas = repository.occupancyAreas(asOf);
        assertThat(areas.parkingSpaces().subtract(baseline.parkingSpaces())).isEqualByComparingTo("2");
        assertThat(areas.parkingRentedSpaces().subtract(baseline.parkingRentedSpaces())).isEqualByComparingTo("3");
    }

    private void snapshot(int hour, int total, int occupied) {
        jdbc.update("INSERT INTO parking_occupancy_snapshots(project_id,reported_at,total_spaces,occupied_total) VALUES(?,?,?,?)",
                project, ts(start.plus(Duration.ofHours(hour))), total, occupied);
    }

    /** 离场时点在当日营业窗口内。 */
    private String session(String tag, String kind, Instant entered, int stayMinutes) {
        String id = "ps_pkd_" + tag + "_" + s;
        Instant exited = entered.plus(Duration.ofMinutes(stayMinutes));
        jdbc.update("""
                INSERT INTO parking_sessions(id,project_id,vendor_session_ref,plate_no,vehicle_kind,entered_at,exited_at,status)
                VALUES(?,?,?,?,?,?,?,'exited')""", id, project, "ref_" + tag, "粤P" + tag.toUpperCase(), kind, ts(entered), ts(exited));
        return id;
    }

    /** 886-R11④：退款中的缴费单、客人买停车抵免券的钱都不进停车收入。 */
    @Test
    void refundingPaymentsAndVoucherPurchasesStayOutOfParkingRevenue() {
        String stay = session("a", "temporary", start.plus(Duration.ofHours(1)), 60);
        usedCredit(stay);
        platformPayment("ppay_pkd_" + s, stay, 500);
        platformPayment("ppay_pkd_back_" + s, stay, 900);
        jdbc.update("UPDATE parking_payments SET status='refunding', paid_at=NULL, grace_until=NULL WHERE id=?", "ppay_pkd_back_" + s);
        jdbc.update("""
                INSERT INTO parking_voucher_orders(id,project_id,customer_id,amount_cent,credit_minutes,payment_intent_id,receiver_entity_id,status,paid_at,
                    voucher_instance_id,idempotency_key) VALUES(?,?,?,700,120,?,'be_pkd','paid',?,?,?)""", "pvo_pkd_" + s, project, "pkd_cus_" + s,
                "pi_pvo_" + s, ts(start.plus(Duration.ofHours(2))), "vi_pkd_3_" + s, "pvo_" + s);
        assertThat(repository.parkingDayFacts(day).get(project).revenueCent()).isEqualTo(500);
    }

    /** 该车次用了两张停车抵免券，客人另有一张没用。 */
    private void usedCredit(String session) {
        String customer = "pkd_cus_" + s;
        jdbc.update("INSERT INTO customers(id,phone,masked_phone,status,created_at,updated_at) VALUES(?,?,'***','active',now(),now())",
                customer, "enc:v1:" + customer);
        String definition = "vdef_pkd_" + s;
        jdbc.update("""
                INSERT INTO voucher_definitions(id,name,voucher_kind,redeem_method,settlement_mode,status,transferable,created_at,updated_at)
                VALUES(?,'停车抵免券（停车看板回归，抵 120 分钟）','parking','parking_payment','none','active',FALSE,now(),now())""", definition);
        for (int i = 1; i <= 3; i++) {
            boolean used = i < 3;
            String voucher = "vi_pkd_" + i + "_" + s;
            jdbc.update("""
                    INSERT INTO voucher_instances(id,definition_id,customer_id,code,source_type,source_ref,status,issued_at,redeemed_at,created_at,updated_at)
                    VALUES(?,?,?,?,'purchase','pkd',?,now(),?,now(),now())""", voucher, definition, customer, "VC" + voucher, used ? "redeemed" : "issued",
                    used ? ts(start.plus(Duration.ofHours(2))) : null);
            jdbc.update("INSERT INTO parking_vouchers(voucher_instance_id,project_id,customer_id,credit_minutes,used_session_id,used_at,offset_hours)"
                    + " VALUES(?,?,?,120,?,?,?)", voucher, project, customer, used ? session : null,
                    used ? ts(start.plus(Duration.ofHours(2))) : null, used ? 1 : null);
        }
    }

    private void platformPayment(String id, String session, long amount) {
        jdbc.update("""
                INSERT INTO parking_payments(id,project_id,session_id,customer_id,amount_cent,payment_intent_id,status,paid_at,grace_until,
                    receiver_entity_id,idempotency_key) VALUES(?,?,?,?,?,?,'paid',?,?,'be_pkd',?)""",
                id, project, session, "pkd_cus_" + s, amount, "pi_" + id, ts(start.plus(Duration.ofHours(2))), ts(start.plus(Duration.ofHours(3))),
                "idem_" + id);
    }

    private void vendorPayment(String tag, long amount, String session, String platformPayment) {
        jdbc.update("""
                INSERT INTO parking_vendor_payments(id,project_id,vendor_payment_ref,session_id,amount_cent,paid_at,platform_payment_id)
                VALUES(?,?,?,?,?,?,?)""", "pvp_pkd_" + tag + "_" + s, project, "vp_" + tag, session, amount, ts(start.plus(Duration.ofHours(4))),
                platformPayment);
    }

    private void monthlyBill(long amount) {
        String contract = "ct_pkm_" + s;
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date, lifecycle_status, created_at, updated_at)
                VALUES (?, 'mch_pkd', 'subj_pkd', 'subj_pkd', ?, ?, 'effective', now(), now())""", contract, day.minusDays(10), day.plusDays(300));
        String item = "arap_pkm_" + s;
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,unpaid_amount_cent,
                    currency,due_date,accounting_period,status,created_at,updated_at,merchant_id)
                VALUES(?,?,'receivable','mch_pkd','contract_parking_monthly',?,?,0,?,'CNY',?,?,'pending_collection',now(),now(),'mch_pkd')""",
                item, "PARKING_MONTHLY-" + s, contract + "|2026-09", amount, amount, DUE, "2026-09");
        jdbc.update("""
                INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,amount_cent,ar_ap_item_id,created_at,planned_at,billed_at,fee_type)
                VALUES(?,?,'mch_pkd',?,'2026-09',?,?,now(),now(),now(),'parking_monthly')""", "crb_pkm_" + s, contract, project, amount, item);
    }

    /** 还没出账的车位月租计划。 */
    private void monthlyPlan(String period, long amount, boolean voided) {
        jdbc.update("""
                INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,amount_cent,created_at,planned_at,fee_type,voided_at,void_reason)
                VALUES(?,?,'mch_pkd',?,?,?,now(),now(),'parking_monthly',CASE WHEN ? THEN now() END,CASE WHEN ? THEN '退租办结' END)""",
                "crb_pkp_" + period + s, "ct_pkm_" + s, project, period, amount, voided, voided);
    }

    private void space(String tag, String area) {
        jdbc.update("""
                INSERT INTO spaces (id, project_id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, created_at, updated_at)
                VALUES (?, ?, ?, 'parking', 'B1', ?, '[]'::jsonb, 'active', now(), now())""",
                "sp_pkd_" + tag + "_" + s, project, tag, new java.math.BigDecimal(area));
    }

    private void staffVehicle(String tag, String status, String userStatus) {
        String user = "pkd_u_" + tag + "_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,?,now())",
                user, user, project, userStatus);
        jdbc.update("""
                INSERT INTO parking_staff_vehicles(id,project_id,user_id,plate_no,status,registered_by) VALUES(?,?,?,?,?,'pkd_admin')""",
                "psv_pkd_" + tag + "_" + s, project, user, "粤S" + tag.toUpperCase(), status);
    }

    private static Timestamp ts(Instant at) {
        return Timestamp.from(at);
    }
}
