package com.complex.platform.settlement;

// 文件版本：V0.08

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.TerminationSettlementProgressPort;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroParties;
import com.complex.platform.ticketing.TicketRewardFacts;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * FS-013 单一酒吧门票综合服务费（BSM L755 / ENUM L57、BSM L804；裁决 Q33/Q33A；操作员裁决 2026-10-19 第 3 条
 * 「售出月，只退款剔除：按客人付款成功（售出）所在月计入；之后只有整张退款成功才从原月剔除重算；到期没用的票照常计费」）。
 * <ol>
 *   <li>出票即逐票锁定（与出票同一事务）：计费基数＝订单客人实付按张均分（「该张票订单上保存的最终选中价」，不取权益分摊、
 *       内部结算价，也不先扣渠道费用），费率或固定额与规则 id、逐票应计费；计费月＝付款成功时刻所属该酒吧营业日的月
 *       （BSM:1682「全系统的钱账统一按「营业日」归集」「酒吧仍按每家酒吧配置」，第十八批 AI 段 213-R1）。
 *       同一项目×酒吧×计费月首张票写入时锁定该月封顶（「该月原锁定合同约定的月度封顶」），之后改配置不影响原月。</li>
 *   <li>月应收总额＝min(Σ未退票逐票费, 锁定封顶)，未设封顶按汇总额；月结过账时单独挂酒吧应收（见
 *       {@link SettlementPostingService#postBill}），不从票款应付里扣（「按总额收付、收支两条线，不得轧差」）。</li>
 *   <li>整张退款成功（与确认拨付同一事务）：回原计费月重算；按台账已有原应收、历次调整与应退核出「已登记总额」，
 *       只登记未被覆盖的差额——先调减原应收未收部分（V344 原行不动＋冲正行＋重述行），超出部分另列应退；
 *       调整记在当前账期（当前时刻所属该酒吧营业日的月，与计费月同一口径）、关联原计费月，不动当前计费月封顶。</li>
 * </ol>
 */
@Service
public class SingleBarServiceFeeService {

    static final String SOURCE_TYPE = "single_bar_service_fee";
    /** 追溯台账的款项名（RetroLedger.LINE_LABELS 之一）。 */
    static final String LINE_LABEL = "单店门票综合服务费";

    private final JdbcTemplate jdbc;
    private final JdbcSettlementBillRepository bills;
    private final FinanceRepository finance;
    private final TerminationSettlementProgressPort settlementProgress;
    private final InternalPayDayService payDays;
    private final BusinessDayResolver businessDays;
    private final RetroLedger retroLedger;
    /** 第十八批 DU 段第 518 条：退票调整短信出口（@Lazy 防初始化环）。 */
    private final MerchantAmountChangeNotifier notifier;
    /** 第十八批 DU 段第 513 条：回流单按客人付款时刻取当时生效的服务费版本。 */
    private final ConfigVersionAt versionAt;
    /** 第十八批 DU 段第 513 条：晚到的单落进已过账月份（它反过来用本类算月额，按需取防初始化环）。 */
    private final ObjectProvider<SingleBarServiceFeeLateArrival> lateArrival;

    public SingleBarServiceFeeService(JdbcTemplate jdbc, JdbcSettlementBillRepository bills, FinanceRepository finance,
                                      InternalPayDayService payDays, BusinessDayResolver businessDays, RetroLedger retroLedger,
                                      @Lazy MerchantAmountChangeNotifier notifier, ConfigVersionAt versionAt,
                                      ObjectProvider<SingleBarServiceFeeLateArrival> lateArrival,
                                      @Lazy TerminationSettlementProgressPort settlementProgress) {
        this.jdbc = jdbc;
        this.bills = bills;
        this.finance = finance;
        this.settlementProgress = settlementProgress;
        this.payDays = payDays;
        this.businessDays = businessDays;
        this.retroLedger = retroLedger;
        this.notifier = notifier;
        this.versionAt = versionAt;
        this.lateArrival = lateArrival;
    }

    /** 时刻 at 所属该酒吧营业日的月（与 TicketOrderService.saleBusinessDate 同口径）：售出计费月与退款调整账期共用。 */
    YearMonth businessMonth(String projectId, String barId, Instant at) {
        return YearMonth.from(businessDays.merchantBusinessDate(projectId, barId, at));
    }

    /** 未挂应收的计费月（过账用）；项目为该计费月锁定的售票项目。 */
    record UnpostedMonth(String id, String projectId, String barMerchantId) {
    }

    /**
     * 第十八批 DU 段第 513 条 513-R1（18DU 控制席判定第 513 条第 3、4 点；JDU-18～JDU-20）：美团、抖音回流带客人付款时刻的单，计费月与服务费版本都按那一刻
     * （{@link com.complex.platform.ticketing.TicketCustomerPaidAt#SQL}），没带的按收到；按那一刻落进已过账的月份的，交 {@link SingleBarServiceFeeLateArrival}
     * 补收或作废重开、记收到那个月。
     */
    @EventListener
    public void onIssued(TicketRewardFacts.Issued fact) {
        Map<String, Object> order = jdbc.queryForList(
                "SELECT project_id, bar_id, ticket_type_id, amount_cent, paid_at, customer_paid_at FROM ticket_orders WHERE id=?",
                fact.orderId()).stream().findFirst().orElse(null);
        if (order == null || order.get("bar_id") == null) {
            return; // 只有单一酒吧门票（票种挂酒吧）走本条；通票酒吧部分仍按原不封顶逐票规则。
        }
        List<String> tickets = jdbc.queryForList(
                "SELECT id FROM ticket_instances WHERE order_id=? ORDER BY seq_in_order, id", String.class, fact.orderId());
        if (tickets.isEmpty()) {
            return;
        }
        String project = (String) order.get("project_id");
        String bar = (String) order.get("bar_id");
        Instant customerPaidAt = order.get("customer_paid_at") == null ? null : ((Timestamp) order.get("customer_paid_at")).toInstant();
        LocalDate month = businessMonth(project, bar, customerPaidAt != null ? customerPaidAt
                : ((Timestamp) order.get("paid_at")).toInstant()).atDay(1);
        var cfg = customerPaidAt == null ? bills.findComprehensiveServiceFee(project, bar, (String) order.get("ticket_type_id"))
                : versionAt.serviceFee(project, bar, (String) order.get("ticket_type_id"), customerPaidAt);
        String monthId = "sbfm_" + UUID.nameUUIDFromBytes((project + "|" + bar + "|" + month).getBytes(StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO single_bar_service_fee_months(id, project_id, bar_merchant_id, billing_month, cap_cent)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING
                """, monthId, project, bar, month, cfg.monthlyCapAmountCent());
        SingleBarServiceFeeLateArrival.Before late = customerPaidAt == null ? null : lateArrival.getObject().before(monthId);
        int added = 0;
        // 与退款按票均分同一算法（整数均分，前 remainder 张各多 1 分），合计恒等于订单实付。
        long amount = ((Number) order.get("amount_cent")).longValue();
        long base = amount / tickets.size();
        long remainder = amount - base * tickets.size();
        for (int i = 0; i < tickets.size(); i++) {
            long ticketBase = base + (i < remainder ? 1 : 0);
            added += jdbc.update("""
                    INSERT INTO single_bar_service_fee_tickets(parent_ticket_id, order_id, month_id, base_cent, config_id,
                        fee_bps, fixed_amount_cent, fee_cent) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (parent_ticket_id) DO NOTHING
                    """, tickets.get(i), fact.orderId(), monthId, ticketBase, cfg.id(),
                    cfg.fixedAmountCent() == null ? cfg.feeBps() : null, cfg.fixedAmountCent(),
                    ComprehensiveServiceFee.perTicketCent(cfg, ticketBase, 1));
        }
        if (late != null && added > 0) {
            lateArrival.getObject().after(late, fact.orderId(), project, bar, month);
        }
    }

    /** 该票是否已在售出时锁定服务费（是则核销时不再另抽，见 {@link SettlementSettledConsumer}）。 */
    boolean accruedAtSale(String parentTicketId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM single_bar_service_fee_tickets WHERE parent_ticket_id=?)",
                Boolean.class, parentTicketId));
    }

    /**
     * 该账单覆盖的项目×月份尚未挂应收的计费月（行锁，与退款重算串行）。生产月结出的是平台单（project_id 为空），与交易窗口同口径
     * 覆盖全部项目（{@code :project_id IS NULL OR project_id = :project_id}）。
     */
    List<UnpostedMonth> lockUnpostedMonths(String billId) {
        return jdbc.query("""
                SELECT m.id, m.project_id, m.bar_merchant_id FROM single_bar_service_fee_months m
                  JOIN settlement_bills b ON b.id = ?
                 WHERE (b.project_id IS NULL OR m.project_id = b.project_id) AND m.billing_month = b.period_start
                   AND m.ar_ap_item_id IS NULL
                 ORDER BY m.id FOR UPDATE OF m
                """, (rs, i) -> new UnpostedMonth(rs.getString("id"), rs.getString("project_id"), rs.getString("bar_merchant_id")),
                billId);
    }

    /** SVC-R4（追-111）：过账那一刻合在月账单里的追溯额一并记下，供综合账单注明其中追溯多少。 */
    void markPosted(String monthId, String arApItemId) {
        jdbc.update("UPDATE single_bar_service_fee_months SET ar_ap_item_id=?, posted_retro_cent=? WHERE id=?", arApItemId,
                monthRetro(monthId), monthId);
    }

    /**
     * 月应收总额的取数段（第十八批 BU 段 374-R2：开票清单台账来源组 {@link JdbcLedgerInvoiceRepository#GROUPS_SQL} 共用）。第十八批 DH 段第 395 条
     * SVC-R2（追-2、追-117、追-125；裁决 82 原票行不改）：s.total 按每张票最新一条逐票追溯记录的费（没有取售出时锁定的费），s.base 不含任何追溯；
     * c 为该月第一张票被追溯换过封顶的最新一次（第二、三段都是不带 GROUP BY 的聚合，恒一行，没有追溯的月不会丢）。
     */
    public static final String MONTH_TOTAL_FROM = """
            single_bar_service_fee_months m,
                   LATERAL (SELECT COALESCE(SUM(t.fee_cent), 0) AS base, COALESCE(SUM(COALESCE(r.fee_cent, t.fee_cent)), 0) AS total
                              FROM single_bar_service_fee_tickets t
                              LEFT JOIN LATERAL (SELECT x.fee_cent FROM single_bar_service_fee_ticket_retros x
                                                  WHERE x.parent_ticket_id = t.parent_ticket_id ORDER BY x.executed_at DESC LIMIT 1) r ON TRUE
                             WHERE t.month_id = m.id AND t.refund_id IS NULL) s,
                   LATERAL (SELECT count(*) > 0 AS switched, (array_agg(x.month_cap_cent ORDER BY x.executed_at DESC))[1] AS cap
                              FROM single_bar_service_fee_ticket_retros x WHERE x.month_id = m.id AND x.locks_month_cap) c
            """;
    /** 追溯后的月应收总额＝min(Σ未退票现行逐票费, 现行封顶)；LEAST 忽略空值＝不封顶（配 {@link #MONTH_TOTAL_FROM}）。 */
    public static final String MONTH_TOTAL = "LEAST(s.total, CASE WHEN c.switched THEN c.cap ELSE m.cap_cent END)";
    /** 不含任何追溯的月应收总额。 */
    static final String MONTH_BASE = "LEAST(s.base, m.cap_cent)";
    /** 月应收里属于追溯的部分（正＝补收，负＝减收）。 */
    static final String MONTH_RETRO = "((" + MONTH_TOTAL + ") - (" + MONTH_BASE + "))";
    /** 追溯补收另起一组开票的那部分（SVC-R8，追-62「一律归执行月，另起一组」）。 */
    static final String MONTH_SEPARATE = "GREATEST(" + MONTH_RETRO + ", 0)";
    /** 已改计到别的会计月的追溯部分（SVC-R7，追-59、追-124）。 */
    static final String MONTH_CARRIED = "(SELECT COALESCE(SUM(a.carried_cent), 0) FROM single_bar_service_fee_adjustments a WHERE a.month_id = m.id)";
    /**
     * 第十八批 DU 段第 517 条（BSM:755；附一类比追-124）：跨月整张退票改计到退票当月的原锁定费部分（不含追溯，追溯部分在 {@link #MONTH_CARRIED}）；
     * 第十八批 DU 段第 513 条（JDU-19）：渠道晚到的单落进已过账月份、改计到收到那个月的部分（late_carried_cent）同样不算在计费月。
     */
    static final String MONTH_REFUND_CARRIED = "(SELECT COALESCE(SUM(a.refund_carried_cent + a.late_carried_cent), 0) FROM single_bar_service_fee_adjustments a"
            + " WHERE a.month_id = m.id)";
    /**
     * 改计各行按种类拆开（第 517 条）：追溯差额 retro、退票里的追溯冲回 reversal（carried_cent），跨月退票的原锁定费 refund（refund_carried_cent）；
     * 渠道晚到补收 late（late_carried_cent，第 513 条）。
     */
    private static final String CARRIED_KINDS = "single_bar_service_fee_adjustments a JOIN single_bar_service_fee_months m ON m.id = a.month_id"
            + " CROSS JOIN LATERAL (VALUES (CASE WHEN a.retro_application_id IS NULL THEN 'reversal' ELSE 'retro' END, a.carried_cent),"
            + " ('refund', a.refund_carried_cent), ('late', a.late_carried_cent)) k(kind, cent)";

    /** 追溯后的月应收总额＝min(Σ未退票现行逐票费, 现行封顶)；未设封顶按汇总额。 */
    long monthTotal(String monthId) {
        return jdbc.queryForObject("SELECT " + MONTH_TOTAL + " FROM " + MONTH_TOTAL_FROM + " WHERE m.id = ?", Long.class, monthId);
    }

    /** 该月应收里属于追溯的部分（SVC-R2）。 */
    long monthRetro(String monthId) {
        return jdbc.queryForObject("SELECT " + MONTH_RETRO + " FROM " + MONTH_TOTAL_FROM + " WHERE m.id = ?", Long.class, monthId);
    }

    /**
     * 第十八批 AR 段第 233 条 233-R4：某计费月各项目的月应收总额，供经营主体收入按 ticket_service_fee 收入归属定主体；第十八批 DH 段第 395 条 SVC-R7：
     * 改计到别的会计月的追溯部分不算在计费月（见 {@link #monthRetros}）。第十八批 DQ 段第 716 条 716-R1（JDQ2-02「自己付给自己的两边都不计」）：自营酒吧的
     * 不计（成本侧同样不计）。第十八批 DU 段第 517 条：跨月退票改计到退票当月的原锁定费部分同样不算在计费月。
     */
    public List<ProjectTotal> monthTotals(LocalDate billingMonth) {
        return jdbc.query("SELECT m.project_id, (" + MONTH_TOTAL + ") - " + MONTH_CARRIED + " - " + MONTH_REFUND_CARRIED + " FROM " + MONTH_TOTAL_FROM
                + " WHERE m.billing_month = ?"
                + " AND m.bar_merchant_id IN (SELECT x.id FROM merchants x WHERE " + com.complex.platform.finance.EntityIncomeService.notSelfOperated("x") + ")"
                + " ORDER BY m.id", (rs, i) -> new ProjectTotal(rs.getString(1), rs.getLong(2)), billingMonth);
    }

    /** 一个计费月行的项目与月应收总额。 */
    public record ProjectTotal(String projectId, long amountCent) {
    }

    /**
     * FS-015 分红费用口径（BSM L1774 分红基数扣门票综合服务费）：该酒吧计费月落在 [from, to] 的各月应收总额之和；第十八批 DH 段第 395 条 SVC-R7
     * （追-59、追-124）：减去改计到执行月、退票当月的追溯部分（那部分由 {@link #barRetroLines} 在那个月单列）；第十八批 DU 段第 517 条：再减去跨月退票改计到
     * 退票当月的原锁定费部分（同样由 {@link #barRetroLines} 在那个月单列）。
     */
    public long barTotal(String barMerchantId, LocalDate from, LocalDate to) {
        return jdbc.queryForObject("SELECT COALESCE(SUM((" + MONTH_TOTAL + ") - " + MONTH_CARRIED + " - " + MONTH_REFUND_CARRIED + "), 0) FROM "
                + MONTH_TOTAL_FROM
                + " WHERE m.bar_merchant_id = ? AND m.billing_month BETWEEN ? AND ?", Long.class, barMerchantId, from, to);
    }

    /** SVC-R7：{@link #barTotal} 里属于追溯的部分（执行月就是计费月、没改计的追溯），供分红说明「其中追溯 x 元」。 */
    public long barRetroIncluded(String barMerchantId, LocalDate from, LocalDate to) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(" + MONTH_RETRO + " - " + MONTH_CARRIED + "), 0) FROM " + MONTH_TOTAL_FROM
                + " WHERE m.bar_merchant_id = ? AND m.billing_month BETWEEN ? AND ?", Long.class, barMerchantId, from, to);
    }

    /**
     * 某计费月的改计一行。kind：retro＝追溯差额（追-59），reversal＝退票里追溯冲回的部分（追-124），refund＝跨月退票的原锁定费部分（第十八批 DU 段第 517 条，
     * 分红与主体收入写「退票调整」），late＝渠道晚到的单落进已过账月份的部分（第 513 条，写「渠道晚到补收」）；同一所属月内按字母序排。
     */
    public record RetroLine(LocalDate billingMonth, String kind, long amountCent) {
    }

    /** SVC-R7（追-114、追-115）：会计月落在 [from, to] 的改计，按（所属计费月、种类）各一行，合计为 0 的不出。 */
    public List<RetroLine> barRetroLines(String barMerchantId, LocalDate from, LocalDate to) {
        return jdbc.query("SELECT m.billing_month, k.kind, SUM(k.cent) AS amount FROM " + CARRIED_KINDS
                + " WHERE m.bar_merchant_id = ? AND a.accounting_period BETWEEN ? AND ?"
                + " GROUP BY 1, 2 HAVING SUM(k.cent) <> 0 ORDER BY 1, 2",
                (rs, i) -> new RetroLine(rs.getObject(1, LocalDate.class), rs.getString(2), rs.getLong(3)), barMerchantId,
                YearMonth.from(from).toString(), YearMonth.from(to).toString());
    }

    /** 某会计月各项目的改计（SVC-R7 四，追-61）；kind 同 {@link RetroLine}。 */
    public record ProjectRetro(String projectId, LocalDate billingMonth, String kind, long amountCent) {
    }

    /** SVC-R7 四：会计月 accountingMonth 的改计，按（项目、所属计费月、种类）汇总，≠0 才出；716-R1：自营酒吧的不计（同 {@link #monthTotals}）。 */
    public List<ProjectRetro> monthRetros(LocalDate accountingMonth) {
        return jdbc.query("SELECT m.project_id, m.billing_month, k.kind, SUM(k.cent) AS amount FROM " + CARRIED_KINDS
                + " WHERE a.accounting_period = ?"
                + " AND m.bar_merchant_id IN (SELECT x.id FROM merchants x WHERE " + com.complex.platform.finance.EntityIncomeService.notSelfOperated("x") + ")"
                + " GROUP BY 1, 2, 3 HAVING SUM(k.cent) <> 0 ORDER BY 1, 2, 3",
                (rs, i) -> new ProjectRetro(rs.getString(1), rs.getObject(2, LocalDate.class), rs.getString(3), rs.getLong(4)),
                YearMonth.from(accountingMonth).toString());
    }

    @EventListener
    public void onRefunded(TicketRewardFacts.Refunded fact) {
        List<Map<String, Object>> tickets = jdbc.queryForList("""
                SELECT DISTINCT t.parent_ticket_id, t.month_id FROM ticket_refund_lines l
                  JOIN issued_entitlements e ON e.id = l.entitlement_id
                  JOIN single_bar_service_fee_tickets t ON t.parent_ticket_id = e.parent_ticket_id
                 WHERE l.refund_id = ?
                """, fact.refundId());
        if (tickets.isEmpty()) {
            return;
        }
        // 一笔退款只属一张订单 → 只属一个计费月。
        String monthId = (String) tickets.get(0).get("month_id");
        Map<String, Object> month = jdbc.queryForMap(
                "SELECT project_id, bar_merchant_id, ar_ap_item_id, billing_month FROM single_bar_service_fee_months WHERE id=? FOR UPDATE", monthId);
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM single_bar_service_fee_adjustments WHERE refund_id=?)", Boolean.class, fact.refundId()))) {
            return; // 同一退款事实重放不重复登记。
        }
        boolean posted = month.get("ar_ap_item_id") != null;
        long totalBefore = monthTotal(monthId);
        long before = posted ? registeredTotal(monthId) : totalBefore;
        long retroBefore = monthRetro(monthId);
        for (Map<String, Object> t : tickets) {
            jdbc.update("UPDATE single_bar_service_fee_tickets SET refund_id=?, refunded_at=now() WHERE parent_ticket_id=? AND refund_id IS NULL",
                    fact.refundId(), t.get("parent_ticket_id"));
        }
        long after = monthTotal(monthId);
        // 第十八批 DH 段第 395 条 SVC-R5（追-123、追-124）：按追溯后的逐票费与封顶回算；追溯那部分的变化记退票当月。
        long carried = monthRetro(monthId) - retroBefore;
        Instant now = Instant.now();
        YearMonth periodMonth = businessMonth((String) month.get("project_id"), (String) month.get("bar_merchant_id"), now);
        String period = periodMonth.toString();
        // 第十八批 DU 段第 517 条（BSM:755「在当前账期生成关联原计费月的调整」、BSM:1761；附一类比追-124；JDU-02、JDU-03）：退款成功时刻所属该酒吧营业月不是
        //   计费月的，不论原月过没过账，原锁定费那部分（不含追溯的月额之变）改计到退票当月、单列退票调整，原月数不动；同月照旧直接从当月扣。
        long refundCarried = periodMonth.equals(YearMonth.from(((java.sql.Date) month.get("billing_month")).toLocalDate())) ? 0L
                : after - totalBefore - carried;
        Cut cut = Cut.NONE;
        long due = 0L;
        String dueId = null;
        String retroDueId = null;
        long retroDue = 0L;
        if (posted && after < before) {
            // 未收部分调整为重算后的待收金额；已多收的差额列为应退，实际退回成功后才结清（登记付款走台账既有规则）。
            cut = cut(monthId, before - after, fact.refundId(), "SBF-CZ-", period, now);
            due = before - after - cut.cent();
            // SVC-R5（追-113）：这张票里追溯补收过的部分（−ΔD）先由冲小抵，剩下的另列「追溯冲回」一行，其余照旧列退票应退；
            //   以前追溯是往下调的（ΔD 为正）只列退票一行（2026-12-02 SVC-Q1 极端，按地图 755「只登记尚未被既有记录覆盖的差额」）。
            retroDue = Math.max(0L, Math.min(due, Math.max(0L, -carried) - cut.cent()));
            long ticketDue = due - retroDue;
            if (retroDue > 0L) {
                retroDueId = reverseRetro(fact.refundId(), monthId, tickets, month, retroDue, period, now);
                if (retroDueId == null) {
                    ticketDue = due;
                    retroDue = 0L;
                }
            }
            if (ticketDue > 0L) {
                dueId = "arap_sbf_tk_" + fact.refundId();
                // FS-021-R4：应退同走三个付账日——按当前账期推算财务指定付账日并固化（不再填「今天+30 天」）。
                var schedule = payDays.schedule(SOURCE_TYPE, (String) month.get("project_id"),
                        periodMonth.atDay(1), now);
                ArApItemRecord dueItem = new ArApItemRecord(dueId, "SBF-TK-" + fact.refundId(), "payable",
                        (String) month.get("bar_merchant_id"), SOURCE_TYPE, fact.refundId(), ticketDue, 0L, ticketDue, "CNY",
                        schedule.dueDate(), period, "pending_payment", now, now,
                        null, (String) month.get("project_id"));
                finance.appendArApItem(dueItem);
                payDays.record(dueItem, schedule, (String) month.get("project_id"));
            }
            notifyRefund(fact.refundId(), month, cut, dueId, ticketDue, retroDueId, retroDue);
        }
        jdbc.update("""
                INSERT INTO single_bar_service_fee_adjustments(refund_id, month_id, accounting_period, before_cent, after_cent,
                    pending_cut_cent, refund_due_cent, reversal_item_id, restated_item_id, refund_due_item_id, retro_due_item_id,
                    retro_due_cent, carried_cent, refund_carried_cent)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, fact.refundId(), monthId, period, before, after, cut.cent(), due, cut.reversalId(), cut.restatedId(), dueId,
                retroDueId, retroDue, carried, refundCarried);
        checkArrearsAfterReduction(cut);
    }

    // 退票或降费可能抵完最后一笔欠款。作废重开只换单，不在冲销与补收之间结清退租单。
    void checkArrearsAfterReduction(Cut cut) {
        if (cut.reversalId() != null) {
            settlementProgress.onArApItemPaid(finance.findArApItemById(cut.reversalId()).orElseThrow());
        }
    }

    /**
     * 第十八批 DU 段第 518 条（BSM:1598「凡涉及商户应收应付金额发生变化的事项一律短信通知，包括结算金额出账与调整……通知中写明金额、原因与异议截止日期」；18DU 控制席判定
     * 第 518 条 1、2、5、6 点，附一类比追-44、追-122）：已过账月份退票当天给酒吧发一条调整短信，不管原账单到没到出账日——冲小、退票应退、追溯冲回各一段（没有的不写），
     * 金额写各段合计、退款不写负数；异议截止有冲小的取被冲账单的，没有的取退票应退那笔的，只有追溯冲回的取它自己的。出口同追溯汇总短信（事件 adjustment，收件人由
     * 通知器解析），幂等键 sbf-refund:退款号。原月没过账没有往来，不调本方法（JDU-14）。
     */
    private void notifyRefund(String refundId, Map<String, Object> month, Cut cut, String ticketDueId, long ticketDue, String retroDueId,
                              long retroDue) {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT (SELECT -r.unpaid_amount_cent FROM ar_ap_items r WHERE r.id = ?) AS pending,
                       (SELECT s.objection_deadline FROM internal_payable_schedules s
                         WHERE s.ar_ap_item_id = COALESCE((SELECT r.origin_item_id FROM ar_ap_items r WHERE r.id = ?), ?, ?)) AS deadline
                """, cut.reversalId(), cut.reversalId(), ticketDueId, retroDueId);
        List<String> parts = new ArrayList<>();
        if (cut.cent() > 0L) {
            long pending = ((Number) row.get("pending")).longValue();
            parts.add("待付由 " + RetroText.money(pending) + "减为 " + RetroText.money(pending - cut.cent()) + "，付款日不变");
        }
        if (ticketDue > 0L) {
            parts.add("退给您 " + RetroText.money(ticketDue) + "（退票应退）");
        }
        if (retroDue > 0L) {
            parts.add("退给您 " + RetroText.money(retroDue) + "（追溯冲回）");
        }
        YearMonth billing = YearMonth.from(((java.sql.Date) month.get("billing_month")).toLocalDate());
        notifier.notifyAfterCommit((String) month.get("bar_merchant_id"), "adjustment", cut.cent() + ticketDue + retroDue,
                ComprehensiveServiceFeeRetroRecalculator.FEE_LABEL + "调整（退票，所属 " + RetroText.month(billing) + "）：" + String.join("；", parts),
                row.get("deadline") == null ? null : ((java.sql.Date) row.get("deadline")).toLocalDate(), null, (String) month.get("project_id"),
                "sbf-refund:" + refundId);
    }

    /**
     * SVC-R5（追-113、追-55）：退票里追溯补收过的那部分另列一行应付「追溯冲回」——编号按退款单号散列（同一计费月先后退两张各一行），冲的是该月最近一次追溯
     * 新挂的账单（合在月账单里的取月账单），会计月与到期日按退票当月重推（追溯补退规则 retro_adjustment），申请取这张票最新一条逐票追溯记录的。
     * 返回应付编号；找不到追溯申请（不会出现）返回 null，由调用方照退票一行列。
     */
    private String reverseRetro(String refundId, String monthId, List<Map<String, Object>> tickets, Map<String, Object> month, long amount,
                                String period, Instant now) {
        String app = null;
        java.sql.Timestamp latest = null;
        for (Map<String, Object> t : tickets) {
            for (Map<String, Object> row : jdbc.queryForList("""
                    SELECT application_id, executed_at FROM single_bar_service_fee_ticket_retros WHERE parent_ticket_id = ?
                     ORDER BY executed_at DESC LIMIT 1""", t.get("parent_ticket_id"))) {
                java.sql.Timestamp at = (java.sql.Timestamp) row.get("executed_at");
                if (latest == null || at.after(latest)) {
                    latest = at;
                    app = (String) row.get("application_id");
                }
            }
        }
        if (app == null) {
            app = jdbc.queryForList("SELECT application_id FROM single_bar_service_fee_ticket_retros WHERE month_id = ? ORDER BY executed_at DESC LIMIT 1",
                    String.class, monthId).stream().findFirst().orElse(null);
        }
        if (app == null) {
            return null;
        }
        String reversed = jdbc.queryForObject("""
                SELECT COALESCE((SELECT a.supplement_item_id FROM single_bar_service_fee_adjustments a
                                  WHERE a.month_id = m.id AND a.supplement_item_id IS NOT NULL ORDER BY a.created_at DESC LIMIT 1), m.ar_ap_item_id)
                  FROM single_bar_service_fee_months m WHERE m.id = ?
                """, String.class, monthId);
        String project = (String) month.get("project_id");
        String bar = (String) month.get("bar_merchant_id");
        String billingMonth = YearMonth.from(((java.sql.Date) month.get("billing_month")).toLocalDate()).toString();
        RetroExecution exec = new RetroExecution(app, null, ComprehensiveServiceFeeRetroRecalculator.FEE_LABEL, now, false,
                businessDays.merchantBusinessDate(project, bar, now), period, 1, null, Map.of(), 0L, new RetroParties());
        return retroLedger.postReversal(exec, new RetroLedger.Entry(app, "service_fee", amount, "merchant", bar, null, project, project,
                SOURCE_TYPE, "sbfrr_" + Hashing.idempotencyCode(refundId), List.of(billingMonth), period, null, LINE_LABEL,
                LINE_LABEL + "（" + ComprehensiveServiceFeeRetroRecalculator.FEE_LABEL + "追溯冲回）", null, null), reversed);
    }

    /** 一次冲小：减了多少、冲正行、重述行（没写的为空）。 */
    record Cut(long cent, String reversalId, String restatedId) {
        static final Cut NONE = new Cut(0L, null, null);
    }

    /**
     * SVC-R2 一（追-116、追-122）：对该月现行账单减 min(maxCent, 未付额)——原行不动，写冲正行（三个金额列取反）与重述行，source_id 一律取现行账单自己的；
     * 重述行抄现行账单的付款时点行（付款日、异议截止照原来的，新的待付数商户看得到）。冲正、重述行不写款项中文名（款项名照来源类型）。
     * 退款编号 arap_sbf_cz_＋key、arap_sbf_bl_＋key 与单号前缀不变。没有现行账单或减 0 返回 {@link Cut#NONE}。
     */
    Cut cut(String monthId, long maxCent, String key, String noPrefix, String period, Instant now) {
        ArApItemRecord current = currentReceivable(monthId);
        long cent = current == null ? 0L : Math.min(maxCent, current.unpaidAmountCent());
        if (cent <= 0L) {
            return Cut.NONE;
        }
        String reversalId = "arap_sbf_cz_" + key;
        finance.appendArApItem(new ArApItemRecord(reversalId, noPrefix + key, current.direction(),
                current.counterpartyId(), SOURCE_TYPE, current.sourceId(), -current.amountCent(), -current.paidAmountCent(),
                -current.unpaidAmountCent(), current.currency(), current.dueDate(), period, "reversed", now, now,
                current.merchantId(), current.projectId(), current.id(), null));
        long restated = current.amountCent() - cent;
        String restatedId = null;
        if (restated > 0L) {
            long unpaid = current.unpaidAmountCent() - cent;
            restatedId = "arap_sbf_bl_" + key;
            finance.appendArApItem(new ArApItemRecord(restatedId, "SBF-BL-" + key, current.direction(),
                    current.counterpartyId(), SOURCE_TYPE, current.sourceId(), restated, current.paidAmountCent(), unpaid,
                    current.currency(), current.dueDate(), period,
                    unpaid == 0L ? "settled" : current.paidAmountCent() > 0L ? "partial_paid" : "pending_collection",
                    now, now, current.merchantId(), current.projectId(), current.id(), null));
            jdbc.update("""
                    INSERT INTO internal_payable_schedules (ar_ap_item_id, route, project_id, counterparty_id, billing_period_start, visible_at,
                        objection_deadline, designated_pay_day, scheduled_due_date, pay_days_rule_id, route_rule_id, objection_working_days)
                    SELECT ?, route, project_id, counterparty_id, billing_period_start, visible_at, objection_deadline, designated_pay_day,
                           scheduled_due_date, pay_days_rule_id, route_rule_id, objection_working_days
                      FROM internal_payable_schedules WHERE ar_ap_item_id = ?
                    ON CONFLICT DO NOTHING
                    """, restatedId, current.id());
        }
        return new Cut(cent, reversalId, restatedId);
    }

    /** 该月应收行的来源：月编号，或追溯补收、作废重开挂过新账单的调整编号（SVC-R2）。 */
    private static final String MONTH_SOURCES = "(source_id = ? OR source_id IN (SELECT refund_id FROM single_bar_service_fee_adjustments"
            + " WHERE month_id = ? AND supplement_item_id IS NOT NULL))";

    /** 台账已登记的该月总额：应收（原账单、补收、重开，含冲正/重述）净额 − 历次应退（退票应退与追溯冲回，SVC-R2、SVC-R5）。 */
    long registeredTotal(String monthId) {
        return jdbc.queryForObject("""
                SELECT COALESCE((SELECT SUM(amount_cent) FROM ar_ap_items
                                  WHERE direction='receivable' AND source_type=? AND %s), 0)
                     - COALESCE((SELECT SUM(i.amount_cent) FROM ar_ap_items i
                                   JOIN single_bar_service_fee_adjustments a ON i.id IN (a.refund_due_item_id, a.retro_due_item_id)
                                  WHERE a.month_id=?), 0)
                """.formatted(MONTH_SOURCES), Long.class, SOURCE_TYPE, monthId, monthId, monthId);
    }

    /**
     * 当前有效、还有没付的该月应收（未被冲正/重述回指的正额行，最新一张），行锁。没付的一律作废重开成一张、付清了才另挂补收，所以同一个月至多一张
     * 没付清的现行账单（追-112、追-119）。
     */
    ArApItemRecord currentReceivable(String monthId) {
        return jdbc.queryForList("""
                SELECT a.id FROM ar_ap_items a
                 WHERE a.direction='receivable' AND a.source_type=? AND %s AND a.amount_cent > 0 AND a.unpaid_amount_cent > 0
                   AND NOT EXISTS (SELECT 1 FROM ar_ap_items c WHERE c.origin_item_id = a.id)
                 ORDER BY a.created_at DESC, a.id DESC LIMIT 1
                """.formatted(MONTH_SOURCES.replace("source_id", "a.source_id")), String.class, SOURCE_TYPE, monthId, monthId).stream().findFirst()
                .flatMap(finance::findArApItemByIdForUpdate).orElse(null);
    }
}
