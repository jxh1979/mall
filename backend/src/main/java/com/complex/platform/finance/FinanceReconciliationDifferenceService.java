package com.complex.platform.finance;

// 文件版本：V0.03

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.EmployeeNoticeRecord;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.finance.FinanceRepository.ReconciliationEscalationCandidate;
import com.complex.platform.finance.FinanceRepository.ReconciliationStageLimit;
import com.complex.platform.finance.dto.CloseReconciliationDifferenceRequest;
import com.complex.platform.finance.dto.IdentifyReconciliationDifferenceRequest;
import com.complex.platform.finance.dto.ReconciliationStageLimitRequest;
import com.complex.platform.finance.dto.RecordReconciliationExplanationRequest;
import com.complex.platform.finance.dto.RequestReconciliationExplanationRequest;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 Y 段第 181 条 181-R1（ENUM:191「差异处理状态 待识别、待处理、待复核、已关闭。……复核环节属业务审批，沿用平台治理地图「全平台审批通用时限」条。
 * 各阶段由财务岗全程负责。」；BSM:1729「对不上的进差异处理，按原因定位、复核后处理」；ENUM:202「复核人须比对原件与录入值后签字；无原件的录入不得进入
 * 对账结论，只能挂为待补凭证。」；PGM:528「任一节点驳回则整单退回起草人」）：财务对账差异四态——登记进待识别（{@link FinanceService} 登记），
 * 识别写原因转待处理，提交复核进统一审批转待复核，审批通过才关闭、驳回退回待处理。负责人按办理人记（登记人、识别人）。
 * 第十八批 Y 段第 181 条 181-R2（ENUM:191「待识别与待处理两个阶段各自的停留时限为业务参数，按项目可配，出厂默认 1 个工作日，须同时配置上下限；
 * 超时未推进的，系统自动提醒并升级到上一级负责人。」）：两阶段停留时限按项目配置，超时扫描见 {@link #escalateOverdue}。
 * 第 1121 条（ENUM:202「两者与渠道对账单不符的由渠道限期说明……渠道逾期未说明的，按本表「差异处理状态」条的终局出口处理」）：差异上请渠道说明、登记说明，
 * 逾期提醒负责人；逾期没说明或拿不到原件的，提交复核时可单方认定，审批通过后关闭。
 */
@Service
public class FinanceReconciliationDifferenceService {

    static final String REVIEW_ACTION = "finance.reconciliation_difference.close";
    static final String REVIEW_OBJECT = "finance_reconciliation_difference";
    private static final String PERM = "finance.reconciliation.resolve";
    // 181-R2：停留时限配置权限、两阶段与中文名、ENUM:191「出厂默认 1 个工作日」（项目未配置该阶段时）。
    private static final String POLICY_PERM = "finance.reconciliation.policy.manage";
    // 1121-R1（ENUM:202「限期为业务参数，按渠道可配，出厂默认 1 个工作日，须同时配置上下限」）：两阶段之后接十个渠道的说明期限。
    private static final List<String> STAGES = Stream.concat(Stream.of("pending_identification", "pending_handling"),
            ReconciliationChannelExplanations.CHANNELS.stream().map(ReconciliationChannelExplanations::stage)).toList();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(LocalZone.ID);
    private static final Map<String, String> STAGE_LABELS = Map.of("pending_identification", "待识别", "pending_handling", "待处理");
    private static final int DEFAULT_WORKING_DAYS = 1;
    private static final AuditedOperation SAVE_LIMIT = AuditedOperation.of("finance.reconciliation_stage_limit.saved",
            "finance.reconciliation_stage_limit.save_failed", POLICY_PERM, "finance_reconciliation_stage_limit");
    // 第十八批第 13 条（BSM 第 1597 行「对账差异认定结果」）：认定结果短信里的差异类型中文名（自 FinanceService 原一步关闭处移来）。
    private static final Map<String, String> DIFFERENCE_TYPE_LABELS = Map.of(
            "amount", "金额差异", "count", "数量差异", "status", "状态差异", "missing", "缺失差异");

    private final FinanceRepository repository;
    private final FinanceService finance;
    private final AuthorizationService authorizationService;
    private final AuditedOperationExecutor operations;
    private final AuditEventService auditEventService;
    private final SupervisorReviewService reviews;
    private final EvidenceAttachmentValidator attachments;
    private final SupervisorReviewRepository supervisorReviews;
    private final JdbcStaffRepository staffRepository;
    private final ReconciliationChannelExplanations explanations;

    public FinanceReconciliationDifferenceService(FinanceRepository repository, FinanceService finance,
            AuthorizationService authorizationService, AuditedOperationExecutor operations, AuditEventService auditEventService,
            SupervisorReviewService reviews, EvidenceAttachmentValidator attachments, SupervisorReviewRepository supervisorReviews,
            JdbcStaffRepository staffRepository, ReconciliationChannelExplanations explanations) {
        this.repository = repository;
        this.finance = finance;
        this.authorizationService = authorizationService;
        this.operations = operations;
        this.auditEventService = auditEventService;
        this.reviews = reviews;
        this.attachments = attachments;
        this.supervisorReviews = supervisorReviews;
        this.staffRepository = staffRepository;
        this.explanations = explanations;
    }

    /** 识别：只收待识别，写识别原因转待处理，负责人改为办理人；范围闸在幂等之前。 */
    @GuardedAction(capability = PERM)
    @Transactional
    public ReconciliationDifferenceRecord identify(String differenceId, IdentifyReconciliationDifferenceRequest request) {
        finance.requireReconciliationDifferenceInScope(differenceId, PERM);
        return write("identifyFinanceReconciliationDifference:" + differenceId, request == null ? null : request.idempotencyKey(), request,
                "finance.reconciliation.difference_identified", "finance.reconciliation.difference_identify_failed", Map.of(), () -> {
                    finance.requirePlatformReconciliationAccess();
                    String cause = requireText(require(request).causeNote(), "cause_note");
                    if (!repository.identifyReconciliationDifference(differenceId, cause, authorizationService.currentActor().id(), Instant.now())) {
                        throw statusConflict();
                    }
                    return find(differenceId);
                });
    }

    /**
     * 1121-R2（ENUM:202「由渠道限期说明」）：请渠道说明——待识别、待处理的差异选一个渠道，记当刻，到期时刻按所属项目该渠道的期限（工作日，口径同统一审批）
     * 当场算好；同一笔只请一次。平台不替人给渠道发消息，由财务自己联系。
     */
    @GuardedAction(capability = PERM)
    @Transactional
    public ReconciliationDifferenceRecord requestExplanation(String differenceId, RequestReconciliationExplanationRequest request) {
        finance.requireReconciliationDifferenceInScope(differenceId, PERM);
        return write("requestFinanceReconciliationExplanation:" + differenceId, request == null ? null : request.idempotencyKey(), request,
                "finance.reconciliation.difference_explanation_requested", "finance.reconciliation.difference_explanation_request_failed",
                Map.of(), () -> {
                    finance.requirePlatformReconciliationAccess();
                    String channel = requireText(require(request).channel(), "channel");
                    if (!ReconciliationChannelExplanations.CHANNELS.contains(channel)) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "渠道不在可请说明的清单里");
                    }
                    if (find(differenceId).explanationRequestedAt() != null) {
                        throw ApiException.conflict("RECONCILIATION_EXPLANATION_ALREADY_REQUESTED", "这笔差异已经请渠道说明过，同一笔只请一次");
                    }
                    Instant now = Instant.now();
                    int days = explanations.workingDays(differenceId, channel).orElse(DEFAULT_WORKING_DAYS);
                    if (!explanations.request(differenceId, channel, now, reviews.addWorkingDays(now, days))) {
                        throw statusConflict();
                    }
                    return find(differenceId);
                });
    }

    /** 1121-R2：登记渠道说明——请过说明、还没提交复核的收，逾期后才回的也收；重填的以后一次为准，每次的原话都进留痕。 */
    @GuardedAction(capability = PERM)
    @Transactional
    public ReconciliationDifferenceRecord recordExplanation(String differenceId, RecordReconciliationExplanationRequest request) {
        finance.requireReconciliationDifferenceInScope(differenceId, PERM);
        String explanation = requireText(require(request).explanation(), "explanation");
        return write("recordFinanceReconciliationExplanation:" + differenceId, request.idempotencyKey(), request,
                "finance.reconciliation.difference_explanation_recorded", "finance.reconciliation.difference_explanation_record_failed",
                Map.of("explanation", explanation), () -> {
                    finance.requirePlatformReconciliationAccess();
                    if (find(differenceId).explanationRequestedAt() == null) {
                        throw ApiException.conflict("RECONCILIATION_EXPLANATION_NOT_REQUESTED", "这笔差异还没请渠道说明，请过之后再登记渠道的说明");
                    }
                    if (!explanations.explain(differenceId, explanation)) {
                        throw statusConflict();
                    }
                    return find(differenceId);
                });
    }

    /**
     * 提交关闭复核：只收待处理；所附凭证须真实存在并追加进原件附件（补原件即在此补）；人工录入合并后仍无原件拒 409（ENUM:202「只能挂为待补凭证」）；
     * 否则进统一审批（每笔都进待审，动作名以 finance. 开头按涉钱 1 个工作日），记复核单号转待复核。范围闸在幂等之前。
     * 第十八批 AL 段 223-R1：勾选认定结果入应收应付台账的，先核可入账（{@link #ledgerSummary}），入账方向与金额写进复核摘要。
     * 1121-R3：勾选单方认定的不要求原件，条件与写进处理结论的那句见 {@link #unilateralReason}，两边金额写进复核摘要。
     */
    @GuardedAction(capability = PERM)
    @Transactional
    public ReconciliationDifferenceRecord submitReview(String differenceId, CloseReconciliationDifferenceRequest request) {
        finance.requireReconciliationDifferenceInScope(differenceId, PERM);
        return write("closeFinanceReconciliationDifference:" + differenceId, request == null ? null : request.idempotencyKey(), request,
                "finance.reconciliation.difference_review_submitted", "finance.reconciliation.difference_review_submit_failed", Map.of(), () -> {
                    finance.requirePlatformReconciliationAccess();
                    CloseReconciliationDifferenceRequest actual = require(request);
                    String closeReason = requireText(actual.closeReason(), "close_reason");
                    ReconciliationDifferenceRecord difference = find(differenceId);
                    if (!"pending_handling".equals(difference.status())) {
                        throw statusConflict();
                    }
                    List<String> added = actual.evidenceAttachmentIds() == null ? List.of() : actual.evidenceAttachmentIds();
                    if (!added.isEmpty()) {
                        attachments.requireExisting(added, "evidence_attachment_ids");
                    }
                    LinkedHashSet<String> merged = new LinkedHashSet<>(difference.evidenceAttachmentIds());
                    merged.addAll(added);
                    List<String> evidence = List.copyOf(merged);
                    boolean unilateral = Boolean.TRUE.equals(actual.unilateral());
                    if (unilateral) {
                        closeReason = unilateralReason(difference, evidence.isEmpty(), closeReason);
                    } else if ("manual".equals(difference.source()) && evidence.isEmpty()) {
                        throw ApiException.conflict("RECONCILIATION_EVIDENCE_PENDING", "人工录入未附渠道对账单原件，只能挂为待补凭证，补上原件后再提交复核");
                    }
                    boolean ledgerEntry = Boolean.TRUE.equals(actual.ledgerEntry());
                    String summary = "对账差异 " + difference.id() + "（" + typeLabel(difference) + "，差额 " + yuan(difference.amountCent())
                            + " 元）处理结论：" + closeReason + (unilateral ? "；核销以平台在线核销记录为准、资金以银行实际到账为准：平台记录 "
                            + yuan(difference.expectedAmountCent()) + " 元、实际到账 " + yuan(difference.actualAmountCent()) + " 元、差 "
                            + yuan(difference.amountCent()) + " 元" : "") + (ledgerEntry ? ledgerSummary(difference) : "");
                    String reviewId = reviews.evaluate(new SupervisorReviewEvaluateRequest(actual.idempotencyKey() + ":review", closeReason, evidence,
                            REVIEW_ACTION, REVIEW_OBJECT, difference.id(), difference.amountCent(), summary,
                            trimToNull(actual.finalApproverId()), List.of())).reviewId();
                    if (!repository.submitReconciliationDifferenceReview(difference.id(), closeReason, evidence, reviewId, ledgerEntry, Instant.now())) {
                        throw statusConflict();
                    }
                    return find(differenceId);
                });
    }

    /**
     * 审批结论回写：通过才关闭（记终审人），照原一步关闭向往来商户发认定结果短信（第十八批第 13 条）；驳回退回待处理，可再提交复核，
     * 审计带驳回意见。申请人与受益人不得审批由统一审批引擎保证。第十八批 AL 段 223-R1（BSM:1751「高价值差异复核通过才入账、同一差异只入账一次」）：
     * 提交时勾选入账的，在差异真正转已关闭的同一处向原往来方入应收应付台账——关闭是带待复核与复核单号条件的单句更新、只成功一次，审批重放不再发结论事件，
     * 台账号按来源＋差异号确定，同一差异只入一次。
     */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord decision) {
        if (!REVIEW_ACTION.equals(decision.actionType()) || !REVIEW_OBJECT.equals(decision.objectType())) {
            return;
        }
        String differenceId = decision.objectId();
        Instant now = Instant.now();
        if ("approved".equals(decision.reviewStatus())) {
            repository.closeReconciliationDifference(differenceId, decision.reviewId(), authorizationService.currentActor().id(), now)
                    .ifPresent(closeReason -> {
                        ReconciliationDifferenceRecord difference = find(differenceId);
                        Optional<ArApItemRecord> origin = originItem(difference);
                        if (difference.ledgerEntry()) {
                            ArApItemRecord item = origin.orElseThrow();
                            finance.postReconciliationDifference(differenceId, ledgerDirection(item, difference), item, difference.amountCent());
                        }
                        origin.ifPresent(item -> finance.notifyMerchantAmount(item.counterpartyId(), "reconciliation_difference",
                                difference.amountCent(), typeLabel(difference) + "；认定结果：" + closeReason, null,
                                item.projectId(), difference.id()));
                        auditEventService.recordSuccess("finance.reconciliation.difference_closed", PERM, REVIEW_OBJECT, differenceId, null, null,
                                Map.of("review_id", decision.reviewId(), "close_reason", closeReason));
                    });
        } else if ("rejected".equals(decision.reviewStatus())
                && repository.returnReconciliationDifferenceToHandling(differenceId, decision.reviewId(), now)) {
            String comment = auditEventService.searchOperationEvents("supervisor_review", decision.reviewId(), null,
                            "governance.supervisor_review.decided", null, null, 1, null).stream()
                    .findFirst().map(event -> event.metadata().get("comment")).map(String::valueOf).orElse("");
            auditEventService.recordSuccess("finance.reconciliation.difference_review_rejected", PERM, REVIEW_OBJECT, differenceId, null, null,
                    Map.of("review_id", decision.reviewId(), "comment", comment));
        }
    }

    /**
     * 18Y 复核修复（ENUM:202「渠道接入前的人工录入必须同时上传渠道提供的对账单原件作为凭证，复核人须比对原件与录入值后签字」）：不带商户编号的账号回读
     * 渠道对账单原件时，引用该附件的对账差异里有一笔——本人是其当前关闭复核单的审批人、被转发人，或持 finance.reconciliation.view 且可触及其所属批次
     * （口径同 {@link FinanceService#requireReconciliationDifferenceInScope}）——即可看（证据附件回读调）。
     */
    public boolean canViewStatement(String attachmentId) {
        String actorId = authorizationService.currentActor().id();
        for (String differenceId : repository.listReconciliationDifferenceIdsByEvidenceAttachment(attachmentId)) {
            String reviewId = find(differenceId).reviewId();
            if (reviewId != null && supervisorReviews.listChainNodes(reviewId).stream()
                    .anyMatch(node -> actorId.equals(node.approverId()) || actorId.equals(node.forwardedTo()))) {
                return true;
            }
            try {
                finance.requireReconciliationDifferenceInScope(differenceId, "finance.reconciliation.view");
                return true;
            } catch (ApiException outOfScope) {
                // 不可触及这笔差异的批次：看下一笔。
            }
        }
        return false;
    }

    /**
     * 第十八批 Y 段第 181 条 181-R2：项目两阶段停留时限（待识别、待处理顺序）；未配置的阶段按出厂默认 1 个工作日返回、上下限为空。
     * 项目须在 finance.reconciliation.policy.manage 可触及范围内（不填取本人项目）。
     */
    public List<ReconciliationStageLimit> stageLimits(String projectId) {
        String project = authorizationService.requireReachableProject(projectId, POLICY_PERM, AuthorizationService.PROJECT_OUT_OF_REACH);
        List<ReconciliationStageLimit> saved = repository.listReconciliationStageLimits(project);
        return STAGES.stream().map(stage -> saved.stream().filter(limit -> limit.stage().equals(stage)).findFirst()
                .orElse(new ReconciliationStageLimit(project, stage, DEFAULT_WORKING_DAYS, null, null))).toList();
    }

    /** 181-R2：配置项目某一阶段的停留时限——时限与上下限须同时填写，1 ≤ 下限 ≤ 时限 ≤ 上限（工作日），否则 400；范围闸在幂等之前。 */
    public ReconciliationStageLimit saveStageLimit(String projectId, ReconciliationStageLimitRequest request) {
        String project = authorizationService.requireReachableProject(projectId, POLICY_PERM, AuthorizationService.PROJECT_OUT_OF_REACH);
        return operations.executeWrite("saveFinanceReconciliationStageLimit:" + project, request == null ? null : request.idempotencyKey(),
                request, ReconciliationStageLimit.class, SAVE_LIMIT, () -> {
                    ReconciliationStageLimit limit = validated(project, require(request));
                    repository.saveReconciliationStageLimit(limit, authorizationService.currentActor().id());
                    return limit;
                }, saved -> project, Map.of());
    }

    /**
     * 181-R2（ENUM:191「待识别与待处理两个阶段各自的停留时限为业务参数，按项目可配，出厂默认 1 个工作日，须同时配置上下限；超时未推进的，系统自动提醒并
     * 升级到上一级负责人。」）：{@link FinanceReconciliationEscalationJob} 的业务规则，系统作业没有登录人，不走员工范围闸。待识别、待处理的差异自进入本阶段起
     * 按所属项目该阶段的时限（工作日，口径同统一审批）到期；到期的本阶段只升级一次（条件写入），给当前负责人发员工系统通知，负责人有直接上级的改为上一级
     * 并同样通知，没有上级的只提醒。待复核属统一审批，由 {@link SupervisorReviewService#escalateOverdue} 按 PGM:529 处理，不在此扫。返回本轮处理的差异数。
     * 1121-R2（ENUM:202「由渠道限期说明」；ENUM:191「各阶段由财务岗全程负责」）：渠道过了期限没说明的，提醒当时的负责人一次，不升级。
     * ponytail: 每条待扫差异各查一次假期表；待扫差异多到成为负担时按项目与阶段缓存到期时刻。
     */
    @Transactional
    public int escalateOverdue(Instant now) {
        int handled = 0;
        for (ReconciliationEscalationCandidate due : repository.listReconciliationEscalationCandidates()) {
            int days = due.workingDays() == null ? DEFAULT_WORKING_DAYS : due.workingDays();
            if (reviews.addWorkingDays(due.stageEnteredAt(), days).isAfter(now)) {
                continue;
            }
            String from = due.responsibleUserId();
            String to = supervisorReviews.findDirectSuperior(from).orElse(null);
            if (!repository.markReconciliationDifferenceEscalated(due.id(), due.status(), to, now)) {
                continue;
            }
            String title = "对账差异超时：" + due.id();
            String body = "对账差异 " + due.id() + " 处于" + STAGE_LABELS.get(due.status()) + "已超过停留时限（" + days + " 个工作日）仍未推进，"
                    + (to == null ? "负责人没有上一级，仅提醒。" : "已升级给上一级负责人 " + to + "。");
            int notified = notify(from, title, body, now) + (to == null ? 0 : notify(to, title, body, now));
            auditEventService.recordSuccess("finance.reconciliation_difference.escalated", PERM, REVIEW_OBJECT, due.id(), null, null,
                    Map.of("stage", due.status(), "from", from, "to", to == null ? from : to, "notified", notified));
            handled++;
        }
        for (ReconciliationChannelExplanations.Overdue due : explanations.claimOverdue(now)) {
            int notified = notify(due.responsibleUserId(), "渠道逾期未说明：" + due.differenceId(), "对账差异 " + due.differenceId() + " 请"
                    + PaymentConfirmationService.channelLabel(due.channel()) + "说明的期限 " + TIME.format(due.dueAt())
                    + " 已过，渠道还没说明。渠道回了就登记渠道说明，一直不说明可以提交单方认定。", now);
            auditEventService.recordSuccess("finance.reconciliation_difference.explanation_overdue", PERM, REVIEW_OBJECT, due.differenceId(),
                    null, null, Map.of("channel", due.channel(), "notified", notified));
            handled++;
        }
        return handled;
    }

    /** 181-R2：给该账号的员工档案发一条员工系统通知；没有员工档案的不发，返回发出条数。 */
    private int notify(String userId, String title, String body, Instant now) {
        return staffRepository.findProfileByUserId(userId).map(profile -> {
            staffRepository.saveNotice(new EmployeeNoticeRecord("notice_" + UUID.randomUUID().toString().replace("-", ""), profile.id(),
                    "system_notice", title, body, false, "pending", null, "system", now, now));
            return 1;
        }).orElse(0);
    }

    private static ReconciliationStageLimit validated(String project, ReconciliationStageLimitRequest request) {
        if (!STAGES.contains(request.stage())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "阶段或渠道不在可配清单里");
        }
        Integer days = request.workingDays();
        Integer min = request.minWorkingDays();
        Integer max = request.maxWorkingDays();
        if (days == null || min == null || max == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "停留时限与时限上下限须同时填写");
        }
        if (min < 1 || min > days || days > max) {
            throw ApiException.badRequest("VALIDATION_FAILED", "须满足 1 ≤ 时限下限 ≤ 停留时限 ≤ 时限上限（工作日）");
        }
        return new ReconciliationStageLimit(project, request.stage(), days, min, max);
    }

    private ReconciliationDifferenceRecord write(String operationId, String idempotencyKey, Object request, String successEvent,
            String failureEvent, Map<String, Object> metadata, Supplier<ReconciliationDifferenceRecord> action) {
        return operations.executeWrite(operationId, idempotencyKey, request, ReconciliationDifferenceRecord.class,
                AuditedOperation.of(successEvent, failureEvent, PERM, REVIEW_OBJECT), action,
                value -> value instanceof ReconciliationDifferenceRecord record ? record.id() : null, metadata);
    }

    private ReconciliationDifferenceRecord find(String differenceId) {
        return repository.findReconciliationDifferenceById(differenceId)
                .orElseThrow(() -> ApiException.notFound("RECONCILIATION_DIFFERENCE_NOT_FOUND", "对账差异不存在或已被删除"));
    }

    private static <T> T require(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private static ApiException statusConflict() {
        return ApiException.conflict("RECONCILIATION_DIFFERENCE_STATUS_CONFLICT", "对账差异当前状态不能办理该步骤，请刷新后按待识别、待处理、待复核的顺序办理");
    }

    private static String typeLabel(ReconciliationDifferenceRecord difference) {
        return DIFFERENCE_TYPE_LABELS.getOrDefault(difference.differenceType(), difference.differenceType());
    }

    /**
     * 1121-R3（ENUM:191「长期无法取得渠道凭证或渠道逾期不说明的差异（含挂为待补凭证的录入），经审批后……单方认定后关闭，关闭原因与依据永久留痕」）：
     * 请过渠道说明、过了期限，并且渠道没说明或仍没有原件的才能单方认定，否则 409；返回前面写明渠道、请说明与期限日期、缺什么的处理结论。
     */
    private static String unilateralReason(ReconciliationDifferenceRecord difference, boolean statementMissing, String conclusion) {
        boolean silent = difference.channelExplanation() == null;
        if (difference.explanationRequestedAt() == null || Instant.now().isBefore(difference.explanationDueAt()) || !silent && !statementMissing) {
            throw ApiException.conflict("RECONCILIATION_UNILATERAL_NOT_ALLOWED",
                    "请过渠道说明、过了说明期限，并且渠道没说明或仍没有对账单原件的差异才能单方认定");
        }
        String reason = "单方认定（" + PaymentConfirmationService.channelLabel(difference.explanationChannel()) + "，"
                + difference.explanationRequestedAt().atZone(LocalZone.ID).toLocalDate() + " 请其说明，期限 "
                + difference.explanationDueAt().atZone(LocalZone.ID).toLocalDate() + (silent ? "，逾期未说明" : "")
                + (statementMissing ? "，未取得对账单原件" : "") + "）：" + conclusion;
        if (reason.length() > 1000) {
            throw ApiException.badRequest("VALIDATION_FAILED", "处理结论加上系统写明的单方认定依据超过 1000 字，请写短一些");
        }
        return reason;
    }

    /**
     * 第十八批 AL 段第 223 条 223-R1（BSM:1751「高价值差异复核通过才入账、同一差异只入账一次」；BSM:1746「资金以银行实际到账为准」）：勾选入账须差额大于 0、
     * 业务单号追得到原往来台账（收款记录或已核验的经销到账），否则 400；返回追加进复核摘要的入账说明，供审批人看方向与金额。
     */
    private String ledgerSummary(ReconciliationDifferenceRecord difference) {
        if (difference.amountCent() <= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "差额为 0，无需入应收应付台账");
        }
        ArApItemRecord origin = originItem(difference).orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED",
                "该差异的业务单号不是收款记录或已核验的经销到账记录，没有可入账的原往来台账"));
        return "；认定后入应收应付台账：向往来方 " + origin.counterpartyId() + " 记"
                + ("receivable".equals(ledgerDirection(origin, difference)) ? "应收" : "应付") + " " + yuan(difference.amountCent())
                + " 元（原台账 " + origin.itemNo() + "）";
    }

    /** 223-R1：业务单号对应的原往来台账（收款记录或已核验的经销到账，见 {@link FinanceRepository#findReconciliationOriginArApItem}）。 */
    private Optional<ArApItemRecord> originItem(ReconciliationDifferenceRecord difference) {
        return difference.businessRef() == null ? Optional.empty() : repository.findReconciliationOriginArApItem(difference.businessRef());
    }

    /** 223-R1：实际到账少于平台记录取原台账同方向（原为应收即对方仍欠，原为应付即我方仍欠），否则取反方向。 */
    private static String ledgerDirection(ArApItemRecord origin, ReconciliationDifferenceRecord difference) {
        String opposite = "receivable".equals(origin.direction()) ? "payable" : "receivable";
        return difference.actualAmountCent() < difference.expectedAmountCent() ? origin.direction() : opposite;
    }

    private static String yuan(long cent) {
        return BigDecimal.valueOf(cent, 2).toPlainString();
    }
}
