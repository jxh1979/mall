package com.complex.platform.finance;

// 文件版本：V0.04

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.dividend.DividendRepository;
import com.complex.platform.dividend.DividendService;
import com.complex.platform.inventory.InventoryRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
 * 专属直付按内部结算价应直付额与渠道费（通路费与销售渠道费，BSM:749）计份额行归属主体、赠送权益兑付实付计单头赠送权益收款主体；另取游乐故障补偿履约
 * （承担主体）、提成与报酬拨付冲回（平台主体付款的应收）、传媒演出门票分成（付方）、积分发行费（合同销售方自身成本，BSM:749）与发放的工资单税前应发。
 * 代收后转付的域间份额、到期未核销归属、单店直付及其追收与外部采购不计。酒吧经营主体与名下有游乐项目或有过游乐域内结算行的游乐商户的经营主体逐店取销货成本（扣坏账订单出库成本）、
 * 费用台账六类与单一酒吧门票综合服务费（同 DividendService.computeStatement），不扣税费。</p>
 */
@Service
public class EntityProfitService {

    /** 收入分项：incomeType 同 EntityTaxService.INCOME_LABELS。 */
    public record RevenueItem(String incomeType, long amountCent) {
    }

    /** 成本分项：costType 平台主体为下列各项，酒吧与引进参股的游乐项目经营主体同持股分红明细行类型（cost_inventory、expense_*）。 */
    public record CostItem(String costType, long amountCent, String note) {
        /** note：第十八批 DH 段第 395 条 E1-R11 追溯成本项写「所属 2026 年 11 月」，其余为空。 */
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
        List<String> months = new ArrayList<>();
        for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
            months.add(m.toString());
            for (var item : incomes.income(entityId, m)) revenue.merge(item.incomeType(), item.amountCent(), Math::addExact);
        }
        Map<String, Long> cost = new LinkedHashMap<>();
        Map<String, String> notes = new LinkedHashMap<>();
        List<Map<String, Object>> bars = incomes.bars(entityId);
        if (bars.isEmpty()) {
            platformCost(entityId, start, end, cost, notes);
        } else {
            for (Map<String, Object> bar : bars) barCost((String) bar.get("id"), start.atDay(1), end.atEndOfMonth(), months, cost);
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
        List<RevenueItem> revenueItems = revenue.entrySet().stream().filter(e -> e.getValue() != 0)
                .map(e -> new RevenueItem(e.getKey(), e.getValue())).toList();
        List<CostItem> costItems = cost.entrySet().stream().filter(e -> e.getValue() != 0)
                .map(e -> new CostItem(e.getKey(), e.getValue(), notes.get(e.getKey()))).toList();
        long revenueCent = revenueItems.stream().mapToLong(RevenueItem::amountCent).reduce(0L, Math::addExact);
        long costCent = costItems.stream().mapToLong(CostItem::amountCent).reduce(0L, Math::addExact);
        return new Profit(revenueCent, revenueItems, costCent, costItems, Math.subtractExact(revenueCent, costCent), bars.isEmpty() ? "platform" : "dividend");
    }

    /** 平台主体按第十八批裁决 60 原文：作为付款方的内部结算应付＋作为发放主体的工资单税前应发。 */
    private void platformCost(String entityId, YearMonth start, YearMonth end, Map<String, Long> cost, Map<String, String> notes) {
        LocalDate first = start.atDay(1);
        LocalDate lastBill = end.atDay(1);
        LocalDate last = end.atEndOfMonth();
        String from = start.toString();
        String to = end.toString();
        // ①工资单税前应发：小费与服务费应发属代收代付不计（同 210-R1 JdbcMerchantExpenseRepository 工资单月结人工成本）。
        cost.put("payroll", sum("SELECT COALESCE(SUM(total_cent + tax_cent - tip_cent - service_fee_cent), 0) FROM staff_payroll_statements"
                + " WHERE payer_company_id = ? AND month BETWEEN ? AND ?", entityId, from, to));
        // 第十八批 DH 段第 395 条 EC-R3 二（2026-12-02 EC-Q5「没扣到手的由发薪公司向员工追」）：卡座提成追溯扣回转成的离职员工应收在挂应收当月冲减工资成本，
        //   作废取消的加回；转坏账另列一行（EC-R10 六，EC-Q5a-8「确认当月加回工资成本，单列一行」，撤销当月减回）。
        cost.put("payroll_retro_receivable", sum("SELECT COALESCE(SUM(CASE WHEN l.amount_cent < 0 THEN -src.amount_cent ELSE src.amount_cent END), 0)"
                + " FROM ar_ap_item_sources src JOIN staff_commission_ledger l ON l.id = src.source_id"
                + " JOIN ar_ap_items i ON i.id = src.ar_ap_item_id AND i.source_type = 'staff_retro_recovery'"
                + " JOIN staff_payroll_statements s ON s.id = split_part(i.source_id, ':', 1)"
                + " WHERE src.source_type = 'staff_commission_ledger' AND s.payer_company_id = ? AND i.accounting_period BETWEEN ? AND ?", entityId, from, to));
        cost.put("payroll_retro_bad_debt", sum("SELECT COALESCE(SUM(CASE WHEN i.accounting_period BETWEEN ? AND ? THEN b.amount_cent ELSE 0 END)"
                + " - SUM(CASE WHEN v.accounting_period BETWEEN ? AND ? THEN b.amount_cent ELSE 0 END), 0) FROM staff_retro_bad_debts b"
                + " JOIN ar_ap_items r ON r.id = b.receivable_item_id JOIN staff_payroll_statements s ON s.id = split_part(r.source_id, ':', 1)"
                + " JOIN ar_ap_items i ON i.id = b.reversal_item_id LEFT JOIN ar_ap_items v ON v.id = b.revoke_item_id WHERE s.payer_company_id = ?",
                from, to, from, to, entityId));
        // ②通票分账池内分配（含超池补贴、分池追收与续算）：付方取同单酒吧份额行的归属主体（月结定格；ENUM:32「票款由娱乐平台公司统一收款」）。
        //   单店直付 exclusive_full 及其追收 exclusive_recovery 不计（BSM:1713「娱乐平台公司不取得已核销门票的收入」；组合通票专属直付在③按份额行计）。
        cost.put("pool_distribution", sum("SELECT COALESCE(SUM(i.final_amount_cent), 0) FROM settlement_items i"
                + " JOIN settlement_bill_format_shares s ON s.bill_id = i.bill_id AND s.business_format = 'bar'" + BILLS
                + " AND i.distribution_method NOT IN ('exclusive_full', 'exclusive_recovery') AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?",
                first, lastBill, entityId));
        // 第十八批 DH 段第 395 条 E1-R11（追-28、追-61）：已确认分账单上的追溯行另成两项、写所属原月——池分账追溯（付给酒吧的，计通票归属主体）与
        //   渠道费追溯（行的受益主体＝本主体的 cost_channel）。不另加超池贴补成本：贴补本来就藏在业态份额余数与池分账之差里。
        retroCost("pool_distribution_retro", "pooled", entityId, first, lastBill, cost, notes);
        retroCost("channel_fee_retro", "cost_channel", entityId, first, lastBill, cost, notes);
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
        for (YearMonth m = start; !m.isAfter(end); m = m.plusMonths(1)) {
            incomes.recoveryDiffs(m).forEach((bill, diffs) -> jdbc.query("SELECT business_format FROM settlement_bill_format_shares WHERE bill_id = ?"
                            + " AND beneficiary_kind = 'entity' AND beneficiary_entity_id = ?",
                    rs -> {
                        cost.merge("channel_fee", diffs.getOrDefault("channel:" + rs.getString("business_format"), 0L), Math::addExact);
                    }, bill, entityId));
        }
        // ⑤赠送权益兑付实付（V377，计单头赠送权益收款主体）与游乐故障补偿履约（应付减撤销追收，计承担主体）。
        cost.put("gift_redemption", sum("SELECT COALESCE(SUM(s.gift_actual_paid_cent), 0) FROM settlement_bill_format_shares s" + BILLS
                + " AND b.gift_beneficiary_entity_id = ?", first, lastBill, entityId));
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
        //   积分兑换券核销按内部结算价记出钱公司（全国积分结算中心）。原有四项原单取数不动：追溯行 source_id 是「申请编号|散列」，联不进去。
        var retro = retroAmounts.cost(entityId, start, end);
        cost.put("internal_price_retro", retro.cent());
        if (retro.cent() != 0L) {
            notes.put("internal_price_retro", "所属 " + String.join("、", retro.months().stream()
                    .map(m -> com.complex.platform.settlement.RetroText.month(YearMonth.parse(m))).toList()));
        }
        cost.put("points_voucher_settlement", retroAmounts.pointsVoucherCost(entityId, first, last));
    }

    /** 酒吧经营主体逐店：同持股分红正式单的销货成本与费用（DividendService.computeStatement），营业日窗同 233-R4。 */
    private void barCost(String merchantId, LocalDate first, LocalDate last, List<String> months, Map<String, Long> cost) {
        String bar = businessDays.barOfMerchant(merchantId);
        String project = bar == null ? businessDays.projectOfMerchant(merchantId) : null;
        Instant from = businessDays.start(project, bar, first);
        Instant to = businessDays.end(project, bar, last);
        long goods = Math.subtractExact(inventory.sumOutboundCost(merchantId, null, first.toString(), last.toString(), from, to).outboundTotalCostCent(),
                inventory.sumBadDebtBarOrderOutboundCost(merchantId, from, to));
        cost.merge("cost_inventory", goods, Math::addExact);
        for (var expense : dividends.sumExpenseByType(merchantId, months, List.copyOf(DividendService.EXPENSE_TYPES))) {
            cost.merge("expense_" + expense.expenseType(), expense.totalCent(), Math::addExact);
        }
        cost.merge("expense_ticket_service_fee", dividends.sumSingleBarServiceFeeCent(merchantId, first, last), Math::addExact);
        // 第十八批 DH 段第 395 条 SVC-R7：门票综合服务费追溯改计到本期的部分单列（追-59、追-124）。
        long serviceFeeRetro = dividends.listSingleBarServiceFeeRetro(merchantId, first, last).stream()
                .mapToLong(com.complex.platform.dividend.DividendRepository.ServiceFeeRetroLine::amountCent).sum();
        if (serviceFeeRetro != 0L) {
            cost.merge("expense_ticket_service_fee_retro", serviceFeeRetro, Math::addExact);
        }
        // 第十八批 DH 段第 395 条 EC-R10 六（EC-Q5a-8「和酒吧那本一致」）：费用台账里转坏账加回、撤销减回的人工行从「费用·人工」挪到单列一行，同月同额。
        long badDebt = sum("SELECT COALESCE(SUM(amount_cent), 0) FROM merchant_expense_entries WHERE merchant_id = ? AND period BETWEEN ? AND ?"
                + " AND source = 'auto_payroll' AND (starts_with(id, 'mex_aru_') OR starts_with(id, 'mex_arv_'))", merchantId, months.getFirst(), months.getLast());
        if (badDebt != 0) {
            cost.merge("expense_labor", -badDebt, Math::addExact);
            cost.merge("payroll_retro_bad_debt", badDebt, Math::addExact);
        }
    }

    /** 已确认分账单上本主体某类追溯行合计，另成一项，note 写所属原月。 */
    private void retroCost(String costType, String kind, String entityId, LocalDate first, LocalDate lastBill, Map<String, Long> cost,
                           Map<String, String> notes) {
        String filter = " FROM settlement_bill_retro_lines rl JOIN settlement_bills b ON b.id = rl.bill_id WHERE b.status IN ('confirmed', 'settled')"
                + " AND b.period_start BETWEEN ? AND ? AND rl.kind = ? AND rl.entity_id = ?";
        long amount = sum("SELECT COALESCE(SUM(rl.amount_cent), 0)" + filter, first, lastBill, kind, entityId);
        if (amount == 0L) {
            return;
        }
        cost.merge(costType, amount, Math::addExact);
        List<String> months = jdbc.queryForList("SELECT DISTINCT to_char(mo.original_month, 'YYYY-MM') FROM settlement_bill_retro_line_months mo"
                + " WHERE mo.line_id IN (SELECT rl.id" + filter + ") ORDER BY 1", String.class, first, lastBill, kind, entityId);
        notes.put(costType, "所属 " + String.join("、", months.stream()
                .map(m -> com.complex.platform.settlement.RetroText.month(YearMonth.parse(m))).toList()));
    }

    private long sum(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
