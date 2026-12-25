package com.complex.platform.customer;

// 文件版本：V0.05

import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.customer.dto.StoredValueCounterTopupReversalRequest;
import com.complex.platform.customer.dto.StoredValueCounterTopupReversalWithdrawRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.StoredValueCounterTopupLedgerEntries;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CT 段第 424 条，第十八批裁决 105 A4（J424-111＋J424-133 操作员选「主管批准撤销该笔」：「办理人填理由、本店主管（直接上级）批准后撤销该笔：
 * 本金与赠送金一并扣回，钱当面退还，留痕；这笔钱已经用掉的不能撤，只能走退卡。与你定的「登记错了主管可以修改」「重要动作填理由、直接上级批准」同类。
 * 办理时不要客人验证码。」）：柜台开卡充值（商户卡与通用卡两路）录错撤销。
 *
 * <p>只认该笔收款人本人申请；申请进主管复核（策略 one_level_up，链上只有申请人的直接上级，取法同第十八批 DA 段 AmusementProjectMerchantChangeService），
 * 申请人没有直接上级的不建单（409）；最高权限本人申请即撤销、不建复核单（第十八批裁决 71）。批准即在同一事务内撤销：卡上本金、赠送金仍足额才撤，扣回该笔
 * 本金与赠送金、记 adjust 冲正流水，并从本笔充值批次扣回本金（不足的按其余批次余量分摊）；通用卡另冲回该笔预收；钱由柜台当面退还，系统只登记。驳回只结案、
 * 可重新申请；批准前申请人可撤回（规矩 48，复核单一并撤掉）。同一笔同时只能有一个待审申请、只能撤一次（柜台充值行行锁串行，V855 部分唯一索引兜底）。
 * 撤销使客人余额减少，提交后发短信（BSM:1596「储值充值到账、储值消费扣款等金额变动」、BSM:1598「涉及客人金额发生变化的通知」不可关闭）。
 * 留痕一律以储值账户为对象（customer_stored_value），商户级卡的对不挂商户的读者不列（第十八批裁决 79，421-R4）。
 */
@Service
public class StoredValueCounterTopupReversalService {

    static final String ACTION = "customer.stored_value.counter_topup_reversal";
    static final String OBJECT = "stored_value_counter_topup_reversal_request";
    static final String NOTIFICATION_EVENT = "counter_topup_reversal";
    static final String TEMPLATE = "sms.stored_value.counter_topup_reversal";
    private static final String PERMISSION = StoredValueCounterTopupService.PERMISSION;
    static final String BUSINESS_TYPE = "customer_stored_value";
    static final String EVENT = "stored_value.counter_topup_";
    private static final String SELECT = "SELECT * FROM stored_value_counter_topup_reversal_requests";
    private static final String TOPUP = """
            SELECT ct.txn_id, ct.merchant_id, ct.project_id, p.name AS project_name, ct.payment_method, ct.pos_transaction_no, ct.prepaid_item_id,
                   ct.cashier_staff_id, ct.created_at, t.account_id, t.customer_id, t.principal_cent, t.bonus_cent
              FROM stored_value_counter_topups ct
              JOIN customer_stored_value_transactions t ON t.id = ct.txn_id
              LEFT JOIN projects p ON p.id = ct.project_id
             WHERE ct.txn_id = ?""";
    // 柜台充值清单（本人办理的、下属办错号码待更正的）共用。驳回意见取该复核单最近一条定案留痕的意见（同 BatchArchiveService reject_comment）。
    static final String ROWS = """
            SELECT ct.txn_id, t.account_id, t.customer_id, CASE WHEN ct.merchant_id IS NULL THEN 'general' ELSE 'merchant' END AS card_scope,
                   ct.project_id, p.name AS project_name, ct.merchant_id, c.masked_phone, t.principal_cent, t.bonus_cent, ct.payment_method,
                   ct.pos_transaction_no, ct.cashier_staff_id, ct.created_at, a.principal_cent >= t.principal_cent AND a.bonus_cent >= t.bonus_cent
                       AND c.status NOT IN ('blacklisted', 'deregistered') AS reversible,
                   r.id AS reversal_request_id, r.status AS reversal_request_status, r.requested_by, r.correct_customer_id,
                   CASE WHEN r.status = 'rejected' THEN (SELECT e.metadata->>'comment' FROM audit_events e
                        WHERE e.event_name = 'governance.supervisor_review.decided' AND e.business_id = r.review_id ORDER BY e.occurred_at DESC LIMIT 1)
                   END AS reject_comment
              FROM stored_value_counter_topups ct
              JOIN customer_stored_value_transactions t ON t.id = ct.txn_id
              JOIN customer_stored_value_accounts a ON a.id = t.account_id
              JOIN customers c ON c.id = t.customer_id
              LEFT JOIN projects p ON p.id = ct.project_id
              LEFT JOIN LATERAL (SELECT x.id, x.status, x.review_id, x.requested_by, x.correct_customer_id FROM stored_value_counter_topup_reversal_requests x WHERE x.txn_id = ct.txn_id
                                  ORDER BY x.created_at DESC, x.id DESC LIMIT 1) r ON TRUE
            """;
    private static final String MINE = ROWS + """
             WHERE ct.cashier_staff_id = ?
             ORDER BY ct.created_at DESC, ct.txn_id DESC
             LIMIT 50""";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(LocalZone.ID);

    /** 本人办理的一笔柜台开卡充值（listMyStoredValueCounterTopups）。 */
    public record CounterTopupRow(String txnId, String accountId, String customerId, String cardScope, String projectId, String projectName,
            String merchantId, String maskedPhone, long principalCent, long bonusCent, String paymentMethod, String posTransactionNo,
            Instant createdAt, boolean reversible, String reversalRequestId, String reversalRequestStatus, String rejectComment,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String counterTopupBlockedReason) {
    }

    /** 柜台充值撤销或更正申请一行。 */
    public record ReversalRecord(String id, String txnId, String accountId, String merchantId, String projectId, long principalCent, long bonusCent,
            String reason, String status, String requestedBy, String reviewId, String decidedBy, Instant decidedAt, Instant createdAt) {
    }

    record Topup(String txnId, String merchantId, String projectId, String projectName, String paymentMethod, String posTransactionNo,
            String prepaidItemId, String cashierStaffId, Instant createdAt, String accountId, String customerId, long principalCent, long bonusCent) {
    }

    private final JdbcTemplate jdbc;
    private final CustomerRepository repository;
    private final StoredValueService storedValueService;
    private final StoredValueCounterTopupLedgerEntries ledgerEntries;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final AuditEventService audit;
    private final StoredValueCounterTopupService counter;
    private final FinanceService finance;

    public StoredValueCounterTopupReversalService(JdbcTemplate jdbc, CustomerRepository repository, StoredValueService storedValueService,
            StoredValueCounterTopupLedgerEntries ledgerEntries, AuthorizationService auth, IdempotencyService idempotency,
            SupervisorReviewService reviews, SupervisorReviewRepository reviewRepository, AuditEventService audit,
            StoredValueCounterTopupService counter, FinanceService finance) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.storedValueService = storedValueService;
        this.ledgerEntries = ledgerEntries;
        this.auth = auth;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.audit = audit;
        this.counter = counter;
        this.finance = finance;
    }

    /** 当前账号作为收款人办理的柜台开卡充值，按办理时间倒序最近 50 笔；带可否撤销与该笔最新一条撤销申请。 */
    public List<CounterTopupRow> listMine() {
        auth.requirePermission(PERMISSION);
        String blocked = counter.counterTopupBlockedReason();
        return jdbc.query(MINE, (rs, n) -> new CounterTopupRow(rs.getString("txn_id"), rs.getString("account_id"), rs.getString("customer_id"),
                rs.getString("card_scope"), rs.getString("project_id"), rs.getString("project_name"), rs.getString("merchant_id"),
                rs.getString("masked_phone"), rs.getLong("principal_cent"), rs.getLong("bonus_cent"), rs.getString("payment_method"),
                rs.getString("pos_transaction_no"), nullableInstant(rs, "created_at"), blocked == null && rs.getBoolean("reversible"), rs.getString("reversal_request_id"),
                rs.getString("reversal_request_status"), rs.getString("reject_comment"), blocked), auth.currentActor().id());
    }

    /** 收款人本人申请撤销该笔；普通账号进直接上级复核，最高权限本人当场撤销。 */
    @Transactional
    public ReversalRecord request(String txnId, StoredValueCounterTopupReversalRequest body) {
        auth.requirePermission(PERMISSION);
        return idempotency.execute("requestStoredValueCounterTopupReversal:" + txnId, body.idempotencyKey(), body,
                () -> submit(txnId, body.reason().trim(), body.idempotencyKey()), ReversalRecord.class);
    }

    private ReversalRecord submit(String txnId, String reason, String key) {
        String actor = auth.currentActor().id();
        // 柜台充值行加锁：同一笔的申请串行（V855 部分唯一索引兜底）。
        Topup topup = jdbc.query(TOPUP + " AND ct.cashier_staff_id = ? FOR UPDATE OF ct", this::topup, txnId, actor).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("STORED_VALUE_COUNTER_TOPUP_NOT_FOUND", "没有你办理的这笔柜台充值"));
        requireNoOpenRequest(txnId);
        counter.requireCounterOperator();
        requireUnused(jdbc.queryForMap("SELECT principal_cent, bonus_cent FROM customer_stored_value_accounts WHERE id = ?", topup.accountId()),
                topup);
        String id = "svctr_" + UUID.randomUUID().toString().replace("-", "");
        Timestamp now = Timestamp.from(Instant.now());
        if (auth.isMasterAuthority(auth.currentActor())) {
            // 第十八批裁决 71：最高权限本人发起不需要任何审批。
            insert(id, topup, reason, "approved", actor, null, actor, now, null, "[]");
            execute(topup, id);
            audit.recordSuccess(EVENT + "reversed", PERMISSION, BUSINESS_TYPE, topup.accountId(), null, key,
                    metadata(id, topup, reason, Map.of("master_self_initiated", true)));
            return find(id);
        }
        // 审批链只有直接上级一个节点：没有直接上级就无人可批，不建单（ApprovalChainService.superiorPath 同一取法）。
        if (reviewRepository.findDirectSuperior(actor).filter(superior -> !superior.equals(actor)).isEmpty()) {
            throw ApiException.conflict("STORED_VALUE_COUNTER_TOPUP_REVERSAL_NO_APPROVER", "你没有直接上级，撤销申请无人审批");
        }
        String reviewId = reviews.evaluate(new SupervisorReviewEvaluateRequest(key + ":review", reason, List.of(), ACTION, OBJECT, id, null,
                summary(topup, reason), null, List.of())).reviewId();
        insert(id, topup, reason, "pending_approval", actor, reviewId, null, now, null, "[]");
        audit.recordSuccess(EVENT + "reversal_requested", PERMISSION, BUSINESS_TYPE, topup.accountId(), null, key,
                metadata(id, topup, reason, Map.of("review_id", reviewId)));
        return find(id);
    }

    /** 撤销与更正共用一张申请表（第 1184 条）：同一笔同时只有一个待审批，且只能撤销或更正一次。 */
    void requireNoOpenRequest(String txnId) {
        List<String> open = jdbc.queryForList("SELECT status FROM stored_value_counter_topup_reversal_requests WHERE txn_id = ?"
                + " AND status IN ('pending_approval', 'approved')", String.class, txnId);
        if (open.contains("approved")) {
            throw ApiException.conflict("STORED_VALUE_COUNTER_TOPUP_REVERSED", "这笔柜台充值已撤销或已更正");
        }
        if (open.contains("pending_approval")) {
            throw ApiException.conflict("STORED_VALUE_COUNTER_TOPUP_REVERSAL_PENDING", "这笔柜台充值已有待审批的撤销或更正申请");
        }
    }

    java.util.Optional<Topup> findTopup(String txnId, boolean lock) {
        return jdbc.query(TOPUP + (lock ? " FOR UPDATE OF ct" : ""), this::topup, txnId).stream().findFirst();
    }

    /** 规矩 48：申请人本人撤回待审批的申请（撤销、更正同一入口），复核单一并撤掉（锁序复核单→申请行，同 BatchArchiveService.withdraw）。 */
    @Transactional
    public ReversalRecord withdraw(String requestId, StoredValueCounterTopupReversalWithdrawRequest body) {
        auth.requirePermission(PERMISSION);
        return idempotency.execute("withdrawStoredValueCounterTopupReversal:" + requestId, body.idempotencyKey(), body, () -> {
            String actor = auth.currentActor().id();
            ReversalRecord request = jdbc.query(SELECT + " WHERE id = ? AND requested_by = ?", this::map, requestId, actor).stream().findFirst()
                    .orElseThrow(() -> ApiException.notFound("STORED_VALUE_COUNTER_TOPUP_REVERSAL_NOT_FOUND", "没有你提交的这笔撤销或更正申请"));
            if ("pending_approval".equals(request.status())) {
                reviews.cancelPendingReview(request.reviewId(), actor, "申请人撤回", true);
            }
            if (jdbc.update("UPDATE stored_value_counter_topup_reversal_requests SET status = 'withdrawn', decided_by = ?, decided_at = ?"
                    + " WHERE id = ? AND status = 'pending_approval'", actor, Timestamp.from(Instant.now()), requestId) == 0) {
                throw ApiException.conflict("STORED_VALUE_COUNTER_TOPUP_REVERSAL_NOT_PENDING", "只有待审批的撤销或更正申请可以撤回");
            }
            audit.recordSuccess(EVENT + "reversal_withdrawn", PERMISSION, BUSINESS_TYPE, request.accountId(), null, body.idempotencyKey(),
                    Map.of("request_id", requestId, "txn_id", request.txnId(), "review_id", request.reviewId()));
            return find(requestId);
        }, ReversalRecord.class);
    }

    /** 审批定案回写：批准即在同一事务内撤销（撤不了整笔回滚、本次审批不生效，另留执行失败痕）；驳回只结案。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        settle(d, ACTION, "reversal", "reversed", (topup, request) -> {
            execute(topup, request.id());
            return Map.of();
        });
    }

    /** 撤销、更正共用的定案回写：effect 在批准时执行，返回要一并写进留痕的内容。 */
    void settle(SupervisorReviewDecisionRecord d, String action, String kind, String done,
            java.util.function.BiFunction<Topup, ReversalRecord, Map<String, Object>> effect) {
        if (!action.equals(d.actionType()) || !OBJECT.equals(d.objectType()) || !List.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        ReversalRecord request = jdbc.query(SELECT + " WHERE review_id = ? AND status = 'pending_approval' FOR UPDATE", this::map, d.reviewId())
                .stream().findFirst().orElse(null);
        if (request == null) {
            return;
        }
        String reviewer = auth.currentActor().id();
        boolean approved = "approved".equals(d.reviewStatus());
        Map<String, Object> metadata = new LinkedHashMap<>(Map.of("request_id", request.id(), "txn_id", request.txnId(), "review_id", d.reviewId(),
                "decided_by", reviewer));
        if (approved) {
            try {
                metadata.putAll(effect.apply(findTopup(request.txnId(), true).orElseThrow(), request));
            } catch (RuntimeException error) {
                audit.recordFailure(EVENT + kind + "_failed", PERMISSION, BUSINESS_TYPE, request.accountId(), null, null,
                        error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
                throw error;
            }
        }
        jdbc.update("UPDATE stored_value_counter_topup_reversal_requests SET status = ?, decided_by = ?, decided_at = ? WHERE id = ?",
                d.reviewStatus(), reviewer, Timestamp.from(Instant.now()), request.id());
        audit.recordSuccess(EVENT + (approved ? done : kind + "_rejected"), PERMISSION, BUSINESS_TYPE, request.accountId(), null, null, metadata);
    }

    /**
     * 撤销该笔：卡上本金、赠送金仍足额才撤（批准时再核一次），扣回该笔本金与赠送金、充值批次本金并记冲正流水；通用卡另冲回该笔预收（营业日已封账
     * 409 DAY_CLOSE_LOCKED）；商户卡不碰平台台账。提交后给客人发金额变动短信。
     */
    private void execute(Topup topup, String requestId) {
        CustomerStoredValueAccountRecord account = repository.findStoredValueAccountForUpdate(topup.customerId(), topup.projectId(), topup.merchantId())
                .orElseThrow(StoredValueCounterTopupReversalService::used);
        requireUnused(Map.of("principal_cent", account.principalCent(), "bonus_cent", account.bonusCent()), topup);
        long principal = topup.principalCent();
        long bonus = topup.bonusCent();
        Instant now = Instant.now();
        CustomerStoredValueAccountRecord after = storedValueService.withSplit(account, account.principalCent() - principal,
                account.bonusCent() - bonus, account.status(), now);
        repository.saveStoredValueAccount(after);
        CustomerStoredValueTransactionRecord txn = repository.saveStoredValueTransaction(new CustomerStoredValueTransactionRecord(
                "svtxn_" + UUID.randomUUID().toString().replace("-", ""), account.id(), topup.customerId(), "adjust", -(principal + bonus),
                after.balanceCent(), null, "柜台充值撤销", requestId, now, null, -principal, -bonus, null));
        takeBackFromBatches(account.id(), topup.txnId(), principal);
        if (topup.merchantId() == null) {
            ledgerEntries.reverseGeneralCardTopup(topup.prepaidItemId(), requestId);
        }
        storedValueService.notifyStoredValueAfterCommit(txn, after, NOTIFICATION_EVENT, TEMPLATE, "svtopuprev:" + requestId, principal + bonus,
                after.balanceCent());
    }

    /** TK-19：本笔批次（编号＝流水编号）先扣回，不足的（本笔已被消费分摊过）按其余开放批次余量比例分摊，批次余量之和与卡上本金一致。 */
    private void takeBackFromBatches(String accountId, String batchId, long principal) {
        long left = principal;
        List<StoredValueTopupBatchRecord> others = new ArrayList<>();
        for (StoredValueTopupBatchRecord batch : repository.listOpenStoredValueTopupBatchesForUpdate(accountId)) {
            if (batch.id().equals(batchId)) {
                long take = Math.min(batch.remainingPrincipalCent(), left);
                repository.addStoredValueTopupBatchRemaining(batch.id(), -take);
                left -= take;
            } else {
                others.add(batch);
            }
        }
        long[] weights = others.stream().mapToLong(StoredValueTopupBatchRecord::remainingPrincipalCent).toArray();
        long[] shares = StoredValueService.allocateProRata(Math.min(left, java.util.Arrays.stream(weights).sum()), weights);
        for (int i = 0; i < others.size(); i++) {
            if (shares[i] > 0) {
                repository.addStoredValueTopupBatchRemaining(others.get(i).id(), -shares[i]);
            }
        }
    }

    void requireUnused(Map<String, Object> card, Topup topup) {
        // 账户关闭登记了待退事项的卡，柜台退卡按登记额一次付清，再撤其中一笔就会多付。
        if (((Number) card.get("principal_cent")).longValue() < topup.principalCent() || ((Number) card.get("bonus_cent")).longValue() < topup.bonusCent()
                || finance.findStoredValuePayoutRefund(StoredValueService.ACCOUNT_CLOSE_KEY_PREFIX + topup.accountId()).isPresent()) {
            throw used();
        }
    }

    static ApiException used() {
        return ApiException.conflict("STORED_VALUE_COUNTER_TOPUP_USED", "这笔钱已经用掉，只能走退卡");
    }

    /** correctCustomerId 有值＝更正到这位客人名下；为空＝撤销。 */
    void insert(String id, Topup topup, String reason, String status, String actor, String reviewId, String decidedBy, Timestamp now,
            String correctCustomerId, String evidenceJson) {
        jdbc.update("""
                INSERT INTO stored_value_counter_topup_reversal_requests (id, txn_id, account_id, merchant_id, project_id, principal_cent, bonus_cent,
                    reason, status, requested_by, review_id, decided_by, decided_at, created_at, correct_customer_id, evidence_attachment_ids)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
                """, id, topup.txnId(), topup.accountId(), topup.merchantId(), topup.projectId(), topup.principalCent(), topup.bonusCent(), reason,
                status, actor, reviewId, decidedBy, decidedBy == null ? null : now, now, correctCustomerId, evidenceJson);
    }

    /** 复核摘要：办理时间、卡种、本金、赠送金、收款方式（POS 带流水号）与理由；不写手机号与卡号。 */
    private static String summary(Topup topup, String reason) {
        return "撤销 " + describe(topup) + "；理由：" + reason;
    }

    static String describe(Topup topup) {
        String card = topup.merchantId() != null ? "商户卡" : (topup.projectName() == null ? topup.projectId() : topup.projectName()) + "通用卡";
        String method = "pos".equals(topup.paymentMethod()) ? "POS 刷卡（流水号 " + topup.posTransactionNo() + "）" : "现金";
        return TIME.format(topup.createdAt()) + " 柜台开卡充值：" + card + "，本金 " + yuan(topup.principalCent()) + " 元、赠送金 "
                + yuan(topup.bonusCent()) + " 元，" + method + "收款";
    }

    private static String yuan(long cent) {
        return cent / 100 + "." + String.format("%02d", cent % 100);
    }

    private static Map<String, Object> metadata(String id, Topup topup, String reason, Map<String, Object> extra) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", id);
        metadata.put("txn_id", topup.txnId());
        metadata.put("principal_cent", topup.principalCent());
        metadata.put("bonus_cent", topup.bonusCent());
        metadata.put("reason", reason);
        metadata.putAll(extra);
        return metadata;
    }

    ReversalRecord find(String id) {
        return jdbc.query(SELECT + " WHERE id = ?", this::map, id).getFirst();
    }

    private ReversalRecord map(ResultSet rs, int n) throws SQLException {
        return new ReversalRecord(rs.getString("id"), rs.getString("txn_id"), rs.getString("account_id"), rs.getString("merchant_id"),
                rs.getString("project_id"), rs.getLong("principal_cent"), rs.getLong("bonus_cent"), rs.getString("reason"), rs.getString("status"),
                rs.getString("requested_by"), rs.getString("review_id"), rs.getString("decided_by"), nullableInstant(rs, "decided_at"),
                nullableInstant(rs, "created_at"));
    }

    private Topup topup(ResultSet rs, int n) throws SQLException {
        return new Topup(rs.getString("txn_id"), rs.getString("merchant_id"), rs.getString("project_id"), rs.getString("project_name"),
                rs.getString("payment_method"), rs.getString("pos_transaction_no"), rs.getString("prepaid_item_id"), rs.getString("cashier_staff_id"),
                nullableInstant(rs, "created_at"),
                rs.getString("account_id"), rs.getString("customer_id"), rs.getLong("principal_cent"), rs.getLong("bonus_cent"));
    }
}
