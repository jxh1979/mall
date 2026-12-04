package com.complex.platform.ticketing;

// 文件版本：V0.01

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1C-R1、E1-RF2：客人在第三方平台真正付款的时刻（追-71）。
 *
 * <p>只用于判一张单在不在追溯范围；不改 paid_at、不改费率锁定、不改售出月。没存的（以前的单、官方渠道、回流没带）按各类锁费率那一刻判
 * （追-70「看付款成功（费率就在那时锁）」、追-71「以前的单没存，仍按收到那天」）。四类票款追溯都按 {@link #SQL} 拼读，不各写各的。
 */
@Component
public class TicketCustomerPaidAt {

    /** 全系统唯一的「客人付款时间」取法：%1$s＝ticket_orders 别名，%2$s＝本类自己锁费率的那一刻。 */
    public static final String SQL = "COALESCE(%1$s.customer_paid_at, %2$s)";

    private final NamedParameterJdbcTemplate jdbc;

    public TicketCustomerPaidAt(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 比系统收到还晚的按收到那一刻存（对方时钟快几秒不该出错）；只写一次，重放不改。 */
    public void record(String orderId, Instant at) {
        jdbc.update("""
                UPDATE ticket_orders SET customer_paid_at = LEAST(CAST(:at AS timestamptz), paid_at)
                 WHERE id = :id AND customer_paid_at IS NULL
                """, new MapSqlParameterSource().addValue("id", orderId).addValue("at", Timestamp.from(at)));
    }
}
