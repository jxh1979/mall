package com.complex.platform.customer;

// 文件版本：V0.01

import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.Strings;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.customer.StoredValueCounterTopupReversalService.ReversalRecord;
import com.complex.platform.customer.StoredValueCounterTopupReversalService.Topup;
import com.complex.platform.customer.dto.StoredValueCounterTopupCorrectionRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.evidence.EvidenceEventRepository;
import com.complex.platform.governance.chain.ApprovalChainService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1184 条，柜台充值录错手机号更正（BSM:833「录错手机号、该笔充值从未使用，而原办理人已离职、停岗等无法办理的，由原办理人的直接上级凭原收款凭据发起，
 * 经再上一级批准、财务复核后，把该笔充值的本金与赠送金改到正确的充值人名下，不退钱，并全程留痕；这是更正录错的号码，不算转赠或过户。」）。
 *
 * <p>与撤销共用申请表、对象类型和撤回接口：同一笔只能有一个待审、只能成一次；商户卡的单据平台各岗位（含最高权限）看不到，也沿用同一套过滤（第十八批裁决 79）。
 * 审批两条线：主线是发起人的直接上级（即再上一级），平行线是发起人指定的财务复核人——通用卡走财务审核线，商户卡走本店财务，不读平台审批线配置。最高权限本人
 * 更正通用卡当场生效（第十八批裁决 71），其余条件照样要满足。只动两张卡和这笔批次的归属：预收台账、收款登记、日结不动，不产生退款单。
 */
@Service
public class StoredValueCounterTopupCorrectionService {

    static final String ACTION = "customer.stored_value.counter_topup_correction";
    private static final String EVIDENCE_TYPE = "stored_value_counter_topup_correction";
    private static final String PERMISSION = StoredValueCounterTopupService.PERMISSION;
    private static final String BUSINESS_TYPE = StoredValueCounterTopupReversalService.BUSINESS_TYPE;
    private static final String EVENT = StoredValueCounterTopupReversalService.EVENT;

    /** 可由当前账号更正的一笔柜台开卡充值（listStoredValueCounterTopupCorrectionCandidates）；mine＝最近一条申请是本人提交的更正。 */
    public record CorrectionCandidate(String txnId, String accountId, String customerId, String cardScope, String projectId, String projectName,
            String merchantId, String maskedPhone, long principalCent, long bonusCent, String paymentMethod, String posTransactionNo,
            Instant createdAt, String cashierName, boolean correctable, String correctBlockedReason, String reversalRequestId,
            String reversalRequestStatus, String rejectComment, boolean mine) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CustomerRepository repository;
    private final StoredValueService storedValueService;
    private final StoredValueCounterTopupService counter;
    private final StoredValueCounterTopupReversalService reversals;
    private final AuthorizationService auth;
    private final AccessRepository access;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final EvidenceAttachmentValidator evidence;
    private final EvidenceEventRepository attachments;
    private final AuditEventService audit;

    public StoredValueCounterTopupCorrectionService(JdbcTemplate jdbc, ObjectMapper json, CustomerRepository repository,
            StoredValueService storedValueService, StoredValueCounterTopupService counter, StoredValueCounterTopupReversalService reversals,
            AuthorizationService auth, AccessRepository access, IdempotencyService idempotency, SupervisorReviewService reviews,
            SupervisorReviewRepository reviewRepository, EvidenceAttachmentValidator evidence, EvidenceEventRepository attachments,
            AuditEventService audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.repository = repository;
        this.storedValueService = storedValueService;
        this.counter = counter;
        this.reversals = reversals;
        this.auth = auth;
        this.access = access;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.evidence = evidence;
        this.attachments = attachments;
        this.audit = audit;
    }

    /** 直接下属（最高权限：任何人）中已无法办理者办的柜台充值，按办理时间倒序最近 50 笔；起止按北京时间的日期。 */
    @Transactional(readOnly = true)
    public List<CorrectionCandidate> candidates(LocalDate from, LocalDate to) {
        auth.requirePermission(PERMISSION);
        var actor = auth.currentActor();
        String merchantId = auth.currentMerchantIdQuietly().orElse(null);
        List<String> cashiers = (auth.isMasterAuthority(actor)
                ? jdbc.queryForList("SELECT DISTINCT cashier_staff_id FROM stored_value_counter_topups WHERE merchant_id IS NULL", String.class)
                : jdbc.queryForList("SELECT user_id FROM org_hierarchy WHERE superior_id = ?", String.class, actor.id()).stream()
                        .filter(id -> isDirectSuperior(actor.id(), id)).toList())
                .stream().filter(this::unavailable).toList();
        AuthorizationService.ProjectReach reach = auth.projectReach(actor, PERMISSION);
        // shortcut: 每行另查几次「能不能更正」，与提交时同一判断；最多 50 行，量大了再并成一条查询。
        return jdbc.query(StoredValueCounterTopupReversalService.ROWS + """
                 WHERE ct.cashier_staff_id = ANY(?) AND ct.created_at >= ? AND ct.created_at < ?
                   AND CASE WHEN CAST(? AS text) IS NOT NULL THEN ct.merchant_id = ?
                            ELSE ct.merchant_id IS NULL AND (? OR ct.project_id = ANY(?)) END
                 ORDER BY ct.created_at DESC, ct.txn_id DESC
                 LIMIT 50""", (rs, n) -> {
                    String blocked = blockedReason(rs.getString("txn_id"));
                    return new CorrectionCandidate(rs.getString("txn_id"), rs.getString("account_id"), rs.getString("customer_id"),
                            rs.getString("card_scope"), rs.getString("project_id"), rs.getString("project_name"), rs.getString("merchant_id"),
                            rs.getString("masked_phone"), rs.getLong("principal_cent"), rs.getLong("bonus_cent"), rs.getString("payment_method"),
                            rs.getString("pos_transaction_no"), nullableInstant(rs, "created_at"), nameOf(rs.getString("cashier_staff_id")),
                            blocked == null, blocked, rs.getString("reversal_request_id"), rs.getString("reversal_request_status"),
                            rs.getString("reject_comment"), rs.getString("correct_customer_id") != null && actor.id().equals(rs.getString("requested_by")));
                }, cashiers.toArray(String[]::new), startOf(from == null ? LocalDate.EPOCH : from),
                startOf((to == null ? LocalDate.now(LocalZone.ID) : to).plusDays(1)), merchantId, merchantId, reach.platformAdmin(),
                reach.organizationIds().toArray(String[]::new));
    }

    private String blockedReason(String txnId) {
        String owner = counter.counterTopupBlockedReason();
        if (owner != null) {
            return owner;
        }
        try {
            reversals.requireNoOpenRequest(txnId);
            requireNeverUsed(reversals.findTopup(txnId, false).orElseThrow());
            return null;
        } catch (ApiException blocked) {
            return blocked.getMessage();
        }
    }

    /** 直接上级发起更正：普通账号进两条线的复核，最高权限本人当场生效。 */
    @Transactional
    public ReversalRecord request(String txnId, StoredValueCounterTopupCorrectionRequest body) {
        auth.requirePermission(PERMISSION);
        return idempotency.execute("requestStoredValueCounterTopupCorrection:" + txnId, body.idempotencyKey(), body, () -> submit(txnId, body),
                ReversalRecord.class);
    }

    private ReversalRecord submit(String txnId, StoredValueCounterTopupCorrectionRequest body) {
        var actor = auth.currentActor();
        boolean master = auth.isMasterAuthority(actor);
        counter.requireCounterOperator();
        Topup topup = reversals.findTopup(txnId, true).filter(this::inScope)
                .orElseThrow(() -> ApiException.notFound("STORED_VALUE_COUNTER_TOPUP_NOT_FOUND", "没有可更正的这笔柜台充值"));
        if (!master && !isDirectSuperior(actor.id(), topup.cashierStaffId())) {
            throw ApiException.forbidden("STORED_VALUE_COUNTER_TOPUP_NOT_SUPERIOR", "只有原办理人的直接上级可以发起更正");
        }
        if (!unavailable(topup.cashierStaffId())) {
            throw ApiException.conflict("STORED_VALUE_COUNTER_TOPUP_CASHIER_AVAILABLE", "原办理人仍可办理，请由其本人申请撤销");
        }
        reversals.requireNoOpenRequest(txnId);
        requireNeverUsed(topup);
        List<String> proofs = requireReceipts(body.evidenceAttachmentIds(), topup.merchantId());
        CustomerRecord right = counter.requireTopupCustomer(repository.findCustomerByPhone(body.correctPhone().trim()));
        if (right.id().equals(topup.customerId())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "正确手机号与原充值手机号是同一位客人");
        }
        String reason = body.reason().trim();
        String id = "svctr_" + UUID.randomUUID().toString().replace("-", "");
        Timestamp now = Timestamp.from(Instant.now());
        String proofsJson = json.valueToTree(proofs).toString();
        Map<String, Object> metadata = metadata(id, topup, right, reason, proofs);
        if (master) {
            // 第十八批裁决 71：最高权限本人发起不需要任何审批。
            reversals.insert(id, topup, reason, "approved", actor.id(), null, actor.id(), now, right.id(), proofsJson);
            metadata.put("correct_account_id", move(topup, id, right));
            metadata.put("master_self_initiated", true);
            audit.recordSuccess(EVENT + "corrected", PERMISSION, BUSINESS_TYPE, topup.accountId(), null, body.idempotencyKey(), metadata);
            return reversals.find(id);
        }
        String financeReviewer = requireFinanceReviewer(body.financeReviewerId(), actor.id(), topup.merchantId());
        if (reviewRepository.findDirectSuperior(actor.id()).filter(superior -> !superior.equals(actor.id())).isEmpty()) {
            throw ApiException.conflict("STORED_VALUE_COUNTER_TOPUP_REVERSAL_NO_APPROVER", "你没有直接上级，更正申请无人审批");
        }
        String summary = "更正 " + StoredValueCounterTopupReversalService.describe(topup) + "；原办理人 " + nameOf(topup.cashierStaffId())
                + "；录错的手机号 " + metadata.get("wrong_phone") + "，正确的手机号 " + right.maskedPhone() + "；理由：" + reason;
        String line = topup.merchantId() == null ? "finance_review" : ApprovalChainService.MERCHANT_FINANCE_LINE;
        String reviewId = reviews.evaluate(new SupervisorReviewEvaluateRequest(body.idempotencyKey() + ":review", reason, proofs, ACTION,
                StoredValueCounterTopupReversalService.OBJECT, id, null, summary, null,
                List.of(new SupervisorReviewEvaluateRequest.ParallelLine(line, financeReviewer)))).reviewId();
        reversals.insert(id, topup, reason, "pending_approval", actor.id(), reviewId, null, now, right.id(), proofsJson);
        metadata.put("review_id", reviewId);
        audit.recordSuccess(EVENT + "correction_requested", PERMISSION, BUSINESS_TYPE, topup.accountId(), null, body.idempotencyKey(), metadata);
        return reversals.find(id);
    }

    /** 审批定案回写：两条线都批准即在同一事务内更正；驳回只结案。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        reversals.settle(d, ACTION, "correction", "corrected", (topup, request) -> {
            CustomerRecord right = counter.requireTopupCustomer(repository.findCustomerById(jdbc.queryForObject(
                    "SELECT correct_customer_id FROM stored_value_counter_topup_reversal_requests WHERE id = ?", String.class, request.id())));
            Map<String, Object> metadata = metadata(request.id(), topup, right, request.reason(), jdbc.queryForList("SELECT jsonb_array_elements_text("
                    + "evidence_attachment_ids) FROM stored_value_counter_topup_reversal_requests WHERE id = ?", String.class, request.id()));
            metadata.put("correct_account_id", move(topup, request.id(), right));
            return metadata;
        });
    }

    /** 不挂商户的账号能不能看这份原收款凭据：只看引用它的通用卡更正申请——最高权限、发起人、本单审批人（含被转交人）、管得到该综合体的储值办理人。 */
    public boolean canViewEvidence(String attachmentId) {
        var actor = auth.currentActor();
        return jdbc.queryForList("SELECT project_id, requested_by, review_id FROM stored_value_counter_topup_reversal_requests"
                        + " WHERE correct_customer_id IS NOT NULL AND merchant_id IS NULL AND evidence_attachment_ids @> jsonb_build_array(CAST(? AS text))",
                attachmentId).stream().anyMatch(request -> auth.isMasterAuthority(actor) || actor.id().equals(request.get("requested_by"))
                        || reviewRepository.listChainNodes((String) request.get("review_id")).stream()
                                .anyMatch(node -> actor.id().equals(node.approverId()) || actor.id().equals(node.forwardedTo()))
                        || auth.currentActorHasPermission(PERMISSION) && auth.canReachProject(actor, (String) request.get("project_id"), PERMISSION));
    }

    /**
     * 生效：锁住录错的那张卡再核一次从未使用，按原数减去、加到正确充值人同一综合体（同一商户）的卡上，赠送金不重算；这笔充值批次改挂新卡，剩余、通路费、
     * 收款时间不变。两条调整流水的幂等键带申请编号（不能用 |bonus_void 结尾或 svwaive_ 开头，那两种会被当成关卡）。返回新卡编号。
     */
    private String move(Topup topup, String requestId, CustomerRecord right) {
        CustomerStoredValueAccountRecord from = repository.findStoredValueAccountForUpdate(topup.customerId(), topup.projectId(), topup.merchantId())
                .orElseThrow(StoredValueCounterTopupReversalService::used);
        requireNeverUsed(topup);
        CustomerStoredValueTransactionRecord out = adjust(from, -topup.principalCent(), -topup.bonusCent(), "录错手机号更正（转出）", requestId + "|out");
        CustomerStoredValueAccountRecord to = counter.openCard(right.id(), topup.projectId(), topup.merchantId());
        CustomerStoredValueTransactionRecord in = adjust(to, topup.principalCent(), topup.bonusCent(), "录错手机号更正（转入）", requestId + "|in");
        jdbc.update("UPDATE stored_value_topup_batches SET account_id = ?, customer_id = ? WHERE id = ?", to.id(), right.id(), topup.txnId());
        storedValueService.notifyStoredValueAfterCommit(out, from, StoredValueCounterTopupReversalService.NOTIFICATION_EVENT,
                StoredValueCounterTopupReversalService.TEMPLATE, "svtopupfix:" + requestId + ":out", topup.principalCent() + topup.bonusCent(),
                out.balanceAfterCent());
        storedValueService.notifyStoredValueAfterCommit(in, to, StoredValueService.NOTIFICATION_EVENT_TOPUP,
                StoredValueService.STORED_VALUE_TOPUP_TEMPLATE, "svtopupfix:" + requestId + ":in", topup.principalCent(), in.balanceAfterCent());
        return to.id();
    }

    private CustomerStoredValueTransactionRecord adjust(CustomerStoredValueAccountRecord card, long principal, long bonus, String reason, String key) {
        Instant now = Instant.now();
        CustomerStoredValueAccountRecord after = storedValueService.withSplit(card, card.principalCent() + principal, card.bonusCent() + bonus,
                card.status(), now);
        repository.saveStoredValueAccount(after);
        return repository.saveStoredValueTransaction(new CustomerStoredValueTransactionRecord("svtxn_" + UUID.randomUUID().toString().replace("-", ""),
                card.id(), card.customerId(), "adjust", principal + bonus, after.balanceCent(), null, reason, key, now, null, principal, bonus, null));
    }

    /** 从未使用：入账以后这张卡没有消费（花了又退回的也算用过），这笔批次一分没动，且撤销的那几条也满足。 */
    private void requireNeverUsed(Topup topup) {
        reversals.requireUnused(jdbc.queryForMap("SELECT principal_cent, bonus_cent FROM customer_stored_value_accounts WHERE id = ?",
                topup.accountId()), topup);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM stored_value_topup_batches WHERE id = ? AND remaining_principal_cent = principal_cent)
                   AND NOT EXISTS (SELECT 1 FROM customer_stored_value_transactions WHERE account_id = ? AND txn_type = 'consume' AND created_at >= ?)
                """, Boolean.class, topup.txnId(), topup.accountId(), Timestamp.from(topup.createdAt())))) {
            throw StoredValueCounterTopupReversalService.used();
        }
    }

    private List<String> requireReceipts(List<String> requested, String merchantId) {
        List<String> ids = requested == null ? List.of() : requested.stream().filter(id -> id != null && !id.isBlank()).map(String::trim).distinct().toList();
        if (ids.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请上传原收款凭据");
        }
        evidence.requirePhotos(ids, "evidence_attachment_ids");
        for (String id : ids) {
            if (attachments.findAttachmentById(id).filter(found -> EVIDENCE_TYPE.equals(found.businessType())
                    && Objects.equals(merchantId, found.merchantId())).isEmpty()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "凭据须是为本次更正上传的原收款凭据");
            }
        }
        return ids;
    }

    /** PGM:528「另行指定该条线的最终审批人」：商户卡须为本店账号（第十八批裁决 79），通用卡须不挂商户。 */
    private String requireFinanceReviewer(String requested, String actorId, String merchantId) {
        String id = Strings.requireText(requested, "finance_reviewer_id");
        if (id.equals(actorId) || unavailable(id)
                || access.findUserById(id).filter(user -> Objects.equals(merchantId, Strings.trimToNull(user.merchantId()))).isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", merchantId == null
                    ? "财务复核人须为在用的平台侧账号（不挂商户），且不能是发起人本人" : "财务复核人须为本店在用的账号，且不能是发起人本人");
        }
        return id;
    }

    /** 挂商户的只办本商户的卡；不挂商户的（含最高权限）只办管得到的综合体的通用卡。 */
    private boolean inScope(Topup topup) {
        return auth.currentMerchantIdQuietly().map(merchant -> merchant.equals(topup.merchantId()))
                .orElseGet(() -> topup.merchantId() == null && auth.canReachProject(auth.currentActor(), topup.projectId(), PERMISSION));
    }

    private boolean isDirectSuperior(String superiorId, String userId) {
        return reviewRepository.findDirectSuperior(userId).filter(superiorId::equals).isPresent();
    }

    /** 无法办理：离职、停岗（档案），或账号不在用。 */
    private boolean unavailable(String userId) {
        return access.isEmploymentBusinessBlocked(userId, Instant.now())
                || access.findUserById(userId).filter(user -> "active".equals(user.status())).isEmpty();
    }

    /** 规矩 40：人显示「姓名（账号）」。 */
    private String nameOf(String userId) {
        return jdbc.queryForList("SELECT COALESCE((SELECT p.name FROM staff_profiles p WHERE p.user_id = u.id ORDER BY p.created_at DESC LIMIT 1)"
                + " || '（' || u.username || '）', u.username) FROM access_users u WHERE u.id = ?", String.class, userId).stream().findFirst().orElse(userId);
    }

    private Map<String, Object> metadata(String requestId, Topup topup, CustomerRecord right, String reason, List<String> proofs) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", requestId);
        metadata.put("txn_id", topup.txnId());
        metadata.put("original_account_id", topup.accountId());
        metadata.put("wrong_phone", repository.findCustomerById(topup.customerId()).map(CustomerRecord::maskedPhone).orElse(null));
        metadata.put("correct_phone", right.maskedPhone());
        metadata.put("principal_cent", topup.principalCent());
        metadata.put("bonus_cent", topup.bonusCent());
        metadata.put("reason", reason);
        metadata.put("evidence_attachment_ids", new ArrayList<>(proofs));
        return metadata;
    }

    private static Timestamp startOf(LocalDate day) {
        return Timestamp.from(day.atStartOfDay(LocalZone.ID).toInstant());
    }
}
