package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1101 条（ENUM:40「已关闭（超过支付时限系统自动关闭，无人工干预）」）：关单作业按后台时限关单并放回库存，正好满时限不关。
 * 固定时钟、订单放在 2020 年，不碰库里别的订单。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class TicketOrderExpiryJobJdbcIntegrationTests {

    private static final Instant NOW = Instant.parse("2020-03-01T04:00:00Z");

    @Autowired private TicketingService service;
    @Autowired private TicketPaymentLimitService limits;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String typeId = "tt_exp_" + s;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, stock_required, stock_quantity, sold_quantity,"
                + " created_at, updated_at) VALUES (?, '支付时限测试票', 'fixed', 'published', TRUE, 10, 3, now(), now())", typeId);
    }

    @Test
    void factoryLimitClosesOnlyOrdersPastFiveMinutesAndReturnsStock() {
        String within = orderPlacedSecondsAgo(4 * 60 + 59);
        String exact = orderPlacedSecondsAgo(5 * 60);
        String over = orderPlacedSecondsAgo(5 * 60 + 1);

        closeOverdue();

        assertThat(status(over)).isEqualTo("cancelled");
        assertThat(status(exact)).isEqualTo("created");
        assertThat(status(within)).isEqualTo("created");
        assertThat(sold()).isEqualTo(2);
    }

    /** 每轮读库里的最新时限，已经下的单也按最新的算。 */
    @Test
    void changedLimitAppliesToOrdersAlreadyPlaced() {
        String six = orderPlacedSecondsAgo(6 * 60);
        String eleven = orderPlacedSecondsAgo(11 * 60);
        jdbc.update("UPDATE ticket_qr_refresh_config SET payment_limit_minutes = 10 WHERE id = 'default'");

        closeOverdue();

        assertThat(status(eleven)).isEqualTo("cancelled");
        assertThat(status(six)).isEqualTo("created");
    }

    private void closeOverdue() {
        new TicketOrderExpiryJob(service, limits, Clock.fixed(NOW, ZoneOffset.UTC), true).closeOverdueUnpaidOrders();
    }

    private String orderPlacedSecondsAgo(int seconds) {
        String id = "ord_exp_" + s + "_" + seconds;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, 1, 'web', 5000, 'unpaid', 'not_issued', 'created', ?, now())",
                id, "NO" + s + seconds, typeId, Timestamp.from(NOW.minusSeconds(seconds)));
        return id;
    }

    private String status(String orderId) {
        return jdbc.queryForObject("SELECT status FROM ticket_orders WHERE id = ?", String.class, orderId);
    }

    private int sold() {
        return jdbc.queryForObject("SELECT sold_quantity FROM ticket_types WHERE id = ?", Integer.class, typeId);
    }
}
