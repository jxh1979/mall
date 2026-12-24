package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

/** 第 868 条：关单与过期票作废各自兜错，一条失败另一条照跑；第 1101 条：拆成两条定时，时限每轮读后台的。 */
class TicketOrderExpiryJobTests {

    private static final Instant NOW = Instant.parse("2026-11-06T04:00:00Z");

    private final TicketingService service = mock(TicketingService.class);
    private final TicketPaymentLimitService limits = mock(TicketPaymentLimitService.class);
    private final TicketOrderExpiryJob job = new TicketOrderExpiryJob(service, limits, Clock.fixed(NOW, ZoneOffset.UTC), true);

    @Test
    void closingUsesTheLimitConfiguredNow() {
        when(limits.current()).thenReturn(new TicketPaymentLimitService.PaymentLimit(10, 1, 30));
        job.closeOverdueUnpaidOrders();
        verify(service).cancelExpiredUnpaidTicketOrders(NOW.minusSeconds(600));
    }

    @Test
    void eachTaskSurvivesTheOthersFailure() {
        when(limits.current()).thenReturn(new TicketPaymentLimitService.PaymentLimit(5, 1, 30));
        when(service.cancelExpiredUnpaidTicketOrders(any())).thenThrow(new IllegalStateException("查询超时"));
        when(service.processExpiredPaidEntitlements(any())).thenThrow(new IllegalStateException("查询超时"));

        assertThatCode(job::closeOverdueUnpaidOrders).doesNotThrowAnyException();
        assertThatCode(job::processExpiredEntitlements).doesNotThrowAnyException();

        verify(service).cancelExpiredUnpaidTicketOrders(NOW.minusSeconds(300));
        verify(service).processExpiredPaidEntitlements(NOW);
    }

    /** 读不出时限的那一轮不关单，等下一轮。 */
    @Test
    void unreadableLimitSkipsTheRound() {
        when(limits.current()).thenThrow(new IllegalStateException("查询超时"));
        assertThatCode(job::closeOverdueUnpaidOrders).doesNotThrowAnyException();
        verify(service, never()).cancelExpiredUnpaidTicketOrders(any());
    }

    @Test
    void switchedOffJobDoesNothing() {
        TicketOrderExpiryJob off = new TicketOrderExpiryJob(service, limits, Clock.fixed(NOW, ZoneOffset.UTC), false);
        off.closeOverdueUnpaidOrders();
        off.processExpiredEntitlements();
        verify(service, never()).cancelExpiredUnpaidTicketOrders(any());
        verify(service, never()).processExpiredPaidEntitlements(any());
    }

    /** 关单一分钟一轮，过期权益仍五分钟一轮。 */
    @Test
    void closingRunsEveryMinuteAndEntitlementExpiryEveryFiveMinutes() {
        Map<String, String> intervals = Arrays.stream(TicketOrderExpiryJob.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Scheduled.class))
                .collect(Collectors.toMap(method -> method.getName(), method -> {
                    Scheduled at = method.getAnnotation(Scheduled.class);
                    return at.fixedDelayString().isEmpty() ? String.valueOf(at.fixedDelay()) : at.fixedDelayString();
                }));
        assertThat(intervals).isEqualTo(Map.of(
                "closeOverdueUnpaidOrders", "${ticket.order.expiry.scheduled.fixed-delay-ms:60000}",
                "processExpiredEntitlements", "300000"));
    }
}
