package com.complex.platform.customer;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.customer.dto.StoredValueFreezeRequest;
import com.complex.platform.customer.dto.StoredValueFreezeResult;
import com.complex.platform.customer.dto.StoredValueFreezeWithdrawRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 储值卡冻结、解冻（BSM:833「账户可冻结/解冻。」）。第十八批 EC 段第 464 条（PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：
 * 按提交编号只算一次。第 638 条（看-26 操作员原话「必须填原因，并且需要批准」，落实句「冻结、解冻客人通用卡必须填原因并经批准。」）：综合体通用卡填原因、
 * 提交人的直接上级批准后才生效，批准前卡照常可用，批准前提交人可撤回；最高权限本人提交即生效。商户卡由发卡商户自行办理，当场生效。
 */
@Service
public class StoredValueFreezeService {

    static final String ACTION = "customer.stored_value.freeze_change";
    static final String OBJECT = "stored_value_freeze_request";
    private static final String PERMISSION = "customer.stored_value.freeze";
    private static final String BUSINESS_TYPE = "customer_stored_value";
    private static final String SELECT = "SELECT * FROM stored_value_freeze_requests";
    // 驳回意见取该复核单定案留痕的意见（同 StoredValueCounterTopupReversalService）。
    private static final String LATEST = """
            SELECT r.id, r.action, r.status, r.reason, r.requested_by = ? AS mine,
                   CASE WHEN r.status = 'rejected' THEN (SELECT e.metadata->>'comment' FROM audit_events e
                        WHERE e.event_name = 'governance.supervisor_review.decided' AND e.business_id = r.review_id ORDER BY e.occurred_at DESC LIMIT 1)
                   END AS decision_comment
              FROM stored_value_freeze_requests r
             WHERE r.account_id = ?
             ORDER BY r.created_at DESC, r.id DESC
             LIMIT 1""";

    /** 查卡带出的该通用卡最近一条冻结、解冻申请；mine＝当前账号提交的。 */
    public record FreezeRequestView(String requestId, String action, String status, String reason, boolean mine, String decisionComment) {
    }

    private record FreezeRequest(String id, String accountId, String customerId, String projectId, String action, String reason,
            String status, String requestedBy, String reviewId) {
    }

    private final JdbcTemplate jdbc;
    private final CustomerRepository repository;
    private final StoredValueService storedValueService;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final AuditEventService audit;

    public StoredValueFreezeService(JdbcTemplate jdbc, CustomerRepository repository, StoredValueService storedValueService,
            AuthorizationService auth, IdempotencyService idempotency, SupervisorReviewService reviews,
            SupervisorReviewRepository reviewRepository, AuditEventService audit) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.storedValueService = storedValueService;
        this.auth = auth;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.audit = audit;
    }

    @Transactional
    @GuardedAction(capability = PERMISSION, permission = PERMISSION)
    public StoredValueFreezeResult freeze(String customerId, StoredValueFreezeRequest body) {
        return change(customerId, body, "freeze");
    }

    @Transactional
    @GuardedAction(capability = PERMISSION, permission = PERMISSION)
    public StoredValueFreezeResult unfreeze(String customerId, StoredValueFreezeRequest body) {
        return change(customerId, body, "unfreeze");
    }

    private StoredValueFreezeResult change(String customerId, StoredValueFreezeRequest body, String action) {
        // 范围闸放在幂等之前，重提也要过（PGM:528「④看不到别的商户和别的项目的数据」）；冻结、解冻与退卡同一范围口径（365-R1、376-R1、421-R1）。
        CustomerStoredValueAccountRecord card = repository.findStoredValueAccount(customerId, body.projectId(), body.merchantId())
                .orElseThrow(StoredValueFreezeService::cardNotFound);
        StoredValueRefundLookupService.requireRefundScope(auth, card, PERMISSION);
        return idempotency.execute(action + "StoredValueAccount:" + customerId, body.idempotencyKey(), body, () -> {
            CustomerStoredValueAccountRecord locked = lock(customerId, body.projectId(), body.merchantId());
            String reason = trimToNull(body.reason());
            if (locked.merchantId() != null) {
                return result(apply(locked, action, body.idempotencyKey(), Map.of("reason", reason == null ? "" : reason)), null, null, null);
            }
            return submit(locked, action, reason, body.idempotencyKey());
        }, StoredValueFreezeResult.class);
    }

    private StoredValueFreezeResult submit(CustomerStoredValueAccountRecord card, String action, String reason, String key) {
        if (reason == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请填写原因");
        }
        requireApplicable(card, action);
        if (jdbc.queryForObject("SELECT count(*) FROM stored_value_freeze_requests WHERE account_id = ? AND status = 'pending_approval'",
                Integer.class, card.id()) > 0) {
            throw ApiException.conflict("STORED_VALUE_FREEZE_REQUEST_PENDING", "该卡已有待审批的冻结或解冻申请");
        }
        String actor = auth.currentActor().id();
        String id = "svfr_" + UUID.randomUUID().toString().replace("-", "");
        if (auth.isMasterAuthority(auth.currentActor())) {
            insert(id, card, action, reason, "approved", actor, null, actor);
            return result(apply(card, action, key, metadata(id, reason, actor, actor)), id, "approved", null);
        }
        // 审批链只有直接上级一个节点：没有直接上级就无人可批，不建单。
        if (reviewRepository.findDirectSuperior(actor).filter(superior -> !superior.equals(actor)).isEmpty()) {
            throw ApiException.conflict("STORED_VALUE_FREEZE_NO_APPROVER", "你没有直接上级，冻结或解冻申请无人审批");
        }
        String reviewId = reviews.evaluate(new SupervisorReviewEvaluateRequest(key + ":review", reason, List.of(), ACTION, OBJECT, id, null,
                summary(card, action, reason), null, List.of())).reviewId();
        insert(id, card, action, reason, "pending_approval", actor, reviewId, null);
        audit.recordSuccess("stored_value.freeze_requested", PERMISSION, BUSINESS_TYPE, card.id(), null, key,
                Map.of("request_id", id, "action", action, "reason", reason, "review_id", reviewId));
        return result(card, id, "pending_approval", reviewId);
    }

    /** 规矩 48：提交人本人撤回待审批的申请，复核单一并撤掉（锁序复核单→申请行，同 StoredValueCounterTopupReversalService.withdraw）。 */
    @Transactional
    public StoredValueFreezeResult withdraw(String requestId, StoredValueFreezeWithdrawRequest body) {
        auth.requirePermission(PERMISSION);
        return idempotency.execute("withdrawStoredValueFreezeRequest:" + requestId, body.idempotencyKey(), body, () -> {
            String actor = auth.currentActor().id();
            FreezeRequest request = jdbc.query(SELECT + " WHERE id = ? AND requested_by = ?", this::map, requestId, actor).stream().findFirst()
                    .orElseThrow(() -> ApiException.notFound("STORED_VALUE_FREEZE_REQUEST_NOT_FOUND", "没有你提交的这张冻结或解冻申请"));
            if ("pending_approval".equals(request.status())) {
                reviews.cancelPendingReview(request.reviewId(), actor, "提交人撤回", true);
            }
            if (!close(requestId, "withdrawn", actor)) {
                throw ApiException.conflict("STORED_VALUE_FREEZE_REQUEST_NOT_PENDING", "只有待审批的冻结或解冻申请可以撤回");
            }
            audit.recordSuccess("stored_value.freeze_request_withdrawn", PERMISSION, BUSINESS_TYPE, request.accountId(), null,
                    body.idempotencyKey(), Map.of("request_id", requestId, "action", request.action(), "review_id", request.reviewId()));
            return result(repository.findStoredValueAccount(request.customerId(), request.projectId(), null)
                    .orElseThrow(StoredValueFreezeService::cardNotFound), requestId, "withdrawn", request.reviewId());
        }, StoredValueFreezeResult.class);
    }

    /** 审批定案回写：批准即在同一事务内按当时的卡状态执行（执行不了整笔回滚、本次批准不生效，另留执行失败痕）；驳回只结案。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (!ACTION.equals(d.actionType()) || !OBJECT.equals(d.objectType()) || !List.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        FreezeRequest request = jdbc.query(SELECT + " WHERE review_id = ? AND status = 'pending_approval' FOR UPDATE", this::map, d.reviewId())
                .stream().findFirst().orElse(null);
        if (request == null) {
            return;
        }
        String reviewer = auth.currentActor().id();
        if ("approved".equals(d.reviewStatus())) {
            try {
                apply(lock(request.customerId(), request.projectId(), null), request.action(), null,
                        metadata(request.id(), request.reason(), request.requestedBy(), reviewer));
            } catch (RuntimeException error) {
                audit.recordFailure("stored_value.freeze_change_failed", PERMISSION, BUSINESS_TYPE, request.accountId(), null, null,
                        error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
                throw error;
            }
        } else {
            audit.recordSuccess("stored_value.freeze_request_rejected", PERMISSION, BUSINESS_TYPE, request.accountId(), null, null,
                    Map.of("request_id", request.id(), "action", request.action(), "review_id", d.reviewId(), "decided_by", reviewer));
        }
        close(request.id(), d.reviewStatus(), reviewer);
    }

    /** 该通用卡最近一条申请，没有则为空（查卡用）。 */
    FreezeRequestView latestRequest(String accountId) {
        return jdbc.query(LATEST, (rs, n) -> new FreezeRequestView(rs.getString("id"), rs.getString("action"), rs.getString("status"),
                rs.getString("reason"), rs.getBoolean("mine"), rs.getString("decision_comment")), auth.currentActor().id(), accountId)
                .stream().findFirst().orElse(null);
    }

    private CustomerStoredValueAccountRecord apply(CustomerStoredValueAccountRecord card, String action, String key, Map<String, Object> metadata) {
        requireApplicable(card, action);
        boolean freeze = "freeze".equals(action);
        CustomerStoredValueAccountRecord after = storedValueService.withSplit(card, card.principalCent(), card.bonusCent(),
                freeze ? "frozen" : "active", Instant.now());
        repository.saveStoredValueAccount(after);
        audit.recordSuccess(freeze ? "stored_value.frozen" : "stored_value.unfrozen", PERMISSION, BUSINESS_TYPE, card.id(), null, key, metadata);
        return after;
    }

    private static void requireApplicable(CustomerStoredValueAccountRecord card, String action) {
        if ("unfreeze".equals(action)) {
            if (!"frozen".equals(card.status())) {
                throw ApiException.conflict("STORED_VALUE_NOT_FROZEN", "储值账户不在冻结状态");
            }
            return;
        }
        if ("closed".equals(card.status())) {
            throw ApiException.conflict("STORED_VALUE_ACCOUNT_CLOSED", "储值账户已销户");
        }
        if ("frozen".equals(card.status())) {
            throw ApiException.conflict("STORED_VALUE_ALREADY_FROZEN", "储值账户已是冻结状态");
        }
    }

    private CustomerStoredValueAccountRecord lock(String customerId, String projectId, String merchantId) {
        return repository.findStoredValueAccountForUpdate(customerId, projectId, merchantId).orElseThrow(StoredValueFreezeService::cardNotFound);
    }

    private static ApiException cardNotFound() {
        return ApiException.notFound("STORED_VALUE_ACCOUNT_NOT_FOUND", "储值账户不存在或已被删除");
    }

    private void insert(String id, CustomerStoredValueAccountRecord card, String action, String reason, String status, String actor,
            String reviewId, String decidedBy) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("""
                INSERT INTO stored_value_freeze_requests (id, account_id, customer_id, project_id, action, reason, status, requested_by, review_id,
                    decided_by, decided_at, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, card.id(), card.customerId(), card.projectId(), action, reason, status, actor, reviewId, decidedBy,
                decidedBy == null ? null : now, now);
    }

    private boolean close(String id, String status, String decidedBy) {
        return jdbc.update("UPDATE stored_value_freeze_requests SET status = ?, decided_by = ?, decided_at = ?"
                + " WHERE id = ? AND status = 'pending_approval'", status, decidedBy, Timestamp.from(Instant.now()), id) > 0;
    }

    /** 复核摘要：动作、综合体、剩余本金与赠送金、原因；不写手机号与卡号。 */
    private String summary(CustomerStoredValueAccountRecord card, String action, String reason) {
        String project = jdbc.queryForList("SELECT name FROM projects WHERE id = ?", String.class, card.projectId()).stream().findFirst().orElse("综合体");
        return ("freeze".equals(action) ? "冻结" : "解冻") + "客人的" + project + "通用卡：剩余本金 " + yuan(card.principalCent()) + " 元、赠送金 "
                + yuan(card.bonusCent()) + " 元；原因：" + reason;
    }

    private static String yuan(long cent) {
        return BigDecimal.valueOf(cent, 2).toPlainString();
    }

    private static Map<String, Object> metadata(String id, String reason, String requestedBy, String decidedBy) {
        return Map.of("request_id", id, "reason", reason, "requested_by", requestedBy, "decided_by", decidedBy);
    }

    private static StoredValueFreezeResult result(CustomerStoredValueAccountRecord card, String requestId, String requestStatus, String reviewId) {
        return new StoredValueFreezeResult(card.id(), card.status(), requestId, requestStatus, reviewId);
    }

    private FreezeRequest map(ResultSet rs, int n) throws SQLException {
        return new FreezeRequest(rs.getString("id"), rs.getString("account_id"), rs.getString("customer_id"), rs.getString("project_id"),
                rs.getString("action"), rs.getString("reason"), rs.getString("status"), rs.getString("requested_by"), rs.getString("review_id"));
    }
}
