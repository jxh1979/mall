package com.complex.platform.dividend;

// 文件版本：V0.04

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.MerchantDataReadScope;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.dividend.DividendRecords.DividendPeriodHoldRecord;
import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import com.complex.platform.dividend.DividendRecords.DividendStatementRecord;
import com.complex.platform.dividend.dto.DividendActionRequest;
import com.complex.platform.dividend.dto.DividendCloseoutRequest;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 AQ 段第 243 条 243-R1 酒吧关停结算（BSM:1787「酒吧关闭须完成关停结算，依法核清本次分红、已算未发分红与发放保护线待释放款项；门店关停结算与
 * 公司依法解散清算分别办理。」「已确认应付及待释款项的法律性质和处理由财务、法务核实，不因关店自动核销或一概改为剩余财产分配；相关款项须按核实结果处理并
 * 留痕后才能结案。」；PGM:528「需要平行线审批的（如法务、财务），另行指定该条线的最终审批人」；PGM:529「申请人与直接受益人不得审批与自己相关的申请」）。
 * <ul>
 *   <li>财务确认永久关停或最后一份经营租约退出并核对齐单后登记（关店最后营业日、原因必填，一家酒吧一条未作废记录），不改商户状态、不动任何应付与计算单。</li>
 *   <li>款项三类现查：本次分红＝按关店最后营业日已生效的方案周期求关店所在期，取该期正式单（该期登记了暂不分红的列一行金额 0）；已算未发分红＝其余草稿、
 *       已驳回、待审批的正式单与未付清的分红应付（主理人、其他股东、已释放留存）；保护线待释放＝未付的留存应付。</li>
 *   <li>本次分红出单（或该期登记了暂不分红）后才能提交核实（「依法核清本次分红」）；逐条填法律性质与处理方式，进统一审批：发起人沿直接上级到指定的
 *       主线最终审批人，必带财务、法务两线，受益人为方案主理人。驳回退回待提交核实（PGM:528「任一节点驳回则整单退回起草人」），可改后再提交。</li>
 *   <li>核实通过后逐条登记处理说明，全部登记且分红款项已结清后才能结案；须付或须释放的仍走既有付款确认、登记付款与留存释放。
 *       登记了公司已转入法定清算的，结案不要求既有应付与留存付清（第 813 条）。</li>
 * </ul>
 * 写路径走 {@link AuditedOperationExecutor#executeWrite}，范围闸放在幂等之前；直接用 JdbcTemplate（照 PaymentConfirmationService）。
 */
@Service
public class DividendCloseoutService {

    static final String ACTION = "finance.dividend.closeout.verify";
    /** 动作名不带 dividend：没有固定平行线的 dividend 动作会被 SupervisorReviewService 升到最高权限档，本事项由直接上级批。 */
    static final String RESUME_ACTION = "finance.bar_closeout.resume";
    static final String OBJECT = "dividend_closeout";
    private static final String KEEP = "keep";
    private static final String CONTINUE = "continue";
    private static final String DECIDED = " AND EXISTS (SELECT 1 FROM supervisor_review_decisions"
            + " WHERE review_id = ? AND action_type = ? AND object_type = ? AND object_id = ? AND review_status = ?)";
    private static final String CURRENT = "current_period";
    private static final String UNPAID = "unpaid_dividend";
    private static final String RESERVE = "reserve_pending";
    private static final Map<String, String> ITEM_LABELS = Map.of(CURRENT, "本次分红", UNPAID, "已算未发分红", RESERVE, "保护线待释放");
    private static final Map<String, String> STATUS_LABELS = Map.of(
            "open", "待提交核实", "pending_review", "财务法务核实中", "verified", "已核实待处理", "closed", "已结案", "voided", "已作废");

    /**
     * 一条款项。id 为提交核实时的快照编号（待提交核实时现查，为空）；periodLabel、statementStatus 为所属计算单的期间与状态；holdType 为本次分红
     * 没有正式单时该期的暂不分红（skip）或暂缓分红（defer）登记；sourceType 为台账来源；法律性质、处理方式与处理留痕在提交核实后才有。
     */
    public record Item(String id, String itemType, String periodLabel, String statementId, String statementStatus, String holdType,
                       String arApItemId, String sourceType, long amountCent, String legalNature, String handling, String handledNote,
                       String handledBy, Instant handledAt) {
    }

    /** 一条关停结算登记。款项键不叫 items：后台客户端会把 data.items 当分页信封拍平。 */
    public record Closeout(String id, String merchantId, LocalDate closedBusinessDate, String reason, String status, String reviewId,
                           String createdBy, Instant createdAt, String submittedBy, Instant submittedAt, String closedBy, Instant closedAt,
                           String sourceSettlementId, Instant exitRejectedAt, boolean exitReviewRequired, String exitReviewNote,
                           String exitReviewedBy, Instant exitReviewedAt, String exitDecision, String resumeReviewId,
                           String liquidationNote, List<String> liquidationEvidenceIds, String liquidationRegisteredBy,
                           Instant liquidationRegisteredAt, List<Item> closeoutItems) {
        Closeout withItems(List<Item> items) {
            return new Closeout(id, merchantId, closedBusinessDate, reason, status, reviewId, createdBy, createdAt, submittedBy, submittedAt,
                    closedBy, closedAt, sourceSettlementId, exitRejectedAt, exitReviewRequired, exitReviewNote,
                    exitReviewedBy, exitReviewedAt, exitDecision, resumeReviewId, liquidationNote, liquidationEvidenceIds,
                    liquidationRegisteredBy, liquidationRegisteredAt, items);
        }
    }

    private final JdbcTemplate jdbc;
    private final DividendRepository repository;
    private final BusinessDayResolver businessDays;
    private final AuthorizationService auth;
    private final AuditedOperationExecutor operations;
    private final SupervisorReviewService reviews;
    /** 第十八批 DF 段 459-R6（第 492 条）：列表的商户读范围。 */
    private final MerchantDataReadScope readScope;
    private final EvidenceAttachmentValidator attachments;
    private final ObjectMapper json;

    public DividendCloseoutService(JdbcTemplate jdbc, DividendRepository repository, BusinessDayResolver businessDays,
                                   AuthorizationService auth, AuditedOperationExecutor operations, SupervisorReviewService reviews,
                                   MerchantDataReadScope readScope, EvidenceAttachmentValidator attachments, ObjectMapper json) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.businessDays = businessDays;
        this.auth = auth;
        this.operations = operations;
        this.reviews = reviews;
        this.readScope = readScope;
        this.attachments = attachments;
        this.json = json;
    }

    /**
     * 关停结算列表（平台口径），最近登记在前；merchantId 非空只看该商户。459-R6（第 492 条，PGM:659）：不挂商户的员工按 finance.dividend.view 可触及项目经营的商户读，
     * 划了时段的外审按关店最后营业日截时段（J459-15），待处理项随结算单列出；商户账号 403 PLATFORM_SCOPE_REQUIRED。
     */
    public List<Closeout> list(String merchantId) {
        auth.requirePermission(DividendService.VIEW_PERM);
        String merchant = trimToNull(merchantId);
        return operations.readSingle(
                AuditedOperation.of("dividend.closeouts_listed", "dividend.closeouts_list_failed", DividendService.VIEW_PERM, OBJECT),
                () -> {
                    MerchantDataReadScope.Read read = readScope.forPlatformReach(DividendService.VIEW_PERM);
                    return (merchant == null
                            ? jdbc.query("SELECT * FROM dividend_closeouts ORDER BY created_at DESC, id", this::mapHead)
                            : jdbc.query("SELECT * FROM dividend_closeouts WHERE merchant_id = ? ORDER BY created_at DESC, id", this::mapHead, merchant))
                            .stream().filter(c -> read.covers(c.merchantId()) && AuditDataWindow.covers(c.closedBusinessDate()))
                            .map(this::withItems).toList();
                },
                result -> "all");
    }

    /** 登记关停结算：只适用于酒吧，须有关店最后营业日已生效的分红方案，一家酒吧一条未作废记录。 */
    @Transactional
    public Closeout register(DividendCloseoutRequest request) {
        auth.requirePermission(DividendService.MANAGE_PERM);
        auth.requirePlatformScope();
        requireRequest(request);
        readScope.requireReadable(readScope.forWrite(DividendService.MANAGE_PERM), requireText(request.merchantId(), "merchant_id"));
        return operations.executeWrite("registerDividendCloseout", request.idempotencyKey(), request, Closeout.class,
                AuditedOperation.of("dividend.closeout_registered", "dividend.closeout_register_failed", DividendService.MANAGE_PERM, OBJECT),
                () -> {
                    String merchantId = requireText(request.merchantId(), "merchant_id");
                    LocalDate closed = parseDate(requireText(request.closedBusinessDate(), "closed_business_date"));
                    String reason = requireText(request.reason(), "reason");
                    if (businessDays.barOfMerchant(merchantId) == null) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "关停结算只适用于酒吧");
                    }
                    planAt(merchantId, closed);
                    String id = insertOpen(merchantId, closed, reason, null);
                    if (id == null) {
                        throw ApiException.conflict("DIVIDEND_CLOSEOUT_EXISTS", "该酒吧已登记关停结算");
                    }
                    return view(id);
                },
                DividendCloseoutService::businessId, Map.of());
    }

    private String insertOpen(String merchantId, LocalDate date, String reason, String settlementId) {
        String id = "dco_" + UUID.randomUUID().toString().replace("-", "");
        int inserted = jdbc.update("""
                INSERT INTO dividend_closeouts (id, merchant_id, closed_business_date, reason, status, created_by, source_settlement_id)
                VALUES (?, ?, ?, ?, 'open', ?, ?) ON CONFLICT (merchant_id) WHERE status <> 'voided' DO NOTHING
                """, id, merchantId, date, reason, auth.currentActor().id(), settlementId);
        return inserted == 1 ? id : null;
    }

    /** 第 627 条：关停沿用原单，只启动核实流程，不代替财务、法务核实。 */
    @Transactional
    public void openForShutdown(String merchantId, LocalDate closedBusinessDate, String reason, String settlementId) {
        if (businessDays.barOfMerchant(merchantId) == null || repository.findPlanInForce(merchantId, closedBusinessDate).isEmpty()) {
            return;
        }
        String id = insertOpen(merchantId, closedBusinessDate, requireText(reason, "reason"), requireText(settlementId, "source_settlement_id"));
        if (id != null) {
            operations.recordDetail("dividend.closeout_registered", DividendService.MANAGE_PERM, OBJECT, id,
                    Map.of("merchant_id", merchantId, "closed_business_date", closedBusinessDate.toString(), "reason", reason));
        }
    }

    /** 已有关停单即须结案，无分红方案且从未登记关停的酒吧不涉及分红清算。 */
    @Transactional
    public void requireClosedForTermination(String merchantId, LocalDate closedBusinessDate, boolean lastLease) {
        if (businessDays.barOfMerchant(merchantId) == null) {
            return;
        }
        Optional<Boolean> blocked = jdbc.queryForList("""
                SELECT status <> 'closed' OR exit_review_required FROM dividend_closeouts
                 WHERE merchant_id = ? AND status <> 'voided' FOR UPDATE
                """, Boolean.class, merchantId).stream().findFirst();
        if (blocked.orElseGet(() -> lastLease && repository.findPlanInForce(merchantId, closedBusinessDate).isPresent())) {
            throw ApiException.conflict("DIVIDEND_CLOSEOUT_REQUIRED", "请核对最后一份经营租约的退租单据并完成酒吧关停结算后再终审");
        }
    }

    /** 退租驳回只作废本次自动登记且从未送核的单。曾被财务法务驳回的单也会回到 open，须看提交时间。继续经营已在送批的维持原申请。 */
    @Transactional
    public void exitRejected(String merchantId, String settlementId) {
        jdbc.query("""
                SELECT * FROM dividend_closeouts WHERE merchant_id = ? AND status <> 'voided' AND resume_review_id IS NULL
                   AND (source_settlement_id = ? OR source_settlement_id IS NULL OR submitted_at IS NOT NULL) FOR UPDATE
                """, this::mapHead, merchantId, settlementId).stream().findFirst().ifPresent(head -> {
            boolean cancel = head.sourceSettlementId() != null && "open".equals(head.status()) && head.submittedAt() == null;
            jdbc.update("""
                    UPDATE dividend_closeouts SET status = ?, exit_rejected_at = clock_timestamp(), exit_review_required = ?,
                        exit_decision = NULL, exit_review_note = NULL, exit_reviewed_by = NULL, exit_reviewed_at = NULL WHERE id = ?
                    """, cancel ? "voided" : head.status(), !cancel, head.id());
            List<String> voided = cancel ? voidShortStatements(head) : List.of();
            operations.recordDetail("dividend.closeout_exit_rejected", DividendService.MANAGE_PERM, OBJECT, head.id(),
                    Map.of("settlement_id", settlementId, "exit_review_required", !cancel, "voided_statement_ids", voided));
        });
    }

    /**
     * 财务登记退租驳回的复核结果，不代替原财务法务核实、不动款项。第 810 条：保留关停只登记意见；继续经营送申请人直接上级批，批准前照旧停算，
     * 最高权限本人直接生效。申请人改选保留关停即撤回未批的申请。
     */
    @Transactional
    public Closeout reviewExit(String closeoutId, DividendCloseoutRequest.ExitReview request) {
        auth.requirePermission(DividendService.MANAGE_PERM);
        auth.requirePlatformScope();
        requireRequest(request);
        String id = requireText(closeoutId, "closeout_id");
        String note = requireText(request.note(), "note");
        String decision = requireText(request.decision(), "decision");
        if (!Set.of(KEEP, CONTINUE).contains(decision)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请选择保留关停，或继续经营、恢复计期");
        }
        Closeout head = lockWritable(id);
        return operations.executeWrite("reviewDividendCloseoutExit:" + id, request.idempotencyKey(), request, Closeout.class,
                AuditedOperation.of("dividend.closeout_exit_reviewed", "dividend.closeout_exit_review_failed", DividendService.MANAGE_PERM, OBJECT),
                () -> {
                    if (!head.exitReviewRequired()) {
                        throw ApiException.conflict("DIVIDEND_EXIT_REVIEW_NOT_REQUIRED", "该关停单没有待复核的退租驳回记录");
                    }
                    String operator = auth.currentActor().id();
                    boolean master = auth.isMasterAuthority(auth.currentActor());
                    boolean resume = CONTINUE.equals(decision);
                    if (head.resumeReviewId() != null) {
                        if (!master && (resume || !operator.equals(head.exitReviewedBy()))) {
                            throw ApiException.conflict("DIVIDEND_EXIT_REVIEW_PENDING", "继续经营的申请正在等直接上级审批；要撤回，请申请人本人改选保留关停");
                        }
                        reviews.cancelPendingReview(head.resumeReviewId(), operator, "改按新的复核意见处理", true);
                    }
                    String reviewId = !resume || master ? null : reviews.evaluate(new SupervisorReviewEvaluateRequest(
                            request.idempotencyKey() + ":" + RESUME_ACTION, note, List.of(), RESUME_ACTION, OBJECT, id, 0L,
                            "酒吧继续经营、恢复分红计期：商户 " + head.merchantId() + "，原关店最后营业日 " + head.closedBusinessDate()
                                    + "。批准后关停单作废。理由：" + note, null, List.of(), null)).reviewId();
                    jdbc.update("""
                            UPDATE dividend_closeouts SET exit_review_required = ?, exit_decision = ?, resume_review_id = ?, exit_review_note = ?,
                                   exit_reviewed_by = ?, exit_reviewed_at = clock_timestamp() WHERE id = ?
                            """, resume, decision, reviewId, note, operator, id);
                    if (resume && master) {
                        resumeBusiness(id);
                    }
                    return view(id);
                }, DividendCloseoutService::businessId, Map.of("exit_decision", decision, "exit_review_note", note));
    }

    /** 关停单作废后不再截止计期。在审的核实单撤掉。 */
    private void resumeBusiness(String id) {
        Closeout head = lock(id);
        reviews.cancelPendingReview(head.reviewId(), auth.currentActor().id(), "酒吧继续经营，关停单作废", true);
        jdbc.update("UPDATE dividend_closeouts SET status = 'voided', exit_review_required = false WHERE id = ?", id);
        List<String> voided = voidShortStatements(head);
        operations.recordDetail("dividend.closeout_resumed", DividendService.MANAGE_PERM, OBJECT, id,
                Map.of("merchant_id", head.merchantId(), "voided_statement_ids", voided));
    }

    /** 关停单登记之后出的单只核到关店日的最终标记与费用挂接（期末后出的也一样），恢复计期后还没批准的作废，按整期重新出单。 */
    private List<String> voidShortStatements(Closeout head) {
        return jdbc.queryForList("""
                UPDATE dividend_statements SET status = 'voided', voided_by = ?, voided_at = now(), updated_at = now()
                 WHERE merchant_id = ? AND kind = 'official' AND status IN ('draft', 'pending_review', 'rejected')
                   AND period_start <= ? AND period_end > ? AND created_at >= ? RETURNING id
                """, String.class, auth.currentActor().id(), head.merchantId(), head.closedBusinessDate(), head.closedBusinessDate(),
                Timestamp.from(head.createdAt()));
    }

    /**
     * 第 813 条（BSM:1787「门店关停结算与公司依法解散清算分别办理」）：登记公司已转入法定清算，之后结案不再要求既有分红应付与保护线留存付清，
     * 款项不核销、不改账。已提交核实的退回重新送核，财务、法务须按清算重新核实；原已登记的处理说明随重新送核清掉，先进留痕。
     */
    @Transactional
    public Closeout registerLiquidation(String closeoutId, DividendCloseoutRequest.Liquidation request) {
        auth.requirePermission(DividendService.MANAGE_PERM);
        auth.requirePlatformScope();
        requireRequest(request);
        String id = requireText(closeoutId, "closeout_id");
        Closeout head = lockWritable(id);
        String note = requireText(request.note(), "note");
        List<String> evidence = request.evidenceAttachmentIds() == null ? List.of() : request.evidenceAttachmentIds();
        if (evidence.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请上传公司法定清算的凭证附件");
        }
        attachments.requireExisting(evidence, "evidence_attachment_ids");
        List<String> handled = jdbc.queryForList("SELECT (sort_order + 1) || '. ' || handled_note FROM dividend_closeout_items"
                + " WHERE closeout_id = ? AND handled_at IS NOT NULL ORDER BY sort_order", String.class, id);
        return operations.executeWrite("registerDividendCloseoutLiquidation:" + id, request.idempotencyKey(), request, Closeout.class,
                AuditedOperation.of("dividend.closeout_liquidation_registered", "dividend.closeout_liquidation_register_failed",
                        DividendService.MANAGE_PERM, OBJECT),
                () -> {
                    if (Set.of("closed", "voided").contains(head.status()) || head.liquidationRegisteredAt() != null) {
                        throw ApiException.conflict("DIVIDEND_STATE_INVALID", "已登记过法定清算、已结案或已作废的关停单不能再登记（当前状态："
                                + STATUS_LABELS.get(head.status()) + "）");
                    }
                    String operator = auth.currentActor().id();
                    reviews.cancelPendingReview(head.reviewId(), operator, "公司已转入法定清算，重新送核", true);
                    jdbc.update("""
                            UPDATE dividend_closeouts SET status = 'open', review_id = NULL, liquidation_note = ?, liquidation_evidence_ids = ?::jsonb,
                                   liquidation_registered_by = ?, liquidation_registered_at = clock_timestamp() WHERE id = ?
                            """, note, json.valueToTree(evidence).toString(), operator, id);
                    return view(id);
                }, DividendCloseoutService::businessId, Map.of("liquidation_note", note, "handled_before", handled));
    }

    /** 清算凭证能否回读：本人在引用它的关停单的核实审批链上，或在列表里看得到这张单（写法同 ManualBackfillService#canViewEvidence）。 */
    public boolean canViewEvidence(String attachmentId) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM dividend_closeouts c JOIN supervisor_review_nodes n ON n.review_id = c.review_id
                                WHERE c.liquidation_evidence_ids @> jsonb_build_array(CAST(? AS text)) AND ? IN (n.approver_id, n.forwarded_to))
                """, Boolean.class, attachmentId, auth.currentActor().id()))) {
            return true;
        }
        if (!auth.currentActorHasPermission(DividendService.VIEW_PERM)) {
            return false;
        }
        MerchantDataReadScope.Read read = readScope.forPlatformReach(DividendService.VIEW_PERM);
        return jdbc.query("SELECT * FROM dividend_closeouts WHERE liquidation_evidence_ids @> jsonb_build_array(CAST(? AS text))",
                this::mapHead, attachmentId).stream().anyMatch(c -> read.covers(c.merchantId()) && AuditDataWindow.covers(c.closedBusinessDate()));
    }

    /** 提交财务、法务核实：只认待提交核实；本次分红未出单（且该期没有暂不分红登记）409；逐条法律性质、处理方式必填，写快照后进统一审批。 */
    @Transactional
    public Closeout submit(String closeoutId, DividendCloseoutRequest.Submit request) {
        auth.requirePermission(DividendService.MANAGE_PERM);
        auth.requirePlatformScope();
        requireRequest(request);
        String id = requireText(closeoutId, "closeout_id");
        Closeout head = lockWritable(id);
        return operations.executeWrite("submitDividendCloseout:" + id, request.idempotencyKey(), request, Closeout.class,
                AuditedOperation.of("dividend.closeout_submitted", "dividend.closeout_submit_failed", DividendService.MANAGE_PERM, OBJECT),
                () -> {
                    if (!"open".equals(head.status())) {
                        throw ApiException.conflict("DIVIDEND_STATE_INVALID",
                                "只有待提交核实的关停结算可以提交核实（当前状态：" + STATUS_LABELS.get(head.status()) + "）");
                    }
                    List<Item> live = liveItems(head.merchantId(), head.closedBusinessDate());
                    Item current = live.getFirst();
                    if (current.statementId() == null && !"skip".equals(current.holdType())) {
                        throw ApiException.conflict("DIVIDEND_CLOSEOUT_CURRENT_STATEMENT_MISSING", "关店所在期正式分红单尚未出单，出单后再提交核实");
                    }
                    String finalApprover = requireText(request.finalApproverId(), "final_approver_id");
                    List<DividendCloseoutRequest.Item> given = request.items() == null ? List.of() : request.items();
                    jdbc.update("DELETE FROM dividend_closeout_items WHERE closeout_id = ?", id);
                    StringBuilder summary = new StringBuilder("酒吧关停结算核实：商户 " + head.merchantId() + "，关店最后营业日 "
                            + head.closedBusinessDate() + "；关店原因：" + head.reason()
                            + (head.liquidationNote() == null ? "" : "；已转入公司法定清算：" + head.liquidationNote()) + "。款项：");
                    long total = 0L;
                    for (int i = 0; i < live.size(); i++) {
                        Item item = live.get(i);
                        DividendCloseoutRequest.Item match = given.stream().filter(row -> row != null && item.itemType().equals(row.itemType())
                                && Objects.equals(item.statementId(), trimToNull(row.statementId()))
                                && Objects.equals(item.arApItemId(), trimToNull(row.arApItemId()))).findFirst().orElse(null);
                        String what = "第 " + (i + 1) + " 条款项（" + describe(item) + "）";
                        String nature = match == null ? null : trimToNull(match.legalNature());
                        String handling = match == null ? null : trimToNull(match.handling());
                        if (nature == null) {
                            throw ApiException.badRequest("VALIDATION_FAILED", what + "须填写法律性质");
                        }
                        if (handling == null) {
                            throw ApiException.badRequest("VALIDATION_FAILED", what + "须填写处理方式");
                        }
                        jdbc.update("INSERT INTO dividend_closeout_items (id, closeout_id, sort_order, item_type, statement_id, ar_ap_item_id,"
                                        + " amount_cent, legal_nature, handling) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                "dcoi_" + UUID.randomUUID().toString().replace("-", ""), id, i, item.itemType(), item.statementId(),
                                item.arApItemId(), item.amountCent(), nature, handling);
                        summary.append('\n').append(i + 1).append(". ").append(describe(item)).append("；法律性质：").append(nature)
                                .append("；处理方式：").append(handling);
                        total += item.amountCent();
                    }
                    String beneficiary = planAt(head.merchantId(), head.closedBusinessDate()).principalUserId();
                    String reviewId = reviews.evaluate(new SupervisorReviewEvaluateRequest(request.idempotencyKey() + ":" + OBJECT, head.reason(),
                            head.liquidationEvidenceIds(), ACTION, OBJECT, id, total, summary.toString(), finalApprover,
                            request.parallelLines() == null ? List.of() : request.parallelLines(), beneficiary)).reviewId();
                    jdbc.update("UPDATE dividend_closeouts SET status = 'pending_review', review_id = ?, submitted_by = ?, submitted_at = clock_timestamp()"
                            + " WHERE id = ? AND status = 'open'", reviewId, auth.currentActor().id(), id);
                    return view(id);
                },
                DividendCloseoutService::businessId, Map.of());
    }

    /**
     * 核实结果回写（照 PaymentConfirmationService#decided）：只认本动作与对象、仍待核实且复核单号相符、复核表里确有该终态的行。驳回退回待提交核实。
     * 继续经营的申请同此核对：批准即作废关停单，驳回则清空申请、由财务重选。
     */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord decision) {
        if (!Set.of(ACTION, RESUME_ACTION).contains(decision.actionType()) || !OBJECT.equals(decision.objectType())
                || !Set.of("approved", "rejected").contains(decision.reviewStatus())) {
            return;
        }
        boolean approved = "approved".equals(decision.reviewStatus());
        if (RESUME_ACTION.equals(decision.actionType())) {
            if (jdbc.update("UPDATE dividend_closeouts SET resume_review_id = " + (approved ? "resume_review_id" : "NULL")
                            + " WHERE id = ? AND resume_review_id = ?" + DECIDED, decision.objectId(), decision.reviewId(), decision.reviewId(),
                    RESUME_ACTION, OBJECT, decision.objectId(), decision.reviewStatus()) == 1 && approved) {
                resumeBusiness(decision.objectId());
            }
            return;
        }
        jdbc.update("UPDATE dividend_closeouts SET status = ?, review_id = " + (approved ? "review_id" : "NULL")
                        + " WHERE id = ? AND review_id = ? AND status = 'pending_review'" + DECIDED,
                approved ? "verified" : "open", decision.objectId(), decision.reviewId(), decision.reviewId(), ACTION, OBJECT,
                decision.objectId(), decision.reviewStatus());
    }

    /** 按核实结果登记一条款项的处理（处理说明必填，只在已核实待处理时，每条只登记一次）。 */
    @Transactional
    public Closeout handle(String closeoutId, String itemId, DividendCloseoutRequest.Handle request) {
        auth.requirePermission(DividendService.MANAGE_PERM);
        auth.requirePlatformScope();
        requireRequest(request);
        String id = requireText(closeoutId, "closeout_id");
        String item = requireText(itemId, "item_id");
        Closeout head = lockWritable(id);
        return operations.executeWrite("handleDividendCloseoutItem:" + id + ":" + item, request.idempotencyKey(), request, Closeout.class,
                AuditedOperation.of("dividend.closeout_item_handled", "dividend.closeout_item_handle_failed", DividendService.MANAGE_PERM, OBJECT),
                () -> {
                    requireVerified(head);
                    String note = requireText(request.handledNote(), "handled_note");
                    if (jdbc.update("UPDATE dividend_closeout_items SET handled_note = ?, handled_by = ?, handled_at = clock_timestamp()"
                            + " WHERE id = ? AND closeout_id = ? AND handled_at IS NULL", note, auth.currentActor().id(), item, id) == 0) {
                        if (jdbc.queryForObject("SELECT count(*) FROM dividend_closeout_items WHERE id = ? AND closeout_id = ?", Integer.class,
                                item, id) > 0) {
                            throw ApiException.conflict("DIVIDEND_CLOSEOUT_ITEM_HANDLED", "该款项已登记处理，不能重复登记");
                        }
                        throw ApiException.notFound("DIVIDEND_CLOSEOUT_NOT_FOUND", "关停结算款项不存在：" + item);
                    }
                    return view(id);
                },
                DividendCloseoutService::businessId, Map.of());
    }

    /** 结案：核实、逐条处理和实际结清三者缺一不可。 */
    @Transactional
    public Closeout close(String closeoutId, DividendActionRequest request) {
        auth.requirePermission(DividendService.MANAGE_PERM);
        auth.requirePlatformScope();
        requireRequest(request);
        String id = requireText(closeoutId, "closeout_id");
        Closeout head = lockWritable(id);
        return operations.executeWrite("closeDividendCloseout:" + id, request.idempotencyKey(), request, Closeout.class,
                AuditedOperation.of("dividend.closeout_closed", "dividend.closeout_close_failed", DividendService.MANAGE_PERM, OBJECT),
                () -> {
                    requireVerified(head);
                    if (head.exitReviewRequired()) {
                        throw ApiException.conflict("DIVIDEND_EXIT_REVIEW_REQUIRED", "退租审批已驳回，请先由财务复核关停登记");
                    }
                    int pending = jdbc.queryForObject("SELECT count(*) FROM dividend_closeout_items WHERE closeout_id = ? AND handled_at IS NULL",
                            Integer.class, id);
                    if (pending > 0) {
                        throw ApiException.conflict("DIVIDEND_CLOSEOUT_ITEMS_PENDING",
                                "还有 " + pending + " 条款项未按核实结果登记处理，逐条处理留痕后才能结案");
                    }
                    requireSettled(head);
                    jdbc.update("UPDATE dividend_closeouts SET status = 'closed', closed_by = ?, closed_at = clock_timestamp()"
                            + " WHERE id = ? AND status = 'verified'", auth.currentActor().id(), id);
                    return view(id);
                },
                DividendCloseoutService::businessId, Map.of());
    }

    /** 第 627 条：提交快照不包含审批后新挂的应付。待释放留存释放后仍是应付，必须实际付清；登记了法定清算的留在账上，由清算程序处理（第 813 条）。 */
    private void requireSettled(Closeout head) {
        String merchantId = head.merchantId();
        String label = DividendPeriod.labelOf(head.closedBusinessDate(), planAt(merchantId, head.closedBusinessDate()).periodType());
        boolean currentReady = repository.findActiveStatement(merchantId, "official", label)
                .map(s -> "approved".equals(s.status()) || "paid".equals(s.status()))
                .orElseGet(() -> repository.findOpenHold(merchantId, label).map(h -> "skip".equals(h.holdType())).orElse(false));
        if (!currentReady || Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM dividend_statements
                                WHERE merchant_id = ? AND kind = 'official' AND status IN ('draft', 'pending_review', 'rejected'))
                    OR ? AND EXISTS (SELECT 1 FROM ar_ap_items
                                WHERE merchant_id = ? AND direction = 'payable' AND origin_item_id IS NULL
                                  AND source_type IN ('dividend_payout', 'dividend_reserve_withheld', 'dividend_reserve_released')
                                  AND unpaid_amount_cent > 0)
                """, Boolean.class, merchantId, head.liquidationRegisteredAt() == null, merchantId))) {
            throw ApiException.conflict("DIVIDEND_CLOSEOUT_UNSETTLED", "仍有分红单未核定、分红款未付清或保护线留存未释放，请先办结");
        }
    }

    // ── 款项 ──────────────────────────────────────────────────

    /** 现查三类款项：本次分红一行在前，再列其余未发的正式单、未付清的分红应付，最后是保护线待释放。 */
    private List<Item> liveItems(String merchantId, LocalDate closed) {
        String label = DividendPeriod.labelOf(closed, planAt(merchantId, closed).periodType());
        List<Item> items = new ArrayList<>();
        Optional<DividendStatementRecord> current = repository.findActiveStatement(merchantId, "official", label);
        String currentId = current.map(DividendStatementRecord::id).orElse(null);
        items.add(current.map(statement -> item(CURRENT, statement.periodLabel(), statement.id(), statement.status(), null, null, null,
                        statement.payoutCent()))
                .orElseGet(() -> item(CURRENT, label, null, null,
                        repository.findOpenHold(merchantId, label).map(DividendPeriodHoldRecord::holdType).orElse(null), null, null, 0L)));
        items.addAll(jdbc.query("SELECT id, period_label, status, payout_cent FROM dividend_statements WHERE merchant_id = ? AND kind = 'official'"
                        + " AND status IN ('draft', 'rejected', 'pending_review') AND period_label <> ? ORDER BY period_start, id",
                (rs, n) -> item(UNPAID, rs.getString("period_label"), rs.getString("id"), rs.getString("status"), null, null, null,
                        rs.getLong("payout_cent")), merchantId, label));
        List<Item> payables = jdbc.query("""
                SELECT a.id, a.source_type, a.source_id, a.unpaid_amount_cent, COALESCE(s.id, ls.id) AS statement_id,
                       COALESCE(s.period_label, ls.period_label) AS period_label, COALESCE(s.status, ls.status) AS statement_status
                  FROM ar_ap_items a
                  LEFT JOIN dividend_statements s ON s.id = a.source_id
                  LEFT JOIN dividend_statement_lines l ON l.id = a.source_id
                  LEFT JOIN dividend_statements ls ON ls.id = l.statement_id
                 WHERE a.merchant_id = ? AND a.direction = 'payable' AND a.origin_item_id IS NULL AND a.unpaid_amount_cent > 0
                   AND a.source_type IN ('dividend_payout', 'dividend_reserve_released', 'dividend_reserve_withheld')
                   AND NOT (a.source_type = 'dividend_payout' AND a.source_id = ?)
                 ORDER BY a.created_at, a.id
                """, (rs, n) -> item("dividend_reserve_withheld".equals(rs.getString("source_type")) ? RESERVE : UNPAID,
                rs.getString("period_label"), rs.getString("statement_id"), rs.getString("statement_status"), null, rs.getString("id"),
                rs.getString("source_type"), rs.getLong("unpaid_amount_cent")), merchantId, currentId == null ? "" : currentId);
        payables.stream().filter(item -> UNPAID.equals(item.itemType())).forEach(items::add);
        payables.stream().filter(item -> RESERVE.equals(item.itemType())).forEach(items::add);
        return items;
    }

    private static Item item(String type, String periodLabel, String statementId, String statementStatus, String holdType, String arApItemId,
                             String sourceType, long amountCent) {
        return new Item(null, type, periodLabel, statementId, statementStatus, holdType, arApItemId, sourceType, amountCent, null, null, null,
                null, null);
    }

    /** 提交核实时的快照（期间、计算单状态与台账来源现读）；本次分红没有计算单的即该期登记了暂不分红。 */
    private List<Item> snapshot(String closeoutId) {
        return jdbc.query("""
                SELECT i.*, s.period_label, s.status AS statement_status, a.source_type
                  FROM dividend_closeout_items i
                  LEFT JOIN dividend_statements s ON s.id = i.statement_id
                  LEFT JOIN ar_ap_items a ON a.id = i.ar_ap_item_id
                 WHERE i.closeout_id = ? ORDER BY i.sort_order
                """, (rs, n) -> new Item(rs.getString("id"), rs.getString("item_type"), rs.getString("period_label"), rs.getString("statement_id"),
                rs.getString("statement_status"), CURRENT.equals(rs.getString("item_type")) && rs.getString("statement_id") == null ? "skip" : null,
                rs.getString("ar_ap_item_id"), rs.getString("source_type"), rs.getLong("amount_cent"), rs.getString("legal_nature"),
                rs.getString("handling"), rs.getString("handled_note"), rs.getString("handled_by"), nullableInstant(rs, "handled_at")), closeoutId);
    }

    private static String describe(Item item) {
        String what = ITEM_LABELS.get(item.itemType()) + (item.periodLabel() == null ? "" : " " + item.periodLabel());
        if (CURRENT.equals(item.itemType()) && item.statementId() == null) {
            what += "skip".equals(item.holdType()) ? "（本期暂不分红）" : "（正式单未出）";
        }
        String ref = item.arApItemId() != null ? "，台账 " + item.arApItemId() : item.statementId() != null ? "，计算单 " + item.statementId() : "";
        return what + ref + "，" + BigDecimal.valueOf(item.amountCent(), 2).toPlainString() + " 元";
    }

    // ── 辅助 ──────────────────────────────────────────────────

    /** 关店最后营业日当日已生效的方案版本（第十八批 AQ 段 234-R1 起方案按版本取）。 */
    private DividendPlanRecord planAt(String merchantId, LocalDate date) {
        return repository.findPlanInForce(merchantId, date)
                .orElseThrow(() -> ApiException.notFound("DIVIDEND_PLAN_NOT_FOUND", "该商户在 " + date + " 没有已生效的分红方案"));
    }

    private Closeout view(String id) {
        return withItems(jdbc.query("SELECT * FROM dividend_closeouts WHERE id = ?", this::mapHead, id).getFirst());
    }

    private Closeout lock(String id) {
        return jdbc.query("SELECT * FROM dividend_closeouts WHERE id = ? FOR UPDATE", this::mapHead, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("DIVIDEND_CLOSEOUT_NOT_FOUND", "关停结算登记不存在：" + id));
    }

    /** 第 816 条：写入口按商户核可触及项目，放在幂等之前。 */
    private Closeout lockWritable(String id) {
        Closeout head = lock(id);
        readScope.requireReadable(readScope.forWrite(DividendService.MANAGE_PERM), head.merchantId());
        return head;
    }

    private Closeout withItems(Closeout head) {
        return head.withItems("open".equals(head.status()) ? liveItems(head.merchantId(), head.closedBusinessDate()) : snapshot(head.id()));
    }

    private static void requireVerified(Closeout head) {
        if (!"verified".equals(head.status())) {
            throw ApiException.conflict("DIVIDEND_CLOSEOUT_NOT_VERIFIED",
                    "关停结算须经财务、法务核实通过后才能登记处理与结案（当前状态：" + STATUS_LABELS.get(head.status()) + "）");
        }
    }

    private Closeout mapHead(ResultSet rs, int rowNum) throws SQLException {
        return new Closeout(rs.getString("id"), rs.getString("merchant_id"), rs.getObject("closed_business_date", LocalDate.class),
                rs.getString("reason"), rs.getString("status"), rs.getString("review_id"), rs.getString("created_by"),
                nullableInstant(rs, "created_at"), rs.getString("submitted_by"), nullableInstant(rs, "submitted_at"), rs.getString("closed_by"),
                nullableInstant(rs, "closed_at"), rs.getString("source_settlement_id"), nullableInstant(rs, "exit_rejected_at"),
                rs.getBoolean("exit_review_required"), rs.getString("exit_review_note"), rs.getString("exit_reviewed_by"),
                nullableInstant(rs, "exit_reviewed_at"), rs.getString("exit_decision"), rs.getString("resume_review_id"),
                rs.getString("liquidation_note"), evidenceIds(rs.getString("liquidation_evidence_ids")),
                rs.getString("liquidation_registered_by"), nullableInstant(rs, "liquidation_registered_at"), List.of());
    }

    private List<String> evidenceIds(String text) {
        try {
            return text == null ? List.of() : List.of(json.readValue(text, String[].class));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("清算凭证清单无法解析", error);
        }
    }

    private static LocalDate parseDate(String value) {
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException error) {
            throw ApiException.badRequest("VALIDATION_FAILED", "关店最后营业日须为日期（如 2026-08-20）");
        }
    }

    private static void requireRequest(Object request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
    }

    private static String businessId(Object saved) {
        return saved instanceof Closeout closeout ? closeout.id() : "all";
    }
}
