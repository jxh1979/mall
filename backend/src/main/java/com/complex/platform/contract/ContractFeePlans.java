package com.complex.platform.contract;

// 文件版本：V0.06

import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.RevenueRefreshMarks;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.PropertyFeeProration;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.settlement.InternalPayDayService;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 合同只预排固定金额。逐月到项目出账日再锁账期、核实有效规则与日历，原计划和正式应收保持一一对应。 */
@Service
public class ContractFeePlans {
    private static final Logger log = LoggerFactory.getLogger(ContractFeePlans.class);
    private final JdbcTemplate jdbc;
    private final ContractRepository contracts;
    private final FinanceRepository finance;
    private final InternalPayDayService payDays;
    private final AuditEventService audit;
    private final MerchantAmountChangeNotifier notifier;
    private final RevenueRefreshMarks refreshMarks;
    private final TransactionTemplate tx;

    public ContractFeePlans(JdbcTemplate jdbc, ContractRepository contracts, FinanceRepository finance,
                            InternalPayDayService payDays, AuditEventService audit, MerchantAmountChangeNotifier notifier,
                            RevenueRefreshMarks refreshMarks,
                            PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.contracts = contracts;
        this.finance = finance;
        this.payDays = payDays;
        this.audit = audit;
        this.notifier = notifier;
        this.refreshMarks = refreshMarks;
        this.tx = new TransactionTemplate(manager);
    }

    /** 合同生效、续租和换约不读未来的银行日历。按期出账与自动出账共用同一份计划。 */
    ContractRentBillRecord create(ContractRentBillRecord bill, boolean onlyPlan) {
        jdbc.queryForList("SELECT id FROM contracts WHERE id=? FOR UPDATE", bill.contractId());
        if (contracts.rentBillExists(bill.contractId(), bill.period(), bill.feeType())) {
            throw ApiException.conflict("CONTRACT_RENT_ALREADY_BILLED", "本期费用已排定，请刷新后查看");
        }
        if (bill.turnoverRuleId() != null) {
            return post(bill, true);
        }
        jdbc.update("""
                INSERT INTO contract_rent_bills(id,contract_id,merchant_id,project_id,period,fee_type,amount_cent,created_at,planned_at)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, bill.id(), bill.contractId(), bill.merchantId(), bill.projectId(), bill.period(), bill.feeType(),
                bill.amountCent(), Timestamp.from(bill.createdAt()), Timestamp.from(bill.createdAt()));
        refreshMarks.markPeriods(List.of(bill.period()));
        if (!onlyPlan) {
            ContractRentBillRecord issued = issue(bill.id(), bill.createdAt(), null);
            if (issued != null) return issued;
        }
        return new ContractRentBillRecord(bill.id(), bill.contractId(), bill.merchantId(), bill.projectId(), bill.period(),
                bill.feeType(), bill.amountCent(), null, bill.createdAt(), null);
    }

    /** 手工补出指定月份的计划。没有到期的部分，不改写应收。 */
    List<ContractRentBillRecord> issuePeriod(String contract, String period, boolean onlyRent) {
        List<ContractRentBillRecord> issued = new ArrayList<>();
        Instant now = Instant.now();
        for (String id : jdbc.queryForList("""
                SELECT id FROM contract_fee_plans WHERE contract_id=? AND period=? AND voided_at IS NULL
                   AND ar_ap_item_id IS NULL AND (NOT ? OR fee_type='rent') ORDER BY fee_type
                """, String.class, contract, period, onlyRent)) {
            ContractRentBillRecord bill = issue(id, now, onlyRent ? "contract.rent_billed" : "contract.fee_billed");
            if (bill != null) issued.add(bill);
        }
        return issued;
    }

    /** 合同日常作业逐笔补齐已过出账日的账期。一家缺配置、缺日历不影响其他项目，补齐后可重跑。 */
    public int issueDue(Instant at) {
        int issued = 0;
        String before = YearMonth.from(at.atZone(LocalZone.ID)).toString();
        for (String id : jdbc.queryForList("""
                SELECT id FROM contract_fee_plans WHERE voided_at IS NULL AND ar_ap_item_id IS NULL AND period<?
                 ORDER BY project_id,period,contract_id,fee_type
                """, String.class, before)) {
            try {
                if (tx.execute(status -> issue(id, at, "contract.fee_billed")) != null) issued++;
            } catch (RuntimeException ex) {
                log.warn("合同费用尚未出账，计划号 {}", id, ex);
            }
        }
        return issued;
    }

    private ContractRentBillRecord issue(String id, Instant at, String event) {
        List<ContractRentBillRecord> pending = jdbc.query("""
                SELECT b.* FROM contract_rent_bills b JOIN contracts c ON c.id=b.contract_id
                 WHERE b.id=? AND b.planned_at IS NOT NULL AND b.ar_ap_item_id IS NULL AND b.voided_at IS NULL
                   AND c.lifecycle_status IN ('effective','expired','amended') FOR UPDATE OF b
                """, (r,n) -> new ContractRentBillRecord(id, r.getString("contract_id"), r.getString("merchant_id"),
                r.getString("project_id"), r.getString("period"), r.getString("fee_type"), r.getLong("amount_cent"),
                "arap_cf_" + Hashing.idempotencyCode(id), at, null), id);
        if (pending.isEmpty()) return null;
        var bill = pending.getFirst();
        LocalDate first = YearMonth.parse(bill.period()).atDay(1);
        LocalDate today = at.atZone(LocalZone.ID).toLocalDate();
        if (!today.isAfter(first.withDayOfMonth(first.lengthOfMonth()))
                || today.isBefore(payDays.merchantStatementDate(false, bill.projectId(), first, at))) return null;
        // 第 1115 条 1115-R3（BSM:1689）：约定的物业费是整月数，首月、末月按本合同自己的起止日折；当月 0 天的留着计划不挂，退租被驳回后还能再出。
        if ("property_fee".equals(bill.feeType())) {
            YearMonth month = YearMonth.from(first);
            int days = jdbc.queryForObject("SELECT c.effective_date, " + PropertyFeeProration.LEASE_END_SQL + " FROM contracts c WHERE c.id=?",
                    (r,n) -> PropertyFeeProration.days(month, r.getObject(1, LocalDate.class), r.getObject(2, LocalDate.class)), bill.contractId());
            if (days == 0) return null;
            long cent = PropertyFeeProration.prorate(BigDecimal.valueOf(bill.amountCent()), month, days);
            if (cent != bill.amountCent()) {
                jdbc.update("UPDATE contract_rent_bills SET amount_cent=? WHERE id=?", cent, id);
                refreshMarks.markPeriods(List.of(bill.period()));
                bill = new ContractRentBillRecord(id, bill.contractId(), bill.merchantId(), bill.projectId(), bill.period(), bill.feeType(), cent,
                        bill.arApItemId(), at, null);
            }
        }
        var posted = post(bill, false);
        if (event != null) audit.recordSuccess(event, "finance.ar_ap.manage", "contract_rent_bill", id, null, null,
                java.util.Map.of("period", bill.period(), "fee_type", bill.feeType(), "amount_cent", bill.amountCent()));
        return posted;
    }

    /** 已出账的费用被退租终审红冲，合成一条调整短信告诉商户不用付了（BSM:1598）。只作废计划的没有冲正行，不发。 */
    void notifyReversed(ContractRecord contract, List<String> voidedBills, Instant now) {
        record Reversed(String month, String fee, long cent) {}
        var reversed = jdbc.query("SELECT accounting_period,source_type,-amount_cent FROM ar_ap_items WHERE id=ANY(?)"
                        + " ORDER BY accounting_period,source_type DESC",
                (r,n) -> new Reversed(r.getString(1), FinanceService.sourceTypeLabel(r.getString(2)), r.getLong(3)),
                (Object) voidedBills.stream().map("arap_void_"::concat).toArray(String[]::new));
        if (reversed.isEmpty()) return;
        notifier.notifyAfterCommit(contract.merchantId(), "adjustment", reversed.stream().mapToLong(Reversed::cent).sum(),
                "退租结算办结，冲回 " + reversed.stream().map(Reversed::month).distinct().collect(Collectors.joining("、")) + " "
                        + reversed.stream().map(Reversed::fee).distinct().collect(Collectors.joining("、")) + "，不用再付",
                null, now.atZone(LocalZone.ID).toLocalDate(), contract.projectId(), "contract-exit:" + contract.id());
    }

    private ContractRentBillRecord post(ContractRentBillRecord bill, boolean turnover) {
        if (bill.arApItemId() == null) return contracts.insertRentBill(bill, null); // 抽成算出 0 元：只留账单行
        var schedule = payDays.merchantFeeSchedule(turnover, bill.projectId(), YearMonth.parse(bill.period()).atDay(1), bill.createdAt());
        ContractRentBillRecord posted = contracts.insertRentBill(bill, schedule.dueDate());
        payDays.record(finance.findArApItemById(posted.arApItemId()).orElseThrow(), schedule, bill.projectId());
        return posted;
    }
}
