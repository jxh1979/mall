package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.common.crypto.BlindIndex;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 1216 条（规矩 120：没订台的客人开台，来源跟着门票走）：查这位客人最近一次入场用的票是从哪个销售渠道买的。只读。 */
@Component
public class TicketEntryChannelLookup {

    private final JdbcTemplate jdbc;
    private final BlindIndex blindIndex;

    public TicketEntryChannelLookup(JdbcTemplate jdbc, BlindIndex blindIndex) {
        this.jdbc = jdbc;
        this.blindIndex = blindIndex;
    }

    /**
     * since 及之后最近一次成功入场的票的 sales_channel。会员按人份持有人找（转赠的跟着实际持有人）；还没归到会员的订单出票时没有持有人，按购票手机号找。
     * 入场类型同 JdbcTicketingRepository.verifiedEntrySince；status='success' 自然排除已冲正的入场。
     */
    public Optional<String> latestSince(String customerId, String phone, Instant since) {
        return jdbc.queryForList("""
                SELECT o.sales_channel
                  FROM (SELECT parent_ticket_id, slot_index FROM ticket_slot_holders WHERE holder_customer_id = ?
                        UNION ALL
                        SELECT t.id, NULL FROM ticket_orders b JOIN ticket_instances t ON t.order_id = b.id
                         WHERE b.customer_id IS NULL AND b.buyer_phone_hash = ?) mine
                  JOIN issued_entitlements e ON e.parent_ticket_id = mine.parent_ticket_id
                       AND (mine.slot_index IS NULL OR e.slot_index = mine.slot_index)
                  JOIN ticket_verifications v ON v.entitlement_id = e.id
                  JOIN ticket_orders o ON o.id = e.order_id
                 WHERE (e.entitlement_type IN ('ticket', 'entry', 'admission') OR e.entitlement_type LIKE 'amusement%')
                   AND v.status = 'success' AND v.created_at >= ?
                 ORDER BY v.created_at DESC LIMIT 1
                """, String.class, customerId, blindIndex.hash(phone), Timestamp.from(since)).stream().findFirst();
    }
}
