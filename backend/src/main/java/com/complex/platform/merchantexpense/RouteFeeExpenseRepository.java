package com.complex.platform.merchantexpense;

// 文件版本：V0.02

import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.finance.ArApRouteFeeSources;
import com.complex.platform.finance.PaymentConfirmationService;
import com.complex.platform.settlement.ConfigVersionAt;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 FY 段 511-R1、511-R2、511-R6：酒吧收款的通路费挂进费用台账（BSM:749「通路费由收款的一方承担，计入其成本，计算净利润与分红时扣除」）。
 * 应收应付上的收款取 {@link ArApRouteFeeSources} 里归本店的，与公司渠道费同一段，不会两边都记。
 *
 * <p>按「每店、每月、每版费率」由来源单据现状算应记额，减去台账里已自动记过的，差额记一行：归集先后、反结、作废、重跑都得到同一个合计。
 * 费率取收款那一刻生效的（BSM:521「已发生的业务一律按当时生效的版本计算」）；退款在付清那月按原收款费率冲回。已关账月份的差额
 * 补在后面第一个没关账的月（BSM:1761「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）。</p>
 */
@Repository
public class RouteFeeExpenseRepository {

    /**
     * 没冲正的结账收款。客人扫码点单的流水由系统落为聚合支付、没有收银员，真实通路在点单的付款意向上：按订单对，
     * 不按流水编号对（作废、反结后的留存流水换了编号）。
     */
    private static final String SETTLEMENTS = """
            SELECT s.id, s.bill_id, s.settlement_amount_cent cent, s.settled_at paid_at, s.settle_channel = 'stored_value' card,
                   COALESCE(CASE WHEN s.cashier_staff_id IS NULL THEN
                       (SELECT p.channel FROM bar_scan_order_payments o JOIN finance_payment_intents p ON p.id = o.payment_intent_id
                         WHERE o.bar_order_id = b.order_id AND o.status = 'paid' LIMIT 1) END, s.settle_channel) channel
              FROM bar_bill_settlements s JOIN bar_bills b ON b.id = s.bill_id
             WHERE b.merchant_id = :bar AND NOT s.reversed
            """;

    /**
     * 本期的收款（sign 1）与定金实际退回、挂账回款原路退款、服务点单取消后退成（sign −1），手续费算法同 {@link ArApRouteFeeSources#ROWS}。
     * 账单退款另走 {@link #REFUNDS}，通用卡另走 {@link #CARD}。
     */
    private static final String MOVEMENTS = """
            SELECT f.id cfg, x.channel, f.fee_bps, x.sign, x.low_cent, x.high_cent FROM (
                SELECT s.channel, s.paid_at, s.paid_at counted_at, 1 sign, 0::bigint low_cent, s.cent high_cent FROM (""" + SETTLEMENTS + """
                    ) s WHERE NOT s.card
                UNION ALL
                SELECT deposit_channel, deposit_paid_at, deposit_paid_at, 1, 0, deposit_amount_cent FROM bar_reservations
                 WHERE merchant_id = :bar AND deposit_paid_at IS NOT NULL
                UNION ALL
                SELECT deposit_channel, deposit_paid_at, deposit_settled_at, -1, 0, deposit_amount_cent FROM bar_reservations
                 WHERE merchant_id = :bar AND deposit_paid_at IS NOT NULL AND deposit_settlement IN ('refunded', 'refunded_on_threshold')
                UNION ALL
                SELECT channel, paid_at, counted_at, sign, low_cent, high_cent FROM (""" + ArApRouteFeeSources.ROWS + """
                    ) a WHERE a.bar_id = :bar
                UNION ALL
                SELECT shortage_repay_method, resolved_at, resolved_at, 1, 0, shortage_repaid_cent FROM bar_shifts
                 WHERE bar_id = :bar AND shortage_repaid_cent > 0
                UNION ALL
                SELECT 'aggregate_pay', paid_at, paid_at, 1, 0, price_cent FROM service_orders WHERE bar_id = :bar AND paid_at IS NOT NULL
                UNION ALL
                SELECT 'aggregate_pay', o.paid_at, r.succeeded_at, -1, 0, r.refund_amount_cent
                  FROM finance_refunds r JOIN service_orders o ON o.id = r.target_id
                 WHERE r.source_type = 'service_order' AND r.status = 'success' AND o.bar_id = :bar) x
              JOIN LATERAL (""" + ConfigVersionAt.routeFeeAt(":project", "x.channel", "x.paid_at") + """
              ) f ON TRUE
             WHERE x.counted_at >= :from AND x.counted_at < :to
            """;

    /**
     * 通用卡付账单：手续费取充值那批固化的（ENUM:86「扣除该笔消费所对应的通路费后与该商户结算」），退款回卡与撤回取恢复记录上的冲减额。对账单的办法同
     * settlement.GeneralCardConsumptionSettlement，结账流水反结冲正了也不过滤（回卡另有恢复记录）。
     */
    private static final String CARD = """
            WITH paid AS (
                SELECT t.id, t.created_at
                  FROM customer_stored_value_transactions t
                  JOIN customer_stored_value_accounts a ON a.id = t.account_id AND a.merchant_id IS NULL
                  JOIN bar_bill_settlements s ON left(t.idempotency_key, 6) = 'barsv_' AND s.id = 'settle_' || substr(t.idempotency_key, 7)
                       AND s.settle_channel = 'stored_value'
                  JOIN bar_bills b ON b.id = s.bill_id
                 WHERE t.txn_type = 'consume' AND b.merchant_id = :bar),
            x AS (
                SELECT c.batch_id, c.principal_cent cent, c.fee_cent, paid.created_at counted_at
                  FROM paid JOIN stored_value_consume_allocations c ON c.consume_txn_id = paid.id
                UNION ALL
                SELECT c.batch_id, -r.principal_cent, r.fee_adjust_cent, back.created_at
                  FROM paid JOIN customer_stored_value_transactions back ON back.original_txn_id = paid.id
                  JOIN stored_value_consume_restorations r ON r.reversal_txn_id = back.id
                  JOIN stored_value_consume_allocations c ON c.id = r.allocation_id)
            SELECT f.id cfg, f.channel, f.fee_bps, x.cent, x.fee_cent
              FROM x JOIN stored_value_topup_batches b ON b.id = x.batch_id JOIN channel_fee_configs f ON f.id = b.fee_config_id
             WHERE x.counted_at >= :from AND x.counted_at < :to
            """;

    /**
     * 当月有退款办成的账单的全部退款，按登记先后。办成时点同 BarRevenueSourceService#completedGoodsRefunds。
     * 退品被驳回的：钱已付出、还没追回的照算，其余（已追回，或根本没付出去）退款与追回都不算。
     */
    private static final String REFUNDS = """
            WITH r AS (
                SELECT a.id, a.bill_id, a.adjustment_type, a.amount_cent, a.idempotency_key, a.created_at,
                       CASE WHEN a.ar_ap_item_id IS NULL THEN a.refunded_at
                            WHEN p.amount >= i.amount_cent THEN
                                CASE WHEN i.amount_cent < a.amount_cent THEN GREATEST(a.refunded_at, p.paid_at) ELSE p.paid_at END END done_at
                  FROM bar_bill_adjustments a JOIN bar_bills b ON b.id = a.bill_id
                  LEFT JOIN ar_ap_items i ON i.id = a.ar_ap_item_id
                  LEFT JOIN LATERAL (SELECT sum(amount_cent) amount, max(payment_time) paid_at FROM ar_ap_payments
                                      WHERE ar_ap_item_id = a.ar_ap_item_id) p ON TRUE
                 WHERE b.merchant_id = :bar AND a.adjustment_type IN ('refund', 'refund_reversal') AND a.status = 'applied'),
            c AS (
                SELECT r.* FROM r WHERE r.adjustment_type = 'refund' AND NOT EXISTS (
                    SELECT 1 FROM bar_order_item_voids v JOIN r back ON back.bill_id = r.bill_id AND back.adjustment_type = 'refund_reversal'
                       AND back.idempotency_key = v.idempotency_key || ':void_reject'
                     WHERE v.bill_adjustment_id = r.id AND (r.done_at IS NULL OR back.done_at IS NOT NULL)))
            SELECT c.bill_id, c.amount_cent cent, c.done_at >= :from AND c.done_at < :to in_month FROM c
             WHERE c.bill_id IN (SELECT bill_id FROM c WHERE done_at >= :from AND done_at < :to)
             ORDER BY c.bill_id, c.created_at, c.id
            """;

    /** 这些账单的收款，按退款占用的先后（同 FinanceBarReceivableLedgerService#createRefundPayable）：留存流水最先，其余后收的先退；储值只占位。 */
    private static final String REFUNDABLE = """
            SELECT s.bill_id, s.cent, f.id cfg, s.channel, f.fee_bps FROM (""" + SETTLEMENTS + """
                AND s.bill_id IN (:bills)) s
              LEFT JOIN LATERAL (""" + ConfigVersionAt.routeFeeAt(":project", "s.channel", "s.paid_at") + """
              ) f ON NOT s.card
             ORDER BY s.bill_id, left(s.id, 12) = 'settle_kept_' DESC, s.paid_at DESC, s.id DESC
            """;

    /** 该店这几个月每版费率已自动记过的合计，与目标月的行数；来源单号＝散列 32 位_费率配置编号_第几次。 */
    private static final String BOOKED = """
            SELECT e.cfg, f.channel, f.fee_bps, sum(e.amount_cent) cent, count(*) FILTER (WHERE e.period = :period) entries FROM (
                SELECT regexp_replace(substr(source_ref, 34), '_[0-9]+$', '') cfg, amount_cent, period
                  FROM merchant_expense_entries
                 WHERE merchant_id = :bar AND period BETWEEN :first AND :period AND source = 'auto_route_fee') e
              JOIN channel_fee_configs f ON f.id = e.cfg
             GROUP BY e.cfg, f.channel, f.fee_bps
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver days;
    private final MerchantExpenseRepository expenses;

    public RouteFeeExpenseRepository(NamedParameterJdbcTemplate jdbc, BusinessDayResolver days, MerchantExpenseRepository expenses) {
        this.jdbc = jdbc;
        this.days = days;
        this.expenses = expenses;
    }

    /** 逐家酒吧把该月每版费率的差额记一行，已关账的店跳过；返回新记行数（含负数行）。 */
    public int attach(String period, String operatorUserId, Instant now) {
        int inserted = 0;
        for (Map<String, Object> bar : jdbc.queryForList("SELECT id, project_id FROM merchants WHERE merchant_type = 'bar' ORDER BY id", Map.of())) {
            String merchantId = (String) bar.get("id");
            for (Line line : gaps(merchantId, (String) bar.get("project_id"), period)) {
                String ref = UUID.nameUUIDFromBytes((merchantId + "|" + period).getBytes(StandardCharsets.UTF_8)).toString().replace("-", "")
                        + "_" + line.configId + "_" + (line.entries + 1);
                inserted += jdbc.update("""
                        INSERT INTO merchant_expense_entries (id, merchant_id, period, expense_type, amount_cent, source, source_ref, note,
                            operator_user_id, created_at)
                        VALUES ('mex_arf_' || :ref, :bar, :period, 'other', :cent, 'auto_route_fee', :ref, :note, :operator, :now)
                        ON CONFLICT DO NOTHING
                        """, new MapSqlParameterSource("ref", ref).addValue("bar", merchantId).addValue("period", period)
                        .addValue("cent", line.dueCent - line.bookedCent).addValue("note", line.note(YearMonth.parse(period)))
                        .addValue("operator", operatorUserId, Types.VARCHAR).addValue("now", timestampWithTimeZone(now)));
            }
        }
        return inserted;
    }

    /** 511-R5：这家店这些月份里手续费还没挂齐的月份；不是酒吧的没有。 */
    public List<String> unattachedMonths(String merchantId, List<String> periods) {
        List<String> project = jdbc.queryForList("SELECT project_id FROM merchants WHERE id = :id AND merchant_type = 'bar'", Map.of("id", merchantId),
                String.class);
        return project.isEmpty() ? List.of() : periods.stream().filter(period -> !gaps(merchantId, project.get(0), period).isEmpty()).toList();
    }

    /** 该店该月应记与已记不等的费率。已关账的月份不算，它的差额并到后面第一个没关账的月（511-R6），每个已关账月只会并进一个月。 */
    private List<Line> gaps(String merchantId, String projectId, String period) {
        if (expenses.isPeriodLocked(merchantId, period)) {
            return List.of();
        }
        YearMonth month = YearMonth.parse(period);
        YearMonth first = month;
        while (expenses.isPeriodLocked(merchantId, first.minusMonths(1).toString())) {
            first = first.minusMonths(1);
        }
        MapSqlParameterSource params = new MapSqlParameterSource("bar", merchantId).addValue("period", period).addValue("first", first.toString())
                .addValue("project", projectId, Types.VARCHAR)
                .addValue("from", timestampWithTimeZone(days.start(null, merchantId, first.atDay(1))))
                .addValue("to", timestampWithTimeZone(days.end(null, merchantId, month.atEndOfMonth())));
        Map<String, Line> lines = new LinkedHashMap<>();
        jdbc.query(MOVEMENTS, params, rs -> {
            line(lines, rs).move(rs.getInt("sign"), rs.getLong("low_cent"), rs.getLong("high_cent"));
        });
        jdbc.query(CARD, params, rs -> {
            line(lines, rs).add(rs.getLong("cent"), rs.getLong("fee_cent"));
        });
        refunds(params, lines);
        jdbc.query(BOOKED, params, rs -> {
            Line line = line(lines, rs);
            line.bookedCent = rs.getLong("cent");
            line.entries = rs.getInt("entries");
        });
        List<Line> gaps = lines.values().stream().filter(line -> line.dueCent != line.bookedCent).toList();
        for (Line line : gaps) {
            line.first = first;
        }
        return gaps;
    }

    /** 退款逐笔占用收款；某笔收款累计退到的手续费减去之前已算的，几次退完正好冲回原来那笔。 */
    private void refunds(MapSqlParameterSource params, Map<String, Line> lines) {
        Map<String, List<BillRefund>> refunds = new LinkedHashMap<>();
        jdbc.query(REFUNDS, params, rs -> {
            refunds.computeIfAbsent(rs.getString("bill_id"), k -> new ArrayList<>()).add(new BillRefund(rs.getLong("cent"), rs.getBoolean("in_month")));
        });
        if (refunds.isEmpty()) {
            return;
        }
        // 同一账单的收款首尾相接排成一条线，退款按登记先后从头占；两段重叠的部分就是这笔退款占用这笔收款的金额。
        Map<String, Long> placed = new LinkedHashMap<>();
        params.addValue("bills", refunds.keySet());
        jdbc.query(REFUNDABLE, params, rs -> {
            String bill = rs.getString("bill_id");
            Line line = rs.getString("cfg") == null ? null : line(lines, rs);
            long low = placed.getOrDefault(bill, 0L);
            long high = Math.addExact(low, rs.getLong("cent"));
            placed.put(bill, high);
            long taken = 0;
            for (BillRefund refund : refunds.get(bill)) {
                long start = Math.max(low, taken);
                taken = Math.addExact(taken, refund.cent());
                long end = Math.min(high, taken);
                if (line != null && refund.inMonth() && end > start) {
                    line.move(-1, start - low, end - low);
                }
            }
        });
    }

    private static Line line(Map<String, Line> lines, ResultSet rs) throws SQLException {
        Line line = lines.get(rs.getString("cfg"));
        if (line == null) {
            line = new Line(rs.getString("cfg"), rs.getString("channel"), rs.getInt("fee_bps"));
            lines.put(line.configId, line);
        }
        return line;
    }

    private record BillRefund(long cent, boolean inMonth) {}

    /** 一店一月一版费率。 */
    private static final class Line {
        private final String configId;
        private final String channel;
        private final int bps;
        private int receipts;
        private long collectedCent;
        private long refundedCent;
        private long dueCent;
        private long bookedCent;
        private int entries;
        private YearMonth first;

        private Line(String configId, String channel, int bps) {
            this.configId = configId;
            this.channel = channel;
            this.bps = bps;
        }

        /** 一笔收款里从 low 到 high 的那一段：正为收、负为退。 */
        private void move(int sign, long low, long high) {
            add(sign * (high - low), sign * (MoneyRounding.bpsOf(high, bps) - MoneyRounding.bpsOf(low, bps)));
        }

        private void add(long cent, long feeCent) {
            if (cent < 0) {
                refundedCent = Math.subtractExact(refundedCent, cent);
            } else {
                receipts++;
                collectedCent = Math.addExact(collectedCent, cent);
            }
            dueCent = Math.addExact(dueCent, feeCent);
        }

        private String note(YearMonth month) {
            YearMonth closed = month.minusMonths(1);
            boolean merged = first.isBefore(month);
            return "收款通路费自动挂接：" + PaymentConfirmationService.channelLabel(channel) + "费率 " + BigDecimal.valueOf(bps, 2).toPlainString()
                    + "%（费率配置 " + configId + "），" + (merged ? first + " 至 " : "") + month + " 收款 " + receipts + " 笔 " + yuan(collectedCent)
                    + "、退回 " + yuan(refundedCent) + "，应记手续费 " + yuan(dueCent) + "，本次补记 " + yuan(dueCent - bookedCent)
                    + (merged ? "，含已关账的 " + (first.isBefore(closed) ? first + " 至 " : "") + closed + " 的调整" : "");
        }

        private static String yuan(long cent) {
            return BigDecimal.valueOf(cent, 2).toPlainString() + " 元";
        }
    }
}
