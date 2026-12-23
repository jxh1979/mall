package com.complex.platform.finance;

// 文件版本：V0.11

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.settlement.InternalPayDayService;
import com.complex.platform.settlement.InternalPriceScope;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * FS-021-R5 普通内部结算应付的执行状态（BSM L1683；ENUM L253「内部应付执行状态：待付（含已发起、尚未确认到账且未收到失败结果的
 * 银行在途，在途不重付）、付款失败待处理、已结清」；DEC-P1B-07、DEC-P1C-02、DEC-R4-53）。
 * <ul>
 *   <li>付款发起记一次尝试（在途）：在途不标失败、不得再发起；异议期未届满的不进入付款（顺延二）。</li>
 *   <li>收到明确失败结果：标「付款失败待处理」，注明原因与预计重付时间，重付不迟于下一个付账日；原路重付或换账户后重付。</li>
 *   <li>更换收款账户须经收款方所属公司财务负责人审批：商户由持该权限的人在商户专区登记即为审批；收款方是公司的（第 828 条），由归属该公司、
 *       持日结锁定权限的人在平台侧登记（认法同追溯通知 {@link com.complex.platform.settlement.RetroNotices#notifyCompanyFinance}）。</li>
 *   <li>资金不足（顺延三）：顺延至下一个付账日，逐次留痕，不另行通知收款方，待付状态对收款方可见。</li>
 *   <li>只有确认到账（既有登记收付款 {@link FinanceService#registerArApPayment}）才结清，同时回写在途那次为到账。</li>
 *   <li>已有冲正/重述行回指的原行（V344 红冲范式）不再是有效款项：执行状态 reversed，不得再发起付款、登记失败或顺延
 *       （409 AR_AP_ITEM_REVERSED，与登记收付款 {@link FinanceService#settleArApItem} 同码）。</li>
 * </ul>
 * 只作用于有付款时点固化（internal_payable_schedules）的普通内部结算往来；包括派驻提成及酒吧报酬跨主体拨付，不包括员工个人工资。
 * 第十八批 AV 段 310-R1、310-R2（ENUM:252「押金退还支付不受三个付账日与账单异议期约束」「押金退还付款状态按「内部应付执行状态」条执行」）：
 * 退租押金退还应付（source_type=deposit_refund，没有付款时点固化行）同样查看执行状态、登记已发起与明确失败、在商户专区可见并可审批更换
 * 收款账户；不判异议期而判到期日（不早于等待期届满或算账完成之日，同 DEPOSIT_REFUND_NOT_DUE），预计重付日只须不早于今天，不适用资金不足顺延。
 */
@Service
public class InternalPayableExecutionService {

    static final String VIEW = "finance.ar_ap.view";
    static final String PAY = "finance.payment.register";
    static final String PORTAL_VIEW = "merchant.portal.settlement.view";
    static final String PAYEE_APPROVE = "merchant.portal.payee_account.approve";
    static final String COMPANY_FINANCE_LEAD = "finance.daily_close.lock";

    public record InitiateRequest(String idempotencyKey, String bankRef, String accountChangeId) {
    }

    public record FailureRequest(String idempotencyKey, String failureReason, LocalDate expectedRepayDate) {
    }

    public record PayDayRequest(String idempotencyKey, LocalDate designatedPayDay) {
    }

    public record FundsInsufficientRequest(String idempotencyKey, String note) {
    }

    public record AccountChangeRequest(String idempotencyKey, String newAccountRef, String reason) {
    }

    public record Attempt(String id, String arApItemId, int attemptNo, long amountCent, String bankRef, String accountChangeId,
                          String status, String failureReason, LocalDate expectedRepayDate, Instant initiatedAt) {
    }

    /**
     * 第十八批 AZ 段 358-R1（BSM:1683「处理路径为原路重付，或更换收款账户后重付；更换收款账户须经收款方所属公司财务负责人审批」）：该款项已审批的换账户单，
     * 换新账户登记已发起付款时 account_change_id 取其编号。
     */
    public record AccountChange(String id, String failedAttemptId, String newAccountRef, String reason, Instant approvedAt) {
    }

    /**
     * 收款方与财务可见的一笔普通内部结算往来：金额、可查看时刻、异议截止、指定付账日、当前到期日与执行状态。
     * 第十八批 AZ 段 358-R1：带已审批的换账户单（按审批时刻先后），付款方财务据此选新账户重付。
     * 第十八批 DH 段第 395 条 E1-R14（追-64）：displayLabel 款项中文名（追溯补付、追收、冲回行有，如「通票分账（支付通路费追溯补付）」；其余为空），
     * 商户专区门票分账有它就照它显示。
     * 第 827 条：configuredPayDays 改期可选的日子，当前生效的三个付账日并上本笔固化的三个。第 828 条：companyPayee 收款方是公司。
     * 第 843 条：billingMonth 账期（年-月），押金退还没有账期为空。
     */
    public record Execution(String arApItemId, String direction, String sourceType, String displayLabel, String counterpartyId,
                            String projectId,
                            long amountCent, long unpaidAmountCent, Instant visibleAt, LocalDate objectionDeadline,
                            LocalDate designatedPayDay, LocalDate dueDate, int[] configuredPayDays, String executionStatus, boolean inTransit,
                            String failureReason, LocalDate expectedRepayDate, List<Attempt> attempts,
                            List<Map<String, Object>> postponements, List<AccountChange> accountChanges,
                            boolean companyPayee, String billingMonth) {
    }

    private record Schedule(LocalDate objectionDeadline, LocalDate designatedPayDay, Instant visibleAt, int[] payDays, String billingMonth) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final FinanceRepository repository;
    private final FinanceService finance;
    private final WorkingDayCalendar calendar;
    private final BusinessDayResolver businessDays;
    private final IdempotencyService idem;
    private final AuditEventService audit;
    private final PaymentConfirmationService paymentConfirmations;
    private final InternalPayDayService payDays;
    private final InternalPriceScope companies;

    public InternalPayableExecutionService(JdbcTemplate jdbc, AuthorizationService auth, FinanceRepository repository,
                                           FinanceService finance, WorkingDayCalendar calendar, IdempotencyService idem,
                                           AuditEventService audit, PaymentConfirmationService paymentConfirmations, BusinessDayResolver businessDays,
                                           InternalPayDayService payDays, InternalPriceScope companies) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.repository = repository;
        this.finance = finance;
        this.calendar = calendar;
        this.businessDays = businessDays;
        this.idem = idem;
        this.audit = audit;
        this.paymentConfirmations = paymentConfirmations;
        this.payDays = payDays;
        this.companies = companies;
    }

    public Execution execution(String arApItemId) {
        ArApItemRecord item = item(arApItemId, false);
        finance.requireArApScope(item, VIEW);
        com.complex.platform.access.AuditDataWindow.requireCovers(item.createdAt()); // 第十八批 BX 段 372-R4：外审数据时段按台账挂账时间
        return view(item, auth.currentActor().merchantId() == null);
    }

    @Transactional
    public Attempt initiate(String arApItemId, InitiateRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            InitiateRequest r = requireRequest(request);
            auth.requirePermission(PAY);
            return idem.execute("initiateInternalPayment:" + arApItemId, key, r, () -> {
                ArApItemRecord item = payable(arApItemId);
                Schedule s = schedule(item);
                LocalDate today = LocalDate.now(LocalZone.ID);
                if (s.payDays() == null) {
                    // 押金退还不判异议期，不早于到期日（等待期届满或算账完成之日，ENUM:252），与登记付款同码。
                    if (today.isBefore(item.dueDate())) {
                        throw ApiException.conflict("DEPOSIT_REFUND_NOT_DUE", "押金退还不早于 " + item.dueDate()
                                + " 支付（等待期届满或退租结算算账完成之日），届时方可登记付款");
                    }
                } else if (today.isBefore(s.objectionDeadline())) {
                    throw ApiException.conflict("OBJECTION_PERIOD_NOT_EXPIRED",
                            "异议期 " + s.objectionDeadline() + " 届满前不进入付款（顺延二）");
                }
                if (latest(item.id()).filter(a -> "initiated".equals(a.status())).isPresent()) {
                    throw ApiException.conflict("PAYMENT_IN_TRANSIT", "该笔付款已发起、尚未确认到账且未收到失败结果，属银行在途，不得重付");
                }
                // 第十八批 AM 段第 241 条 241-R1（第十八批裁决 55「所有应付都先走付款确认」）：发起付款前须有已通过的付款确认；登记明确失败、
                // 资金不足顺延不是出款不判，原路重付仍用同一张确认。
                paymentConfirmations.requireApproved("ar_ap_item", item.id());
                String change = trimToNull(r.accountChangeId());
                if (change != null) {
                    // 第 802 条。收款方后批的账户取代先批的，只认最近一张。
                    List<String> approved = jdbc.queryForList(
                            "SELECT id FROM internal_payable_account_changes WHERE ar_ap_item_id=? ORDER BY approved_at DESC, id DESC",
                            String.class, item.id());
                    if (!approved.contains(change)) {
                        throw ApiException.conflict("ACCOUNT_CHANGE_NOT_APPROVED", "更换收款账户须经收款方所属公司财务负责人审批");
                    }
                    if (!change.equals(approved.getFirst())) {
                        throw ApiException.conflict("ACCOUNT_CHANGE_SUPERSEDED", "已有更新的换账户审批，请用最近一张或原收款账户");
                    }
                }
                // 看-19：在应付行锁内按已登记的付款次数判断，退汇也不恢复换账户审批。相同请求由幂等入口重放。
                if (change != null && Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM internal_payable_payment_attempts WHERE ar_ap_item_id=? AND account_change_id=?)",
                        Boolean.class, item.id(), change))) {
                    throw ApiException.conflict("ACCOUNT_CHANGE_ALREADY_USED", "该换账户审批已用于付款，请原路重付或重新申请换账户");
                }
                String id = "ippa_" + UUID.randomUUID().toString().replace("-", "");
                int no = jdbc.queryForObject("SELECT count(*)+1 FROM internal_payable_payment_attempts WHERE ar_ap_item_id=?",
                        Integer.class, item.id());
                jdbc.update("""
                        INSERT INTO internal_payable_payment_attempts(id,ar_ap_item_id,attempt_no,amount_cent,bank_ref,account_change_id,
                            status,initiated_by,initiated_at)
                        VALUES(?,?,?,?,?,?,'initiated',?,?)
                        """, id, item.id(), no, item.unpaidAmountCent(), trimToNull(r.bankRef()), change, auth.currentActor().id(),
                        Timestamp.from(Instant.now()));
                audit.recordSuccess("finance.internal_payment.initiated", PAY, "ar_ap_item", item.id(), null, key,
                        Map.of("attempt_id", id, "amount_cent", item.unpaidAmountCent()));
                return attempt(id);
            }, Attempt.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("finance.internal_payment.initiate_failed", PAY, "ar_ap_item", arApItemId, null, key, code(exception));
            throw exception;
        }
    }

    @Transactional
    public Attempt fail(String arApItemId, String attemptId, FailureRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            FailureRequest r = requireRequest(request);
            auth.requirePermission(PAY);
            requireText(r.failureReason(), "failure_reason");
            return idem.execute("failInternalPayment:" + attemptId, key, r, () -> {
                ArApItemRecord item = payable(arApItemId);
                Attempt attempt = latest(item.id()).filter(a -> a.id().equals(attemptId) && "initiated".equals(a.status()))
                        .orElseThrow(() -> ApiException.conflict("ATTEMPT_NOT_IN_TRANSIT", "只有在途的那次付款可登记失败结果"));
                LocalDate today = LocalDate.now(LocalZone.ID);
                LocalDate repay = r.expectedRepayDate();
                int[] payDays = schedule(item).payDays();
                if (payDays == null) {
                    // 押金退还不受三个付账日约束（ENUM:252）；「重付不迟于下一个付账日」只管普通内部结算款项（ENUM:253），只须不早于今天。
                    if (repay == null || repay.isBefore(today)) {
                        throw ApiException.badRequest("REPAY_AFTER_NEXT_PAY_DAY", "预计重付时间不得早于今天");
                    }
                } else {
                    LocalDate nextPayDay = calendar.bankDayOnOrAfter(
                            com.complex.platform.settlement.InternalPayDayService.firstPayDayOnOrAfter(payDays, today.plusDays(1)));
                    if (repay == null || repay.isBefore(today) || repay.isAfter(nextPayDay)) {
                        throw ApiException.badRequest("REPAY_AFTER_NEXT_PAY_DAY", "预计重付时间须在今天至下一个付账日（" + nextPayDay + "）之间");
                    }
                }
                jdbc.update("""
                        UPDATE internal_payable_payment_attempts SET status='failed',failure_reason=?,expected_repay_date=?,
                            resolved_by=?,resolved_at=now() WHERE id=?
                        """, r.failureReason().trim(), repay, auth.currentActor().id(), attempt.id());
                audit.recordSuccess("finance.internal_payment.failed", PAY, "ar_ap_item", item.id(), null, key,
                        Map.of("attempt_id", attempt.id(), "expected_repay_date", repay.toString()));
                return attempt(attempt.id());
            }, Attempt.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("finance.internal_payment.fail_record_failed", PAY, "ar_ap_item", arApItemId, null, key, code(exception));
            throw exception;
        }
    }

    /** 判-8②：逐笔改期只处理已挂未付的普通应付，不改规则版本、异议期、实际收付和资金不足顺延记录。 */
    @Transactional
    public Execution changePayDay(String arApItemId, PayDayRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            auth.requirePermission(PAY);
            auth.requirePlatformScope();
            finance.requireArApScope(item(arApItemId, false), PAY);
            PayDayRequest r = requireRequest(request);
            return idem.execute("changeInternalPayablePayDay:" + arApItemId, key, r, () -> {
                ArApItemRecord item = payable(arApItemId);
                requireNotLocked(item);
                Schedule s = schedule(item);
                if (s.payDays() == null) {
                    throw ApiException.conflict("INTERNAL_PAYABLE_NOT_SCHEDULED", "押金退还不适用普通内部应付改期");
                }
                Attempt last = latest(item.id()).orElse(null);
                if (last != null && "initiated".equals(last.status())) {
                    throw ApiException.conflict("PAYMENT_IN_TRANSIT", "该笔付款已在途，不能改期");
                }
                LocalDate chosen = r.designatedPayDay();
                int[] days = selectablePayDays(s);
                if (chosen == null || chosen.isBefore(businessDays.businessDate(null, null, Instant.now()))
                        || Arrays.stream(days).noneMatch(d -> d == chosen.getDayOfMonth())) {
                    throw ApiException.badRequest("VALIDATION_FAILED", "请选择当前生效或本笔原定的付账日，且不能早于当前营业日");
                }
                LocalDate visible = s.visibleAt().atZone(LocalZone.ID).toLocalDate();
                if (!chosen.isAfter(visible)) {
                    throw ApiException.badRequest("VALIDATION_FAILED", "指定付账日须晚于实际出账日 " + visible);
                }
                LocalDate earliest = InternalPayDayService.earliestPaymentDate(visible, s.objectionDeadline());
                LocalDate eligible = chosen.isBefore(earliest)
                        ? InternalPayDayService.firstPayDayOnOrAfter(days, earliest) : chosen;
                LocalDate due = calendar.bankDayOnOrAfter(eligible);
                if (last != null && "failed".equals(last.status()) && due.isAfter(last.expectedRepayDate())) {
                    throw ApiException.conflict("REPAY_AFTER_NEXT_PAY_DAY", "改期不能晚于已登记的预计重付日");
                }
                jdbc.update("UPDATE internal_payable_schedules SET designated_pay_day=?,scheduled_due_date=? WHERE ar_ap_item_id=?",
                        chosen, due, item.id());
                jdbc.update("UPDATE ar_ap_items SET due_date=?,updated_at=now() WHERE id=?", due, item.id());
                audit.recordSuccess("finance.internal_payment.pay_day_changed", PAY, "ar_ap_item", item.id(), null, key,
                        Map.of("previous_designated_pay_day", s.designatedPayDay().toString(), "designated_pay_day", chosen.toString(),
                                "previous_due_date", item.dueDate().toString(), "due_date", due.toString()));
                return view(repository.findArApItemById(item.id()).orElseThrow(), true);
            }, Execution.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("finance.internal_payment.pay_day_change_failed", PAY, "ar_ap_item", arApItemId, null, key, code(exception));
            throw exception;
        }
    }

    /** 顺延三：账上资金不足的，该笔付款顺延至下一个付账日；不另行通知收款方。 */
    @Transactional
    public Execution fundsInsufficient(String arApItemId, FundsInsufficientRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            FundsInsufficientRequest r = requireRequest(request);
            auth.requirePermission(PAY);
            requireText(r.note(), "note");
            return idem.execute("postponeInternalPayment:" + arApItemId, key, r, () -> {
                ArApItemRecord item = payable(arApItemId);
                if (latest(item.id()).filter(a -> "initiated".equals(a.status())).isPresent()) {
                    throw ApiException.conflict("PAYMENT_IN_TRANSIT", "该笔付款已发起在途，不属资金不足顺延");
                }
                requireNotLocked(item);
                Schedule s = schedule(item);
                if (s.payDays() == null) {
                    throw ApiException.conflict("INTERNAL_PAYABLE_NOT_SCHEDULED", "押金退还不受三个付账日约束，不适用资金不足顺延至下一个付账日");
                }
                LocalDate next = calendar.bankDayOnOrAfter(
                        com.complex.platform.settlement.InternalPayDayService.firstPayDayOnOrAfter(s.payDays(), item.dueDate().plusDays(1)));
                jdbc.update("""
                        INSERT INTO internal_payable_postponements(id,ar_ap_item_id,reason_code,previous_due_date,due_date,note,recorded_by)
                        VALUES(?,?,'funds_insufficient',?,?,?,?)
                        """, "ipp_" + UUID.randomUUID().toString().replace("-", ""), item.id(), item.dueDate(), next, r.note().trim(),
                        auth.currentActor().id());
                jdbc.update("UPDATE ar_ap_items SET due_date=?,updated_at=now() WHERE id=?", next, item.id());
                audit.recordSuccess("finance.internal_payment.postponed", PAY, "ar_ap_item", item.id(), null, key,
                        Map.of("previous_due_date", item.dueDate().toString(), "due_date", next.toString()));
                return view(repository.findArApItemById(item.id()).orElseThrow(), auth.currentActor().merchantId() == null);
            }, Execution.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("finance.internal_payment.postpone_failed", PAY, "ar_ap_item", arApItemId, null, key, code(exception));
            throw exception;
        }
    }

    /** 收款方所属公司财务负责人在商户专区登记新收款账户即为审批；只有付款失败待处理的款项可换账户。 */
    @Transactional
    public Map<String, Object> approveAccountChange(String arApItemId, AccountChangeRequest request) {
        return approveAccountChange(arApItemId, request, PAYEE_APPROVE);
    }

    /** 第 828 条：收款方是公司的，由该公司财务负责人在平台侧登记。 */
    @Transactional
    public Map<String, Object> approveCompanyAccountChange(String arApItemId, AccountChangeRequest request) {
        return approveAccountChange(arApItemId, request, COMPANY_FINANCE_LEAD);
    }

    private Map<String, Object> approveAccountChange(String arApItemId, AccountChangeRequest request, String permission) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            AccountChangeRequest r = requireRequest(request);
            auth.requirePermission(permission);
            requireText(r.newAccountRef(), "new_account_ref");
            requireText(r.reason(), "reason");
            requirePayee(item(arApItemId, false), permission);
            return idem.execute("approveInternalPayeeAccount:" + arApItemId, key, r, () -> {
                ArApItemRecord item = item(arApItemId, true);
                schedule(item);
                Attempt failed = latest(item.id()).filter(a -> "failed".equals(a.status()))
                        .orElseThrow(() -> ApiException.conflict("ACCOUNT_CHANGE_NOT_ALLOWED", "只有付款失败待处理的款项可更换收款账户"));
                String id = "ipac_" + UUID.randomUUID().toString().replace("-", "");
                // 批准时刻取锁住应付行之后的时钟。事务开始时刻可能与批准先后相反，付款只认最近一张。
                jdbc.update("""
                        INSERT INTO internal_payable_account_changes(id,ar_ap_item_id,failed_attempt_id,new_account_ref,reason,approved_by,approved_at)
                        VALUES(?,?,?,?,?,?,clock_timestamp())
                        """, id, item.id(), failed.id(), r.newAccountRef().trim(), r.reason().trim(), auth.currentActor().id());
                audit.recordSuccess("merchant_portal.payee_account.approved", permission, "ar_ap_item", item.id(), null, key,
                        Map.of("account_change_id", id, "failed_attempt_id", failed.id()));
                return Map.<String, Object>of("id", id, "ar_ap_item_id", item.id(), "failed_attempt_id", failed.id());
            }, Map.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("merchant_portal.payee_account.approve_failed", permission, "ar_ap_item", arApItemId, null, key,
                    code(exception));
            throw exception;
        }
    }

    /** 商户专区「门票分账」：本商户作为对方的、已可查看的普通内部结算往来及其执行状态。
     *  第十八批 E 段 20-R3：商户账号看各经营项目里本商户的往来，只按商户（不再按本人项目过滤）。
     *  第十八批 AV 段 310-R2（BSM:1683「对收款方可见并注明失败原因与预计重付时间」）：并入本商户为往来方的退租押金退还应付（不含冲正、重述行），
     *  押金退还按挂账时刻排序。
     *  第 842 条：租金、物业费等商户费用与营业额抽成在「我的账单」里看，不列。
     *  第 843 条：只列一个账期（缺省最近一期）；付款失败待处理的等收款方换账户，不分账期都列；押金退还没有账期，一直列。 */
    public List<Execution> merchantTicketSettlements(String month) {
        auth.requirePermission(PORTAL_VIEW);
        String merchant = auth.currentMerchantIdQuietly()
                .orElseThrow(() -> ApiException.forbidden("MERCHANT_SCOPE_REQUIRED", "此操作必须在商户范围内进行"));
        List<String> ids = jdbc.queryForList("""
                        WITH mine AS (SELECT ar_ap_item_id, visible_at, billing_period_start FROM internal_payable_schedules
                                       WHERE counterparty_id=? AND visible_at<=now() AND route NOT IN ('merchant_fee','turnover_rent'))
                        SELECT ar_ap_item_id FROM (
                            SELECT ar_ap_item_id, visible_at FROM mine
                             WHERE billing_period_start = COALESCE(?::date, (SELECT max(billing_period_start) FROM mine))
                                OR ar_ap_item_id IN (
                                   SELECT i.id FROM ar_ap_items i JOIN internal_payable_payment_attempts a ON a.ar_ap_item_id=i.id
                                    WHERE i.counterparty_id=? AND i.unpaid_amount_cent>0 AND a.status='failed'
                                      AND NOT EXISTS (SELECT 1 FROM internal_payable_payment_attempts n
                                                       WHERE n.ar_ap_item_id=i.id AND n.attempt_no>a.attempt_no)
                                      AND NOT EXISTS (SELECT 1 FROM ar_ap_items r WHERE r.origin_item_id=i.id))
                            UNION ALL
                            SELECT id, created_at FROM ar_ap_items WHERE direction='payable' AND source_type='deposit_refund' AND counterparty_id=?
                               AND origin_item_id IS NULL) listed
                         ORDER BY visible_at DESC, ar_ap_item_id
                        """, String.class, merchant, periodStart(month), merchant, merchant);
        Map<String, ArApItemRecord> items = repository.findArApItemsByIds(ids).stream()
                .collect(Collectors.toMap(ArApItemRecord::id, Function.identity()));
        List<Execution> listed = views(ids.stream().map(items::get).toList(), false);
        // 第 92 条（BSM:1597 首页未读账单提醒）：列出的就是商户看过的，按商户记已读，首次已读时间不改。
        jdbc.update("INSERT INTO merchant_bill_reads (merchant_id, bill_kind, bill_id) SELECT ?, 'ar_ap_item', unnest(?) ON CONFLICT DO NOTHING",
                merchant, ids.toArray(String[]::new));
        return listed;
    }

    private static LocalDate periodStart(String month) {
        try {
            return trimToNull(month) == null ? null : YearMonth.parse(month.trim()).atDay(1);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "月份格式不正确，应为 YYYY-MM");
        }
    }

    // ─── 内部 ───────────────────────────────────────────

    private ArApItemRecord payable(String arApItemId) {
        ArApItemRecord item = item(arApItemId, true);
        finance.requireArApScope(item, PAY);
        if (!"payable".equals(item.direction())) {
            throw ApiException.conflict("INTERNAL_PAYABLE_REQUIRED", "只有平台向对方的应付适用付款执行状态");
        }
        if (repository.hasCorrectionItems(item.id())) {
            throw ApiException.conflict("AR_AP_ITEM_REVERSED", "该应收应付已被冲正作废，请使用当前有效款项");
        }
        if (item.unpaidAmountCent() == 0) {
            throw ApiException.conflict("AR_AP_ITEM_SETTLED", "该笔应付已结清");
        }
        return item;
    }

    private ArApItemRecord item(String arApItemId, boolean lock) {
        String id = requireText(arApItemId, "ar_ap_item_id");
        return (lock ? repository.findArApItemByIdForUpdate(id) : repository.findArApItemById(id))
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
    }

    /** 第 841 条：已锁的改了日子也登记不了付款（{@link FinanceService#registerArApPayment} 同码），锁由补录审批处理，这里不清。 */
    private void requireNotLocked(ArApItemRecord item) {
        if (repository.findArApItemLockedDayCloseId(item.id()).isPresent()) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED", "该笔应付已被日结锁定，不能再改付款日，付款请走锁账收付款补录");
        }
    }

    private void requirePayee(ArApItemRecord item, String permission) {
        AccessActor actor = auth.currentActor();
        String payee;
        if (COMPANY_FINANCE_LEAD.equals(permission)) {
            auth.requirePlatformScope();
            payee = auth.isMasterAuthority(actor) ? item.counterpartyId() : companies.companyOfUser(actor.id());
        } else {
            payee = auth.currentMerchantIdQuietly().orElse(null);
        }
        if (!item.counterpartyId().equals(payee)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "只有收款方所属公司的财务负责人可审批更换收款账户");
        }
        // 按固化付款时点的项目（往来对方所属项目）判定，写入口只到本人项目（列表对商户账号只按商户，第十八批 E 段 20-R3）；平台单台账行本身无项目归属。
        // 第十八批 AV 段 310-R2：押金退还没有付款时点固化行，取台账行项目（310-R0 起挂出租合同所属项目）。
        List<String> scheduled = jdbc.queryForList("SELECT project_id FROM internal_payable_schedules WHERE ar_ap_item_id=?", String.class,
                item.id());
        String project = scheduled.isEmpty() ? item.projectId() : scheduled.getFirst();
        if (!auth.projectReach(actor, permission).covers(project)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权处理其他项目的款项");
        }
    }

    /** 付款时点固化行；退租押金退还应付没有该行：挂账即可查看，没有异议截止与指定付账日（payDays＝null，ENUM:252）。 */
    private Schedule schedule(ArApItemRecord item) {
        return schedules(List.of(item)).get(item.id());
    }

    private Map<String, Schedule> schedules(List<ArApItemRecord> items) {
        Map<String, Schedule> found = new HashMap<>();
        jdbc.query("""
                SELECT s.objection_deadline, s.designated_pay_day, s.visible_at, r.day_1, r.day_2, r.day_3,
                       to_char(s.billing_period_start, 'YYYY-MM'), s.ar_ap_item_id
                  FROM internal_payable_schedules s JOIN internal_pay_day_rules r ON r.id = s.pay_days_rule_id
                 WHERE s.ar_ap_item_id = ANY(?)
                """, rs -> {
            found.put(rs.getString(8), new Schedule(rs.getObject(1, LocalDate.class), rs.getObject(2, LocalDate.class),
                    rs.getTimestamp(3).toInstant(), new int[]{rs.getInt(4), rs.getInt(5), rs.getInt(6)}, rs.getString(7)));
        }, ids(items));
        for (ArApItemRecord item : items) {
            if (found.containsKey(item.id())) {
                continue;
            }
            if (!"payable".equals(item.direction()) || !"deposit_refund".equals(item.sourceType())) {
                throw ApiException.conflict("INTERNAL_PAYABLE_NOT_SCHEDULED", "该款项不是按付账日执行的普通内部结算往来");
            }
            found.put(item.id(), new Schedule(null, null, item.createdAt(), null, null));
        }
        return found;
    }

    /** 第 827 条：改期可选当前生效的三个付账日，并上本笔固化的三个。 */
    private int[] selectablePayDays(Schedule s) {
        return IntStream.concat(Arrays.stream(payDays.currentPayDays()), Arrays.stream(s.payDays())).distinct().sorted().toArray();
    }

    /** 查询参数用的编号数组；转成 Object 免得被当成可变参数展开。 */
    private static Object ids(List<ArApItemRecord> items) {
        return items.stream().map(ArApItemRecord::id).toArray(String[]::new);
    }

    /** platform：平台侧才给可选付账日与收款方是不是公司。 */
    private Execution view(ArApItemRecord item, boolean platform) {
        return views(List.of(item), platform).getFirst();
    }

    /** 附属数据按编号集合各查一次。 */
    private List<Execution> views(List<ArApItemRecord> items, boolean platform) {
        Object ids = ids(items);
        Map<String, Schedule> schedules = schedules(items);
        Map<String, List<Attempt>> attempts = attempts(ids);
        Set<String> reversed = Set.copyOf(jdbc.queryForList("SELECT DISTINCT origin_item_id FROM ar_ap_items WHERE origin_item_id = ANY(?)",
                String.class, ids));
        Map<String, List<Map<String, Object>>> postponements = new HashMap<>();
        jdbc.queryForList("""
                SELECT ar_ap_item_id, reason_code, previous_due_date, due_date, recorded_at FROM internal_payable_postponements
                 WHERE ar_ap_item_id = ANY(?) ORDER BY recorded_at
                """, ids).forEach(row -> postponements.computeIfAbsent((String) row.remove("ar_ap_item_id"), k -> new ArrayList<>()).add(row));
        Map<String, List<AccountChange>> changes = new HashMap<>();
        jdbc.query("""
                SELECT id, failed_attempt_id, new_account_ref, reason, approved_at, ar_ap_item_id FROM internal_payable_account_changes
                 WHERE ar_ap_item_id = ANY(?) ORDER BY approved_at, id
                """, rs -> {
            changes.computeIfAbsent(rs.getString(6), k -> new ArrayList<>()).add(new AccountChange(rs.getString(1), rs.getString(2),
                    rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant()));
        }, ids);
        return items.stream().map(item -> view(item, schedules.get(item.id()), platform, attempts.getOrDefault(item.id(), List.of()),
                reversed.contains(item.id()), postponements.getOrDefault(item.id(), List.of()), changes.getOrDefault(item.id(), List.of())))
                .toList();
    }

    private Execution view(ArApItemRecord item, Schedule s, boolean platform, List<Attempt> attempts, boolean reversed,
                           List<Map<String, Object>> postponements, List<AccountChange> changes) {
        Attempt last = attempts.isEmpty() ? null : attempts.getLast();
        boolean failed = last != null && "failed".equals(last.status());
        String status = reversed ? "reversed" : item.unpaidAmountCent() == 0 ? "settled" : failed ? "failed_pending" : "pending";
        return new Execution(item.id(), item.direction(), item.sourceType(), item.displayLabel(), item.counterpartyId(), item.projectId(),
                item.amountCent(), item.unpaidAmountCent(), s.visibleAt(), s.objectionDeadline(), s.designatedPayDay(),
                item.dueDate(), platform && "payable".equals(item.direction()) && s.payDays() != null ? selectablePayDays(s) : null, status,
                last != null && "initiated".equals(last.status()),
                failed ? last.failureReason() : null, failed ? last.expectedRepayDate() : null, attempts, postponements, changes,
                platform && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM business_entities WHERE id=?)",
                        Boolean.class, item.counterpartyId())), s.billingMonth());
    }

    private java.util.Optional<Attempt> latest(String arApItemId) {
        return jdbc.query("SELECT * FROM internal_payable_payment_attempts WHERE ar_ap_item_id=? ORDER BY attempt_no DESC LIMIT 1",
                this::mapAttempt, arApItemId).stream().findFirst();
    }

    private Attempt attempt(String id) {
        return jdbc.query("SELECT * FROM internal_payable_payment_attempts WHERE id=?", this::mapAttempt, id).getFirst();
    }

    private Map<String, List<Attempt>> attempts(Object ids) {
        return jdbc.query("SELECT * FROM internal_payable_payment_attempts WHERE ar_ap_item_id = ANY(?) ORDER BY attempt_no",
                this::mapAttempt, ids).stream().collect(Collectors.groupingBy(Attempt::arApItemId));
    }

    private Attempt mapAttempt(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Attempt(rs.getString("id"), rs.getString("ar_ap_item_id"), rs.getInt("attempt_no"), rs.getLong("amount_cent"),
                rs.getString("bank_ref"), rs.getString("account_change_id"), rs.getString("status"), rs.getString("failure_reason"),
                rs.getObject("expected_repay_date", LocalDate.class), rs.getTimestamp("initiated_at").toInstant());
    }

    private static <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "request body is required");
        }
        return request;
    }

    private static String code(RuntimeException exception) {
        return exception instanceof ApiException api ? api.code() : "INTERNAL_ERROR";
    }
}
