package com.complex.platform.parking;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * 第 1185、1186 条（BSM:1435「停车时间从车辆入场到离场连续计算……从入场起每满 24 小时为一天，每天收费不超过封顶金额，与营业日无关」；BSM:1437 赠券按次、
 * 兑换与购买的券按时长）：免费 30 分、每小时 5 元、每天封顶 30 元。时刻都是北京时间，营业日 10:00 换日。
 */
class ParkingFeeCalculatorTests {

    /** 正好 30 分钟不收；多一分钟就从入场起算，不减免费的 30 分钟；不满一小时按一小时。 */
    @Test
    void exactlyTheFreeTimeIsFreeAndOneMoreMinuteChargesFromEntry() {
        assertThat(fee("14:00", "14:30")).isZero();
        assertThat(fee("14:00", "14:31")).isEqualTo(500);
        assertThat(fee("14:00", "15:10")).isEqualTo(1_000);
        assertThat(fee("14:00", "16:10")).isEqualTo(1_500);
        assertThat(fee("22:00", "+01:30")).as("跨零点").isEqualTo(2_000);
    }

    /** 跨 10 点换营业日不分开算。 */
    @Test
    void aStayAcrossTheBusinessDayIsOneDay() {
        assertThat(fee("20:00", "+14:00")).isEqualTo(3_000);
        assertThat(fee("08:30", "11:30")).isEqualTo(1_500);
    }

    /** 从入场起每满 24 小时为一天：满 24 小时前后各一分钟。 */
    @Test
    void theCapCountsEvery24HoursFromEntry() {
        assertThat(fee("20:00", "+19:59")).isEqualTo(3_000);
        assertThat(fee("20:00", "+20:00")).isEqualTo(3_000);
        assertThat(fee("20:00", "+20:01")).isEqualTo(3_500);
        assertThat(fee("20:00", "+22:10")).isEqualTo(4_500);
    }

    /** 时长券从入场起抵，扣完接着收，不再另给免费时长；封顶的天不因用券后移。 */
    @Test
    void creditMinutesCountFromEntryWithoutAnotherFreePeriod() {
        assertThat(quote("14:00", "17:20", null, 120)).isEqualTo(new ParkingFeeCalculator.Quote(2_000, 1_000, 2));
        assertThat(quote("14:00", "16:20", null, 120)).isEqualTo(new ParkingFeeCalculator.Quote(1_500, 500, 2));
        assertThat(quote("14:00", "16:00", null, 120).netFeeCent()).isZero();
        assertThat(quote("14:00", "14:20", null, 120)).as("没超过免费时长，没有可抵的").isEqualTo(new ParkingFeeCalculator.Quote(0, 0, 0));
        assertThat(quote("20:00", "+22:10", null, 120)).isEqualTo(new ParkingFeeCalculator.Quote(4_500, 4_500, 0));
    }

    /** 赠券从入场免到截止，截止之后正常收；时长券从截止那一刻接着抵。 */
    @Test
    void aGiftIsFreeUntilItsDeadlineAndTimedVouchersFollow() {
        assertThat(quote("19:00", "+01:00", "+19:00", 0)).isEqualTo(new ParkingFeeCalculator.Quote(3_000, 0, 6));
        assertThat(quote("19:00", "+19:00", "+19:00", 0)).isEqualTo(new ParkingFeeCalculator.Quote(3_000, 0, 6));
        assertThat(quote("19:00", "+19:01", "+19:00", 0)).isEqualTo(new ParkingFeeCalculator.Quote(3_500, 500, 6));
        assertThat(quote("19:00", "+20:30", "+19:00", 0)).isEqualTo(new ParkingFeeCalculator.Quote(4_000, 1_000, 6));
        assertThat(quote("19:00", "+20:30", "+19:00", 120)).isEqualTo(new ParkingFeeCalculator.Quote(4_000, 0, 8));
        assertThat(quote("12:00", "22:00", "21:00", 0)).isEqualTo(new ParkingFeeCalculator.Quote(3_000, 500, 5));
        assertThat(quote("12:00", "+08:00", "21:00", 0)).as("封顶，一分没少收").isEqualTo(new ParkingFeeCalculator.Quote(3_000, 3_000, 0));
    }

    /** 第十二批裁决补充第 11 条「按实际少收的钱算」：封顶下抵免前后同价＝一分没少收，不算抵掉；7 小时只少收 1 小时的钱按 1 小时。 */
    @Test
    void offsetHoursFollowActualShortfallUnderDailyCap() {
        assertThat(quote("14:00", "+00:00", null, 120)).isEqualTo(new ParkingFeeCalculator.Quote(3_000, 3_000, 0));
        assertThat(quote("14:00", "21:00", null, 120)).isEqualTo(new ParkingFeeCalculator.Quote(3_000, 2_500, 1));
        // 少收金额不足一小时费率按一小时；不超过抵免覆盖的计费小时差；没少收为 0。
        assertThat(ParkingFeeCalculator.offsetHours(300, 500, 2)).isEqualTo(1);
        assertThat(ParkingFeeCalculator.offsetHours(5000, 500, 2)).isEqualTo(2);
        assertThat(ParkingFeeCalculator.offsetHours(0, 500, 2)).isZero();
    }

    private static long fee(String entered, String until) {
        return quote(entered, until, null, 0).grossFeeCent();
    }

    private static ParkingFeeCalculator.Quote quote(String entered, String until, String freeUntil, int creditMinutes) {
        return ParkingFeeCalculator.quote(at(entered), at(until), 30, 500, 3_000, freeUntil == null ? null : at(freeUntil), creditMinutes);
    }

    /** 2026-10-21 的钟点，前面带「+」的是次日。 */
    private static Instant at(String clock) {
        boolean next = clock.startsWith("+");
        return LocalDateTime.parse((next ? "2026-10-22T" + clock.substring(1) : "2026-10-21T" + clock) + ":00").toInstant(ZoneOffset.ofHours(8));
    }
}
