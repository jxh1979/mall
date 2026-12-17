package com.complex.platform.settlement;

// 文件版本：V0.03

import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.ticketing.TicketOrderService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批第 3 条：票务订单的两层渠道费——付款成功时按实际支付通路固化通路费、按订单销售渠道固化销售渠道费所用配置；
 * 核销与到期时通路费按金额占比分摊；追溯后按追溯后的整单通路费分摊（第十八批 DH 段第 395 条 E1-RF1，追-73「以后直接按新数」）。
 *
 * <p>依据：BSM L749「通路费（银行、微信、支付宝等支付通路收取）所有支付都会产生、官方渠道同样产生……两者一律在拆分给各域之前
 * 从整单扣除且只扣一次，由各域按分配份额自然共担……每笔分摊须记录所用合同版本」；BSM L1757「多方分配产生的非涉税尾差单独留痕」；
 * ENUM L86「储值卡充值时即产生通路费，按该笔充值实际使用的支付通路记录金额与费率」。
 */
@Component
public class RouteFeeShares {

    static final String STORED_VALUE_CHANNEL = "stored_value";

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcSettlementBillRepository billRepository;
    private final ConfigVersionAt versionAt;

    public RouteFeeShares(NamedParameterJdbcTemplate jdbc, JdbcSettlementBillRepository billRepository, ConfigVersionAt versionAt) {
        this.jdbc = jdbc;
        this.billRepository = billRepository;
        this.versionAt = versionAt;
    }

    /**
     * 一笔付款成功（同一事务内）固化其通路费：储值笔＝该笔消费在各充值批次分摊的通路费之和（充值时已产生，不再按费率另算）；
     * 其它笔＝付款额 × 该支付通路在订单项目下的生效通路费率（未配置＝0），记所用配置行与其版本号（第十八批 BQ 段第 360 条 360-R2，
     * 第十八批裁决 72「每单记录所用版本号」）。同一笔重放不改已固化行。
     * 本单销售渠道费所用配置同时固化（见 {@link #fixSalesChannelFee}）。
     * 第十八批 DU 段第 513 条 513-R1（JDU-18、JDU-20）：美团、抖音回流带客人付款时刻的单按那一刻生效的版本锁（{@link ConfigVersionAt}），没带的按收到。
     */
    public void fix(String paymentIntentId, String orderId, String projectId, String paymentChannel, long amountCent) {
        Integer feeBps = null;
        String configId = null;
        long feeCent;
        if (STORED_VALUE_CHANNEL.equals(paymentChannel)) {
            feeCent = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(fee_cent), 0) FROM stored_value_consume_allocations WHERE consume_txn_id = :id",
                    new MapSqlParameterSource("id", paymentIntentId), Long.class);
        } else {
            Instant customerPaidAt = customerPaidAt(orderId);
            JdbcSettlementBillRepository.RouteFee fee = customerPaidAt == null ? billRepository.findRouteFee(projectId, paymentChannel)
                    : versionAt.routeFee(projectId, paymentChannel, customerPaidAt);
            feeBps = fee.feeBps();
            configId = fee.configId();
            feeCent = MoneyRounding.bpsOf(amountCent, fee.feeBps());
        }
        jdbc.update("""
                INSERT INTO ticket_payment_route_fees
                    (payment_intent_id, order_id, project_id, payment_channel, amount_cent, fee_bps, fee_cent, config_id, config_version)
                VALUES (:payment_intent_id, :order_id, :project_id, :payment_channel, :amount_cent, :fee_bps, :fee_cent, :config_id,
                        (SELECT version_no FROM channel_fee_configs WHERE id = :config_id))
                ON CONFLICT (payment_intent_id) DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("payment_intent_id", paymentIntentId)
                .addValue("order_id", orderId)
                .addValue("project_id", projectId)
                .addValue("payment_channel", paymentChannel)
                .addValue("amount_cent", amountCent)
                .addValue("fee_bps", feeBps, java.sql.Types.INTEGER)
                .addValue("fee_cent", feeCent)
                .addValue("config_id", configId));
        fixSalesChannelFee(orderId);
    }

    /**
     * 本单首笔受理付款时固化销售渠道费所用配置（之后改配置不回改，核销、到期与售票池快照都按这一版算）：官方渠道与未标渠道不扣、不记；
     * 第三方渠道按订单项目与销售渠道解析当时生效的配置（比例或每张票固定金额），记配置行 id 与其版本号（第十八批 BQ 段第 360 条 360-R2，
     * 第十八批裁决 72「每单记录所用版本号」）。第十八批 DU 段第 513 条 513-R1：带客人付款时刻的回流单按那一刻生效的版本（同 {@link #fix}）。
     */
    public void fixSalesChannelFee(String orderId) {
        Map<String, Object> order = jdbc.queryForList("SELECT project_id, sales_channel, customer_paid_at FROM ticket_orders WHERE id = :id",
                new MapSqlParameterSource("id", orderId)).stream().findFirst().orElse(null);
        String channel = order == null ? null : com.complex.platform.common.Strings.trimToNull((String) order.get("sales_channel"));
        if (channel == null || TicketOrderService.OFFICIAL_SALES_CHANNELS.contains(channel)) {
            return;
        }
        String projectId = (String) order.get("project_id");
        JdbcSettlementBillRepository.ChannelFeeConfig cfg = order.get("customer_paid_at") == null
                ? billRepository.findChannelFee(projectId, channel)
                : versionAt.channelFee(projectId, channel, ((Timestamp) order.get("customer_paid_at")).toInstant());
        jdbc.update("""
                INSERT INTO ticket_order_channel_fees (order_id, project_id, sales_channel, sales_fee_config_id, sales_fee_bps,
                    sales_fixed_amount_cent, sales_fee_config_version, sales_fixed_at)
                VALUES (:order_id, :project_id, :sales_channel, :config_id, :fee_bps, :fixed_amount_cent,
                        (SELECT version_no FROM channel_fee_configs WHERE id = :config_id), now())
                ON CONFLICT (order_id) DO UPDATE SET sales_channel = EXCLUDED.sales_channel,
                    sales_fee_config_id = EXCLUDED.sales_fee_config_id, sales_fee_bps = EXCLUDED.sales_fee_bps,
                    sales_fixed_amount_cent = EXCLUDED.sales_fixed_amount_cent,
                    sales_fee_config_version = EXCLUDED.sales_fee_config_version, sales_fixed_at = EXCLUDED.sales_fixed_at
                 WHERE ticket_order_channel_fees.sales_fixed_at IS NULL
                """, new MapSqlParameterSource()
                .addValue("order_id", orderId)
                .addValue("project_id", projectId)
                .addValue("sales_channel", channel)
                .addValue("config_id", cfg.id())
                .addValue("fee_bps", cfg.feeBps())
                .addValue("fixed_amount_cent", cfg.fixedAmountCent(), java.sql.Types.BIGINT));
    }

    /** 本单存的客人在第三方平台付款成功的时刻（没有＝空）。 */
    private Instant customerPaidAt(String orderId) {
        return jdbc.query("SELECT customer_paid_at FROM ticket_orders WHERE id = :id", new MapSqlParameterSource("id", orderId),
                rs -> rs.next() && rs.getTimestamp(1) != null ? rs.getTimestamp(1).toInstant() : null);
    }

    /**
     * 本单某一部分（一次核销额、一份未核销额、一张票的酒吧毛额）应分摊的通路费，按本单累计额差分：
     * 本部分＝round(合计 ×（已分摊部分＋本部分）÷ 实付) − round(合计 × 已分摊部分 ÷ 实付)。本单各部分分摊完后合计恰为固化的通路费，
     * 不留尾差。每一部分只调用一次（调用即计入已分摊部分）。本单无固化行（无付款、存量订单）＝0。
     *
     * <p>第十八批 DH 段第 395 条 E1-RF1：每份记一行 ticket_route_fee_parts（targetType＝pool_snapshot 记父票编号、settlement_fact 记结算事实编号），
     * 追溯执行按同一份重摊写差额（追-76、追-86）。次序不能换：先累加进度取得本单行锁，锁后才读「固化费＋全部付款差额」——执行事务持本单行锁到提交，
     * 排在后面的分摊读到的就是新数（追-73「以后直接按新数」）；一单多笔付款合在一起按整单摊（追-88）。
     */
    public long shareOf(String orderId, long partCent, String targetType, String targetId) {
        if (orderId == null || partCent == 0L) {
            return 0L;
        }
        Map<String, Object> totals = jdbc.queryForMap("""
                SELECT COALESCE(SUM(amount_cent), 0) AS paid, MAX(project_id) AS project_id
                  FROM ticket_payment_route_fees WHERE order_id = :order_id
                """, new MapSqlParameterSource("order_id", orderId));
        long paid = ((Number) totals.get("paid")).longValue();
        if (paid == 0L) {
            return 0L;
        }
        long after = jdbc.queryForObject("""
                INSERT INTO ticket_order_channel_fees (order_id, project_id, route_allocated_part_cent)
                VALUES (:order_id, :project_id, :part)
                ON CONFLICT (order_id) DO UPDATE
                   SET route_allocated_part_cent = ticket_order_channel_fees.route_allocated_part_cent + EXCLUDED.route_allocated_part_cent
                RETURNING route_allocated_part_cent
                """, new MapSqlParameterSource().addValue("order_id", orderId)
                .addValue("project_id", totals.get("project_id")).addValue("part", partCent), Long.class);
        long fee = jdbc.queryForObject("""
                SELECT COALESCE(SUM(f.fee_cent), 0)
                       + COALESCE((SELECT SUM(d.delta_cent) FROM ticket_retro_deltas d
                                    WHERE d.component = 'route_fee' AND d.target_type = 'payment'
                                      AND d.target_id IN (SELECT payment_intent_id FROM ticket_payment_route_fees WHERE order_id = :order_id)), 0)
                  FROM ticket_payment_route_fees f WHERE f.order_id = :order_id
                """, new MapSqlParameterSource("order_id", orderId), Long.class);
        jdbc.update("""
                INSERT INTO ticket_route_fee_parts (target_type, target_id, order_id, part_cent, part_to_cent)
                VALUES (:target_type, :target_id, :order_id, :part, :part_to)
                ON CONFLICT DO NOTHING
                """, new MapSqlParameterSource().addValue("target_type", targetType).addValue("target_id", targetId)
                .addValue("order_id", orderId).addValue("part", partCent).addValue("part_to", after));
        return MoneyRounding.prorate(fee, after, paid) - MoneyRounding.prorate(fee, after - partCent, paid);
    }
}
