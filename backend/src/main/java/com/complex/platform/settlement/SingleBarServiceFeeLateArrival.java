package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.common.Hashing;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DU 段第 513 条 513-R1（18DU 控制席判定第 513 条第 4、5 点；JDU-19、JDU-21）：美团、抖音晚到的单按客人付款时刻落进已过账的计费月。
 *
 * <p>账单侧照追溯的现成写法（{@link SingleBarServiceFeeRetro}；追-119（逐条答复）「作废重开 8000 元，全部 1 月付」，BSM:755「已实收不足的补收差额」）：原月账单还有没付的，
 * 连这笔一起作废重开一张（只管没付的那部分）；付清了的另挂一笔补收；新账单记收到那个月、按收到那个月推付账日。报表侧（附一类比追-61、追-49、追-124）：分红、主体收入
 * 与利润把这笔记在收到那个月、单列「门票综合服务费渠道晚到补收（所属…）」（调整行 late_carried_cent），原月数不动。当天给酒吧发一条调整短信（BSM:1598；出口与写法同
 * 退票调整），写补多少、异议截止用原账单的（附一类比追-122），到新账单的出账日不再逐笔发。原月没过账的照常并进原月，不走本类。
 */
@Component
class SingleBarServiceFeeLateArrival {

    private final JdbcTemplate jdbc;
    private final SingleBarServiceFeeService fees;
    private final FinanceRepository finance;
    private final InternalPayDayService payDays;
    private final MerchantAmountChangeNotifier notifier;

    SingleBarServiceFeeLateArrival(JdbcTemplate jdbc, SingleBarServiceFeeService fees, FinanceRepository finance, InternalPayDayService payDays,
                                   @Lazy MerchantAmountChangeNotifier notifier) {
        this.jdbc = jdbc;
        this.fees = fees;
        this.finance = finance;
        this.payDays = payDays;
        this.notifier = notifier;
    }

    /** 落票之前：该月已过账（挂过月应收，或该月结算单已结清）的，锁月行（与过账、退票串行），记下台账已登记额与月总额；没过账返回空。 */
    Before before(String monthId) {
        Map<String, Object> month = jdbc.queryForMap("""
                SELECT m.ar_ap_item_id,
                       EXISTS (SELECT 1 FROM settlement_bills b WHERE b.period_start = m.billing_month
                                  AND (b.project_id IS NULL OR b.project_id = m.project_id) AND b.status = 'settled') AS settled
                  FROM single_bar_service_fee_months m WHERE m.id = ? FOR UPDATE OF m
                """, monthId);
        String arId = (String) month.get("ar_ap_item_id");
        if (arId == null && !Boolean.TRUE.equals(month.get("settled"))) {
            return null;
        }
        return new Before(monthId, arId, arId != null ? fees.registeredTotal(monthId) : 0L, fees.monthTotal(monthId));
    }

    record Before(String monthId, String arId, long registered, long total) {
    }

    /** 落票之后：月总额变了才登记——补收或作废重开、调整行（记收到那个月）与当天的调整短信。同一张单只落一次票，不会重入。 */
    void after(Before b, String orderId, String project, String bar, LocalDate billingMonth) {
        long after = fees.monthTotal(b.monthId());
        if (after == b.total()) {
            return; // 封顶已满：月总额不变，没有要补的。
        }
        Instant now = Instant.now();
        YearMonth periodMonth = fees.businessMonth(project, bar, now);
        YearMonth billing = YearMonth.from(billingMonth);
        String period = periodMonth.toString();
        String key = "sbfl_" + Hashing.idempotencyCode(orderId);
        long diff = after - b.registered();
        SingleBarServiceFeeService.Cut cut = SingleBarServiceFeeService.Cut.NONE;
        String supplement = null;
        String original = null;
        long reopened = 0L;
        if (diff > 0L) {
            ArApItemRecord current = fees.currentReceivable(b.monthId());
            if (current != null) {
                original = current.id();
                reopened = current.unpaidAmountCent();
                cut = fees.cut(b.monthId(), reopened, key, "SBF-作废-", period, now);
            } else {
                original = jdbc.queryForObject("""
                        SELECT COALESCE((SELECT a.supplement_item_id FROM single_bar_service_fee_adjustments a
                                          WHERE a.month_id = m.id AND a.supplement_item_id IS NOT NULL ORDER BY a.created_at DESC LIMIT 1),
                                        m.ar_ap_item_id)
                          FROM single_bar_service_fee_months m WHERE m.id = ?
                        """, String.class, b.monthId());
            }
            supplement = "arap_sbf_wd_" + key;
            var schedule = payDays.schedule(SingleBarServiceFeeService.SOURCE_TYPE, project, periodMonth.atDay(1), now);
            ArApItemRecord item = new ArApItemRecord(supplement, "SBF-WD-" + key, "receivable", bar, SingleBarServiceFeeService.SOURCE_TYPE, key,
                    reopened + diff, 0L, reopened + diff, "CNY", schedule.dueDate(), period, "pending_collection", now, now, null, project, null, null,
                    SingleBarServiceFeeService.LINE_LABEL + (reopened > 0L ? "（作废重开，含渠道晚到补收 " + RetroText.money(diff) + "）" : "（渠道晚到补收）"));
            finance.appendArApItem(item);
            payDays.record(item, schedule, project);
            if (b.arId() == null) {
                jdbc.update("UPDATE single_bar_service_fee_months SET ar_ap_item_id = ? WHERE id = ?", supplement, b.monthId());
            }
        }
        jdbc.update("""
                INSERT INTO single_bar_service_fee_adjustments (refund_id, month_id, accounting_period, before_cent, after_cent, pending_cut_cent,
                    refund_due_cent, reversal_item_id, restated_item_id, supplement_item_id, supplement_cent, reopened_cent, late_carried_cent)
                VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?)
                """, key, b.monthId(), period, b.registered(), after, cut.cent(), cut.reversalId(), cut.restatedId(), supplement,
                supplement == null ? 0L : diff, reopened, periodMonth.equals(billing) ? 0L : after - b.total());
        if (supplement != null) {
            LocalDate deadline = jdbc.queryForList("SELECT objection_deadline FROM internal_payable_schedules WHERE ar_ap_item_id = ?",
                    LocalDate.class, original == null ? supplement : original).stream().findFirst().orElse(null);
            notifier.notifyAfterCommit(bar, "adjustment", diff, ComprehensiveServiceFeeRetroRecalculator.FEE_LABEL + "调整（渠道晚到的单，所属 "
                            + RetroText.month(billing) + "）：应补交 " + RetroText.money(diff) + (reopened > 0L ? "；" + RetroText.month(billing) + "账单 "
                            + RetroText.money(reopened) + "作废，重开 " + RetroText.money(reopened + diff) : ""),
                    deadline, null, project, "sbf-late:" + orderId);
        }
    }
}
