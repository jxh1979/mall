package com.complex.platform.finance;

// 文件版本：V0.15

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.dividend.DividendRepository;
import com.complex.platform.dividend.DividendService;
import com.complex.platform.inventory.InventoryRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 AR 段第 233 条 233-R6：按主体汇总所属期的收入、成本与利润。只读、不建表，由「主体收入成本利润」页签与 233-R7 企业所得税系统计算现算。
 * 依据 BSM:1760「娱乐平台公司、游乐公司、传媒公司、中央餐饮公司、城市项目公司五家主体各自的收入、成本与利润，由平台汇总计算；其中涉税的正式核算数据由专业
 * 财税软件回传关键信息，平台据此与自身的内部结算数据合并计算」；第十八批裁决 60「成本＝该主体在平台内作为付款方的内部结算应付（提成拨付、渠道费、赠送权益
 * 兑付等）＋该主体作为发放主体的工资单税前应发；利润＝收入−成本……酒吧经营主体沿用持股分红的税前口径（收入−销货成本−费用）」。
 *
 * <p>收入取 233-R4 各月合计（{@link EntityIncomeService}，数据未定照样 409）；口径分流同 233-R4（名下有酒吧商户或名下有游乐项目或有过游乐域内结算行的游乐商户的按持股分红
 * 口径，后者为第十八批 CC 段 401-R1 引进参股的游乐项目经营主体）。平台主体的成本中
 * 与收入同源的项取同一批已确认或已结清的月度分账单（台账 accounting_period 是付账日所在月，会和收入错开一个月）：池内分配付方取同单酒吧份额行的归属主体、
 * 专属直付按内部结算价应直付额与渠道费（通路费与销售渠道费，BSM:749）计份额行归属主体、赠送权益兑付实付计单头赠送权益收款主体（含本期单上跨月撤销追收行的
 * 实付之差，第十八批 DQ 段第 711 条）；另取游乐故障补偿履约
 * （承担主体）、提成与报酬拨付冲回（平台主体付款的应收）、传媒演出门票分成（付方）、积分发行费（合同销售方自身成本，BSM:749）与发放的工资单税前应发。
 * 代收后转付的域间份额、到期未核销归属、单店直付及其追收与外部采购不计。酒吧经营主体与名下有游乐项目或有过游乐域内结算行的游乐商户的经营主体逐店取销货成本（扣坏账订单出库成本）、
 * 费用台账六类与单一酒吧门票综合服务费（同 DividendService.computeStatement），不扣税费。</p>
 *
 * <p>第十八批 DQ 段第 716 条 716-R2（BSM:1463 / PGM:580「在商户档案上标注为自营的商户视同公司自有」；JDQ2-01、JDQ2-02、JDQ2-26）：自营酒吧与游乐商户
 * 不按商户单列，其销货成本与费用并入经营主体的平台口径（人工只计别的主体派驻人员的提成拨付与手工录入的），付给自营店的池分账、送酒、按内部结算价的专属
 * 直付及其追溯扣出；并入的项说明写「含自营店：店名」。</p>
 */
@Service
public class EntityProfitService {

    /**
     * 收入分项：incomeType 同 EntityTaxService.INCOME_LABELS。note：第十八批 DQ 段第 711 条（JDQ2-24，追-61）该类收入里追溯调整与跨月撤销冲减的说明
     * （{@link EntityIncomeService.IncomeItem#note}），同类多条以「；」连接、去重；第十八批 DQ 段第 716 条（JDQ2-26）并入了自营店的末尾写「含自营店：店名」
     * （本店在该类收入的净额不为 0 才写，同成本侧）；其余为空。
     */
    public record RevenueItem(String incomeType, long amountCent, String note) {
    }

    /** 成本分项：costType 平台主体为下列各项，酒吧与引进参股的游乐项目经营主体同持股分红明细行类型（cost_inventory、expense_*）另加渠道费。 */
    public record CostItem(String costType, long amountCent, String note) {
        /**
         * note：第十八批 DH 段第 395 条 E1-R11 追溯成本项写「所属 2026 年 11 月」；第十八批 DQ 段第 711 条赠送权益兑付与渠道费并入了跨月撤销追回的写
         * 「含跨月撤销追回（所属 2026 年 11 月）」；第十八批 DQ 段第 716 条并入了自营店的末尾写「含自营店：店名」；所属月与跨月撤销追回都只写扣出付给
         * 自营店的那部分之后仍有的；其余为空。
         */
        public CostItem(String costType, long amountCent) {
            this(costType, amountCent, null);
        }
    }

    /** basis：platform 平台主体口径，dividend 酒吧与引进参股的游乐项目经营主体（401-R1）持股分红税前口径。金额为 0 的分项不列。 */
    public record Profit(long revenueCent, List<RevenueItem> revenueItems, long costCent, List<CostItem> costItems, long profitCent, String basis) {
    }

    private static final String BILLS = " JOIN settlement_bills b ON b.id = s.bill_id WHERE b.status IN ('confirmed', 'settled')"
            + " AND b.period_start BETWEEN ? AND ?";

    private final JdbcTemplate jdbc;
    private final EntityIncomeService incomes;
    private final BusinessDayResolver businessDays;
    private final InventoryRepository inventory;
    private final DividendRepository dividends;
    private final com.complex.platform.settlement.InternalPriceRetroAmounts retroAmounts;

    public EntityProfitService(JdbcTemplate jdbc, EntityIncomeService incomes, BusinessDayResolver businessDays, InventoryRepository inventory,
            DividendRepository dividends, com.complex.platform.settlement.InternalPriceRetroAmounts retroAmounts) {
        this.jdbc = jdbc;
        this.incomes = incomes;
        this.businessDays = businessDays;
        this.inventory = inventory;
        this.dividends = dividends;
        this.retroAmounts = retroAmounts;
    }

    public Profit profit(String entityId, YearMonth start, YearMonth end) {
        Map<String, Long> revenue = new TreeMap<>();
        Map<String, Set<String>> revenueNotes = new LinkedHashMap<>();
        Map<String, Map<String, Long>> revenueStores = new LinkedHashMap<>();
        List<String> months = new ArrayList<>();
        for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
            months.add(m.toString());
            for (var item : incomes.income(entityId, m)) {
                revenue.merge(item.incomeType(), item.amountCent(), Math::addExact);
                if (item.note() != null) revenueNotes.computeIfAbsent(item.incomeType(), k -> new LinkedHashSet<>()).add(item.note());
                if (item.selfStore() != null) revenueStores.computeIfAbsent(item.incomeType(), k -> new LinkedHashMap<>())
                        .merge(item.selfStore(), item.amountCent(), Math::addExact);
            }
        }
        Map<String, Long> cost = new LinkedHashMap<>();
        Map<String, String> notes = new LinkedHashMap<>();
        Map<String, Set<String>> retroMonths = new LinkedHashMap<>(); // 追溯成本项 → 所属原月（年-月）
        List<Map<String, Object>> bars = incomes.bars(entityId);
        if (bars.isEmpty()) {
            platformCost(entityId, start, end, months, cost, notes, retroMonths);
        } else {
            for (Map<String, Object> bar : bars) barCost((String) bar.get("id"), start.atDay(1), end.atEndOfMonth(), months, cost);
            // 第 889 条：原公司仍经营原单那家酒吧的，新公司扣回、补发的提成已进那家的人工（mex_afp_、mex_arr_）；店已不在本公司名下的在这里补上。
            cost.merge("payroll_former_payer", sum("SELECT COALESCE(SUM(l.amount_cent), 0) FROM staff_payroll_statement_lines l"
                    + " JOIN staff_payroll_statements s ON s.id = l.statement_id WHERE s.month BETWEEN ? AND ? AND l.component_type = 'commission'"
                    + " AND l.calculation_snapshot->>'former_payer_id' = ? AND l.calculation_snapshot->>'former_bar_id' = l.calculation_snapshot->>'former_merchant_id'"
                    + " AND l.calculation_snapshot->>'former_merchant_id' <> ALL (string_to_array(?, ','))", start.toString(), end.toString(), entityId,
                    String.join(",", bars.stream().map(bar -> (String) bar.get("id")).toList())), Math::addExact);
            // 第十八批 DH 段第 395 条 EC-R10 六（EC-Q5a「只有派驻到别家、由别的公司发薪的，才只由发薪公司担」、EC-Q5a-8）：摊到从没在任何酒吧人工里减过的台账行
            // （派驻到别家那几行）的转坏账额由发薪公司自己担，每个主体只算一次。
            cost.merge("payroll_retro_bad_debt", sum("SELECT COALESCE(SUM(CASE WHEN i.accounting_period BETWEEN ? AND ? THEN u.amount_cent ELSE 0 END)"
                    + " - SUM(CASE WHEN v.accounting_period BETWEEN ? AND ? THEN u.amount_cent ELSE 0 END), 0) FROM staff_retro_bad_debts b"
                    + " JOIN ar_ap_items r ON r.id = b.receivable_item_id JOIN staff_payroll_statements s ON s.id = split_part(r.source_id, ':', 1)"
                    + " JOIN ar_ap_items i ON i.id = b.reversal_item_id LEFT JOIN ar_ap_items v ON v.id = b.revoke_item_id"
                    + " JOIN ar_ap_item_sources u ON u.ar_ap_item_id = b.reversal_item_id AND u.source_type = 'staff_retro_uncollectible'"
                    + " JOIN ar_ap_item_sources x ON x.ar_ap_item_id = b.receivable_item_id AND x.source_type = 'staff_commission_ledger' AND x.source_id = u.source_id"
                    + " WHERE s.payer_company_id = ? AND NOT EXISTS (SELECT 1 FROM merchant_expense_entries e"
                    + " WHERE e.id IN ('mex_arr_' || u.source_id, 'mex_aer_' || x.id))", start.toString(), end.toString(), start.toString(), end.toString(),
                    entityId), Math::addExact);
        }
        // 第十八批 FY 段 511-R3：本公司全部第三方支付收款的通路费（BSM:749）。
        for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
            cost.merge("channel_fee", incomes.routeFeeCent(entityId, m), Math::addExact);
            cost.merge("card_bonus", incomes.cardBonusCent(entityId, m), Math::addExact);
            // 1113-R4：门票以外收款的手续费追溯差额记执行当月，与票款的追溯行并成一项。
            EntityIncomeService.RouteFeeRetro retro = incomes.routeFeeRetro(entityId, m);
            cost.merge("channel_fee_retro", retro.cent(), Math::addExact);
            if (!retro.months().isEmpty()) {
                retroMonths.computeIfAbsent("channel_fee_retro", k -> new TreeSet<>()).addAll(retro.months());
            }
        }
        retroMonths.forEach((type, originals) -> notes.put(type, "所属 " + String.join("、", originals.stream()
                .map(m -> com.complex.platform.settlement.RetroText.month(YearMonth.parse(m))).toList())));
        List<RevenueItem> revenueItems = revenue.entrySet().stream().filter(e -> e.getValue() != 0)
                .map(e -> new RevenueItem(e.getKey(), e.getValue(), note(revenueNotes.get(e.getKey()), revenueStores.get(e.getKey())))).toList();
        List<CostItem> costItems = cost.entrySet().stream().filter(e -> e.getValue() != 0)
                .map(e -> new CostItem(e.getKey(), e.getValue(), notes.get(e.getKey()))).toList();
        long revenueCent = revenueItems.stream().mapToLong(RevenueItem::amountCent).reduce(0L, Math::addExact);
        long costCent = costItems.stream().mapToLong(CostItem::amountCent).reduce(0L, Math::addExact);
        return new Profit(revenueCent, revenueItems, costCent, costItems, Math.subtractExact(revenueCent, costCent), bars.isEmpty() ? "platform" : "dividend");
    }

    /** 平台主体按第十八批裁决 60 原文：作为付款方的内部结算应付＋作为发放主体的工资单税前应发。 */
    private void platformCost(String entityId, YearMonth start, YearMonth end, List<String> months, Map<String, Long> cost, Map<String, String> notes,
                              Map<String, Set<String>> retroMonths) {
        LocalDate first = start.atDay(1);
        LocalDate lastBill = end.atDay(1);
        LocalDate last = end.atEndOfMonth();
        String from = start.toString();
        String to = end.toString();
        // ①工资单税前应发：小费与服务费应发、服务点单份额（第 1104 条，BSM:1715、1144）属代收代付不计（同 JdbcMerchantExpenseRepository 工资单月结人工成本）。
        cost.put("payroll", sum("SELECT COALESCE(SUM(s.total_cent + s.tax_cent - s.tip_cent - s.service_fee_cent - (SELECT COALESCE(SUM(l.amount_cent), 0)"
                + " FROM staff_payroll_statement_lines l JOIN staff_commission_ledger c ON c.id = l.source_id AND c.source_type = 'service_order'"
                + " WHERE l.statement_id = s.id AND l.source_type = 'staff_commission_ledger')), 0) FROM staff_payroll_statements s"
                + " WHERE s.payer_company_id = ? AND s.month BETWEEN ? AND ?", entityId, from, to));
        // 第 889 条：员工换公司后新公司工资里扣回、补发的原公司提成，按两家往来还给原公司——新公司加回，原公司冲减，两家合起来为零。
        cost.put("payroll_former_payer", sum("SELECT COALESCE(SUM(CASE WHEN s.payer_company_id = ? THEN -l.amount_cent ELSE l.amount_cent END), 0)"
                + " FROM staff_payroll_statement_lines l JOIN staff_payroll_statements s ON s.id = l.statement_id"
                + " WHERE s.month BETWEEN ? AND ? AND l.component_type = 'commission' AND l.calculation_snapshot->>'former_payer_id' IS NOT NULL"
                + " AND ? IN (s.payer_company_id, l.calculation_snapshot->>'former_payer_id')", entityId, from, to, entityId));
        // 第十八批 DH 段第 395 条 EC-R3 二（2026-12-02 EC-Q5「没扣到手的由发薪公司向员工追」）：卡座提成追溯扣回转成的离职员工应收在挂应收当月冲减工资成本，
        //   作废取消的加回；转坏账另列一行（EC-R10 六，EC-Q5a-8「确认当月加回工资成本，单列一行」，撤销当月减回）。
        // 第 1017 条（BSM:1490、1775）：账单作废、退款重算后向离职员工追收的卡座提成同样在挂应收当月冲减，记当时发这笔提成的公司；
        //   小费与服务费代收代付（BSM:1720），上面①本来就没计，不冲。
        cost.put("payroll_retro_receivable", sum("SELECT COALESCE(SUM(CASE WHEN l.amount_cent < 0 THEN -src.amount_cent ELSE src.amount_cent END), 0)"
                + " FROM ar_ap_item_sources src JOIN staff_commission_ledger l ON l.id = src.source_id"
                + " JOIN ar_ap_items i ON i.id = src.ar_ap_item_id AND i.source_type = 'staff_retro_recovery'"
                + " JOIN staff_payroll_statements s ON s.id = split_part(i.source_id, ':', 1)"
                + " WHERE src.source_type = 'staff_commission_ledger' AND s.payer_company_id = ? AND i.accounting_period BETWEEN ? AND ?", entityId, from, to)
                - sum("SELECT COALESCE(SUM(src.amount_cent), 0) FROM ar_ap_item_sources src"
                + " JOIN ar_ap_items i ON i.id = src.ar_ap_item_id AND i.source_type = 'staff_bar_recovery'"
                + " JOIN staff_payroll_statement_lines l ON l.source_type = 'bar_commission' AND l.source_id = src.source_id"
                + " JOIN staff_payroll_statements s ON s.id = l.statement_id"
                + " WHERE src.source_type = 'bar_commission_reversal' AND s.payer_company_id = ? AND i.accounting_period BETWEEN ? AND ?", entityId, from, to));
        cost.put("payroll_retro_bad_debt", sum("SELECT COALESCE(SUM(CASE WHEN i.accounting_period BETWEEN ? AND ? THEN b.amount_cent ELSE 0 END)"
                + " - SUM(CASE WHEN v.accounting_period BETWEEN ? AND ? THEN b.amount_cent ELSE 0 END), 0) FROM staff_retro_bad_debts b"
                + " JOIN ar_ap_items r ON r.id = b.receivable_item_id JOIN staff_payroll_statements s ON s.id = split_part(r.source_id, ':', 1)"
                + " JOIN ar_ap_items i ON i.id = b.reversal_item_id LEFT JOIN ar_ap_items v ON v.id = b.revoke_item_id WHERE s.payer_company_id = ?",
                from, to, from, to, entityId));
        // ②通票分账池内分配（含超池补贴、分池追收与续算）：付方取同单酒吧份额行的归属主体（月结定格；ENUM:32「票款由娱乐平台公司统一收款」）。
        //   单店直付 exclusive_full 及其追收 exclusive_recovery 不计（BSM:1713「娱乐平台公司不取得已核销门票的收入」；组合通票专属直付在③按份额行计）。
        //   第十八批 DQ 段第 716 条 716-R2（JDQ2-02）：分给本主体自营店的不计（自己付给自己，收入侧同样不计）。
        cost.put("pool_distribution", sum("SELECT COALESCE(SUM(i.final_amount_cent), 0) FROM settlement_items i"
                + " JOIN settlement_bill_format_shares s ON s.bill_id = i.bill_id AND s.business_format = 'bar'" + BILLS
                + " AND i.distribution_method NOT IN ('exclusive_full', 'exclusive_recovery') AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?"
                + " AND i.merchant_id NOT IN (" + EntityIncomeService.SELF_OPERATED_IDS + ")", first, lastBill, entityId, entityId));
        // 第十八批 DH 段第 395 条 E1-R11（追-28、追-61）：已确认分账单上的追溯行另成两项、写所属原月——池分账追溯（付给酒吧的，计通票归属主体）与
        //   渠道费追溯（行的受益主体＝本主体的 cost_channel）。不另加超池贴补成本：贴补本来就藏在业态份额余数与池分账之差里。
        retroCost("pool_distribution_retro", "pooled", entityId, first, lastBill, cost, retroMonths);
        retroCost("channel_fee_retro", "cost_channel", entityId, first, lastBill, cost, retroMonths);
        // ③专属直付按内部结算价应直付额（V606 列注释「为负由归属主体承担」）与④渠道费（通路费与销售渠道费，BSM:749、DEC-R3-2026-08-04-08）。
        jdbc.query("SELECT COALESCE(SUM(s.internal_settled_cent + s.recovery_internal_settled_cent), 0) AS exclusive,"
                        + " COALESCE(SUM(s.channel_fee_cent + s.route_fee_cent), 0) AS channel FROM settlement_bill_format_shares s" + BILLS
                        + " AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?",
                rs -> {
                    cost.put("exclusive_direct_settlement", rs.getLong("exclusive"));
                    cost.put("channel_fee", rs.getLong("channel"));
                }, first, lastBill, entityId);
        //   跨月撤销核销：撤销所在月按同一原月两次重算之差冲减渠道费，计原月结算单该业态份额行的归属主体（同收入 a2 一批重算，收支同冲；决策台账 FS-021
        //   「单独列追收、按原月重算」，BSM:1760「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）。
        //   第十八批 DQ 段第 711 条（JDQ2-23；追-61、规矩 19）：并入了冲减的，说明写「含跨月撤销追回（所属原月）」，同赠送权益兑付。
        Set<String> channelOriginals = new TreeSet<>();
        for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
            // 第十八批 DT 段 504-R1：「其他」按主管公司分行，键带主管公司（同收入 a2）。
            incomes.recoveryDiffs(m).forEach((bill, diffs) -> jdbc.query("SELECT s.business_format || CASE WHEN s.business_format = 'other'"
                            + " THEN '|' || COALESCE(s.beneficiary_entity_id, '') ELSE '' END AS k, to_char(b.period_start, 'YYYY-MM') AS original"
                            + " FROM settlement_bill_format_shares s JOIN settlement_bills b ON b.id = s.bill_id WHERE s.bill_id = ?"
                            + " AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?",
                    rs -> {
                        long diff = diffs.getOrDefault("channel:" + rs.getString("k"), 0L);
                        cost.merge("channel_fee", diff, Math::addExact);
                        if (diff != 0L) channelOriginals.add(rs.getString("original"));
                    }, bill, entityId));
        }
        recoveryNote("channel_fee", channelOriginals, notes);
        // ⑤赠送权益兑付实付（V377，计单头赠送权益收款主体）与游乐故障补偿履约（应付减撤销追收，计承担主体）。
        cost.put("gift_redemption", sum("SELECT COALESCE(SUM(s.gift_actual_paid_cent), 0) FROM settlement_bill_format_shares s" + BILLS
                + " AND b.gift_beneficiary_entity_id = ?", first, lastBill, entityId));
        //   第十八批 DQ 段第 711 条 711-R1（决策台账 FS-021 裁决 4「单独列追收、按原月重算」；已-9「自动冲回」；追-61、规矩 19）：原月已结付后撤销核销或退票，
        //   本期单上追收行的赠付实付之差（524-R1，与结算单表头赠付实付同口径）并入赠送权益兑付，说明写所属原月（扣出自营店之后仍有的，见⑨）。只取追收行，
        //   追溯行已在 internal_price_retro。
        Map<String, Long> giftRecovery = new TreeMap<>();
        jdbc.query("SELECT to_char(s.recovery_original_month, 'YYYY-MM') AS original, SUM(s.actual_paid_cent) AS cent"
                        + " FROM pass_gift_cost_variance_ledger s" + BILLS + " AND s.recovery_original_month IS NOT NULL AND b.gift_beneficiary_entity_id = ?"
                        + " GROUP BY 1 HAVING SUM(s.actual_paid_cent) <> 0",
                rs -> {
                    giftRecovery.put(rs.getString("original"), rs.getLong("cent"));
                }, first, lastBill, entityId);
        giftRecovery.values().forEach(cent -> cost.merge("gift_redemption", cent, Math::addExact));
        cost.put("compensation_fulfillment", sum("SELECT COALESCE(SUM(CASE WHEN i.direction = 'payable' THEN i.amount_cent ELSE -i.amount_cent END), 0)"
                + " FROM ar_ap_items i JOIN amusement_compensation_fulfillments f"
                + " ON (i.direction = 'payable' AND i.source_type = 'compensation_fulfillment' AND i.source_id = f.id)"
                + " OR (i.direction = 'receivable' AND i.source_type = 'compensation_fulfillment_recovery' AND i.source_id = f.reversal_item_id)"
                + " WHERE f.bearer_company_id = ? AND i.accounting_period BETWEEN ? AND ?", entityId, from, to));
        //   第十八批 BR 段 357-R4（裁决 60「作为付款方的内部结算应付」）：游乐域内结算应付减跨月撤销追收，计付款方游乐公司；一笔台账行对应多条结算行，用 EXISTS 不放大。
        cost.put("amusement_domain_settlement", sum("SELECT COALESCE(SUM(CASE WHEN i.direction = 'payable' THEN i.amount_cent ELSE -i.amount_cent END), 0)"
                + " FROM ar_ap_items i WHERE i.source_type = 'amusement_domain_settlement' AND i.accounting_period BETWEEN ? AND ?"
                + " AND EXISTS (SELECT 1 FROM amusement_domain_settlement_lines l WHERE l.ar_ap_item_id = i.id AND l.payer_entity_id = ?)",
                from, to, entityId));
        // ⑥提成与报酬拨付冲回：平台主体付款的应收（往来方＝本主体，按工资月）。
        cost.put("commission_transfer_reversal", sum("SELECT COALESCE(SUM(amount_cent), 0) FROM ar_ap_items WHERE direction = 'receivable'"
                + " AND source_type IN ('dispatch_commission_transfer', 'bar_payroll_transfer') AND counterparty_id = ? AND accounting_period BETWEEN ? AND ?",
                entityId, from, to));
        // ⑦传媒演出门票分成：付方为本主体（all_pass_ticket 归属），同收入 d 按应收应付台账出账营业日（应付到期日）取月：原应付留在原月，跨月调整的冲正行
        //   （来源回指原结算行）与新应付都落调整当日（BSM:1760「跨月退款和调整在当期生成冲正」）。
        cost.put("media_ticket_share", sum("SELECT COALESCE(SUM(i.amount_cent), 0) FROM ar_ap_items i JOIN media_performance_settlements s ON s.id = i.source_id"
                + " WHERE i.direction = 'payable' AND i.source_type = 'media_performance_settlement' AND s.fee_kind = 'ticket_share'"
                + " AND s.payer_entity_id = ? AND i.due_date BETWEEN ? AND ?", entityId, first, last));
        // ⑧积分发行费：本主体是合同销售方的计费月应收（BSM:749「作为合同销售方自身成本单独列支」）。
        cost.put("points_issuance", sum("SELECT COALESCE(SUM(amount_cent), 0) FROM ar_ap_items WHERE direction = 'receivable'"
                + " AND source_type = 'ticket_points_issuance' AND counterparty_id = ? AND accounting_period BETWEEN ? AND ?", entityId, from, to));
        // 第十八批 DH 段第 395 条 E1P-R7（追-61、追-175、追-176）：内部结算价追溯差额按承担公司单列一行、写所属原月（含冲回，记执行或冲回当月）；
        //   积分兑换券核销按内部结算价记出钱公司（全国积分结算中心），营销赠券记券定义的出资公司（第 531 条，BSM:1757）。原有四项原单取数不动：追溯行 source_id 是「申请编号|散列」，联不进去。
        //   所属原月在⑨扣出自营店之后写。
        cost.put("internal_price_retro", retroAmounts.cost(entityId, start, end).cent());
        //   第 886 条（BSM:1437）：积分兑换的停车抵免券没有核销流水，按挂出的应付取、记结算时定下的出钱公司；自己付给自己的不挂账，两边都不计。
        cost.put("points_voucher_settlement", Math.addExact(retroAmounts.voucherCost("points_redemption", entityId, first, last),
                sum("SELECT COALESCE(SUM(a.amount_cent), 0) FROM ar_ap_items a JOIN parking_vouchers v ON v.voucher_instance_id = a.source_id"
                        + " WHERE a.source_type = 'partner_voucher' AND a.direction = 'payable' AND v.bearer_entity_id = ?"
                        + " AND a.accounting_period BETWEEN ? AND ?", entityId, from, to)));
        cost.put("gift_voucher_settlement", retroAmounts.voucherCost("marketing_grant", entityId, first, last));
        // ⑨第十八批 DQ 段第 716 条 716-R2（BSM:1463 / PGM:580「在商户档案上标注为自营的商户视同公司自有」；JDQ2-01、JDQ2-02、JDQ2-26）：本主体名下自营店
        //   （酒吧与游乐）的销货成本与费用台账并入（同持股分红逐店取数）；人工只计别的主体派驻人员的提成拨付与手工录入的（本主体发薪的工资单月结已在①）；
        //   自营酒吧收到的送酒结算款、按内部结算价的专属直付与其内部结算价追溯是本主体付给自己的，从③⑤与追溯行扣出（收入侧同额不计）；单一酒吧门票综合服务费
        //   自付自收不计。并入的项说明写「含自营店：店名」。
        Map<String, Set<String>> stores = new LinkedHashMap<>();
        List<String> types = DividendService.EXPENSE_TYPES.stream().filter(type -> !"labor".equals(type)).toList();
        for (Map<String, Object> store : incomes.selfOperatedMerchants(entityId)) {
            String id = (String) store.get("id");
            String name = (String) store.get("merchant_name");
            Map<String, Long> own = new LinkedHashMap<>();
            storeCost(id, first, last, months, types, own);
            own.merge("expense_labor", selfLabor(id, entityId, from, to), Math::addExact);
            own.forEach((type, cent) -> {
                cost.merge(type, cent, Math::addExact);
                if (cent != 0L) stores.computeIfAbsent(type, k -> new LinkedHashSet<>()).add(name);
            });
            if ("bar".equals(store.get("merchant_type"))) {
                var paid = incomes.selfPaid(id, first, last);
                cost.merge("exclusive_direct_settlement", -paid.paidDirect(), Math::addExact);
                cost.merge("gift_redemption", -Math.addExact(paid.giftDrink(), paid.freeDirect()), Math::addExact);
                cost.merge("internal_price_retro", -Math.addExact(retroAmounts.merchant(id, "gift_drink", start, end).cent(),
                        retroAmounts.merchant(id, "exclusive_item", start, end).cent()), Math::addExact);
                // R1 意见 2（JDQ2-02、JDQ2-21；规矩 19）：本店跨月撤销的送酒与无价专属直付已随上面 selfPaid 扣出，⑤追收里属于本店的按原月同额减掉，
                //   剩下不为 0 的原月才写「含跨月撤销追回」。
                giftRecovery.replaceAll((month, cent) -> Math.subtractExact(cent, incomes.selfRecovery(id, first, last, YearMonth.parse(month))));
            }
        }
        //   第 720 条（BSM:1464 / PGM:580；JDQ2-01、JDQ2-02）：自营的餐饮、零售、其他类店只扣本主体自己付出的那部分指定店套餐——有价的看当月该业态份额行归不归
        //   本主体（「其他」只扣核销那一刻由本主体主管的，见 selfPaid），零元的看当月赠送权益收款主体；两家公司之间真付的钱照计。店内收银在第三方，收入与销货成本都不并入。
        for (String id : jdbc.queryForList(EntityIncomeService.SELF_OPERATED_STORE_IDS, String.class, entityId)) {
            for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
                LocalDate day = m.atDay(1);
                LocalDate monthEnd = m.atEndOfMonth();
                var paid = incomes.selfPaid(id, day, monthEnd);
                if (sum("SELECT COUNT(*) FROM merchants m JOIN settlement_bill_format_shares s ON s.business_format = m.merchant_type" + BILLS
                        + " AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ? AND m.id = ?", day, day, entityId, id) > 0) {
                    cost.merge("exclusive_direct_settlement", -paid.paidDirect(), Math::addExact);
                }
                if (sum("SELECT COUNT(*) FROM settlement_bill_format_shares s" + BILLS + " AND b.gift_beneficiary_entity_id = ?", day, day, entityId) > 0) {
                    cost.merge("gift_redemption", -paid.freeDirect(), Math::addExact);
                    giftRecovery.replaceAll((original, cent) -> Math.subtractExact(cent, incomes.selfRecovery(id, day, monthEnd, YearMonth.parse(original))));
                }
            }
        }
        cost.merge("internal_price_retro", -sum("SELECT COALESCE(SUM(c.cost_cent), 0) FROM internal_price_retro_costs c"
                + " JOIN ar_ap_items a ON a.id = c.ar_ap_item_id JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = a.id"
                + " WHERE c.bearer_entity_id = ? AND a.accounting_period BETWEEN ? AND ? AND l.money_kind = 'exclusive_item'"
                + " AND a.counterparty_id IN (" + EntityIncomeService.SELF_OPERATED_STORE_IDS + ")", entityId, from, to, entityId), Math::addExact);
        recoveryNote("gift_redemption", giftRecovery.entrySet().stream().filter(e -> e.getValue() != 0L).map(Map.Entry::getKey).toList(), notes);
        //   内部结算价追溯的所属原月只取扣出付给自营店的送酒与指定本店套餐之后剩下的台账行（R1 意见 2；第 720 条）。
        if (cost.get("internal_price_retro") != 0L) {
            notes.put("internal_price_retro", "所属 " + String.join("、", jdbc.queryForList("SELECT DISTINCT mo FROM internal_price_retro_costs c"
                    + " JOIN ar_ap_items a ON a.id = c.ar_ap_item_id JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = a.id,"
                    + " unnest(l.original_months) mo WHERE c.bearer_entity_id = ? AND a.accounting_period BETWEEN ? AND ?"
                    + " AND NOT (l.money_kind IN ('gift_drink', 'exclusive_item') AND a.counterparty_id IN (" + EntityIncomeService.SELF_OPERATED_IDS
                    + " AND m.merchant_type = 'bar')) AND NOT (l.money_kind = 'exclusive_item' AND a.counterparty_id IN ("
                    + EntityIncomeService.SELF_OPERATED_STORE_IDS + ")) ORDER BY 1", String.class, entityId, from, to, entityId, entityId).stream()
                    .map(m -> com.complex.platform.settlement.RetroText.month(YearMonth.parse(m))).toList()));
        }
        stores.forEach((type, names) -> notes.merge(type, "含自营店：" + String.join("、", names), (a, b) -> a + "；" + b));
    }

    /**
     * 716-R2（JDQ2-01）：自营店费用台账里计入的人工——手工录入的（含其冲正，冲正行沿 source_ref 回到原行判来源）与别的主体派驻人员的提成拨付（mex_adc_，
     * 对应应付的往来方不是本主体）；本主体发薪的工资单月结（mex_apy_ 等）与其追溯扣回不计（工资单已在①）。
     */
    private long selfLabor(String merchantId, String entityId, String from, String to) {
        return sum("SELECT COALESCE(SUM(e.amount_cent), 0) FROM merchant_expense_entries e"
                + " LEFT JOIN merchant_expense_entries o ON e.source = 'manual' AND o.id = e.source_ref"
                + " WHERE e.merchant_id = ? AND e.period BETWEEN ? AND ? AND e.expense_type = 'labor'"
                + " AND (COALESCE(o.source, e.source) <> 'auto_payroll' OR (starts_with(COALESCE(o.id, e.id), 'mex_adc_')"
                + " AND EXISTS (SELECT 1 FROM ar_ap_items a WHERE a.id = COALESCE(o.source_ref, e.source_ref) AND a.counterparty_id IS DISTINCT FROM ?)))",
                merchantId, from, to, entityId);
    }

    /** 酒吧经营主体逐店：同持股分红正式单的销货成本与费用（DividendService.computeStatement），营业日窗同 233-R4。 */
    private void barCost(String merchantId, LocalDate first, LocalDate last, List<String> months, Map<String, Long> cost) {
        storeCost(merchantId, first, last, months, List.copyOf(DividendService.EXPENSE_TYPES), cost);
        cost.merge("expense_ticket_service_fee", dividends.sumSingleBarServiceFeeCent(merchantId, first, last), Math::addExact);
        // 第十八批 DH 段第 395 条 SVC-R7：门票综合服务费追溯改计到本期的部分单列（追-59、追-124）；第十八批 DU 段第 517 条（JDU-06，附一类比追-61「单列一行」）：
        //   跨月退票改计到本期的原锁定费部分另单列一项（合计为 0 的分项随后不列）；第 513 条（JDU-19）：渠道晚到的单落进已过账月份、改计到本期的部分另单列一项。
        for (var line : dividends.listSingleBarServiceFeeRetro(merchantId, first, last)) {
            cost.merge("refund".equals(line.kind()) ? "expense_ticket_service_fee_refund_adjust"
                    : "late".equals(line.kind()) ? "expense_ticket_service_fee_late_arrival" : "expense_ticket_service_fee_retro", line.amountCent(),
                    Math::addExact);
        }
        // 第十八批 DH 段第 395 条 EC-R10 六（EC-Q5a-8「和酒吧那本一致」）：费用台账里转坏账加回、撤销减回的人工行从「费用·人工」挪到单列一行，同月同额。
        long badDebt = sum("SELECT COALESCE(SUM(amount_cent), 0) FROM merchant_expense_entries WHERE merchant_id = ? AND period BETWEEN ? AND ?"
                + " AND source = 'auto_payroll' AND (starts_with(id, 'mex_aru_') OR starts_with(id, 'mex_arv_'))", merchantId, months.getFirst(), months.getLast());
        if (badDebt != 0) {
            cost.merge("expense_labor", -badDebt, Math::addExact);
            cost.merge("payroll_retro_bad_debt", badDebt, Math::addExact);
        }
    }

    /** 一店的销货成本（扣坏账订单出库成本）与费用台账 types 各类（同 DividendService.computeStatement），营业日窗同 233-R4。 */
    private void storeCost(String merchantId, LocalDate first, LocalDate last, List<String> months, List<String> types, Map<String, Long> cost) {
        String bar = businessDays.barOfMerchant(merchantId);
        String project = bar == null ? businessDays.projectOfMerchant(merchantId) : null;
        Instant from = businessDays.start(project, bar, first);
        Instant to = businessDays.end(project, bar, last);
        long goods = Math.subtractExact(inventory.sumOutboundCost(merchantId, null, first.toString(), last.toString(), from, to).outboundTotalCostCent(),
                inventory.sumBadDebtBarOrderOutboundCost(merchantId, from, to));
        cost.merge("cost_inventory", goods, Math::addExact);
        for (var expense : dividends.sumExpenseByType(merchantId, months, types)) {
            cost.merge("expense_" + expense.expenseType(), expense.totalCent(), Math::addExact);
        }
    }

    /**
     * 收入说明：各条以「；」连接，第十八批 DQ 段第 716 条（JDQ2-26）并入了自营店的末尾写「含自营店：店名」——本店在该类收入的净额（stores：店名 → 净额）
     * 不为 0 才写，同成本侧（R1 意见 1）；都没有为空。
     */
    private static String note(Set<String> notes, Map<String, Long> stores) {
        List<String> parts = new ArrayList<>(notes == null ? Set.of() : notes);
        List<String> names = stores == null ? List.of()
                : stores.entrySet().stream().filter(e -> e.getValue() != 0L).map(Map.Entry::getKey).toList();
        if (!names.isEmpty()) {
            parts.add("含自营店：" + String.join("、", names));
        }
        return parts.isEmpty() ? null : String.join("；", parts);
    }

    /** 第十八批 DQ 段第 711 条：并入了跨月撤销追回的成本项，说明写所属原月（originals 为年-月，空则不写）。 */
    private static void recoveryNote(String costType, Collection<String> originals, Map<String, String> notes) {
        if (!originals.isEmpty()) {
            notes.put(costType, "含跨月撤销追回（所属 " + String.join("、", originals.stream()
                    .map(m -> com.complex.platform.settlement.RetroText.month(YearMonth.parse(m))).toList()) + "）");
        }
    }

    /** 已确认分账单上本主体某类追溯行合计，另成一项，所属原月收进 retroMonths。 */
    private void retroCost(String costType, String kind, String entityId, LocalDate first, LocalDate lastBill, Map<String, Long> cost,
                           Map<String, Set<String>> retroMonths) {
        // 第十八批 DQ 段第 716 条 716-R2（JDQ2-02）：付给本主体自营店的追溯行不计（收入侧同样不计）。
        String filter = " FROM settlement_bill_retro_lines rl JOIN settlement_bills b ON b.id = rl.bill_id WHERE b.status IN ('confirmed', 'settled')"
                + " AND b.period_start BETWEEN ? AND ? AND rl.kind = ? AND rl.entity_id = ?"
                + " AND COALESCE(rl.merchant_id, '') NOT IN (" + EntityIncomeService.SELF_OPERATED_IDS + ")";
        long amount = sum("SELECT COALESCE(SUM(rl.amount_cent), 0)" + filter, first, lastBill, kind, entityId, entityId);
        if (amount == 0L) {
            return;
        }
        cost.merge(costType, amount, Math::addExact);
        retroMonths.computeIfAbsent(costType, k -> new TreeSet<>()).addAll(jdbc.queryForList("SELECT to_char(mo.original_month, 'YYYY-MM')"
                + " FROM settlement_bill_retro_line_months mo WHERE mo.line_id IN (SELECT rl.id" + filter + ")", String.class, first, lastBill, kind,
                entityId, entityId));
    }

    private long sum(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
