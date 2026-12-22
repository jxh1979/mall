package com.complex.platform.settlement;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 DH 段第 395 条 E1P-R7：内部结算价追溯差额给下游的只读取数（追-61、追-139、追-175）。
 *
 * <p>{@link #cost} 公司承担的追溯差额（含冲回）与所属原月；{@link #voucherCost} 积分兑换券、营销赠券核销按内部结算价记出钱公司的原单；
 * {@link #giftPaidByApplication} 记进通票赠送预扣实付表执行当月实付调整的那部分（送酒＋零元指定店权益，减当月冲回的同两类），按申请分组。
 * {@link #merchant} 店家那一层某种款的追溯差额（含冲回）与所属原月，给分红与主体收入（追-59、追-61）；{@link #collected} 开票待红冲的追溯追收（追-63）；
 * {@link #byProvider}、{@link #ofBill} 给结算单审阅页（追-67、追-68）。
 */
@Repository
public class InternalPriceRetroAmounts {

    /** 金额（分）与所属原月（去重升序）。 */
    public record Amount(long cent, List<String> months) {
        /** 所属原月的中文，如「2026 年 11 月、2026 年 12 月」。 */
        public String monthText() {
            return months.stream().map(m -> RetroText.month(YearMonth.parse(m))).collect(Collectors.joining("、"));
        }
    }

    /** 审阅页按提供方一行：本单账期月里店家那一层的送酒、指定店套餐追溯台账行合计（应付为正、应收为负、含冲回）。 */
    public record ProviderRetro(String merchantId, String merchantName, long giftDrinkRetroCent, long exclusiveItemRetroCent) {
    }

    /** 原月单一行：明细营业日落在本单账期月、已执行的送酒与指定店套餐，按申请、执行月（billMonth）、提供方汇总的影响。 */
    public record RetroOfBill(String applicationId, String billMonth, String merchantId, String merchantName, long impactCent) {
    }

    private static final String COST_FROM = " FROM internal_price_retro_costs c JOIN ar_ap_items a ON a.id = c.ar_ap_item_id"
            + " WHERE c.bearer_entity_id = ? AND a.accounting_period BETWEEN ? AND ?";

    /** 店家那一层：往来对方是该店的追溯台账行（城市项目公司代付层的对方是公司，不在内）。 */
    private static final String MERCHANT_FROM = " FROM settlement_config_retro_ledger rl JOIN ar_ap_items a ON a.id = rl.ar_ap_item_id"
            + " WHERE a.counterparty_id = ? AND rl.money_kind = ? AND a.accounting_period BETWEEN ? AND ?";

    private static final String SIGNED = "CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END";

    /**
     * 开票待红冲（追-63）：已执行、没冲回的内部结算价追溯追收逐笔（别名 ri，影响为负）的条件。补付另起 rta 组（{@link JdbcLedgerInvoiceRepository#RETRO_GROUPS_SQL}），
     * 不在这里；冲回过的（internal_price_retro_reversals 同申请同类型同编号）不再扣。
     */
    static final String LIVE_COLLECT = "ri.phase = 'executed' AND ri.impact_cent < 0 AND ri.adjustment_ref IS NOT NULL"
            + " AND EXISTS (SELECT 1 FROM settlement_config_retro_applications ra WHERE ra.id = ri.application_id AND ra.status = 'executed')"
            + " AND NOT EXISTS (SELECT 1 FROM internal_price_retro_reversals rr WHERE rr.application_id = ri.application_id"
            + " AND rr.document_type = ri.document_type AND rr.document_id = ri.document_id)";

    /** R(类型, 店家, 原月)：该类单据该店原月（单据营业日所在月）待红冲的追溯追收额（正数）。merchant、month 是外层 SQL 的表达式，extra 另加条件。 */
    static String collected(String documentType, String merchant, String month, String extra) {
        return "(SELECT COALESCE(SUM(-ri.impact_cent), 0) FROM settlement_config_retro_items ri WHERE " + LIVE_COLLECT
                + " AND ri.document_type = '" + documentType + "' AND ri.merchant_id = " + merchant
                + " AND to_char(ri.business_date, 'YYYY-MM') = " + month + extra + ")";
    }

    /**
     * 第十八批 DN 段第 533 条 533-R1（追-63「待红冲 1,450 元，对应 11 月单」；ENUM:187「钱账统一按营业日归集」；JDN2-10）：同 {@link #collected} 那几笔追溯追收的
     * 执行月（追收台账行 adjustment_ref 的会计期间，已是营业月），逗号分隔、去重；没有为空。供已超开说明写「{执行月}追溯应退」。
     */
    static String collectedMonths(String documentType, String merchant, String month, String extra) {
        return "(SELECT string_agg(DISTINCT rx.accounting_period, ',') FROM settlement_config_retro_items ri JOIN ar_ap_items rx ON rx.id = ri.adjustment_ref"
                + " WHERE " + LIVE_COLLECT + " AND ri.document_type = '" + documentType + "' AND ri.merchant_id = " + merchant
                + " AND to_char(ri.business_date, 'YYYY-MM') = " + month + extra + ")";
    }

    /** 预扣实付表只收送酒与零元指定店权益（同 JdbcSettlementBillRepository.aggregateGiftPaid 的原单口径）。 */
    private static final String GIFT_TYPES = " AND (i.document_type = 'pass_gift_drink_verification' OR (i.document_type = 'pass_exclusive_verification'"
            + " AND EXISTS (SELECT 1 FROM settlement_transactions st WHERE st.transaction_no = 'ST-VS-' || i.document_id AND st.domain_share_cent IS NULL)))";

    private final JdbcTemplate jdbc;

    public InternalPriceRetroAmounts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Amount cost(String entityId, YearMonth from, YearMonth to) {
        Object[] args = {entityId, from.toString(), to.toString()};
        long cent = jdbc.queryForObject("SELECT COALESCE(SUM(c.cost_cent), 0)" + COST_FROM, Long.class, args);
        return new Amount(cent, cent == 0L ? List.of() : months("SELECT c.ar_ap_item_id" + COST_FROM, args));
    }

    /** 店家某种款（money_kind）的追溯台账行合计（差额与冲回，补偿的冲正、重述行一并）与所属原月，记执行（冲回）当月（追-59、追-61）。 */
    public Amount merchant(String merchantId, String moneyKind, YearMonth from, YearMonth to) {
        Object[] args = {merchantId, moneyKind, from.toString(), to.toString()};
        long cent = jdbc.queryForObject("SELECT COALESCE(SUM(" + SIGNED + "), 0)" + MERCHANT_FROM, Long.class, args);
        return new Amount(cent, cent == 0L ? List.of() : months("SELECT a.id" + MERCHANT_FROM, args));
    }

    /** 这些台账行的所属原月（去重升序）；与金额分两句取，免得展开后重复计。 */
    private List<String> months(String itemIds, Object[] args) {
        return jdbc.queryForList("SELECT DISTINCT m FROM settlement_config_retro_ledger l, unnest(l.original_months) m WHERE l.ar_ap_item_id IN ("
                + itemIds + ") ORDER BY 1", String.class, args);
    }

    /** sourceType：points_redemption 积分兑换券、marketing_grant 营销赠券；没挂应付的（自己付给自己，第 531 条）不计。 */
    public long voucherCost(String sourceType, String entityId, LocalDate first, LocalDate last) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.settlement_amount_cent), 0) FROM voucher_redemption_records r"
                + " JOIN voucher_instances i ON i.id = r.voucher_instance_id AND i.source_type = ?"
                + " WHERE r.payer_entity_id = ? AND r.ar_ap_item_id IS NOT NULL AND r.business_date BETWEEN ? AND ?", Long.class,
                sourceType, entityId, first, last);
    }

    /** 申请 → 该项目（平台单项目空＝全部）该月内部结算价追溯实付调整（正＝多付给店家）；交 {@link PassGiftCostRetroVariance#replaceInternalPricePaid}。 */
    public Map<String, Long> giftPaidByApplication(String projectId, YearMonth month) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT app, SUM(cent) FROM ("
                + " SELECT i.application_id AS app, i.impact_cent AS cent FROM settlement_config_retro_items i JOIN ar_ap_items a ON a.id = i.adjustment_ref"
                + " WHERE i.phase = 'executed' AND (CAST(? AS varchar) IS NULL OR i.project_id = ?) AND a.accounting_period = ?" + GIFT_TYPES
                + " UNION ALL SELECT r.application_id, -r.impact_cent FROM internal_price_retro_reversals r JOIN ar_ap_items a ON a.id = r.ar_ap_item_id"
                + " JOIN settlement_config_retro_items i ON i.application_id = r.application_id AND i.phase = 'executed'"
                + " AND i.document_type = r.document_type AND i.document_id = r.document_id"
                + " WHERE (CAST(? AS varchar) IS NULL OR i.project_id = ?) AND a.accounting_period = ?" + GIFT_TYPES
                + ") x GROUP BY app HAVING SUM(cent) <> 0", rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        }, projectId, projectId, month.toString(), projectId, projectId, month.toString());
        return out;
    }

    /** 审阅①（追-67）：本单账期月里店家那一层的送酒、指定店套餐追溯台账行按提供方合计；平台单（项目空）取全部。单头、月合计、份额行不含。 */
    public List<ProviderRetro> byProvider(String projectId, YearMonth month) {
        return jdbc.query("SELECT a.counterparty_id, m.merchant_name,"
                        + " SUM(CASE WHEN rl.money_kind = 'gift_drink' THEN " + SIGNED + " ELSE 0 END),"
                        + " SUM(CASE WHEN rl.money_kind = 'exclusive_item' THEN " + SIGNED + " ELSE 0 END)"
                        + " FROM settlement_config_retro_ledger rl JOIN ar_ap_items a ON a.id = rl.ar_ap_item_id JOIN merchants m ON m.id = a.counterparty_id"
                        + " WHERE rl.money_kind IN ('gift_drink', 'exclusive_item') AND a.accounting_period = ?"
                        + " AND (CAST(? AS varchar) IS NULL OR a.project_id = ?) GROUP BY 1, 2 ORDER BY 1",
                (rs, n) -> new ProviderRetro(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)), month.toString(), projectId, projectId);
    }

    /** 审阅②（追-68）：明细营业日落在本单账期月、已执行的送酒与指定店套餐，按（申请、执行月、提供方）汇总影响（执行时的数）。 */
    public List<RetroOfBill> ofBill(String projectId, YearMonth month) {
        return jdbc.query("SELECT i.application_id, a.accounting_period, i.merchant_id, m.merchant_name, SUM(i.impact_cent)"
                        + " FROM settlement_config_retro_items i JOIN ar_ap_items a ON a.id = i.adjustment_ref LEFT JOIN merchants m ON m.id = i.merchant_id"
                        + " WHERE i.phase = 'executed' AND i.impact_cent <> 0 AND i.document_type IN ('" + InternalPriceRetroRecalculator.DRINK + "', '"
                        + InternalPriceRetroRecalculator.EXCLUSIVE + "') AND i.business_date BETWEEN ? AND ?"
                        + " AND (CAST(? AS varchar) IS NULL OR i.project_id = ?) GROUP BY 1, 2, 3, 4 ORDER BY 2, 1, 3",
                (rs, n) -> new RetroOfBill(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5)),
                month.atDay(1), month.atEndOfMonth(), projectId, projectId);
    }
}
