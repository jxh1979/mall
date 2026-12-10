package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.ticketing.PassPoolOverflowChanges;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DP 段第 512 条 512-R2（2026-12-10 18DP 控制席判定第 5 点「审批列表写出改动内容」，JDP2-36「审批人要据改动内容判断该不该贴钱」；规矩 19）：
 * 超池审批申请的改动内容摘要。落申请时写入 {@code pass_pool_overflow_applications.change_summary}，之后不随现数据变（R1 修复意见 1：现算会在版本生效、
 * 草案重存后变样）；提交申请（{@link PassPoolOverflowService#submit}）与最高权限本人改动自动记批准（{@link PassPoolFloorGuard#requireWithinPool}）共用，
 * 须在改动套用之前取。照 {@link RetroIncentiveService} 取费种与版本摘要；票务三类见 {@link PassPoolOverflowChanges#summary}。
 */
@Component
public class PassPoolOverflowSummary {

    /** 配置类改动「改前」取同范围上一行用的范围列。 */
    private static final Map<String, List<String>> SCOPES = Map.of(
            "channel_fee_configs", List.of("project_id", "fee_layer", "channel"),
            "comprehensive_service_fee_configs", List.of("project_id", "merchant_id", "ticket_type_id"),
            "pass_gift_cost_configs", List.of("project_id", "ticket_type_id"),
            "internal_price_catalog", List.of("item_code"));

    private final NamedParameterJdbcTemplate jdbc;
    private final PassPoolOverflowChanges changes;

    public PassPoolOverflowSummary(NamedParameterJdbcTemplate jdbc, PassPoolOverflowChanges changes) {
        this.jdbc = jdbc;
        this.changes = changes;
    }

    /**
     * 此刻这笔改动的内容：配置类写费种、范围、改前→改后、生效日；内部结算价写提供方、条目、改前→改后、生效日；票种规则版本写票名与改前→改后的价格、
     * 增减的派生价、动态价与权益（票还没上架的写「上架：票名」），恢复在售写票名或价格规则名。
     */
    public String of(String type, String id) {
        RetroText text = new RetroText(jdbc.getJdbcTemplate());
        return switch (type) {
            case "channel_fee" -> configSummary("channel_fee_configs", id, r -> ("route".equals(r.get("fee_layer")) ? RouteFeeRetroRecalculator.FEE_LABEL
                    : SalesChannelFeeRetroRecalculator.FEE_LABEL) + "：" + project(r, text) + " · "
                    + SalesChannelFeeRetroRecalculator.channelName((String) r.get("channel")), PassPoolOverflowSummary::channelValue);
            case "comprehensive_service_fee" -> configSummary("comprehensive_service_fee_configs", id,
                    r -> "门票综合服务费：" + project(r, text) + " · " + ticket(r, "全部票种"), PassPoolOverflowSummary::serviceFeeValue);
            case "pass_gift_cost" -> configSummary("pass_gift_cost_configs", id,
                    r -> "赠送权益预估成本：" + project(r, text) + " · " + ticket(r, "全部票种通用"), PassPoolOverflowSummary::giftValue);
            case "pass_gift_cost_archive" -> jdbc.queryForList("SELECT * FROM pass_gift_cost_configs WHERE id = :id", new MapSqlParameterSource("id", id))
                    .stream().findFirst().map(r -> "下线赠送权益预估成本：" + project(r, text) + " · " + ticket(r, "全部票种通用") + " " + giftValue(r)
                            + "→回落更粗一层的预估成本").orElse("下线赠送权益预估成本");
            case "internal_price_item" -> configSummary("internal_price_catalog", id,
                    r -> "内部结算价：" + (r.get("merchant_id") != null ? text.merchant((String) r.get("merchant_id"))
                            : text.entity((String) r.get("provider_entity_id"))) + " · " + r.get("item_name"), PassPoolOverflowSummary::priceValue);
            default -> changes.summary(type, id);
        };
    }

    /** 「{费种与范围} {改前}→{改后}，{生效日}生效」；改前取同范围上一行非草案（生效起始日期更早或没填），没有写「原来没有单独配置」。 */
    private String configSummary(String table, String id, Function<Map<String, Object>, String> head, Function<Map<String, Object>, String> value) {
        Map<String, Object> row = jdbc.queryForList("SELECT * FROM " + table + " WHERE id = :id", new MapSqlParameterSource("id", id))
                .stream().findFirst().orElse(null);
        if (row == null) {
            return "";
        }
        StringBuilder sql = new StringBuilder("SELECT * FROM " + table + " p WHERE p.id <> :id AND p.is_draft = FALSE"
                + " AND (p.effective_from IS NULL OR CAST(:from AS DATE) IS NULL OR p.effective_from < CAST(:from AS DATE))");
        MapSqlParameterSource params = new MapSqlParameterSource("id", id).addValue("from", row.get("effective_from"));
        for (String column : SCOPES.get(table)) {
            sql.append(" AND p.").append(column).append(" IS NOT DISTINCT FROM CAST(:").append(column).append(" AS TEXT)");
            params.addValue(column, row.get(column));
        }
        sql.append(" ORDER BY p.effective_from DESC NULLS LAST, p.updated_at DESC LIMIT 1");
        String before = jdbc.queryForList(sql.toString(), params).stream().findFirst().map(value).orElse("原来没有单独配置");
        LocalDate from = row.get("effective_from") == null ? null : ((java.sql.Date) row.get("effective_from")).toLocalDate();
        return head.apply(row) + " " + before + "→" + value.apply(row) + (from == null ? "" : "，" + RetroText.date(from) + "生效");
    }

    private static String project(Map<String, Object> r, RetroText text) {
        return r.get("project_id") == null ? "全平台默认" : text.project((String) r.get("project_id"));
    }

    private String ticket(Map<String, Object> r, String none) {
        return r.get("ticket_type_id") == null ? none : jdbc.queryForList("SELECT ticket_name FROM ticket_types WHERE id = :id",
                new MapSqlParameterSource("id", r.get("ticket_type_id")), String.class).stream().findFirst().orElse("已删除的票种");
    }

    private static String channelValue(Map<String, Object> r) {
        return r.get("fixed_amount_cent") != null ? "每张 " + RetroText.money(((Number) r.get("fixed_amount_cent")).longValue())
                : RetroText.bps(((Number) r.get("fee_bps")).longValue());
    }

    private static String serviceFeeValue(Map<String, Object> r) {
        return new SingleBarServiceFeeRetro.FeeVersion(null, null, (String) r.get("merchant_id"), null, ((Number) r.get("fee_bps")).intValue(),
                r.get("fixed_amount_cent") == null ? null : ((Number) r.get("fixed_amount_cent")).longValue(),
                r.get("merchant_id") == null || r.get("monthly_cap_amount_cent") == null ? null
                        : ((Number) r.get("monthly_cap_amount_cent")).longValue()).valueLabel();
    }

    private static String giftValue(Map<String, Object> r) {
        return "by_item".equals(r.get("prededuct_mode")) ? "按件计"
                : "按票计每张 " + RetroText.money(r.get("ticket_gift_amount_cent") == null ? 0L : ((Number) r.get("ticket_gift_amount_cent")).longValue());
    }

    private static String priceValue(Map<String, Object> r) {
        int pack = r.get("pack_quantity") == null ? 1 : ((Number) r.get("pack_quantity")).intValue();
        String price = RetroText.money(((Number) r.get("price_cent")).longValue());
        return pack > 1 ? price.replace(" 元", " 元／份（" + pack + " 件）") : price;
    }
}
