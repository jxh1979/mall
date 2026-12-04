package com.complex.platform.settlement;

// 文件版本：V0.01

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第十八批 DH 段第 395 条 E1C-R2～R4 测试夹具：在通路费追溯夹具（综合体、票种、商户、出票、核销、请求）上加第三方平台佣金版本与第三方平台订单。
 * 订单不走支付通路（通路费 0），佣金按指定版本在收到那一刻固化，同 RouteFeeShares#fixSalesChannelFee 写的那一行。
 */
final class SalesFeeRetroFixture {

    final RouteFeeRetroFixture f;
    final JdbcTemplate jdbc;
    private int seq;

    SalesFeeRetroFixture(RouteFeeRetroFixture f) {
        this.f = f;
        this.jdbc = f.jdbc;
    }

    /** 一版第三方平台佣金（fee_layer＝sales）：project 空＝全平台、channel 空＝其他第三方平台；fixed 非空＝每张固定额。 */
    String sales(String project, String channel, int bps, Long fixed, int versionNo, String status, LocalDate from) {
        String id = "cfc_sf395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, fixed_amount_cent, effective_from, status, is_draft,
                    fee_layer, version_no)
                VALUES (?, ?, ?, ?, ?, ?, ?, FALSE, 'sales', ?)""", id, project, channel, fixed == null ? bps : 0, fixed, from, status, versionNo);
        return id;
    }

    /** 本综合体一单已付清的第三方平台订单，收到时按 config 固化佣金。返回订单号。 */
    String order(Instant receivedAt, long amount, String channel, String config) {
        return order(f.project, receivedAt, amount, channel, config);
    }

    String order(String project, Instant receivedAt, long amount, String channel, String config) {
        String id = "o_sf395_" + (++seq) + "_" + f.s;
        Timestamp at = Timestamp.from(receivedAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id, paid_at)
                VALUES (?, ?, ?, 1, ?, ?, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)""",
                id, "SF" + seq + f.s, f.type, channel, amount, at, at, project, at);
        jdbc.update("""
                INSERT INTO ticket_order_channel_fees (order_id, project_id, sales_channel, sales_fee_config_id, sales_fee_bps,
                    sales_fixed_amount_cent, sales_fee_config_version, sales_fixed_at)
                SELECT ?, ?, ?, c.id, c.fee_bps, c.fixed_amount_cent, c.version_no, ? FROM channel_fee_configs c WHERE c.id = ?""",
                id, project, channel, at, config);
        return id;
    }

    /** 一张票（parts：商户 → 份额，同 RouteFeeRetroFixture#ticket）并出票（池快照走真实监听）。返回票号。 */
    String issued(String order, int people, int times, Map<String, Long> parts) {
        String ticket = f.ticket(order, people, times, parts);
        f.issue(order);
        return ticket;
    }

    /** 本申请佣金差额：目标类|目标 → 合计。 */
    Map<String, Long> deltas(String app) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT target_type, target_id, SUM(delta_cent) FROM ticket_retro_deltas WHERE application_id = ? AND component = 'sales_fee'"
                + " GROUP BY target_type, target_id", rs -> {
            out.put(rs.getString(1) + "|" + rs.getString(2), rs.getLong(3));
        }, app);
        return out;
    }

    /** 本申请某轮某票 ticket 行的 base_cent。 */
    long base(String app, int round, String ticket) {
        return jdbc.queryForObject("SELECT base_cent FROM ticket_retro_deltas WHERE application_id = ? AND round_no = ? AND component = 'sales_fee'"
                + " AND target_type = 'ticket' AND target_id = ?", Long.class, app, round, ticket);
    }

    long channelFee(String fact) {
        return jdbc.queryForObject("SELECT channel_fee_cent FROM settlement_transactions WHERE id = ?", Long.class, fact);
    }

    String expiredFact(String entitlement) {
        return jdbc.queryForObject("SELECT id FROM settlement_transactions WHERE entitlement_id = ? AND transaction_type = 'unverified_expired'",
                String.class, entitlement);
    }

    static String ent(String ticket, String merchant) {
        return "ent_" + ticket + "_" + merchant;
    }
}
