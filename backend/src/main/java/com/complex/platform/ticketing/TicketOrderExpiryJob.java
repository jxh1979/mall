package com.complex.platform.ticketing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 票务两条定时：① 超过支付时限没付款的订单自动关闭并放回库存（ENUM:40），时限是全平台后台参数，每轮读一次
 * （{@link TicketPaymentLimitService}）；② 到期、全未核销的权益作废（F-TXN-03，按权益 valid_to 实时判定）。
 * 业务逻辑在 {@link TicketingService}，此处只做薄包装；ticket.order.expiry.scheduled.enabled=true 才执行（prod 开）。
 */
@Component
public class TicketOrderExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(TicketOrderExpiryJob.class);

    private final TicketingService service;
    private final TicketPaymentLimitService limits;
    private final Clock clock;
    private final boolean scheduledEnabled;

    @Autowired
    public TicketOrderExpiryJob(TicketingService service, TicketPaymentLimitService limits,
                                @Value("${ticket.order.expiry.scheduled.enabled:false}") boolean scheduledEnabled) {
        this(service, limits, Clock.systemUTC(), scheduledEnabled);
    }

    TicketOrderExpiryJob(TicketingService service, TicketPaymentLimitService limits, Clock clock, boolean scheduledEnabled) {
        this.service = service;
        this.limits = limits;
        this.clock = clock;
        this.scheduledEnabled = scheduledEnabled;
    }

    @Scheduled(fixedDelayString = "${ticket.order.expiry.scheduled.fixed-delay-ms:60000}")
    public void closeOverdueUnpaidOrders() {
        if (!scheduledEnabled) {
            return;
        }
        try {
            service.cancelExpiredUnpaidTicketOrders(
                    Instant.now(clock).minus(Duration.ofMinutes(limits.current().limitMinutes())));
        } catch (RuntimeException failure) {
            log.warn("expired unpaid ticket orders not processed this round", failure);
        }
    }

    // 查询没有到期时间打头的索引，不跟关单一起改成一分钟一轮。
    @Scheduled(fixedDelay = 300_000)
    public void processExpiredEntitlements() {
        if (!scheduledEnabled) {
            return;
        }
        try {
            service.processExpiredPaidEntitlements(Instant.now(clock));
        } catch (RuntimeException failure) {
            log.warn("expired ticket entitlements not processed this round", failure);
        }
    }
}
