package com.complex.platform.parking;

// 文件版本：V0.02

import java.time.Instant;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * HP-P01 停车抵免券的内部结算（BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算」）：赠券只处理已结束月份，兑换券出场后逐张结。
 * 这里只做 @Scheduled 薄包装（同 FacilityAlarmEscalationJob 范式，默认关闭、prod 开启，每日一轮），业务规则在 {@link ParkingVoucherSettlement}。
 */
@Component
public class ParkingCreditCostMonthlyJob {

    private static final Logger log = LoggerFactory.getLogger(ParkingCreditCostMonthlyJob.class);

    private final ParkingVoucherSettlement settlement;
    private final boolean scheduledEnabled;

    public ParkingCreditCostMonthlyJob(ParkingVoucherSettlement settlement,
            @Value("${parking.credit-cost.scheduled.enabled:false}") boolean scheduledEnabled) {
        this.settlement = settlement;
        this.scheduledEnabled = scheduledEnabled;
    }

    @ConditionalOnProperty(name = "parking.credit-cost.scheduled.enabled", havingValue = "true")
    @Scheduled(cron = "${parking.credit-cost.scheduled.cron:0 30 4 * * *}", zone = "Asia/Shanghai")
    public void scheduledRun() {
        if (scheduledEnabled) {
            run(Instant.now());
        }
    }

    /** 返回本轮结算的笔数；每笔各自一个事务，没成的记日志，下一轮再试。 */
    public int run(Instant now) {
        for (String gift : settlement.giftsToFill(now)) {
            attempt(gift, () -> settlement.fill(gift));
        }
        int posted = 0;
        for (ParkingVoucherSettlement.MonthGroup g : settlement.dueMonths(now)) {
            posted += attempt(g, () -> {
                settlement.postMonth(g, now);
                return true;
            });
        }
        for (String voucher : settlement.dueRedeemed()) {
            posted += attempt(voucher, () -> settlement.settleRedeemed(voucher, now));
        }
        return posted;
    }

    private static int attempt(Object target, BooleanSupplier step) {
        try {
            if (step.getAsBoolean()) {
                return 1;
            }
            log.warn("parking voucher settlement skipped, bearer entity or hour price missing: {}", target);
        } catch (RuntimeException e) {
            log.warn("parking voucher settlement failed: {}", target, e);
        }
        return 0;
    }
}
