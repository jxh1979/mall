package com.complex.platform.parking;

// 文件版本：V0.03

import java.time.Duration;
import java.time.Instant;

/**
 * HP-P01 停车费试算（BSM:1435）：停车没超过免费时长不收费；超过的从入场时起全部收费、不减免费时长，不足一小时按一小时；从入场起每满 24 小时为一天，
 * 每天不超过每日封顶，与营业日无关。用了停车抵免券的（BSM:1437）从赠券的免费截止（没用赠券就从入场）再加时长券合计时长起收，封顶的天仍从入场时刻数。
 * 与下发给停车系统的是同一套规则；道闸出场计费以停车系统为准，差额进对账。
 */
public final class ParkingFeeCalculator {

    private ParkingFeeCalculator() {
    }

    /**
     * grossFeeCent 不扣抵免；netFeeCent 扣抵免后；offsetHours＝抵免实际抵掉的计费小时数：按实际少收的钱折回小时
     * （第十二批操作员裁决补充第 11 条，见 {@link #offsetHours}），免费时长内离场、封顶下抵免前后同价均为 0。
     */
    public record Quote(long grossFeeCent, long netFeeCent, long offsetHours) {}

    /** freeUntil：所用赠券的免费截止时刻，没用赠券为空；creditMinutes：所用时长券合计分钟。 */
    public static Quote quote(Instant enteredAt, Instant until, int freeMinutes, long hourlyRateCent, long dailyCapCent,
            Instant freeUntil, int creditMinutes) {
        if (!until.isAfter(enteredAt.plus(Duration.ofMinutes(freeMinutes)))) {
            return new Quote(0, 0, 0);
        }
        long[] gross = fee(enteredAt, enteredAt, until, hourlyRateCent, dailyCapCent);
        Instant billFrom = (freeUntil == null ? enteredAt : freeUntil).plus(Duration.ofMinutes(creditMinutes));
        long[] net = fee(enteredAt, billFrom, until, hourlyRateCent, dailyCapCent);
        return new Quote(gross[0], net[0], offsetHours(gross[0] - net[0], hourlyRateCent, gross[1] - net[1]));
    }

    /**
     * 第十二批操作员裁决补充第 11 条「按实际少收的钱算」：一分没少收为 0；少收了按少收金额折回的小时数（不足一小时按一小时），
     * 不超过抵免覆盖的计费小时数 maxHours。
     */
    public static long offsetHours(long shortfallCent, long hourlyRateCent, long maxHours) {
        return shortfallCent <= 0 ? 0 : Math.min((shortfallCent + hourlyRateCent - 1) / hourlyRateCent, maxHours);
    }

    /** 从 billFrom 收到 until，每日封顶的天从入场时刻数；返回 {金额, 计费小时数}。 */
    private static long[] fee(Instant enteredAt, Instant billFrom, Instant until, long hourlyRateCent, long dailyCapCent) {
        long cent = 0;
        long hours = 0;
        for (Instant start = billFrom; start.isBefore(until); ) {
            Instant dayEnd = enteredAt.plus(Duration.ofDays(Duration.between(enteredAt, start).toDays() + 1));
            Instant segmentEnd = dayEnd.isBefore(until) ? dayEnd : until;
            long seconds = Duration.between(start, segmentEnd).toSeconds();
            long segmentHours = (seconds + 3599) / 3600;
            hours += segmentHours;
            cent += Math.min(segmentHours * hourlyRateCent, dailyCapCent);
            start = segmentEnd;
        }
        return new long[] {cent, hours};
    }
}
