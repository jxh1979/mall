package com.complex.platform.finance;

// 文件版本：V0.03

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.settlement.InternalPayDayService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 发生时入账的商户费用、通票赠饮和内部价券不预设到期日，由每日出账补定。商户费用正式出账后人工发单只用已确认排期。 */
@Service
public class MerchantFeePostings {
    private static final Logger log = LoggerFactory.getLogger(MerchantFeePostings.class);
    private static final Set<String> ACCRUALS = Set.of("property_fee", "work_order_material", "termination_penalty");
    public static final String ACCRUALS_SQL = "('" + String.join("','", ACCRUALS) + "')";
    private final JdbcTemplate jdbc;
    private final InternalPayDayService payDays;
    private final BusinessDayResolver days;
    private final FinanceRepository finance;
    private final TransactionTemplate tx;

    public MerchantFeePostings(JdbcTemplate jdbc, InternalPayDayService payDays, BusinessDayResolver days,
                               FinanceRepository finance, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.payDays = payDays;
        this.days = days;
        this.finance = finance;
        this.tx = new TransactionTemplate(manager);
    }

    static boolean accrual(String type) {
        return ACCRUALS.contains(type);
    }

    /** 只处理还没有到期日的新账。旧账已有到期日，绝不回写。 */
    public int issueDue(Instant now) {
        String before = YearMonth.from(now.atZone(LocalZone.ID)).toString();
        int posted = 0;
        for (String id : jdbc.queryForList("""
                SELECT id FROM ar_ap_items WHERE due_date IS NULL AND accounting_period<? AND origin_item_id IS NULL
                  AND (source_type IN ('pass_drink_settlement','partner_voucher') OR source_type IN """ + ACCRUALS_SQL + """
                )
                 ORDER BY project_id,accounting_period,id
                """, String.class, before)) {
            try {
                if (Boolean.TRUE.equals(tx.execute(status -> issue(id, now)))) posted++;
            } catch (RuntimeException error) {
                log.warn("往来尚未汇总出账，明细号 {}", id, error);
            }
        }
        return posted;
    }

    private boolean issue(String id, Instant now) {
        var item = finance.findArApItemByIdForUpdate(id).orElse(null);
        if (item == null || item.dueDate() != null) return false;
        boolean fee = accrual(item.sourceType());
        String route = fee ? "merchant_fee" : item.sourceType();
        String project = fee && item.projectId() != null ? item.projectId() : days.projectOfMerchant(item.counterpartyId());
        if (project == null) project = item.projectId(); // 停车兑换券的往来方是公司，按商户取不到综合体
        LocalDate first = YearMonth.parse(item.accountingPeriod()).atDay(1);
        // 按日比：同店首笔的出账时刻从库里读回，进位到微秒后会比 now 晚。
        LocalDate statement = payDays.statementAt(route, project, first, now, item.counterpartyId()).atZone(LocalZone.ID).toLocalDate();
        if (now.atZone(LocalZone.ID).toLocalDate().isBefore(statement)) return false;
        var schedule = payDays.schedule(route, project, first, now, item.counterpartyId());
        if (jdbc.update("UPDATE ar_ap_items SET due_date=?,updated_at=? WHERE id=? AND due_date IS NULL",
                schedule.dueDate(), java.sql.Timestamp.from(now), id) != 1) return false;
        payDays.record(item, schedule, project);
        return true;
    }

    public record Terms(LocalDate periodStart, Instant visibleAt, LocalDate objectionDeadline, LocalDate dueDate) {}

    public Terms terms(String itemId) {
        if (itemId == null) return null;
        return jdbc.query("""
                WITH RECURSIVE chain AS (
                    SELECT id,origin_item_id FROM ar_ap_items WHERE id=?
                    UNION SELECT o.id,o.origin_item_id FROM ar_ap_items o JOIN chain c ON c.origin_item_id=o.id
                )
                SELECT s.billing_period_start,s.visible_at,s.objection_deadline,s.scheduled_due_date
                  FROM internal_payable_schedules s JOIN chain c ON c.id=s.ar_ap_item_id
                 WHERE s.route IN ('merchant_fee','turnover_rent')
                """, (r,n) -> new Terms(r.getObject(1,LocalDate.class), r.getTimestamp(2).toInstant(),
                        r.getObject(3,LocalDate.class), r.getObject(4,LocalDate.class)), itemId).stream().findFirst().orElse(null);
    }

    public Terms requireIssued(ArApItemRecord item, Instant now) {
        Terms terms = terms(item.id());
        if ((terms != null && now.isBefore(terms.visibleAt())) || (accrual(item.sourceType()) && item.dueDate() == null)) {
            throw ApiException.conflict("MERCHANT_FEE_NOT_ISSUED", "该费用尚未汇总出账，不能提前发单");
        }
        return terms;
    }
}
