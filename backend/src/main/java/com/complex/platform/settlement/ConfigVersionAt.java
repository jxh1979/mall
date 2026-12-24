package com.complex.platform.settlement;

// 文件版本：V0.03

import com.complex.platform.ticketing.TicketingRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DU 段第 513 条 513-R1（18DU 控制席判定第 513 条第 2 点；JDU-18；BSM:521「已发生的业务一律按当时生效的版本计算」；规矩 16「票款按付款成功
 * 那一刻锁定费率」）：按某一时刻取当时生效的配置版本——非草案、启用不晚于该刻、那时还没被替换或停用（停用、被替换的行 updated_at 即那一刻；
 * V772 前的老种子没有启用时刻，视为一直在用），同一范围取最晚启用的一行。判据同赠送权益追溯取目录价（PassGiftCostRetroRecalculator）。
 * 用于美团、抖音回流带客人付款时刻的单锁通路费、销售渠道费、门票综合服务费、赠送权益预估成本与赠送物品内部结算价；该刻一行都取不到（配置在付款后才建）
 * 退回现行取法。范围与优先级同 {@link JdbcSettlementBillRepository} 的现行取法。
 */
@Component
public class ConfigVersionAt {

    /** 该刻生效：非草案、启用不晚于该刻、那时还没停用或被替换。 */
    private static final String AT = inForce(":at");

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcSettlementBillRepository bills;
    private final TicketingRepository ticketing;

    public ConfigVersionAt(NamedParameterJdbcTemplate jdbc, JdbcSettlementBillRepository bills, TicketingRepository ticketing) {
        this.jdbc = jdbc;
        this.bills = bills;
        this.ticketing = ticketing;
    }

    /** 参数是绑定变量或外层列；会员等级、生日规则按付款时刻取版本也用它（1136-R5）。 */
    public static String inForce(String at) {
        return """
                 is_draft = FALSE AND status IN ('active', 'inactive')
                   AND (activated_at IS NULL OR activated_at <= %1$s) AND (status = 'active' OR updated_at > %1$s)
                """.formatted(at);
    }

    /**
     * 第十八批 FY 段 511-R1：该刻某支付通路的通路费率子查询（id、fee_bps），参数是外层列或绑定变量，供成批取数一次关联取完。
     * 本综合体特例先于全局；该刻没有生效的就没有行，不退回现行费率。
     */
    public static String routeFeeAt(String project, String channel, String at) {
        return "SELECT id, fee_bps FROM channel_fee_configs WHERE" + inForce(at) + """
                   AND fee_layer = 'route' AND channel = %s
                   AND COALESCE(project_id, '__DEFAULT__') IN (COALESCE(%s, '__DEFAULT__'), '__DEFAULT__')
                 ORDER BY (project_id IS NOT NULL) DESC, activated_at DESC NULLS LAST LIMIT 1
                """.formatted(channel, project);
    }

    /** 该刻某支付通路的通路费率（同 {@link JdbcSettlementBillRepository#findRouteFee}）。 */
    public JdbcSettlementBillRepository.RouteFee routeFee(String projectId, String paymentChannel, Instant at) {
        return jdbc.query(routeFeeAt(":project_id", ":channel", ":at"),
                params(at).addValue("project_id", projectId).addValue("channel", paymentChannel),
                rs -> rs.next() ? new JdbcSettlementBillRepository.RouteFee(rs.getString("id"), rs.getInt("fee_bps"))
                        : bills.findRouteFee(projectId, paymentChannel));
    }

    /** 该刻某第三方销售渠道的销售渠道费（同 {@link JdbcSettlementBillRepository#findChannelFee}）。 */
    public JdbcSettlementBillRepository.ChannelFeeConfig channelFee(String projectId, String channel, Instant at) {
        return jdbc.query("SELECT id, fee_bps, fixed_amount_cent FROM channel_fee_configs WHERE" + AT + """
                   AND fee_layer = 'sales' AND (channel IS NULL OR channel = :channel)
                   AND COALESCE(project_id, '__DEFAULT__') IN (COALESCE(:project_id, '__DEFAULT__'), '__DEFAULT__')
                 ORDER BY (project_id IS NOT NULL) DESC, (channel IS NOT NULL) DESC, activated_at DESC NULLS LAST LIMIT 1
                """, params(at).addValue("project_id", projectId).addValue("channel", channel),
                rs -> rs.next() ? new JdbcSettlementBillRepository.ChannelFeeConfig(rs.getString("id"), rs.getInt("fee_bps"),
                        rs.getObject("fixed_amount_cent") == null ? null : rs.getLong("fixed_amount_cent"))
                        : bills.findChannelFee(projectId, channel));
    }

    /** 该刻的门票综合服务费（同 {@link JdbcSettlementBillRepository#findComprehensiveServiceFee}）。 */
    public JdbcSettlementBillRepository.ServiceFeeConfig serviceFee(String projectId, String merchantId, String ticketTypeId, Instant at) {
        return jdbc.query("SELECT id, fee_bps, fixed_amount_cent, monthly_cap_amount_cent FROM comprehensive_service_fee_configs WHERE" + AT + """
                   AND (project_id IS NULL OR project_id = :project_id)
                   AND (merchant_id IS NULL OR merchant_id = :merchant_id)
                   AND (ticket_type_id IS NULL OR ticket_type_id = :ticket_type_id)
                 ORDER BY (project_id IS NOT NULL) DESC, (merchant_id IS NOT NULL) DESC, (ticket_type_id IS NOT NULL) DESC,
                          activated_at DESC NULLS LAST LIMIT 1
                """, params(at).addValue("project_id", projectId).addValue("merchant_id", merchantId).addValue("ticket_type_id", ticketTypeId),
                rs -> rs.next() ? new JdbcSettlementBillRepository.ServiceFeeConfig(rs.getString("id"), rs.getInt("fee_bps"),
                        rs.getObject("fixed_amount_cent") == null ? null : rs.getLong("fixed_amount_cent"),
                        rs.getObject("monthly_cap_amount_cent") == null ? null : rs.getLong("monthly_cap_amount_cent"))
                        : bills.findComprehensiveServiceFee(projectId, merchantId, ticketTypeId));
    }

    /** 该刻的赠送权益预估成本规则（同 {@link JdbcSettlementBillRepository#findPassGiftCostConfig}）。 */
    public JdbcSettlementBillRepository.PassGiftCostConfig passGiftCost(String projectId, String ticketTypeId, Instant at) {
        return jdbc.query("SELECT id, prededuct_mode, ticket_gift_amount_cent FROM pass_gift_cost_configs WHERE" + AT + """
                   AND (project_id IS NULL OR project_id = :project_id)
                   AND (ticket_type_id IS NULL OR ticket_type_id = :ticket_type_id)
                 ORDER BY (project_id IS NOT NULL) DESC, (ticket_type_id IS NOT NULL) DESC, activated_at DESC NULLS LAST LIMIT 1
                """, params(at).addValue("project_id", projectId).addValue("ticket_type_id", ticketTypeId),
                rs -> rs.next() ? new JdbcSettlementBillRepository.PassGiftCostConfig(rs.getString("id"), rs.getString("prededuct_mode"),
                        rs.getObject("ticket_gift_amount_cent") == null ? null : rs.getLong("ticket_gift_amount_cent"))
                        : bills.findPassGiftCostConfig(projectId, ticketTypeId));
    }

    /** 该刻某赠送物品的内部结算价目录行（同 {@code TicketingRepository#findActiveCatalogPrice}）。 */
    public Optional<TicketingRepository.CatalogPriceRef> catalogPrice(String itemCode, Instant at) {
        Optional<TicketingRepository.CatalogPriceRef> hit = jdbc.query("SELECT id, merchant_id, price_cent FROM internal_price_catalog WHERE" + AT + """
                   AND item_code = :code ORDER BY activated_at DESC NULLS LAST, id DESC LIMIT 1
                """, params(at).addValue("code", itemCode), (rs, i) -> new TicketingRepository.CatalogPriceRef(rs.getString("merchant_id"),
                rs.getLong("price_cent"), rs.getString("id"))).stream().findFirst();
        return hit.isPresent() ? hit : ticketing.findActiveCatalogPrice(itemCode);
    }

    private static MapSqlParameterSource params(Instant at) {
        return new MapSqlParameterSource("at", Timestamp.from(at));
    }
}
