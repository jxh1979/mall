package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 EI 段第 740 条（真库）。依据：BSM:1063「客人已到店但所选商品未达该台位最低消费、未能开台的，台位预留保持至最晚到店时间届满后顺延后台配置时长
 * （业务参数，按酒吧可配，出厂默认 1 小时，须同时配置上下限），届满仍未开台的按超时自动释放路径退出……已付定金按超时规则同样不退、予以没收；
 * 系统保留其到店记录，并单独记录「到店未达最低消费」原因。因爽约、超时取消或到店未达最低消费……员工代订的记一笔爽约到经手员工名下」。
 *
 * <p>时刻都由用例传入：最晚到店时间固定，超时作业逐笔入口按给定时刻判。不开测试事务：每笔释放照作业那样各自一个事务。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class BarReservationArrivalJdbcIntegrationTests {

    private static final Instant LATEST = Instant.parse("2031-03-08T13:00:00Z");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private BarRepository bars;
    @Autowired private BarEntryService entry;
    @Autowired private BarReservationArrivalService arrivals;
    @Autowired private BarArrivalReminderService reminders;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = Long.toString(System.nanoTime());
    private final String bar = "arh_bar_" + s;
    private final AtomicInteger seq = new AtomicInteger();

    @BeforeEach
    void seed() {
        String project = "arh_prj_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "到店顺延综合体" + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,'active',now(),now())", bar, "到店顺延酒吧" + s, project);
    }

    /** 740-R1①：顺延时长与上下限同填、值在闭区间内才能存；值低于下限被库内约束拒绝。 */
    @Test
    void extensionMinutesMustStayWithinTheConfiguredBounds() {
        assertThatCode(() -> extension(60, 30, 120)).doesNotThrowAnyException();
        assertThatThrownBy(() -> extension(20, 30, 120)).hasMessageContaining("chk_merchants_arrived_hold_extension_minutes");
    }

    /** 740-R1②：登记到店后订台再整行保存（改备注），到店时刻不丢。 */
    @Test
    void savingTheReservationAgainKeepsTheArrival() {
        String reservation = paidSelfBooking();
        arrive(reservation);
        bars.saveReservation(found(reservation).withRemark("客人要靠窗"));
        assertThat(found(reservation).remark()).isEqualTo("客人要靠窗");
        assertThat(found(reservation).arrivedAt()).isEqualTo(LATEST);
    }

    /** 740-R2⑦：正好在最晚到店时间到的算到店，晚 1 秒不算。 */
    @Test
    void arrivalCountsUpToTheLatestArrivalMoment() {
        String onTime = paidSelfBooking();
        assertThat(arrivals.markArrived(onTime, LATEST)).isTrue();
        assertThat(found(onTime).arrivedAt()).isEqualTo(LATEST);

        String late = paidSelfBooking();
        assertThat(arrivals.markArrived(late, LATEST.plusSeconds(1))).isFalse();
        assertThat(found(late).arrivedAt()).isNull();
    }

    /** 740-R2⑨（BSM:1597「最晚到店时间前提醒」）：人已到店的不再提醒，没到的照发。 */
    @Test
    void arrivedGuestsAreNotRemindedToArrive() {
        String arrived = paidSelfBooking();
        String waiting = paidSelfBooking();
        bars.saveReservationCustomerPhone(arrived, "13900000001");
        bars.saveReservationCustomerPhone(waiting, "13900000002");
        arrivals.markArrived(arrived, LATEST.minus(Duration.ofMinutes(20)));

        reminders.remindApproaching(LATEST.minus(Duration.ofMinutes(10)));

        assertThat(reminders(waiting)).isEqualTo(1);
        assertThat(reminders(arrived)).as("已到店").isZero();
    }

    /** 740-R3①：出厂顺延 1 小时——满 59 分钟不放，过 61 分钟按超时释放、没收定金，单独记「到店未达最低消费」并保留到店时刻。 */
    @Test
    void arrivedGuestKeepsTheTableForOneMoreHourThenForfeits() {
        String reservation = paidSelfBooking();
        arrive(reservation);

        assertThat(expire(reservation, 59)).isFalse();
        assertThat(found(reservation).holdStatus()).isEqualTo("held");
        assertThat(found(reservation).status()).isEqualTo("reserved");

        assertThat(expire(reservation, 61)).isTrue();
        BarReservationRecord released = found(reservation);
        assertThat(released.status()).isEqualTo("cancelled");
        assertThat(released.holdStatus()).isEqualTo("released");
        assertThat(released.depositSettlement()).isEqualTo("forfeited");
        assertThat(released.holdReleaseReason()).isEqualTo("arrived_min_spend_not_met");
        assertThat(released.arrivedAt()).isEqualTo(LATEST);
        assertThat(jdbc.queryForObject("SELECT metadata->>'hold_release_reason' FROM audit_events"
                + " WHERE event_name = 'bar.reservation_timeout_released' AND business_id = ?", String.class, reservation))
                .isEqualTo("arrived_min_spend_not_met");
    }

    /** 740-R3②：没到店的照旧，最晚到店时间一过就释放，不记释放原因。 */
    @Test
    void absentGuestLosesTheTableRightAfterTheLatestArrivalTime() {
        String reservation = paidSelfBooking();
        assertThat(expire(reservation, 1)).isTrue();
        assertThat(found(reservation).depositSettlement()).isEqualTo("forfeited");
        assertThat(found(reservation).holdReleaseReason()).isNull();
        assertThat(found(reservation).arrivedAt()).isNull();
    }

    /** 740-R3③：酒吧把顺延时长配成 30 分钟，满 29 分钟不放，过 31 分钟释放。 */
    @Test
    void theBarsOwnExtensionIsUsed() {
        extension(30, 10, 120);
        String reservation = paidSelfBooking();
        arrive(reservation);
        assertThat(expire(reservation, 29)).isFalse();
        assertThat(expire(reservation, 31)).isTrue();
        assertThat(found(reservation).holdReleaseReason()).isEqualTo("arrived_min_spend_not_met");
    }

    /** 740-R3④：员工代订没有定金，到店未开台届满同样释放并记一笔爽约到经手员工名下，没有可没收的定金。 */
    @Test
    void staffBookingRecordsANoShowWhenTheExtensionRunsOut() {
        String reservation = reservation("staff", "staff_waived", 0L);
        arrive(reservation);
        assertThat(expire(reservation, 59)).isFalse();
        assertThat(noShow(reservation)).isFalse();
        assertThat(expire(reservation, 61)).isTrue();
        assertThat(noShow(reservation)).isTrue();
        assertThat(found(reservation).depositSettlement()).isNull();
        assertThat(found(reservation).holdReleaseReason()).isEqualTo("arrived_min_spend_not_met");
    }

    // ---------- 夹具 ----------

    private void arrive(String reservation) {
        assertThat(arrivals.markArrived(reservation, LATEST)).as("前置：登记到店").isTrue();
    }

    /** 超时作业对单笔订台的处理（BarReservationTimeoutJob 逐笔一个事务），时刻＝最晚到店时间后 minutes 分钟。 */
    private boolean expire(String reservation, int minutes) {
        return Boolean.TRUE.equals(new TransactionTemplate(transactions)
                .execute(status -> entry.expireOverdue(reservation, LATEST.plus(Duration.ofMinutes(minutes)))));
    }

    private void extension(int value, int min, int max) {
        jdbc.update("UPDATE merchants SET arrived_hold_extension_minutes = ?, arrived_hold_extension_min_minutes = ?,"
                + " arrived_hold_extension_max_minutes = ? WHERE id = ?", value, min, max, bar);
    }

    /** 客人自助订台：200 元微信定金已付、占着台位。 */
    private String paidSelfBooking() {
        return reservation("miniapp", "paid", 20_000L);
    }

    private String reservation(String source, String depositStatus, long depositCent) {
        String id = "arh_res_" + s + "_" + seq.incrementAndGet();
        String table = "arh_tbl_" + s + "_" + seq.get();
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at) VALUES(?,?,?,?,'卡座','card_seat',4,4,68000,'CNY','active',now(),now())",
                table, bar, bar, "A" + table);
        jdbc.update("INSERT INTO bar_reservations(id,bar_id,merchant_id,table_id,reserved_at,guest_count,deposit_amount_cent,deposit_status,"
                + "deposit_channel,deposit_paid_at,order_source,sales_staff_id,status,created_at,updated_at,latest_arrival_at,hold_status)"
                + " VALUES(?,?,?,?,?,2,?,?,?,?,?,?,'reserved',now(),now(),?,'held')",
                id, bar, bar, table, Timestamp.from(LATEST.minus(Duration.ofHours(1))), depositCent, depositStatus,
                depositCent > 0 ? "wechat" : null, depositCent > 0 ? Timestamp.from(Instant.parse("2031-03-01T02:00:00Z")) : null,
                source, "staff".equals(source) ? "usr_arh_" + s : null, Timestamp.from(LATEST));
        return id;
    }

    private BarReservationRecord found(String reservation) {
        return bars.findReservationById(reservation).orElseThrow();
    }

    private boolean noShow(String reservation) {
        return jdbc.queryForObject("SELECT no_show_at IS NOT NULL FROM bar_reservations WHERE id = ?", Boolean.class, reservation);
    }

    private int reminders(String reservation) {
        return jdbc.queryForObject("SELECT count(*) FROM notification_send_log WHERE request_id = ?", Integer.class,
                "barres:arrival_reminder:" + reservation);
    }
}
