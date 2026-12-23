package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** 第十八批第 868 条：超时取消整步失败时，后面的过期票作废照跑。 */
class TicketOrderExpiryJobTests {

    @Test
    void expiredEntitlementsStillProcessedWhenOrderExpiryFails() {
        Instant now = Instant.parse("2026-11-06T04:00:00Z");
        TicketingService service = mock(TicketingService.class);
        when(service.cancelExpiredUnpaidTicketOrders(any())).thenThrow(new IllegalStateException("查询超时"));

        assertThatCode(() -> new TicketOrderExpiryJob(service, Clock.fixed(now, ZoneOffset.UTC), 30).scheduledReleaseExpired())
                .doesNotThrowAnyException();

        verify(service).processExpiredPaidEntitlements(now);
    }
}
