package com.complex.platform.bar;

// 文件版本：V0.14

import static com.complex.platform.bar.BarValidation.requireRequest;
import static com.complex.platform.bar.BarValidation.requireText;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.settlement.InternalPayDayService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十六批第 16 条（ENUM L101「账单状态 …… 异常」；ENUM L221「任何单据进入“异常”后，必须由主管在系统内选择“更正后恢复”或“作废并冲正”
 * 两种方式之一处置，填写原因并留痕；恢复后回到进入异常之前的那个状态」；操作员裁决补充第 2 条「客人对账单提出争议时员工登记置异常。
 * 之后都走主管「更正后恢复」或「作废并冲正」」）：
 * <ul>
 *   <li>登记：账单置 abnormal，进入前的 payment_status 记在 abnormal_prior_status；异常期间不收款、不反结（见 BarBillingService）。</li>
 *   <li>更正后恢复：回到进入异常之前的那个状态；已结账单再按已成功退款额重算部分退款／已退款（异常期间办过的退款也算上）。</li>
 *   <li>作废并冲正：账单作废（void），已登记的收款流水按反结同一做法冲正（reversed，不再计入营收与对账）；
 *       同反结，结账营业日已锁定日结的拒绝（DAY_CLOSE_LOCKED，走补录调整流程）。
 *       第十七批（操作员裁决补充第 1 条「全部自动冲回（推荐）：作废时系统自动把已收款项登记为原路待退（走现有退款链），
 *       并冲回已发积分、成长值和提成（工资单不再挂待定）」）同一事务内：已收款项原路待退（{@link BarBillingService#refundCollectedOnVoid}）、
 *       本单商户消费积分与成长值按退款冲回同一路径冲回、销售提成置 void（工资单记下的该单提成待定当即结清；已月结拨付所属主体的追加应收冲回）、
 *       本单低消留款与留款抵用置 reversed；挂账账单挂出的应收未收部分冲正、财务不再追收，已由财务收回的部分并入退款应付原路待退；
 *       作废前已办过退款的只冲正未退部分的收款（各期合计为 0）。</li>
 * </ul>
 * 原因随成功审计留痕（BarService）。
 */
@Service
public class BarBillAnomalyService {

    static final Set<String> RESOLUTIONS = Set.of("restored", "voided_reversed");

    private final JdbcTemplate jdbc;
    private final BarRepository repository;
    private final AuthorizationService authorizationService;
    private final BarBillRefundStatusService refundStatus;
    private final BarBillingService billing;
    private final FinanceRepository finance;
    private final InternalPayDayService payDays;

    // 第十八批第 1 条（ENUM:187）：已锁原行的冲正行记该酒吧当前营业日。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.common.BusinessDayResolver businessDays = new com.complex.platform.common.BusinessDayResolver();
    // 第十八批 T 段第 157 条 157-R2：作废并冲正不绕过挂起（字段注入免改构造点；单测未注入即不查）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarOrderSuspensionService suspensions;
    // 第十八批 CR 段第 395 条：作废并冲正时冲回该单已执行的卡座提成追溯调整（字段注入免改构造点；单测未注入即不冲）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.settlement.CommissionRateRetroRecalculator retroCommissions;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.settlement.CommissionRetroResettlement retroResettlement;

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.complex.platform.settlement.CommissionRetroRecovery> payrollRecovery;

    public BarBillAnomalyService(JdbcTemplate jdbc, BarRepository repository, AuthorizationService authorizationService,
            BarBillRefundStatusService refundStatus, BarBillingService billing, FinanceRepository finance, InternalPayDayService payDays) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.refundStatus = refundStatus;
        this.billing = billing;
        this.finance = finance;
        this.payDays = payDays;
    }

    BarBillRecord raise(String billId, BarBillAnomalyRequest request) {
        requireText(requireRequest(request).reason(), "reason");
        BarBillRecord bill = lockedBill(billId);
        if ("abnormal".equals(bill.paymentStatus())) {
            throw ApiException.conflict("BAR_BILL_ALREADY_ABNORMAL", "该账单已在异常中，等待主管处置");
        }
        if ("void".equals(bill.paymentStatus())) {
            throw ApiException.conflict("BAR_BILL_VOIDED", "账单已作废");
        }
        jdbc.update("""
                UPDATE bar_bills SET abnormal_prior_status = payment_status, payment_status = 'abnormal', updated_at = now()
                 WHERE id = ?""", bill.id());
        return repository.findBillById(bill.id()).orElseThrow();
    }

    /**
     * 第十八批 AK 段第 225 条 225-R1（PGM:664「单店层面的财务工作——日结确认与锁定、商户费用账单出账、差异认定、异常单据处置、报损物品的财务确认——
     * 由该酒吧对应的财务 BP 负责」；照 142-R1 {@link BarShiftService#requireFinanceScope}，在幂等之前）：处置范围闸。有商户号的（本店商户侧主管，
     * 含派驻口径）只能处置本商户的账单；没有商户号的平台侧账号（财务 BP）须按处置权限码可触及该酒吧所属综合体。
     */
    void requireResolveScope(String billId) {
        BarBillRecord bill = repository.findBillById(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        Optional<String> merchant = authorizationService.currentMerchantIdQuietly();
        if (merchant.isPresent()) {
            if (!merchant.get().equals(bill.merchantId())) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
            }
        } else if (!authorizationService.canReachProject(authorizationService.currentActor(),
                businessDays.projectOfMerchant(bill.barId()), "bar.bill.anomaly.resolve")) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权处置该酒吧的账单异常");
        }
    }

    BarBillRecord resolve(String billId, BarBillAnomalyResolveRequest request) {
        BarBillAnomalyResolveRequest actual = requireRequest(request);
        String resolution = requireText(actual.resolution(), "resolution");
        if (!RESOLUTIONS.contains(resolution)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "处置方式只能是更正后恢复或作废并冲正");
        }
        requireText(actual.reason(), "reason");
        // 225-R1：范围已由 requireResolveScope 在幂等之前判过，这里只锁账单行。
        BarBillRecord bill = repository.findBillByIdForUpdate(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        if (!"abnormal".equals(bill.paymentStatus())) {
            throw ApiException.conflict("BAR_BILL_NOT_ABNORMAL", "账单不在异常中，无需处置");
        }
        if ("restored".equals(resolution)) {
            jdbc.update("""
                    UPDATE bar_bills SET payment_status = abnormal_prior_status, abnormal_prior_status = NULL, updated_at = now()
                     WHERE id = ?""", bill.id());
            refundStatus.refresh(bill.id());
        } else {
            // 第十八批 T 段第 157 条 157-R2（BSM:1107「已出品挂起订单取消须经理审批」；BSM:1109「不可回库的已出品商品不得走普通取消」）。
            if (suspensions != null) suspensions.requireNotSuspended(bill);
            voidAndReverse(bill, actual.reason());
        }
        return repository.findBillById(bill.id()).orElseThrow();
    }

    /**
     * 作废并冲正（异常处置「作废并冲正」与第十八批 T 段第 157 条 157-R6 挂起订单取消生效共用；调用方已锁账单）：BSM:1108「取消生效时作废未完成付款」
     * 同此口径——已收原路待退、挂账应收冲正、已拨付提成追加应收冲回、账单作废、未退收款冲正、低消留款冲正、提成作废并结清工资单待定、积分成长值冲回。
     */
    void voidAndReverse(BarBillRecord bill, String reason) {
        billing.requireSettleDayUnlocked(bill);
        long onAccountCollected = jdbc.queryForObject("""
                SELECT COALESCE(sum(paid_amount_cent), 0) FROM ar_ap_items
                 WHERE direction = 'receivable' AND source_type = 'bar_bill' AND source_id = ? AND origin_item_id IS NULL""",
                Long.class, bill.id());
        long refunded = billing.refundCollectedOnVoid(bill, reason, onAccountCollected);
        reverseOnAccountReceivable(bill.id());
        reverseDispatchedCommissionTransfers(bill.id());
        jdbc.update("""
                UPDATE bar_bills SET payment_status = 'void', settlement_status = 'void', abnormal_prior_status = NULL,
                       updated_at = now()
                 WHERE id = ?""", bill.id());
        // 第十七批⑤：作废前已办过的退款已在退款营业日冲减（现有跨期退款口径；那一天可能已锁日结，不改），作废只冲正未退部分的收款，
        // 作废账单在各期合计为 0（日结、分红与经营分析都按收款流水取实收、按退款取冲减，不重复冲减）；与反结共用（第十八批裁决 45）。
        billing.reverseUnrefundedCollections(bill.id(), refunded);
        // BSM L1064「以该笔留款抵付的部分不重复收款、不重复确认收入」：本单低消留款含在实收里已随作废退回，不再作台组抵用额；
        // 本单抵用过的台组留款不再算已用、回到台组余额（同退品驳回把留款置 reversed）。已合入本单的副单（可隔几层）的钱收在本单里，同样置回。
        // 低消补足的钱也已退回，不再算低消进度。
        jdbc.update("""
                UPDATE bar_bill_adjustments SET status = 'reversed'
                 WHERE id IN (SELECT id FROM bar_collection_adjustments(?)) AND status = 'applied'
                   AND adjustment_type IN ('min_spend_retained', 'min_spend_retained_applied', 'min_spend_top_up')""",
                bill.id());
        // 第 1106 条：合过单的有几桌就有几行，各冲各的。
        List<Map<String, Object>> commissions = jdbc.queryForList("SELECT id, sales_staff_id FROM bar_commission_calculations"
                + " WHERE bill_id = ? AND status NOT IN ('void', 'cancelled') ORDER BY sales_staff_id, id", bill.id());
        jdbc.update("UPDATE bar_commission_calculations SET status = 'void' WHERE bill_id = ?", bill.id());
        // 第十八批 CR 段第 395 条（第十八批裁决 82「自动补记调整、多退少补」）：该单提成已执行的卡座提成追溯调整一并冲回——提成台账补记反向追溯调整行，
        // 派驻期内挂过的拨付同样追加一笔反向内部应收应付。
        if (retroCommissions != null) {
            retroCommissions.reverseVoided(bill.id());
            // 第 822 条。退款、反结后补过的追溯差额一并冲到 0。
            commissions.forEach(c -> retroResettlement.settle((String) c.get("id"), 0L, 0L, "void"));
        }
        if (payrollRecovery != null) {
            commissions.stream().map(c -> (String) c.get("sales_staff_id")).distinct()
                    .forEach(sales -> payrollRecovery.getObject().bookReceivables(sales, false));
        }
        // 工资单不再挂待定：此前工资单记下的该单提成待定当即结清（原单不再显示，之后的工资单也不再按历史待定展开）。
        jdbc.update("""
                UPDATE staff_payroll_pending_sources SET status = 'resolved', resolved_at = clock_timestamp()
                 WHERE source_type = 'BAR_COMMISSION_PENDING' AND status = 'pending'
                   AND source_id IN (SELECT id FROM bar_commission_calculations WHERE bill_id = ?)""", bill.id());
        billing.reconcileRewards(bill.id());
    }

    /**
     * BSM L1142/L1143（营销、派驻人员促成订单的提成「由该酒吧按月拨付给…所属主体」）：本单提成作废前已随提成月结
     * （StaffService 提成月结，bar_commission_settlements）拨付所属主体的，按作废提成额向所属主体追加一笔应收冲回
     * （同酒吧报酬月结负额单列应收，不轧差、不改原月结）；月结之后才计提的不在原月结内，不冲。提成所属月结按原账单开台或下单时点所属
     * 营业日的月份（ENUM:187，同工资单与提成月结）。第十八批 AQ 段第 242 条 242-R1（第十八批裁决 46「凡判断是否在派驻期内都按酒吧营业日：
     * 结束日当天的夜班过零点后、到营业日结束前仍算派驻期内。……派驻提成归集也改按计提时所属营业日。」）：派驻起止按计提时点所属该酒吧营业日判，
     * 与提成月结归集（JdbcStaffRepository#aggregateDispatchedCommissions）同口径。
     */
    private void reverseDispatchedCommissionTransfers(String billId) {
        Instant now = Instant.now();
        for (Object[] accrual : jdbc.query("""
                SELECT c.id, c.created_at, c.source_bill_id, COALESCE(b.merchant_id, b.bar_id) AS merchant_id
                  FROM bar_commission_current c JOIN bar_bills b ON b.id = c.bill_id
                 WHERE c.bill_id = ? AND c.status NOT IN ('void', 'cancelled') AND c.commission_amount_cent > 0
                   AND b.settlement_status = 'settled'""", (rs, n) -> new Object[] {rs.getString("id"), java.sql.Date.valueOf(
                businessDays.merchantBusinessDate(null, rs.getString("merchant_id"), rs.getTimestamp("created_at").toInstant())),
                rs.getString("source_bill_id")}, billId)) {
            java.time.YearMonth month = java.time.YearMonth.from(businessDays.barBillBusinessDate((String) accrual[2]));
            for (Map<String, Object> row : jdbc.queryForList("""
                    SELECT c.id, c.commission_amount_cent, s.merchant_id, s.company_id, s.project_id
                      FROM bar_commission_current c
                      JOIN bar_bills b ON b.id = c.bill_id
                      JOIN staff_dispatch_records d ON d.user_id = c.sales_staff_id AND d.merchant_id = COALESCE(b.merchant_id, b.bar_id)
                       AND d.start_date <= CAST(? AS date) AND (d.end_date IS NULL OR d.end_date >= CAST(? AS date))
                      JOIN bar_commission_settlements s ON s.month = ? AND s.component = 'bar_commission'
                       AND s.merchant_id = COALESCE(b.merchant_id, b.bar_id) AND s.company_id = d.company_id AND s.created_at >= c.created_at
                     WHERE c.id = ?""", accrual[1], accrual[1], month.toString(), accrual[0])) {
                String commission = (String) row.get("id");
                long amount = ((Number) row.get("commission_amount_cent")).longValue();
                String key = UUID.nameUUIDFromBytes(commission.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
                String item = "arap_dcr_" + key;
                String project = (String) row.get("project_id");
                // 第 803 条。本次新挂的账按现在的时刻排付款日，原月结的付款日可能已过。
                var schedule = payDays.schedule("dispatch_commission_transfer", project, month.atDay(1), now);
                var entry = new ArApItemRecord(item, "ARAP-DCR-" + key, "receivable", (String) row.get("company_id"),
                        "dispatch_commission_transfer", commission, amount, 0L, amount, "CNY",
                        schedule.dueDate(), month.toString(), "pending_collection", now, now, (String) row.get("merchant_id"), project);
                finance.appendArApItem(entry);
                payDays.record(entry, schedule, project);
                finance.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + item, item, "dispatch_commission_transfer", commission,
                        amount, now));
            }
        }
    }

    /**
     * 第十七批②：挂账账单作废——冲销挂账时挂出的应收（{@link BarReceivableLedgerService#createReceivableForOnAccountBill}），
     * 同合同预排账单作废（JdbcContractRepository.voidUnpaidRentBills）的冲正行写法：追加一行回指原行（origin_item_id）、未收金额取反、
     * 状态 reversed，原行不动；之后原行不能再登记收款（FinanceService.settleArApItem 409 AR_AP_ITEM_REVERSED）、不计欠款，财务不再追收。
     * 原行已锁日结的，冲正行记作废当日（不改已锁日结）。原行已由财务收回的部分不冲正，随作废并入退款应付原路待退（见 resolve）。
     */
    private void reverseOnAccountReceivable(String billId) {
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id,
                        origin_item_id)
                SELECT 'arap_void_' || md5(a.id), 'CZ-' || md5(a.id), a.direction, a.counterparty_id, a.source_type, a.source_id,
                       -a.unpaid_amount_cent, 0, -a.unpaid_amount_cent, a.currency,
                       CASE WHEN a.locked_day_close_id IS NULL THEN a.due_date ELSE CAST(? AS DATE) END, a.accounting_period,
                       'reversed', now(), now(), a.merchant_id, a.project_id, a.id
                  FROM ar_ap_items a
                 WHERE a.direction = 'receivable' AND a.source_type = 'bar_bill' AND a.source_id = ? AND a.origin_item_id IS NULL
                   AND a.unpaid_amount_cent > 0 AND NOT EXISTS (SELECT 1 FROM ar_ap_items c WHERE c.origin_item_id = a.id)
                ON CONFLICT (id) DO NOTHING""", java.sql.Date.valueOf(businessDays.businessDate(null,
                jdbc.queryForObject("SELECT bar_id FROM bar_bills WHERE id = ?", String.class, billId), Instant.now())), billId);
    }

    private BarBillRecord lockedBill(String billId) {
        BarBillRecord bill = repository.findBillByIdForUpdate(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        Optional<String> scope = authorizationService.currentMerchantScope();
        if (scope.isPresent() && !scope.get().equals(bill.merchantId())) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
        return bill;
    }
}
